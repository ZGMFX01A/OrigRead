package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.ash.reader.domain.model.feed.SourceType
import me.ash.reader.infrastructure.sync.identity.SyncEntityType

/** 单包与流式分片使用与历史 Genesis 一致的默认字段和扩展字段策略。 */
internal val legacySnapshotJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** 旧格式允许可空标量，结构字段不能强转成字符串。 */
internal fun JsonObject.stringValue(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content

/** 旧扩展字段仅消费能解析的布尔值。 */
internal fun JsonObject.booleanValue(name: String): Boolean? = (this[name] as? JsonPrimitive)?.booleanOrNull

/** 旧扩展代次与时间戳可以缺席。 */
internal fun JsonObject.longValue(name: String): Long? = (this[name] as? JsonPrimitive)?.longOrNull

/** 单个分片的解析生命周期；实体、字段和墓碑共享同一代次索引，不跨安装保留正文。 */
internal class LegacySnapshotLane(val shard: SyncSnapshotShardEntity) {
    private val json = legacySnapshotJson
    val lane = shard.replicationLaneId
    // type:id 老表只保存令牌；列表格式的因果元数据则是签名快照的一部分。
    val tokenTable = shard.fieldVersionStateJson.trimStart().startsWith("{")
    internal val root by lazy(LazyThreadSafetyMode.NONE) {
        runCatching { json.parseToJsonElement(shard.entityStateJson) }.getOrElse {
            throw SnapshotCorruptedError("Corrupted Snapshot entityStateJson: ${it.message}")
        }
    }
    val entities by lazy(LazyThreadSafetyMode.NONE) { genericEntities() }
    val library by lazy(LazyThreadSafetyMode.NONE) { decodeLibraryState() }
    val articles by lazy(LazyThreadSafetyMode.NONE) { decodeArticleState() }

    /** 专用结构解码后缺键与 null 都是 Kotlin null；只在原始记录中索引确实下发的图标。 */
    val feedIcons: Map<String, JsonElement> by lazy(LazyThreadSafetyMode.NONE) {
        val state = root as? JsonObject
        val direct = state?.containsKey("groups") == true
        val id = if (direct) "syncId" else "entitySyncId"
        val feeds = if (direct) {
            state?.get("feeds")?.jsonArray.orEmpty().asSequence().map { it.jsonObject }
        } else {
            entities.asSequence().filter { it.stringValue("entityType") == SyncEntityType.FEED.wireName }
        }
        buildMap {
            for (feed in feeds) {
                val fields = if (direct) feed else feed["fields"]?.jsonObject
                val icon = fields?.get("icon") ?: continue
                put(requireNotNull(feed.stringValue(id)), icon)
            }
        }
    }

    // 旧写端用 type:id 或单独 id 输出代次；无汇总的通用实体携带自己的代次。
    private val summary by lazy(LazyThreadSafetyMode.NONE) {
        if (shard.generationSummaryJson.isBlank()) null
        else runCatching { json.parseToJsonElement(shard.generationSummaryJson).jsonObject }.getOrElse {
            throw SnapshotCorruptedError("Corrupted generationSummaryJson in lane $lane: ${it.message}")
        }
    }
    private val generations by lazy(LazyThreadSafetyMode.NONE) {
        buildMap<Pair<String?, String?>, Long> {
            entities.forEach { row ->
                val key = row.stringValue("entityType") to row.stringValue("entitySyncId")
                row.longValue("generation")?.let { putIfAbsent(key, it) }
            }
        }
    }

    /** 通用实体用自身的活体代次；旧专用结构没有此列，才按完整键或短键读取摘要。 */
    fun generation(type: String, id: String): Long = generations[type to id] ?: summarized(type, id) ?: 0L

    /** 删除摘要的代次可能描述旧墓碑，不能用它覆盖通用实体明示的代次。 */
    private fun summarized(type: String, id: String): Long? =
        (summary?.get("$type:$id") ?: summary?.get(id))?.jsonPrimitive?.longOrNull

    /** Reader 先删除子实体，再删除 Feed、Group；跨库阶段复用相同的删除见证。 */
    fun deletions(now: Long): List<SyncTombstoneEntity> = deletionRows().map { tombstone(it, now) }

    /** 兼容旧墓碑缺列只限该身份本身；派生子删除必须有原始代次与令牌。 */
    fun recoveryDeletions(now: Long): List<Deletion> = deletionRows().map { row ->
        val token = row.stringValue("versionToken")
        val signed = !token.isNullOrBlank() && !token.startsWith("TOMBSTONE|")
        Deletion(tombstone(row, now), row.longValue("generation") != null && signed)
    }

    data class Deletion(val row: SyncTombstoneEntity, val witnessed: Boolean)

    /** 旧格式能从同一摘要读取删除代次，但这些补齐值不能成为跨实体的签名证明。 */
    private fun tombstone(row: JsonObject, now: Long): SyncTombstoneEntity {
        val type = row.stringValue("entityType") ?: throw SnapshotCorruptedError("Tombstone entityType is missing")
        val id = row.stringValue("entitySyncId") ?: throw SnapshotCorruptedError("Tombstone entitySyncId is missing")
        if (SyncSnapshotRecordLane.entityLane(type) != lane) {
            throw SnapshotCorruptedError("Snapshot tombstone $type/$id does not belong to $lane")
        }
        return SyncTombstoneEntity(
            syncSpaceId = shard.syncSpaceId, entityType = type, entitySyncId = id,
            entityGeneration = row.longValue("generation") ?: (summarized(type, id) ?: generation(type, id)).coerceAtLeast(1L),
            versionToken = row.stringValue("versionToken") ?: "TOMBSTONE|${shard.snapshotBundleId}|$type|$id",
            sourceOperationId = null, updatedAt = row.longValue("deletedAt") ?: now,
        )
    }

    /** 两种旧删除摘要均按依赖逆序和同步身份排序。 */
    private fun deletionRows(): List<JsonObject> {
        if (shard.deletionSummaryJson.isBlank() || shard.deletionSummaryJson == "[]") {
            return emptyList()
        }
        val root =
            runCatching { json.parseToJsonElement(shard.deletionSummaryJson) }
                .getOrElse {
                    throw SnapshotCorruptedError(
                        "Corrupted deletionSummaryJson in lane " +
                            shard.replicationLaneId + ": " + it.message
                    )
                }
        val rows =
            when {
                root is JsonArray -> root
                root is JsonObject && root["deleted"] != null -> root["deleted"]!!.jsonArray
                else ->
                    throw SnapshotCorruptedError(
                        "Unsupported deletionSummaryJson in lane " + shard.replicationLaneId
                    )
            }
        return rows.map { it.jsonObject }
            .sortedWith(
                compareBy<JsonObject>(
                    { tombstoneEntityPriority(it.stringValue("entityType")) },
                    { it.stringValue("entitySyncId").orEmpty() },
                )
            )
    }

    /** 文章必须先于所在订阅和分组删除。 */
    private fun tombstoneEntityPriority(entityType: String?): Int =
        when (entityType) {
            SyncEntityType.ARTICLE.wireName -> 0
            SyncEntityType.FEED.wireName -> 1
            SyncEntityType.GROUP.wireName -> 2
            else -> 3
        }

    /** 区分直接实体数组和带 entities 的历史包，不能将损坏的数组视为缺席。 */
    private fun genericEntities(): List<JsonObject> {
        if (shard.entityStateJson.isBlank()) return emptyList()
        val rows = when (val value = root) {
            is JsonArray -> value
            is JsonObject -> {
                val array = value["entities"] ?: return emptyList()
                array as? JsonArray ?: throw SnapshotCorruptedError("Snapshot entityStateJson entities must be an array")
            }
            else -> throw SnapshotCorruptedError("Snapshot entityStateJson must be an object or array")
        }
        return rows.mapIndexed { index, row ->
            val entity = row as? JsonObject ?: throw SnapshotCorruptedError("Snapshot entityStateJson entity[$index] must be an object")
            val type = entity.stringValue("entityType") ?: throw SnapshotCorruptedError("Missing Snapshot entityType")
            val owner = if (type == "auth_ledger") "AUTH" else SyncSnapshotRecordLane.entityLane(type)
            if (owner != lane) throw SnapshotCorruptedError("Snapshot entity $type does not belong to $lane")
            entity
        }
    }

    /** Desktop 的空域显式带有 entities:[]。缺少数组或夹带异域记录都不能作为空基线。 */
    private fun requireReaderEntities(allowed: Set<String>) {
        if (root !is JsonArray && (root as? JsonObject)?.get("entities") !is JsonArray) {
            throw SnapshotCorruptedError("$lane Snapshot has no entity array")
        }
        if (entities.any { it.stringValue("entityType") !in allowed }) {
            throw SnapshotCorruptedError("Snapshot entity does not belong to $lane")
        }
    }

    /** 历史专用结构与跨端通用实体使用相同的分组、Feed 依赖语义。 */
    private fun decodeLibraryState(): GenesisLibraryState {
        if ((root as? JsonObject)?.containsKey("groups") == true) return json.decodeFromJsonElement(root)
        requireReaderEntities(setOf("group", "feed"))
        val groups =
            entities.filter { it.stringValue("entityType") == SyncEntityType.GROUP.wireName }
                .map { entity ->
                    val fields = entity["fields"]?.jsonObject ?: JsonObject(emptyMap())
                    GenesisGroupSnapshot(
                        syncId = requireNotNull(entity.stringValue("entitySyncId")),
                        name = fields.stringValue("name") ?: "Group",
                    )
                }
        val feeds =
            entities.filter { it.stringValue("entityType") == SyncEntityType.FEED.wireName }.map(::feed)
        return GenesisLibraryState(groups = groups, feeds = feeds)
    }

    /** 跨端旧包允许 groupId 作为父分组键，来源必须交给 Reader 的统一枚举解释。 */
    private fun feed(entity: JsonObject): GenesisFeedSnapshot {
        val fields = entity["fields"]?.jsonObject ?: JsonObject(emptyMap())
        return GenesisFeedSnapshot(
            syncId = requireNotNull(entity.stringValue("entitySyncId")),
            groupSyncId =
                fields.stringValue("groupSyncId")
                    ?: fields.stringValue("groupId")
                    ?: throw SnapshotDependencyMissingError("Feed Snapshot is missing groupSyncId"),
            groupGeneration = fields.longValue("groupGeneration"),
            name = fields.stringValue("name") ?: "Feed",
            icon = fields.stringValue("icon"),
            url = fields.stringValue("url") ?: "",
            sourceType = fields.stringValue("sourceType")?.lowercase() ?: SourceType.RSS.name.lowercase(),
            isNotification = fields.booleanValue("isNotification") ?: false,
            isFullContent = fields.booleanValue("isFullContent") ?: false,
            isBrowser = fields.booleanValue("isBrowser") ?: false,
        )
    }

    /** 两种旧文章格式均在此转换，正文摘要和父代次随实体保留。 */
    private fun decodeArticleState(): GenesisArticleState {
        if ((root as? JsonObject)?.containsKey("articles") == true) return json.decodeFromJsonElement(root)
        requireReaderEntities(setOf("article"))
        return GenesisArticleState(articles = entities.map(::article))
    }

    /** 将旧 feedId 与时间字段归一为 Genesis 文章，同时保留正文和封面。 */
    private fun article(entity: JsonObject): GenesisArticleSnapshot {
        val fields = entity["fields"]?.jsonObject ?: JsonObject(emptyMap())
        return article(requireNotNull(entity.stringValue("entitySyncId")), fields)
    }

    /** Desktop 的可空链接、日期和正文只在写产品行时转换，不能动候选的原始 null。 */
    fun article(id: String, fields: JsonObject): GenesisArticleSnapshot {
        return GenesisArticleSnapshot(
            syncId = id,
            feedSyncId = fields.stringValue("feedSyncId") ?: fields.stringValue("feedId")
                ?: throw SnapshotDependencyMissingError("Article Snapshot is missing feedSyncId"),
            feedGeneration = fields.longValue("feedGeneration"),
            title = fields.stringValue("title").orEmpty(),
            author = fields.stringValue("author"),
            link = fields.stringValue("url") ?: fields.stringValue("link").orEmpty(),
            date = fields.longValue("publishedAt") ?: fields.longValue("date") ?: 0L,
            description = fields.stringValue("description").orEmpty(),
            contentHtml = fields.stringValue("contentHtml").orEmpty(),
            imageUrl = fields.stringValue("imageUrl"),
            isUnread = fields.booleanValue("isUnread") ?: false,
            isStarred = fields.booleanValue("isStarred") ?: false,
            isReadLater = fields.booleanValue("isReadLater") ?: false,
            fullContentHash = fields.stringValue("fullContentHash"),
        )
    }
}
