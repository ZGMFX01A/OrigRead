package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.sync.identity.SyncEntityType

/** 旧快照的字段寄存器。只在同一实体、代次、字段内部裁决，绝不把本地残留候选算入新基线。 */
internal class LegacySnapshotRegisters(
    private val inbox: SyncInboxDao,
    private val scope: LegacyInstallScope,
    private val evidence: LegacyFieldEvidence,
) {
    /** 先按原始身份裁决，持久化每个成员的独立候选；共享物理行的跨身份裁决在写产品行时完成。 */
    suspend fun restore(lane: LegacySnapshotLane): List<SyncFieldVersionEntity> {
        val versions = LegacyFieldDecoder(scope.space, scope.now).decode(lane)
        if (versions.isEmpty()) return emptyList()
        val candidates = versions.map { evidence.attach(it) }
        val registers = candidates.groupBy { ReaderEntityKey(it) to it.fieldId }
        val winners = registers.values.map(::legacyFieldWinner)
        inbox.upsertFieldCandidates(candidates.map(::SyncFieldCandidateEntity))
        inbox.upsertFieldVersionRows(winners)
        return candidates
    }
}

/** 字段必须属于签名分片中的真实逻辑实体，不能以本机恰好存在同名映射代替。 */
internal class LegacyFieldDecoder(private val space: String, private val now: Long) {
    /** Desktop CORE_META 是作者端的捕获见证，只校验字段，不为本机身份创建业务寄存器。 */
    fun decode(lane: LegacySnapshotLane): List<SyncFieldVersionEntity> {
        val raw = lane.shard.fieldVersionStateJson
        if (lane.lane == "AUTH") {
            requireLedgerOnly(lane, raw)
            return emptyList()
        }
        if (raw.isBlank() || raw == "[]") return emptyList()
        val rows = LegacyFieldValues(lane).decode(raw)
        val types = typesById(lane)
        val candidates = rows.map { candidate(lane, types, it) }
        // 同一令牌出现冲突时，在 STARTED 之前中止，不能进入恢复合并或用 REPLACE 掩盖。
        val values = mutableMapOf<Triple<ReaderEntityKey, String, String>, String>()
        for (row in candidates) {
            val key = Triple(ReaderEntityKey(row), row.fieldId, row.versionToken)
            val prior = values.putIfAbsent(key, row.valueJson)
            if (prior != null && prior != row.valueJson) {
                throw SyncGenesisVersionCollisionException("Same VersionToken carries different values for ${row.fieldId}")
            }
        }
        if (lane.lane != SyncReplicationLane.CORE_META.wireName) return candidates
        if (candidates.isNotEmpty()) validateCore(lane, candidates)
        return emptyList()
    }

    /** AUTH 仅携带账本对象，不是业务寄存器来源。预检阶段就要阻止越过暂停域。 */
    private fun requireLedgerOnly(lane: LegacySnapshotLane, raw: String) {
        if (lane.entities.singleOrNull()?.stringValue("entityType") != "auth_ledger") {
            throw SnapshotCorruptedError("AUTH Snapshot must contain exactly one auth_ledger entity")
        }
        if (raw.isNotBlank() && LegacyFieldValues(lane).decode(raw).isNotEmpty()) {
            throw SnapshotCorruptedError("AUTH Snapshot cannot carry business field versions")
        }
    }

    /** 作者账户、设备和见证 ID 只属于快照来源，实体必须指向当前空间且字段真实存在。 */
    private fun validateCore(lane: LegacySnapshotLane, candidates: List<SyncFieldVersionEntity>) {
        val core = lane.entities.singleOrNull { it.stringValue("entityType") == "sync_core" }
            ?: throw SnapshotCorruptedError("CORE_META Snapshot must contain one sync_core entity")
        val fields = core["fields"] as? JsonObject ?: throw SnapshotCorruptedError("Missing sync_core fields")
        val id = "$space:core"
        if (core.stringValue("entitySyncId") != id || fields.stringValue("syncSpaceId") != space ||
            core.longValue("generation") != 0L) throw SnapshotCorruptedError("CORE_META Snapshot identity mismatch")
        candidates.forEach { requireCoreField(id, fields, it) }
    }

    /** 只允许 sync_core 自有的见证字段，不能将其他实体的版本借给核心记录。 */
    private fun requireCoreField(id: String, fields: JsonObject, row: SyncFieldVersionEntity) {
        if (row.entityType != "sync_core" || row.entitySyncId != id || row.entityGeneration != 0L ||
            fields[row.fieldId] != legacySnapshotJson.parseToJsonElement(row.valueJson)) {
            throw SnapshotCorruptedError("CORE_META Snapshot field mismatch: ${row.fieldId}")
        }
    }

    /** 同 ID 不同类型在旧 type:id 表中合法；省略类型的列表只能指向唯一实体。 */
    private fun typesById(lane: LegacySnapshotLane): Map<String, Set<String>> {
        val entries = when (lane.lane) {
            SyncReplicationLane.LIBRARY.wireName ->
                lane.library.feeds.map { it.syncId to "feed" } + lane.library.groups.map { it.syncId to "group" }
            SyncReplicationLane.ARTICLE_STATE.wireName -> lane.articles.articles.map { it.syncId to "article" }
            else -> lane.entities.map { entity ->
                val id = entity.stringValue("entitySyncId") ?: throw SnapshotCorruptedError("Missing Snapshot entitySyncId")
                val type = entity.stringValue("entityType") ?: throw SnapshotCorruptedError("Missing Snapshot entityType")
                id to type
            }
        }
        return entries.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
    }

    /** 存储完整原始候选；来源操作只能由经核验的原始日志提供。 */
    private fun candidate(
        lane: LegacySnapshotLane,
        types: Map<String, Set<String>>,
        version: GenesisFieldVersionSnapshot,
    ): SyncFieldVersionEntity {
        val id = version.entitySyncId
        val type = infer(version, types[id].orEmpty())
        val generation = lane.generation(type, id)
        if (version.entityGeneration != null && version.entityGeneration != generation) {
            throw SnapshotCorruptedError("Snapshot field version generation does not match entity mapping: $type/$id")
        }
        return SyncFieldVersionEntity(
            syncSpaceId = space, entityType = type, entitySyncId = id, fieldId = version.fieldId,
            entityGeneration = generation, versionToken = version.versionToken, sourceOperationId = null,
            valueJson = version.valueJson, updatedAt = now, causalContextJson = version.causalContextJson,
            logicalClock = version.logicalClock,
        )
    }

    /** 旧版本省略类型时只接受唯一候选。 */
    private fun infer(row: GenesisFieldVersionSnapshot, types: Set<String>): String = when {
        row.entityType != null && row.entityType in types -> row.entityType
        row.entityType != null -> throw SnapshotCorruptedError("Snapshot field version entity type does not match lane state: ${row.entityType}/${row.entitySyncId}")
        types.isEmpty() -> throw SnapshotCorruptedError("Snapshot field version has no matching entity: ${row.entitySyncId}")
        types.size == 1 -> types.single()
        else -> throw SnapshotCorruptedError("Snapshot field version entity type is ambiguous for ${row.entitySyncId}")
    }

}

/** 不能先用 Map 折叠重复 token；完整输入由统一裁决器检查同令牌异值冲突。 */
internal fun legacyFieldWinner(rows: List<SyncFieldVersionEntity>): SyncFieldVersionEntity {
    val policy = SyncVersionResolver.policy(rows.first().fieldId)
    val candidates = rows.map { it.asLegacyCandidate() }
    val winner = SyncVersionResolver.resolve(candidates, policy)
    return rows.first { it.versionToken == winner.token }
}

/** 状态表和恢复合并只提取同一组因果裁决字段，旧 Genesis 没有操作时钟。 */
internal fun SyncFieldVersionEntity.asLegacyCandidate() = SyncFieldCandidate(
    fieldId = fieldId, valueJson = valueJson, token = versionToken,
    source = SyncVersionToken.source(versionToken), causalContextJson = causalContextJson,
    logicalClock = logicalClock ?: 0L,
)

/** 兼容列表式版本和早期按 type:id 编排的令牌表；只有后者需要从已解码的实体还原字段值。 */
internal class LegacyFieldValues(private val lane: LegacySnapshotLane) {
    private val json = legacySnapshotJson

    /** 畸形令牌表直接拒绝，不将损坏的候选集当成空列表。 */
    fun decode(raw: String): List<GenesisFieldVersionSnapshot> {
        if (!lane.tokenTable) {
            return runCatching { json.decodeFromString<List<GenesisFieldVersionSnapshot>>(raw) }.getOrElse {
                throw SnapshotCorruptedError("Corrupted fieldVersionStateJson in lane ${lane.lane}: ${it.message}")
            }
        }
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrElse {
            throw SnapshotCorruptedError("Corrupted fieldVersionStateJson in lane ${lane.lane}: ${it.message}")
        }
        val values = entityValues()
        return (root["fields"]?.jsonObject ?: root).flatMap { (key, row) ->
            val tokens = row as? JsonObject
                ?: throw SnapshotCorruptedError("Snapshot field-version map is invalid for entity: $key")
            val separator = key.indexOf(':')
            if (separator <= 0 || separator == key.lastIndex) {
                throw SnapshotCorruptedError("Snapshot field-version entity key is invalid: $key")
            }
            val fields = values[key] ?: throw SnapshotCorruptedError("Snapshot field-version has no matching entity: $key")
            tokens.map { (field, token) ->
                if (field.isBlank()) throw SnapshotCorruptedError("Snapshot field-version has a blank fieldId for entity: $key")
                val version = (token as? JsonPrimitive)?.content?.takeIf(String::isNotBlank)
                    ?: throw SnapshotCorruptedError("Snapshot field-version token is invalid for $key/$field")
                val value = fields[field]?.toString()
                    ?: throw SnapshotCorruptedError("Snapshot field-version has no matching field value: $key/$field")
                GenesisFieldVersionSnapshot(
                    entitySyncId = key.substring(separator + 1), fieldId = field,
                    valueJson = value, versionToken = version, entityType = key.substring(0, separator),
                )
            }
        }
    }

    /** 旧令牌表缺失实体值时必须中止；不能凭字段名推测缺省值。 */
    fun entityValues(): Map<String, JsonObject> = when (lane.lane) {
        SyncReplicationLane.LIBRARY.wireName -> buildMap {
            lane.library.groups.forEach { group ->
                put("${SyncEntityType.GROUP.wireName}:${group.syncId}", buildJsonObject { put("name", group.name) })
            }
            val originals = lane.entities.filter { it.stringValue("entityType") == "feed" }
                .associateBy { it.stringValue("entitySyncId") }
            for (feed in lane.library.feeds) {
                val raw = originals[feed.syncId]?.get("fields")?.jsonObject.orEmpty()
                put("${SyncEntityType.FEED.wireName}:${feed.syncId}", JsonObject(feedValues(feed) + raw))
            }
        }
        SyncReplicationLane.ARTICLE_STATE.wireName -> articleFields()
        else -> lane.entities.associate { entity ->
            val type = entity.stringValue("entityType")?.takeIf(String::isNotBlank)
                ?: throw SnapshotCorruptedError("Snapshot entity has no entityType while restoring FieldVersion")
            val id = entity.stringValue("entitySyncId")?.takeIf(String::isNotBlank)
                ?: throw SnapshotCorruptedError("Snapshot entity has no entitySyncId while restoring FieldVersion")
            val fields = entity["fields"] as? JsonObject
                ?: throw SnapshotCorruptedError("Snapshot entity $type/$id has no fields while restoring FieldVersion")
            "$type:$id" to fields
        }
    }

    /** 旧令牌表从通用实体取原值，保留 Desktop 可空字段；专用结构才需要反向转换字段名。 */
    private fun articleFields(): Map<String, JsonObject> {
        val original = lane.entities.associateBy { it.stringValue("entitySyncId") }
        return lane.articles.articles.associate {
            val raw = original[it.syncId]?.get("fields")?.jsonObject.orEmpty()
            "${SyncEntityType.ARTICLE.wireName}:${it.syncId}" to JsonObject(articleValues(it) + raw)
        }
    }

    /** 专用 Feed 状态按旧寄存器约定保留可空图标和父代次。 */
    private fun feedValues(feed: GenesisFeedSnapshot) = buildJsonObject {
        put("groupSyncId", feed.groupSyncId)
        put("groupGeneration", feed.groupGeneration)
        put("name", feed.name)
        lane.feedIcons[feed.syncId]?.let { put("icon", it) }
        put("url", feed.url)
        put("sourceType", feed.sourceType)
        put("isNotification", feed.isNotification)
        put("isFullContent", feed.isFullContent)
        put("isBrowser", feed.isBrowser)
    }

    /** 文章链接、时间和正文哈希采用寄存器键，而非本机 Room 列名。 */
    private fun articleValues(article: GenesisArticleSnapshot) = buildJsonObject {
        put("feedSyncId", article.feedSyncId)
        put("feedGeneration", article.feedGeneration)
        put("title", article.title)
        put("url", article.link)
        put("author", article.author)
        put("publishedAt", article.date)
        put("description", article.description)
        put("contentHtml", article.contentHtml)
        put("imageUrl", article.imageUrl)
        put("isUnread", article.isUnread)
        put("isStarred", article.isStarred)
        put("isReadLater", article.isReadLater)
        article.fullContentHash?.let { put(SYNC_ARTICLE_FULL_CONTENT_FIELD, it) }
    }
}
