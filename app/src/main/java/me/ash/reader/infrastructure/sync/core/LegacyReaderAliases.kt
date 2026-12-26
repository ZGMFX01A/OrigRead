package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 本次事务内按完整代次键索引组件；直接身份与无物理行成员始终保留各自的候选。 */
internal class LegacyReaderAliases private constructor(
    private val members: Map<ReaderEntityKey, List<String>>,
    private val edges: List<SyncAliasEdgePayloadV1>,
) {
    fun members(key: ReaderEntityKey): List<String> = members[key].orEmpty()

    /** 同代组件只裁决一次。不同代次即使同步键相同也不能共享业务值。 */
    fun representative(key: ReaderEntityKey): ReaderEntityKey =
        members[key]?.let { key.copy(id = it.first()) } ?: key

    /** 完成倒序删除后才将新别名边关联到已存在的删除见证，避免在子实体删除前触发父级清理。 */
    suspend fun reconcile(scope: LegacyInstallScope, resolver: AndroidSyncAliasResolver) {
        for (edge in edges) {
            resolver.reconcileDeleteWins(
                syncSpaceId = scope.space, entityType = edge.targetEntityType,
                syncId = edge.leftSyncId, generation = edge.leftGeneration, now = scope.now,
            )
        }
    }

    companion object {
        /** 先批量建图，再用正式解析器按组件读取投影。无别名的实体不逐条查询。 */
        suspend fun install(
            database: AndroidDatabase,
            resolver: AndroidSyncAliasResolver,
            input: Pair<LegacyInstallScope, String>,
        ): LegacyReaderAliases {
            val (scope, raw) = input
            val edges = decode(raw)
            for (edge in edges) {
                resolver.recordSnapshotEdge(AndroidSyncAliasResolver.SnapshotEdge(
                    space = scope.space, payload = edge, sourceOperationId = null,
                    now = scope.now, deferProjection = true,
                ))
            }
            edges.map { it.targetEntityType }.distinct().forEach { resolver.rebuild(scope.space, it, scope.now) }
            val members = mutableMapOf<ReaderEntityKey, List<String>>()
            for (edge in database.syncAliasDao().listEdges(scope.space)) {
                val key = ReaderEntityKey(scope.space, edge.entityType, edge.leftSyncId, edge.leftGeneration)
                if (key in members) continue
                val ids = resolver.componentMembers(key.space, key.type, key.id, key.generation).sorted()
                ids.forEach { members[key.copy(id = it)] = ids }
            }
            return LegacyReaderAliases(members, edges)
        }

        /** 旧包别名证据仅来自 CORE_META 因果元数据。 */
        private fun decode(raw: String): List<SyncAliasEdgePayloadV1> {
            if (raw.isBlank() || raw == "{}") return emptyList()
            val json = legacySnapshotJson
            val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrElse {
                throw SnapshotCorruptedError("Corrupted CORE_META causal metadata: ${it.message}")
            }
            val edges = root["aliasEdges"] ?: return emptyList()
            return runCatching { json.decodeFromJsonElement<List<SyncAliasEdgePayloadV1>>(edges) }.getOrElse {
                throw SnapshotCorruptedError("Corrupted Alias Edge snapshot state: ${it.message}")
            }
        }
    }
}

/** 只将组件联合胜者投影到产品行，独立成员的寄存器不改名、不搬移 token。 */
internal class LegacyReaderValues(
    private val aliases: LegacyReaderAliases,
    val lane: LegacySnapshotLane,
    candidates: List<SyncFieldVersionEntity>,
) {
    private val json = legacySnapshotJson
    private val winners = candidates.groupBy { aliases.representative(ReaderEntityKey(it)) }
        .mapValues { (key, fields) -> productFields(key.type, fields) }

    /** 父键先裁决；代次只认同一成员、同一次关系写入。没有父键候选时保留旧实体的完整关系。 */
    private fun productFields(type: String, rows: List<SyncFieldVersionEntity>): Map<String, JsonElement> {
        val parent = when (type) {
            "feed" -> "group"
            "article" -> "feed"
            else -> null
        }
        val groups = rows.groupBy { productName(type, it.fieldId) }
        val generation = parent?.let { "${it}Generation" }
        val winners = groups.filterKeys { it != generation }.mapValues { legacyFieldWinner(it.value) }
        val values = winners.mapValues { json.parseToJsonElement(it.value.valueJson) }
        if (generation == null) return values
        val id = winners["${parent}SyncId"] ?: return values
        val paired = groups[generation].orEmpty().firstOrNull { sameOrigin(it, id) }
        val value = paired?.let { json.parseToJsonElement(it.valueJson) } ?: JsonNull
        return values + (generation to value)
    }

    /** 预检已校验每个 Genesis 的域、实体及字段；同一来源还必须共享基线，操作则必须是同一个 Dot。 */
    private fun sameOrigin(left: SyncFieldVersionEntity, right: SyncFieldVersionEntity): Boolean {
        if (ReaderEntityKey(left) != ReaderEntityKey(right)) return false
        if (left.versionToken == right.versionToken) return true
        if (SyncVersionToken.source(left.versionToken) != SyncVersionSource.GENESIS ||
            SyncVersionToken.source(right.versionToken) != SyncVersionSource.GENESIS) return false
        return left.versionToken.substringAfter('|').substringBefore('|') ==
            right.versionToken.substringAfter('|').substringBefore('|')
    }

    /** 业务实体按稳定同步键顺序处理；共享行无版本的显示元数据不能由网络返回顺序决定。 */
    fun library(): GenesisLibraryState = GenesisLibraryState(
        groups = lane.library.groups.sortedBy { it.syncId }.map { project(it, "group", it.syncId) },
        feeds = lane.library.feeds.sortedBy { it.syncId }.map { project(it, "feed", it.syncId) },
    )

    /** 同代组件的图标胜者优先于原始行；JsonNull 表示确实清空，只有无键才沿用本机图标。 */
    fun icon(id: String): JsonElement? {
        val key = ReaderEntityKey(lane.shard.syncSpaceId, "feed", id, lane.generation("feed", id))
        return winners[aliases.representative(key)]?.get("icon") ?: lane.feedIcons[id]
    }

    /** 正文引用仍以实际胜者的成员键和代次定位。 */
    fun articles(): List<GenesisArticleSnapshot> =
        lane.articles.articles.sortedBy { it.syncId }.map { row ->
            val values = fields(row, "article", row.syncId)
            if (values == null) row else lane.article(row.syncId, values)
        }

    /** 通用字段名转换回 Genesis 专用结构，不向业务实体注入远端主键或未知扩展字段。 */
    private inline fun <reified T> project(row: T, type: String, id: String): T {
        val values = fields(row, type, id) ?: return row
        return json.decodeFromJsonElement(values)
    }

    /** 对签名元数据仅做字段名翻译，空值保留到目标业务类型的解码边界。 */
    private inline fun <reified T> fields(row: T, type: String, id: String): JsonObject? {
        val key = ReaderEntityKey(lane.shard.syncSpaceId, type, id, lane.generation(type, id))
        val fields = winners[aliases.representative(key)] ?: return null
        val output = json.encodeToJsonElement(row).jsonObject.toMutableMap()
        for ((name, value) in fields) {
            if (name != "syncId" && name in output) output[name] = value
        }
        return JsonObject(output)
    }

    /** 历史业务键与当前投影共用同一文章正文寄存器。 */
    private fun productName(type: String, field: String): String = when (type to field) {
        "article" to "feedId" -> "feedSyncId"
        "article" to "url" -> "link"
        "article" to "publishedAt" -> "date"
        "article" to SYNC_ARTICLE_FULL_CONTENT_FIELD -> "fullContentHash"
        "feed" to "title" -> "name"
        "feed" to "groupId" -> "groupSyncId"
        else -> field
    }
}
