package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 只在接收边界识别旧字段名，历史和增量看到相同的寄存器键。 */
internal object ReaderFieldPayload {
    /** 这些字段可在稳定授权前生效，别名捕获必须按各自来源保存它们的可撤销证据。 */
    private val PROVISIONAL_FIELDS = mapOf(
        "group" to setOf("name"),
        "feed" to setOf("name"),
        "article" to setOf("isStarred", "isUnread", "isReadLater"),
    )

    fun provisionalFields(type: String): Set<String> = PROVISIONAL_FIELDS[type].orEmpty()
    /** 操作与历史载荷都必须能解析；不能把 JSON 损坏当作没有候选。 */
    fun parse(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

    /** 原作者在信封上承诺的完整字段集合；快照完成检查仍逐个核对原键，不能用别名代替。 */
    fun signed(mutation: String, payload: JsonObject): Map<String, JsonElement> = when (mutation) {
        SyncMutationType.FIELD_SET.name -> {
            val key = payload["field"]?.jsonPrimitive?.contentOrNull
            require(!key.isNullOrBlank()) { "FIELD_SET requires a field" }
            mapOf(key to requireNotNull(payload["value"]) { "FIELD_SET requires a value" })
        }
        SyncMutationType.UPSERT.name, SyncMutationType.RELATION_SET.name -> payload["fields"]?.jsonObject ?: payload
        else -> throw SyncApplyDeferredException("Unsupported field mutation: $mutation")
    }

    /** 保留原始签名字段，同时只允许 Feed 同身份、同代次、同值的确定性旧键映射。 */
    fun evidence(entity: ReaderEntityKey, mutation: String, payload: JsonObject): Map<String, JsonElement> {
        val original = signed(mutation, payload)
        if (entity.type != "feed") return original
        val mapped = if (mutation == "RELATION_SET") relation(entity, original) else feedFields(original)
        return original + mapped
    }

    /** 业务寄存器只接受规范键，签名原文和大小写不在这里改写。 */
    fun fields(entity: ReaderEntityKey, mutation: String, payload: JsonObject): Map<String, JsonElement> {
        val values = signed(mutation, payload)
        if (mutation == "RELATION_SET") return relation(entity, values)
        return if (entity.type == "feed") feedFields(values) else values
    }

    /** 标题和分组在旧 Feed UPSERT 中使用不同键，显式的正式字段优先。 */
    private fun feedFields(fields: Map<String, JsonElement>): Map<String, JsonElement> = buildMap {
        putAll(fields)
        remove("title")?.let { putIfAbsent("name", it) }
        remove("groupId")?.let { putIfAbsent("groupSyncId", it) }
    }

    /** 关系的显式端点必须与真实作者签名中的实体及代次一致。 */
    private fun requireFeedOwner(entity: ReaderEntityKey, payload: Map<String, JsonElement>) {
        val ids = listOfNotNull(payload["feedSyncId"], payload["fromSyncId"])
        val generation = payload["feedGeneration"].readerGeneration("feedGeneration")
        if (entity.type != "feed" || ids.any { it.jsonPrimitive.contentOrNull != entity.id } ||
            generation != null && generation != entity.generation) {
            throw SyncApplyDeferredException("Relation does not name the signed Feed generation")
        }
    }

    /** 只把分组端点映射到原始 Feed，不将别的实体或代次的 Dot 搬入订阅。 */
    private fun relation(entity: ReaderEntityKey, payload: Map<String, JsonElement>): Map<String, JsonElement> {
        requireFeedOwner(entity, payload)
        val group = payload["groupSyncId"] ?: payload["targetGroupId"] ?: payload["toSyncId"]
            ?: throw SyncApplyDeferredException("Relation requires groupSyncId")
        return buildMap {
            put("groupSyncId", group)
            (payload["groupGeneration"] ?: payload["targetGroupGeneration"])?.let { put("groupGeneration", it) }
        }
    }
}

/** 操作、代次和字段构成寄存器完整身份；不跨实体复用历史。 */
internal data class ReaderEntityKey(val space: String, val type: String, val id: String, val generation: Long) {
    constructor(operation: SyncOperationEntity) : this(
        operation.syncSpaceId, operation.entityType, operation.entitySyncId, operation.entityGeneration,
    )

    constructor(version: SyncFieldVersionEntity) : this(
        version.syncSpaceId, version.entityType, version.entitySyncId, version.entityGeneration,
    )

    fun key(field: String) = SyncFieldStateRows.Field(space, type, id, field)
    fun candidates(field: String) = SyncFieldStateRows.Candidates(key(field), generation)
}

internal fun SyncOperationEntity.readerFields(): Map<String, JsonElement> =
    ReaderFieldPayload.fields(ReaderEntityKey(this), operationType, ReaderFieldPayload.parse(payloadJson))
