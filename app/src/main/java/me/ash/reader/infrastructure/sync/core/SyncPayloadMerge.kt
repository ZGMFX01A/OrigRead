package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 字段以真实操作版本参与裁决，原始载荷留在日志内，不用 winner 取代。 */
object SyncPayloadMerge {
    /** 逐条展开原始字段，保留败选版本以便后续撤销和因果合并。 */
    fun candidates(operations: List<SyncOperationEntity>): Map<String, List<SyncFieldCandidate>> {
        val candidates = linkedMapOf<String, MutableList<SyncFieldCandidate>>()
        operations.forEach { operation ->
            val payload = Json.parseToJsonElement(operation.payloadJson).jsonObject
            val fields = when (operation.operationType) {
                SyncMutationType.FIELD_SET.name -> mapOf(
                    (payload["field"]?.jsonPrimitive?.content ?: error("FIELD_SET has no field")) to
                        (payload["value"] ?: error("FIELD_SET has no value")),
                )
                SyncMutationType.UPSERT.name, SyncMutationType.RELATION_SET.name ->
                    // 旧入组载荷的外层引用用于传输，只有 fields 内的原始键可作为寄存器证据。
                    (payload["fields"] as? JsonObject) ?: payload
                else -> emptyMap()
            }
            fields.forEach { (field, value) ->
                candidates.getOrPut(field) { mutableListOf() }.add(SyncFieldCandidate(
                    fieldId = field, valueJson = SyncOperationCanonicalizer.canonicalJson(value.toString()),
                    token = SyncVersionToken.operation(operation.actorIncarnationId, operation.replicationLaneId, operation.sequence),
                    source = SyncVersionSource.OPERATION, causalContextJson = operation.causalContextJson,
                    logicalClock = operation.logicalClock,
                ))
            }
        }
        return candidates
    }

    /** 逐字段合并保留候选与本轮日志。 */
    fun resolve(operations: List<SyncOperationEntity>, retained: List<SyncFieldCandidate> = emptyList()): Map<String, SyncFieldCandidate> {
        val all = candidates(operations).values.flatten() + retained
        return all.groupBy { it.fieldId }.mapValues { (_, values) ->
            SyncVersionResolver.resolve(values, SyncGenesisMergePolicy.DETERMINISTIC)
        }
    }
}
