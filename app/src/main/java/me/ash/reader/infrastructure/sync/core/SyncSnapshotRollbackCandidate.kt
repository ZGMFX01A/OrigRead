package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.*

/** 真实回滚旧值单独保留为 Genesis 候选；不同本机 predecessor 不改写原 Operation token。 */
object SyncSnapshotRollbackCandidate {
    data class Input(val space: String, val lane: String, val value: JsonObject)

    /** 只转换冻结视图中真实存在的旧值，不能用新的 Operation token 取代先前事实。 */
    fun capture(input: Input, stored: String): JsonObject {
        val value = input.value
        val parsed = Json.parseToJsonElement(stored)
        val oldValue = if ((parsed as? JsonObject)?.get("__syncRollbackBaselineV2")?.jsonPrimitive?.booleanOrNull == true)
            parsed.getValue("valueJson").jsonPrimitive.content else SyncOperationCanonicalizer.canonicalJson(stored)
        val identity = JsonArray(listOf(JsonPrimitive(input.space), value.getValue("entityType"), value.getValue("entitySyncId"),
            value.getValue("entityGeneration"), value.getValue("fieldId"), JsonPrimitive(oldValue)))
        val baseline = "rollback-" + SyncOperationCanonicalizer.sha256Hex(SyncOperationCanonicalizer.canonicalJson(identity.toString()))
        return JsonObject(value.filterKeys { it in listOf("entityType", "entitySyncId", "entityGeneration", "fieldId") } + mapOf(
            "valueJson" to JsonPrimitive(oldValue), "versionToken" to JsonPrimitive(SyncVersionToken.genesis(SyncVersionToken.Genesis(baseline, input.lane),
                value.getValue("entitySyncId").jsonPrimitive.content, value.getValue("fieldId").jsonPrimitive.content)),
            "causalContextJson" to JsonNull, "logicalClock" to JsonNull))
    }

    /** 同 token 业务内容必须相等，已 GC 的一端可以从另一端补齐原始签名证据。 */
    fun merge(left: JsonObject, right: JsonObject): JsonObject {
        val fields = left.filterKeys { it != "sourceOperation" }
        check(SyncOperationCanonicalizer.canonicalJson(JsonObject(fields).toString()) ==
            SyncOperationCanonicalizer.canonicalJson(JsonObject(right.filterKeys { it != "sourceOperation" }).toString())) {
            "SNAPSHOT_CORRUPTED: conflicting field commitment"
        }
        val a = normalizedSource(left)
        val b = normalizedSource(right)
        check(a == null || b == null || SyncOperationCanonicalizer.canonicalJson(a.toString()) ==
            SyncOperationCanonicalizer.canonicalJson(b.toString())) { "SNAPSHOT_CORRUPTED: conflicting original operation" }
        val source = a ?: b
        return JsonObject(fields + (source?.let { mapOf("sourceOperation" to it) } ?: emptyMap()))
    }

    /** 公钥提示不属于签名承诺；正式 codec 验证并保留完整签名操作字段。 */
    private fun normalizedSource(value: JsonObject): JsonElement? {
        val source = value["sourceOperation"]?.takeUnless { it == JsonNull } ?: return null
        val operation = SyncOperationWireCodec.decode(source.toString())
        SyncOperationWireCodec.validate(operation)
        return Json.parseToJsonElement(SyncOperationWireCodec.encode(operation))
    }
}
