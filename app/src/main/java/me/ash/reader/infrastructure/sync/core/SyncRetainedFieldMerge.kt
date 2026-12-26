package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 在调用者的业务事务中保留历史、写入胜者；批量 UPSERT 只查一次实体日志和离线队列。 */
class SyncRetainedFieldMerge @Inject constructor(
    private val database: AndroidDatabase,
    rows: SyncSnapshotSqlRows,
    private val fields: SyncFieldStateRows,
) {
    @Inject lateinit var resolver: SyncPagedFieldResolver
    @Inject lateinit var aliases: AndroidSyncAliasResolver
    @Inject lateinit var feedConfigs: SyncFeedConfigProjection
    private val history = ReaderFieldHistory(database, rows)

    /** 历史、GC 后的当前值和新操作均进入同一寄存器；不以到达顺序覆盖字段。 */
    internal suspend fun resolve(
        operation: SyncOperationEntity,
        changes: Map<String, JsonElement>,
        current: Map<String, SyncFieldVersionEntity>,
    ): Map<String, SyncFieldCandidate> {
        val entity = ReaderEntityKey(operation)
        val dao = database.syncInboxDao()
        if (current.isNotEmpty()) dao.upsertFieldCandidates(current.values.map(::SyncFieldCandidateEntity))
        history.retain(entity, changes.keys)
        val now = System.currentTimeMillis()
        val token = SyncVersionToken.operation(operation.actorIncarnationId, operation.replicationLaneId, operation.sequence)
        val candidates = changes.map { (field, value) ->
            val incoming = SyncFieldVersionEntity(entity.space, entity.type, entity.id, field, entity.generation,
                token, operation.operationId, SyncOperationCanonicalizer.canonicalJson(value.toString()), now,
                operation.causalContextJson, operation.logicalClock)
            SyncFieldCandidateEntity(incoming)
        }
        dao.upsertFieldCandidates(candidates)
        val winners = changes.keys.associateWith { field ->
            val scope = entity.candidates(field)
            val winner = checkNotNull(select(listOf(scope))) { "No retained candidate for ${entity.type}/$field" }
            winner.copy(updatedAt = now)
        }
        // 裁决使用的候选已经落盘；只更新胜者行，避免 DAO 再次插入同一候选。
        dao.upsertFieldVersionRows(winners.values.toList())
        return winners.mapValues { (field, winner) -> projectConfig(entity.candidates(field), winner) }
    }

    /** 撤销只补充本代次的合法历史；直接从胜者行取来源，不再回扫 Inbox 或逐条反查签名。 */
    internal suspend fun replacement(current: SyncFieldVersionEntity, revoked: Set<String>): SyncFieldVersionEntity? {
        val entity = ReaderEntityKey(current)
        // 撤销败选来源时，未被撤销的当前寄存器也必须参加重裁，包括已压缩的版本。
        if (current.sourceOperationId !in revoked) persist(current)
        history.retain(entity, setOf(current.fieldId))
        return select(listOf(entity.candidates(current.fieldId)), revoked)
    }

    /** 旧值捕获与最终投影必须基于同一组存活身份，只查一次别名图。 */
    internal suspend fun component(entity: ReaderEntityKey, changed: Set<String>): List<ReaderEntityKey> {
        if (entity.type !in LIBRARY_TYPES || SYNC_ARTICLE_FULL_CONTENT_FIELD in changed) return listOf(entity)
        val members = aliases.componentMembers(entity.space, entity.type, entity.id, entity.generation)
        return members.map { entity.copy(id = it) }.filter { it == entity || live(it) }
    }

    /** 同代存活别名联合决定共享行的值；各身份寄存器仍只保存自己的胜者。 */
    internal suspend fun shared(
        patch: ReaderPatch,
        active: List<ReaderEntityKey>,
        revoked: Set<String> = emptySet(),
    ): ReaderPatch {
        val entity = patch.entity
        if (active.size <= 1) return patch
        for (member in active) {
            if (member == entity) continue
            retain(member, patch.values.keys)
        }
        val winners = patch.values.keys.mapNotNull { field ->
            val scopes = active.map { it.candidates(field) }
            select(scopes, revoked)?.let { field to it }
        }.toMap()
        return ReaderPatch(entity,
            patch.values + winners.mapValues { Json.parseToJsonElement(it.value.valueJson) },
            patch.tokens + winners.mapValues { it.value.versionToken },
            winners.mapValues { ReaderEntityKey(it.value) })
    }

    /** 已清空的共享文章要按全部同代成员重新选择父关系，不能把任一历史父项当作现行归属。 */
    internal suspend fun articleParent(entity: ReaderEntityKey): ReaderParent? {
        val names = setOf("feedSyncId", "feedGeneration")
        val active = component(entity, names)
        for (member in active) retain(member, names)
        val selected = select(active.map { it.candidates("feedSyncId") }) ?: return null
        val source = ReaderEntityKey(selected)
        val paired = fields.findPaired(source.candidates("feedGeneration"), selected.versionToken)
        val generation = paired?.let { Json.parseToJsonElement(it.valueJson) }.readerGeneration("feedGeneration")
        return ReaderParent(Json.parseToJsonElement(selected.valueJson).jsonPrimitive.content, generation)
    }

    /** 跨别名选胜与原业务物化读取相同的当前值、历史和待签名操作。 */
    private suspend fun retain(member: ReaderEntityKey, names: Set<String>) {
        val prior = fields.current(member, names)
        if (prior.isNotEmpty()) database.syncInboxDao().upsertFieldCandidates(prior.values.map(::SyncFieldCandidateEntity))
        history.retain(member, names)
    }

    /** 没有直接映射时，别名可借同代业务行；墓碑和已复活的新代次都不能参与旧代裁决。 */
    private suspend fun live(entity: ReaderEntityKey): Boolean {
        val tombstone = database.syncInboxDao().findTombstone(entity.space, entity.type, entity.id)
        if (tombstone != null && tombstone.entityGeneration >= entity.generation) return false
        val direct = database.syncIdentityMappingDao().findBySyncId(entity.space, entity.type, entity.id)
        return direct == null || direct.generation == entity.generation
    }

    /** 单一候选无需二次读取；长历史仍由分页裁决器在轻量因果索引中选择。 */
    private fun select(scopes: List<SyncFieldStateRows.Candidates>, revoked: Set<String> = emptySet()): SyncFieldVersionEntity? {
        val records = {
            scopes.asSequence().flatMap(fields::candidates).filterNot { record ->
                revoked.isNotEmpty() && record.value["sourceOperationId"]?.jsonPrimitive?.contentOrNull in revoked
            }
        }
        val cursor = records().iterator()
        if (!cursor.hasNext()) return null
        val first = cursor.next()
        if (!cursor.hasNext()) return fields.selected(first)
        // 第一次遍历接续已打开的迭代；裁决器仅为读取最终胜者才重开序列。
        var initial = true
        val selected = resolver.resolveRecords(scopes.first().field.fieldId, {
            if (!initial) records() else {
                initial = false
                sequenceOf(first) + cursor.asSequence()
            }
        })
        return fields.selected(selected)
    }

    /** 同一 Feed 的别名按组件联合投影，但不把另一个身份的胜者搬到本寄存器。 */
    private suspend fun projectConfig(scope: SyncFieldStateRows.Candidates, winner: SyncFieldVersionEntity): SyncFieldCandidate {
        val candidate = SyncFieldCandidate(winner.fieldId, winner.valueJson, winner.versionToken,
            SyncVersionToken.source(winner.versionToken), causalContextJson = winner.causalContextJson,
            logicalClock = winner.logicalClock ?: GENESIS_CLOCK)
        val current = SyncFeedConfigProjection.Current(scope, candidate)
        val groups = feedConfigs.groups(current) ?: return candidate
        if (groups.size == 1) return candidate
        for (group in groups) {
            if (group == scope) continue
            val field = group.field
            val entity = ReaderEntityKey(field.syncSpaceId, field.entityType, field.entitySyncId, group.generation)
            fields.find(field)?.takeIf { it.entityGeneration == group.generation }?.let { persist(it) }
            history.retain(entity, setOf(field.fieldId))
        }
        return feedConfigs.project(current, groups)
    }

    private suspend fun persist(version: SyncFieldVersionEntity) =
        database.syncInboxDao().upsertFieldCandidate(SyncFieldCandidateEntity(version))

    private companion object {
        /** 正文与订阅配置已有各自的组件投影，其余 Library 字段由本组件处理。 */
        val LIBRARY_TYPES = setOf("article", "feed", "group")
        /** Genesis 候选未携带操作时钟时的协议起点。 */
        const val GENESIS_CLOCK = 0L
    }
}
