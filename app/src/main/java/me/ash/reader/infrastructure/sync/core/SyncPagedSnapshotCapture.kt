package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 固定视图按实体输出完整字段候选，历史证据保留在数据库而不是整 lane 集合。 */
class SyncPagedSnapshotCapture @Inject constructor(
    database: AndroidDatabase,
    private val rows: SyncSnapshotSqlRows,
) {
    // 冻结转换只读取当前 cut 的副本，普通业务调用继续访问自身数据库。
    private val liveDatabase = database
    private val database get() = me.ash.reader.infrastructure.sync.core.SyncFrozenSourceContext.database(liveDatabase)

    @Inject lateinit var aliases: AndroidSyncAliasResolver
    @Inject lateinit var feedConfigs: SyncPagedFeedConfig
    @Inject lateinit var operationEvidence: SyncPagedOperationEvidence
    @Inject lateinit var history: SyncFrozenFieldHistory
    @Inject lateinit var fieldRows: SyncFieldStateRows
    data class Context(val cut: SyncGenesisCut, val writer: SyncSnapshotPageWriter)
    data class Entity(val context: Context, val lane: String, val entity: SyncGenesisProjectionEntity)

    /** 当前实体和字段 winner 先输出，再逐条追加同代次历史候选。 */
    suspend fun appendEntity(input: Entity) {
        val entity = input.entity
        val configs = feedConfigs.capture(SyncPagedFeedConfig.Capture(input.context.cut.syncSpaceId, entity))
        if (configs != null) {
            for (config in configs) appendSingle(input.copy(entity = config))
            return
        }
        val key = ReaderEntityKey(input.context.cut.syncSpaceId, entity.entityType, entity.entitySyncId, entity.generation)
        val members = aliases.componentMembers(key)
        val states = ReaderFieldPayload.provisionalFields(entity.entityType)
        if (members.size > 1 && states.isNotEmpty()) {
            appendAliases(input, members)
            return
        }
        for (id in members.sorted()) appendSingle(input.copy(entity = entity.copy(entitySyncId = id)))
    }

    private data class FrozenEntity(
        val input: Entity,
        val scope: SyncFrozenFieldHistory.Scope,
        val snapshot: SyncFrozenFieldHistory.Snapshot,
    )

    /** 单一身份继续从物理行捕获；每个字段只读当前代次。 */
    private suspend fun appendSingle(input: Entity) {
        val fields = Json.parseToJsonElement(input.entity.fieldsJson).jsonObject
        appendFrozen(freeze(input, fields), fields)
    }

    /** 同一行的各个逻辑身份先确定各自寄存器，再允许生成 Genesis，不能按遍历顺序推断归属。 */
    private suspend fun appendAliases(input: Entity, members: Set<String>) {
        val entity = input.entity
        val physical = Json.parseToJsonElement(entity.fieldsJson).jsonObject
        val space = input.context.cut.syncSpaceId
        val keys = members.sorted().map { ReaderEntityKey(space, entity.entityType, it, entity.generation) }
        val frozen = keys.associateWith { key ->
            freeze(input.copy(entity = entity.copy(entitySyncId = key.id)), physical)
        }
        val owned = ReaderAliasSnapshot(database, fieldRows, frozen.mapValues { it.value.snapshot })
        for ((key, item) in frozen) {
            val fields = owned.fields(key, physical)
            appendFrozen(item, fields)
        }
    }

    /** 快照索引保留行定位符，不为别名组件加载历史候选或多份正文。 */
    private fun freeze(input: Entity, fields: JsonObject): FrozenEntity {
        val entity = input.entity
        val scope = SyncFrozenFieldHistory.Scope(database.openHelper.writableDatabase, input.context.cut.syncSpaceId, entity)
        val keys = fields.keys.mapTo(mutableSetOf()) { register(entity.entityType, it) }
        return FrozenEntity(input, scope, history.snapshot(scope, keys))
    }

    /** ENTITY 和 FIELD_VERSION 必须由同一份身份值生成。 */
    private suspend fun appendFrozen(item: FrozenEntity, fields: JsonObject) {
        val (input, scope, snapshot) = item
        val entity = input.entity
        SyncConfigExport.requireExportable(entity.entityType, fields)
        input.context.writer.append(input.lane, "ENTITY", buildJsonObject {
            put("entityType", entity.entityType); put("entitySyncId", entity.entitySyncId)
            put("generation", entity.generation); put("fields", fields)
        })
        for ((sourceField, value) in fields) {
            if (entity.entityType == "article" && sourceField == "fullContentHash" && value == JsonNull) continue
            val field = register(entity.entityType, sourceField)
            val version = winner(input, Field(field, SyncOperationCanonicalizer.canonicalValue(value)), snapshot.current(field))
            appendVersion(input, snapshot, version)
        }
        history.candidates(scope) { appendVersion(input, snapshot, it) }
    }

    private data class Field(val id: String, val canonical: String)

    /** 正文 hash 的 ENTITY 名称与实际字段寄存器名称遵循既有跨端协议。 */
    private fun register(type: String, name: String): String =
        if (type == "article" && name == "fullContentHash") SYNC_ARTICLE_FULL_CONTENT_FIELD else name

    /** 只有同代次、同规范值且因果证据齐备的寄存器才能复用原版本，否则由此次 Genesis 声明。 */
    private fun winner(input: Entity, field: Field, persisted: JsonObject?): JsonObject {
        val entity = input.entity
        val existing = persisted?.takeIf {
            SyncOperationCanonicalizer.canonicalJson(it.getValue("valueJson").jsonPrimitive.content) == field.canonical
        }?.takeIf {
            SyncVersionToken.source(it.getValue("versionToken").jsonPrimitive.content) == SyncVersionSource.GENESIS ||
                (it["causalContextJson"] != JsonNull && it["logicalClock"] != JsonNull)
        }
        return existing ?: buildJsonObject {
            put("entityType", entity.entityType); put("entitySyncId", entity.entitySyncId)
            put("entityGeneration", entity.generation); put("fieldId", field.id); put("valueJson", field.canonical)
            put("versionToken", SyncVersionToken.genesis(SyncVersionToken.Genesis(input.context.cut.genesisBaselineId, input.lane), entity.entitySyncId, field.id))
            put("causalContextJson", JsonNull); put("logicalClock", JsonNull)
        }
    }

    /** 剔除本地存储字段后生成共享 FV；历史 Genesis 基线也必须进入因果观察索引。 */
    private suspend fun appendVersion(input: Entity, snapshot: SyncFrozenFieldHistory.Snapshot, value: JsonObject) {
        val (context, lane) = input
        SyncConfigExport.checkVersion(value)
        val prior = snapshot.takePrior(value.getValue("fieldId").jsonPrimitive.content)
        if (prior != null) {
            val predecessor = SyncSnapshotRollbackCandidate.capture(
                SyncSnapshotRollbackCandidate.Input(context.cut.syncSpaceId, lane, value),
                confirmedPrior(input, value, prior),
            )
            SyncConfigExport.checkVersion(predecessor)
            context.writer.append(lane, "FIELD_VERSION", predecessor)
            context.writer.append(lane, "GENESIS", buildJsonObject { put("genesisBaselineId", predecessor.getValue("versionToken").jsonPrimitive.content.split('|')[1]) })
        }
        val fields = listOf("entityType", "entitySyncId", "entityGeneration", "fieldId", "valueJson",
            "versionToken", "causalContextJson", "logicalClock")
        val token = value.getValue("versionToken").jsonPrimitive.content
        val genesis = SyncVersionToken.source(token) == SyncVersionSource.GENESIS
        val commitment = fields.associateWith { field ->
            when {
                genesis && field in listOf("causalContextJson", "logicalClock") -> JsonNull
                // 本地寄存器可能保留对象原顺序；跨端候选必须使用原操作的规范因果编码。
                field == "causalContextJson" && value.getValue(field) != JsonNull ->
                    kotlinx.serialization.json.JsonPrimitive(SyncOperationCanonicalizer.canonicalJson(value.getValue(field).jsonPrimitive.content))
                else -> value.getValue(field)
            }
        }
        val evidence = if (context.writer.deferred) emptyMap() else operationEvidence.capture(context.cut.syncSpaceId, value)
        context.writer.append(lane, "FIELD_VERSION", JsonObject(commitment + evidence))
        if (genesis) {
            context.writer.append(lane, "GENESIS", buildJsonObject { put("genesisBaselineId", token.split('|')[1]) })
        }
    }

    /** 老库撤销已完成时不会再触发寄存器修复，冻结捕获仍须按原身份的精确 token 核实旧值。 */
    private fun confirmedPrior(input: Entity, value: JsonObject, prior: JsonObject): String {
        val raw = prior.getValue("valueJson").jsonPrimitive.content
        val baseline = ReaderRollbackBaseline.decode(raw)
        if (baseline.token == null) return raw
        val entity = input.entity
        val key = ReaderEntityKey(input.context.cut.syncSpaceId, entity.entityType, entity.entitySyncId, entity.generation)
        val scope = key.candidates(value.getValue("fieldId").jsonPrimitive.content)
        return baseline.confirmed(fieldRows, scope).encoded()
    }

    /** 有效历史逐条转为候选，并拒绝固定 cut 尚未覆盖的已应用操作。 */
    suspend fun retainHistory(context: Context) {
        val sql = database.openHelper.writableDatabase
        val query = """SELECT o.rowid FROM sync_operation_log o WHERE o.syncSpaceId=? AND o.buildStatus<>'REJECTED'
            AND NOT EXISTS(SELECT 1 FROM sync_inbox_operation i WHERE i.operationId=o.operationId AND i.state<>'APPLIED')
            ORDER BY o.replicationLaneId,o.actorIncarnationId,o.sequence"""
        rows.forEachRowId(SyncSnapshotSqlRows.Selection(sql, query, arrayOf(context.cut.syncSpaceId))) { id ->
            retainOperation(context, rows.readRow(SyncSnapshotSqlRows.Row(sql, "sync_operation_log", id)))
        }
    }

    /** 候选 token 保持原始操作 dot，不能由捕获时间或页面顺序替代历史因果身份。 */
    private suspend fun retainOperation(context: Context, row: JsonObject) {
        val lane = row.getValue("replicationLaneId").jsonPrimitive.content
        val actor = row.getValue("actorIncarnationId").jsonPrimitive.content
        val sequence = row.getValue("sequence").jsonPrimitive.long
        check(sequence <= (context.cut.laneFrontiers[lane]?.get(actor) ?: 0L)) {
            "REBASE_UNSAFE: materialized Operation exceeds fixed Snapshot cut: $lane/$actor/$sequence"
        }
        val payload = Json.parseToJsonElement(row.getValue("payloadJson").jsonPrimitive.content).jsonObject
        val mutation = row.getValue("operationType").jsonPrimitive.content
        if (mutation !in FIELD_MUTATIONS) return
        val entity = ReaderEntityKey(context.cut.syncSpaceId, row.getValue("entityType").jsonPrimitive.content,
            row.getValue("entitySyncId").jsonPrimitive.content, row.getValue("entityGeneration").jsonPrimitive.long)
        val fields = ReaderFieldPayload.evidence(entity, mutation, payload)
        val token = SyncVersionToken.operation(actor, lane, sequence)
        for ((field, value) in fields) {
            val version = SyncFieldVersionEntity(
                syncSpaceId = entity.space, entityType = entity.type, entitySyncId = entity.id, fieldId = field,
                entityGeneration = entity.generation, versionToken = token,
                sourceOperationId = row.getValue("operationId").jsonPrimitive.content,
                valueJson = SyncOperationCanonicalizer.canonicalValue(value), updatedAt = context.cut.capturedAt,
                causalContextJson = row.getValue("causalContextJson").jsonPrimitive.content,
                logicalClock = row.getValue("logicalClock").jsonPrimitive.long,
            )
            database.syncInboxDao().upsertFieldCandidate(SyncFieldCandidateEntity(version))
            if (entity.type == "feed" && field == "sourceType") restoreSignedSourceType(version, value.jsonPrimitive.content)
        }
    }

    /** 旧增量曾把 RSS 等枚举转为小写存入寄存器。冻结副本只修复同一 Dot，保留签名原值。 */
    private suspend fun restoreSignedSourceType(version: SyncFieldVersionEntity, wire: String) {
        if (wire == wire.trim().lowercase()) return
        val dao = database.syncInboxDao()
        val current = dao.findFieldVersion(version.syncSpaceId, version.entityType, version.entitySyncId, version.fieldId)
            ?: return
        if (current.entityGeneration == version.entityGeneration && current.versionToken == version.versionToken) {
            dao.upsertFieldVersionRow(version)
        }
    }

    private companion object {
        /** 只有真实字段变更属于候选来源；删除有独立的墓碑证明。 */
        val FIELD_MUTATIONS = setOf("FIELD_SET", "UPSERT", "RELATION_SET")
    }
}
