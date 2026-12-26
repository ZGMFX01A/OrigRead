package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@kotlinx.serialization.Serializable
private data class SyncGenesisPolicySnapshot(
    val defaultPolicy: String,
    val fieldPolicies: Map<String, String>,
    val lanes: List<String>,
)

/** Canonical encodings shared by the durable cut row and Snapshot manifest. */
object SyncGenesisCodec {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    fun encodeFrontiers(frontiers: Map<String, Map<String, Long>>): String {
        val rows =
            frontiers
                .toSortedMap()
                .map { (lane, actors) ->
                    SyncLaneFrontierSnapshot(lane, actors.toSortedMap())
                }
        return SyncOperationCanonicalizer.canonicalJson(json.encodeToString(rows))
    }

    /** 历史对象与现有列表按真实 JSON 形状区分。列表损坏时保留原错误，不改用另一种格式重试。 */
    fun decodeFrontiers(value: String): Map<String, Map<String, Long>> {
        val input = json.parseToJsonElement(value)
        if (input is JsonArray) {
            return json.decodeFromJsonElement<List<SyncLaneFrontierSnapshot>>(input)
                .associate { it.replicationLaneId to it.actorFrontiers.toSortedMap() }
                .toSortedMap()
        }
        val root = input.jsonObject
        return root.entries
            .sortedBy { it.key }
            .associate { (lane, actorsElement) ->
                lane to actorsElement.jsonObject.entries
                    .sortedBy { it.key }
                    .associate { (actor, prefix) ->
                        actor to (
                            prefix.jsonPrimitive.content.toLongOrNull()
                                ?: error("Invalid Genesis frontier prefix for $actor")
                            )
                    }
            }
    }

    fun encodeStringList(values: Iterable<String>): String =
        SyncOperationCanonicalizer.canonicalJson(json.encodeToString(values.toList().sorted()))

    fun encodePolicy(lanes: Iterable<String>, fieldPolicies: Map<String, String>): String =
        SyncOperationCanonicalizer.canonicalJson(
            json.encodeToString(
                SyncGenesisPolicySnapshot(
                    defaultPolicy = "DETERMINISTIC",
                    fieldPolicies = fieldPolicies.toSortedMap(),
                    lanes = lanes.toList(),
                ),
            ),
        )

    fun hashCanonicalJson(value: String): String =
        SyncOperationCanonicalizer.sha256Hex(SyncOperationCanonicalizer.canonicalJson(value))
}
