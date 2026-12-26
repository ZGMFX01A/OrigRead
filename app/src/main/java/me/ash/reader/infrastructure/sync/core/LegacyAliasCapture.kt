package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.ash.reader.infrastructure.db.AndroidDatabase

/** V1 实体的显示值和字段证据分开存放：必填的业务列可以共享，原始操作和正文引用不能借用。 */
internal class LegacyAliasMember(
    val key: ReaderEntityKey,
    val physicalId: String,
    private val evidence: Map<String, GenesisFieldVersionSnapshot?>,
) {
    // 有键无值说明只有其他成员持有证据，此时不得从共享行复制字段版本。
    val affected get() = evidence.keys
    val versions get() = evidence.values.filterNotNull()

    /** 别名只覆盖自身有证据的字段，未签名的必填列由安装时的组件胜者统一投影。 */
    private fun value(field: String) = evidence[field]?.let { legacyJson.parseToJsonElement(it.valueJson).jsonPrimitive }

    /** V1 分组和订阅的 name 都是必填列。 */
    fun group(row: GenesisGroupSnapshot) = row.copy(syncId = key.id, name = value("name")?.content ?: row.name)
    fun feed(row: GenesisFeedSnapshot) = row.copy(syncId = key.id, name = value("name")?.content ?: row.name)

    /** 别名借用业务行但不借用正文；独立成员只投影与自身引用匹配的版本。 */
    fun article(row: GenesisArticleSnapshot) = row.copy(
        syncId = key.id,
        isUnread = value("isUnread")?.boolean ?: row.isUnread,
        isStarred = value("isStarred")?.boolean ?: row.isStarred,
        isReadLater = value("isReadLater")?.boolean ?: row.isReadLater,
        fullContentHash = if (key.id == physicalId) row.fullContentHash else value(SYNC_ARTICLE_FULL_CONTENT_FIELD)?.contentOrNull,
    )
}

/** 只遍历切点中真实存在的别名组件，普通文章不逐行查别名、寄存器或旧值。 */
class LegacyAliasCapture @Inject constructor(
    private val database: AndroidDatabase,
    private val resolver: AndroidSyncAliasResolver,
    private val rows: SyncFieldStateRows,
) {
    private val shared = ReaderSharedBaseline(database)

    /** 与增量裁决共用同代成员和墓碑条件。旧边不能把已复活的身份重新拉回旧代次。 */
    private class Source(
        val fields: LegacySnapshotFields,
        val rows: LegacyReaderRows,
        facts: LegacyShardMetadata.State,
    ) {
        private val deleted = facts.tombstones.associate { (it.entityType to it.entitySyncId) to it.entityGeneration }

        fun direct(key: ReaderEntityKey) = rows.synced[key.type to key.id]?.generation == key.generation

        /** 没有独立映射的成员仍可通过本代别名持有真实操作。 */
        fun live(key: ReaderEntityKey): Boolean {
            val id = key.type to key.id
            return deleted[id]?.let { it >= key.generation } != true && (id !in rows.synced || direct(key))
        }

        /** 正文独立于临时状态；仅写正文的无行成员同样要进入实体清单和字段历史。 */
        fun owned(key: ReaderEntityKey): Map<String, GenesisFieldVersionSnapshot> = buildMap {
            for (field in ReaderFieldPayload.provisionalFields(key.type)) {
                fields.owned(key, field)?.let { put(field, it) }
            }
            if (key.type == "article" && !direct(key)) {
                val body = fields.aliasBody(key, rows.hashes(key.id, key.generation))
                if (body != null) put(body.fieldId, body)
            }
        }
    }

    /** 业务行、独立身份与临时来源的旧值基于同一切点，不让入组时的当前值混入历史。 */
    internal suspend fun capture(
        rows: LegacyReaderRows,
        facts: LegacyShardMetadata.State,
        fields: LegacySnapshotFields,
    ): LegacyMappings {
        if (facts.aliases.isEmpty()) return LegacyMappings(rows, emptyList(), predecessors(fields, emptyMap()))
        val source = Source(fields, rows, facts)
        val components = components(source, facts)
        val aliases = components.flatMap { members(source, it) }
        val live = buildMap {
            for (keys in components) for (key in keys) put(key, keys)
        }
        return LegacyMappings(rows, aliases, predecessors(fields, live))
    }

    /** 每个连通组件只向正式解析器查询一次。只有首个直接映射负责携带无行成员。 */
    private suspend fun components(
        source: Source,
        facts: LegacyShardMetadata.State,
    ): List<List<ReaderEntityKey>> {
        val visited = hashSetOf<ReaderEntityKey>()
        val result = mutableListOf<List<ReaderEntityKey>>()
        for (edge in facts.aliases) {
            val key = ReaderEntityKey(source.fields.space, edge.targetEntityType, edge.leftSyncId, edge.leftGeneration)
            if (key in visited || ReaderFieldPayload.provisionalFields(key.type).isEmpty()) continue
            val ids = resolver.componentMembers(key.space, key.type, key.id, key.generation)
            val component = ids.sorted().map { key.copy(id = it) }
            visited.addAll(component)
            val live = component.filter(source::live)
            if (live.size > 1) result.add(live)
        }
        return result
    }

    /** 先查每个身份的原始版本，再决定哪些共享值不能签发为新的 Genesis。 */
    private suspend fun members(
        source: Source,
        live: List<ReaderEntityKey>,
    ): List<LegacyAliasMember> {
        val first = live.firstOrNull(source::direct) ?: return emptyList()
        val owners = live.associateWith(source::owned)
        if (owners.values.all { it.isEmpty() }) return emptyList()
        // 只有临时字段可以从共享行的首次覆盖取旧值。正文不能借用其他成员的引用或令牌。
        val affected = owners.values.flatMapTo(linkedSetOf()) { it.keys } - SYNC_ARTICLE_FULL_CONTENT_FIELD
        val result = mutableListOf<LegacyAliasMember>()
        for ((key, owned) in owners) {
            val direct = source.direct(key)
            if (!direct && owned.isEmpty()) continue
            val evidence = if (!direct) owned else affected.associateWith { field ->
                owned[field] ?: original(key, field, live)?.let { source.fields.predecessor(key, field, it) }
            }
            result += LegacyAliasMember(key, if (direct) key.id else first.id, evidence)
        }
        return result
    }

    /** 首次临时写入可能只有裸旧值，尚无历史候选。按空间批读，不为每篇普通文章查询回滚表。 */
    private suspend fun predecessors(
        fields: LegacySnapshotFields,
        components: Map<ReaderEntityKey, List<ReaderEntityKey>>,
    ): Map<SyncFieldStateRows.Candidates, GenesisFieldVersionSnapshot> {
        val inbox = database.syncInboxDao()
        val pending = inbox.provisionalFields(fields.space).mapTo(hashSetOf()) { it.scope(fields.space) }
        if (pending.isEmpty()) return emptyMap()
        val result = mutableMapOf<SyncFieldStateRows.Candidates, GenesisFieldVersionSnapshot>()
        for (row in inbox.listRollbackBaselines(fields.space)) {
            val key = ReaderEntityKey(row.syncSpaceId, row.entityType, row.entitySyncId, row.entityGeneration)
            val scope = key.candidates(row.fieldId)
            if (scope !in pending) continue
            val own = ReaderRollbackBaseline.decode(row.valueJson)
            val live = components[key]
            // V2 的前任只认同一身份和令牌；共享行的裸值只认第一次实际覆盖。
            val previous = when {
                own.token != null -> own
                live == null -> own
                else -> checkNotNull(original(key, row.fieldId, live)) { "REBASE_UNSAFE: missing shared baseline" }
            }
            result[scope] = fields.predecessor(key, row.fieldId, previous)
        }
        return result
    }

    /** 与分页捕获和撤销走相同的首次写入顺序，不以同步 ID 顺序推测原业务值。 */
    private suspend fun original(key: ReaderEntityKey, field: String, live: List<ReaderEntityKey>): ReaderRollbackBaseline? {
        val first = shared.firstOwner(key, field, live)
        val row = database.syncInboxDao().findRollbackBaseline(first.space, first.type, first.id, first.generation, field) ?: return null
        return ReaderRollbackBaseline.decode(row.valueJson).confirmed(rows, first.candidates(field)).copy(token = null)
    }
}
