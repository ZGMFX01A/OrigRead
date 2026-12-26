package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** 字段是寄存器原值，正文额外携带引用，绝不把正文文本本身写入操作。 */
internal data class LocalMutation(
    val owner: ReaderEntityKey,
    val lane: SyncReplicationLane,
    val type: SyncMutationType,
    val fields: JsonObject = JsonObject(emptyMap()),
    val body: SyncPayloadBlobRefWire? = null,
) {
    /** 只声明本代实际写入的字段，删除不捎带旧一代的版本。 */
    fun entry(prior: List<LocalObservedField>): SyncOutboxAllocator.Entry {
        val observed = prior.filter { it.entityGeneration == owner.generation && it.fieldId in fields }
            .sortedBy { it.fieldId }
        val draft = SyncOutboxDraft(
            entityType = owner.type, entitySyncId = owner.id, entityGeneration = owner.generation,
            mutationType = type, payloadJson = payload().toString(),
            observedEntityVersionJson = if (type == SyncMutationType.GLOBAL_DELETE && lane == SyncReplicationLane.CONFIG) null
                else buildJsonObject { observed.forEach { put(it.fieldId, it.versionToken) } }.toString(),
        )
        return SyncOutboxAllocator.Entry(lane, draft)
    }

    /** 保留三种现有 Reader 载荷格式，FIELD_SET 一次只能更新一个字段。 */
    private fun payload() = buildJsonObject {
        when (type) {
            SyncMutationType.UPSERT -> put("fields", fields)
            SyncMutationType.FIELD_SET -> {
                val (name, value) = fields.entries.single()
                put("field", name)
                put("value", value)
                if (body != null) put("blobRefs", buildJsonArray {
                    add(BLOB_JSON.encodeToJsonElement(SyncPayloadBlobRefWire.serializer(), body))
                })
            }
            SyncMutationType.GLOBAL_DELETE -> Unit
            else -> error("Unsupported Reader mutation: $type")
        }
    }

    private companion object {
        /** 正文清单包括默认属性，保持现有附件编码。 */
        val BLOB_JSON = Json { encodeDefaults = true }
    }
}

/** 本机所有 Reader 域统一写入 Dot、原始候选、胜者和删除见证。调用方持有业务事务。 */
class LocalMutationJournal @Inject constructor(
    private val database: AndroidDatabase,
    private val allocator: SyncOutboxAllocator,
    private val blobs: SyncBlobStateService,
) {
    /** 组件只签一条删除；旧别名多个物理行不得耗用多个删除序号。 */
    internal suspend fun append(context: SyncWritableActorContext, input: List<LocalMutation>) {
        if (input.isEmpty()) return
        val inbox = database.syncInboxDao()
        val deleted = input.filter { it.type == SyncMutationType.GLOBAL_DELETE }.map { it.owner }
        val aliases = inbox.localAliases(context.syncSpaceId, deleted)
        val seen = hashSetOf<ReaderEntityKey>()
        val changes = input.filter { change ->
            change.type != SyncMutationType.GLOBAL_DELETE || seen.add(aliases.representative(change.owner))
        }
        val previous = observed(context.syncSpaceId, changes)
        val entries = changes.map { it.entry(previous[it.owner.type to it.owner.id].orEmpty()) }
        val coverage = inbox.listCoverage(context.syncSpaceId).map {
            SyncAppliedFrontierEntity(syncSpaceId = it.syncSpaceId, replicationLaneId = it.replicationLaneId,
                actorIncarnationId = it.actorIncarnationId, appliedPrefix = it.appliedPrefix, updatedAt = it.updatedAt)
        }
        val batch = SyncOutboxAllocator.Batch(entries, coverage)
        val rows = allocator.allocate(database.syncOutboxDao(), context, batch)
        val updates = mutableListOf<SyncFieldVersionEntity>()
        for ((index, row) in rows.withIndex()) {
            val change = changes[index]
            if (change.type == SyncMutationType.GLOBAL_DELETE) {
                delete(row, aliases.members(change.owner))
            } else {
                updates += versions(row, change.fields)
            }
        }
        if (updates.isEmpty()) return
        inbox.upsertFieldCandidates(updates.map(::SyncFieldCandidateEntity))
        inbox.upsertFieldVersionRows(updates)
    }

    /** 不读取上次的正文及因果大列；批量标记已读只需查询命中的文章身份。 */
    private suspend fun observed(space: String, changes: List<LocalMutation>): Map<Pair<String, String>, List<LocalObservedField>> {
        val updates = changes.filter { it.fields.isNotEmpty() }.groupBy { it.owner.type }
        return buildMap {
            for ((type, group) in updates) {
                val rows = group.map { it.owner.id }.chunked(LOCAL_MUTATION_KEYS).flatMap {
                    database.syncInboxDao().observedFields(space, type, it)
                }
                putAll(rows.groupBy { type to it.entitySyncId })
            }
        }
    }

    /** 本机写入的候选保存真实操作来源，日志签名尚未完成时也能参与因果裁决。 */
    private fun versions(row: SyncOutboxEntity, fields: JsonObject): List<SyncFieldVersionEntity> {
        val token = row.token()
        val source = row.operationId()
        return fields.map { (field, value) ->
            SyncFieldVersionEntity(
                syncSpaceId = row.syncSpaceId, entityType = row.entityType, entitySyncId = row.entitySyncId,
                fieldId = field, entityGeneration = row.entityGeneration, versionToken = token, sourceOperationId = source,
                valueJson = value.toString(), updatedAt = row.createdAt, causalContextJson = row.causalContextJson,
                logicalClock = row.sequence,
            )
        }
    }

    /** 一条全局删除覆盖同代所有逻辑别名，即便别名没有自己的物理文章，也清理其真实正文引用。 */
    private suspend fun delete(row: SyncOutboxEntity, members: Set<String>) {
        val witness = SyncTombstoneEntity(syncSpaceId = row.syncSpaceId, entityType = row.entityType,
            entitySyncId = row.entitySyncId, entityGeneration = row.entityGeneration, versionToken = row.token(),
            sourceOperationId = row.operationId(), updatedAt = row.createdAt)
        for (member in members) {
            database.syncInboxDao().upsertTombstone(witness.copy(entitySyncId = member))
            if (row.entityType == "article") blobs.removeOwnerReferences(
                syncSpaceId = row.syncSpaceId, lane = row.replicationLaneId, ownerEntityType = row.entityType,
                ownerEntitySyncId = member, ownerEntityGeneration = row.entityGeneration,
            )
        }
    }

    private fun SyncOutboxEntity.token() = SyncVersionToken.operation(actorIncarnationId, replicationLaneId, sequence)
    private fun SyncOutboxEntity.operationId() =
        SyncOperationCanonicalizer.operationId(syncSpaceId, actorIncarnationId, replicationLaneId, sequence)
}

/** 同一代别名才共享删除及父配置槽位。 */
internal class LocalAliases(private val ids: Map<Triple<String, String, Long>, Set<String>>) {
    fun members(owner: SyncIdentityMappingEntity) = members(owner.localKey())
    fun representative(owner: ReaderEntityKey) = owner.copy(id = members(owner).min())
    fun members(owner: ReaderEntityKey) =
        ids[Triple(owner.type, owner.id, owner.generation)] ?: setOf(owner.id)
}

/** 按受影响身份批量查询，避免对每篇无别名的文章单独查询。 */
internal suspend fun LocalMutationQueries.localAliases(space: String, owners: List<ReaderEntityKey>): LocalAliases {
    val index = mutableMapOf<Triple<String, String, Long>, MutableSet<String>>()
    for ((type, group) in owners.groupBy { it.type }) {
        val rows = group.map { it.id }.distinct().chunked(LOCAL_MUTATION_KEYS).flatMap { aliasMembers(space, type, it) }
        for (row in rows) index.getOrPut(Triple(type, row.id, row.generation)) { linkedSetOf() }.add(row.member)
    }
    return LocalAliases(index)
}

/** 写入寄存器只认空间、类型、同步 ID 和代次，不能使用本机主键。 */
internal fun SyncIdentityMappingEntity.localKey() = ReaderEntityKey(syncSpaceId, entityType, syncId, generation)
