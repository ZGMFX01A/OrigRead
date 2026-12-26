package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/** 只在跨域强依赖收敛后生成分片，内容、正文引用和代次的摘要取自同一份最终结果。 */
internal class RecoveryShardWriter(private val lane: RecoveryLanePair, graph: RecoveryGraph) {
    private val rows = graph.members(lane.name)
    private val members = rows.values.sortedWith(compareBy({ it.entity.key.type }, { it.entity.key.id }))
    private val deletions = graph.tombstones(lane.name)
    private val json = legacySnapshotJson

    /** 旧格式要求删除与代次既独立签名、又有组合视图；复用同一 JSON 树。 */
    fun write(): SyncSnapshotShardWire {
        val tombstones = JsonArray(deletions.map(::tombstone))
        val generations = generations()
        val blobs = RecoveryBlobIndex(lane, rows).merge()
        val combined = buildJsonObject {
            put("schemaVersion", LEGACY_SNAPSHOT_VERSION)
            put("deleted", tombstones)
            put("generations", generations)
        }
        val unsigned = SyncSnapshotShardWire(
            replicationLaneId = lane.name, frontierJson = frontier(),
            entityStateJson = entityState(), fieldVersionStateJson = versions(),
            causalMetadataJson = causalMetadata(), genesisCoverageJson = observations(),
            deletionGenerationSummaryJson = canonical(combined), contentHash = "",
            deletionSummaryJson = canonical(tombstones), generationSummaryJson = canonical(generations),
            blobManifestIndexJson = blobs.manifestIndexJson, blobReferenceIndexJson = blobs.referenceIndexJson,
        )
        return unsigned.copy(contentHash = SyncSnapshotWireCodec.richShardHash(unsigned))
    }

    /** 本地 CORE 和已验证的 AUTH 保留原始结构，不从目标设备转签状态。 */
    private fun entityState(): String {
        if (lane.core) return lane.local.wire.entityStateJson
        return canonical(buildJsonObject {
            put("schemaVersion", LEGACY_SNAPSHOT_VERSION)
            put("lane", lane.name)
            put("entities", JsonArray(members.map { it.entity.encode() }))
        })
    }

    /** 只输出存活代次的全部字段候选；保留真实的撤销依据。 */
    private fun versions(): String {
        if (lane.core) return lane.local.wire.fieldVersionStateJson
        return canonical(json.encodeToJsonElement(members.flatMap { it.wireRows() }))
    }

    /** 取两侧连续前缀的逐作者并集；只有正序号才能证明已覆盖日志。 */
    private fun frontier(): String {
        val left = lane.local.frontier
        val right = lane.target.frontier
        val maxima = (left.keys + right.keys).associateWith { maxOf(left[it] ?: 0L, right[it] ?: 0L) }
        return SyncGenesisCodec.encodeFrontiers(mapOf(lane.name to maxima.filterValues { it > 0L }))
    }

    /** 删除与存活代次共同保护旧端的身份重建。 */
    private fun generations(): JsonObject {
        val epochs = mutableMapOf<String, Long>()
        for (side in listOf(lane.local, lane.target)) {
            val summary = side.source.shard.generationSummaryJson
            if (summary.isBlank()) continue
            for ((id, generation) in json.parseToJsonElement(summary).jsonObject) {
                val number = generation.jsonPrimitive.long
                require(number >= 0L) { "Snapshot entity generation is invalid" }
                epochs[id] = maxOf(epochs[id] ?: 0L, number)
            }
        }
        for ((id, member) in rows) epochs[id] = maxOf(epochs[id] ?: 0L, member.entity.key.generation)
        for ((row) in deletions) {
            val key = "${row.entityType}:${row.entitySyncId}"
            epochs[key] = maxOf(epochs[key] ?: 0L, row.entityGeneration)
        }
        return JsonObject(epochs.mapValues { JsonPrimitive(it.value) })
    }

    /** 删除由输入原始版本与时间证明，不将合并时间冒充删除时间。 */
    private fun tombstone(deletion: LegacySnapshotLane.Deletion) = buildJsonObject {
        val row = deletion.row
        put("entityType", row.entityType)
        put("entitySyncId", row.entitySyncId)
        // 摘要可能已经包含更高的复活代次；固定本次实际解释的删除代次，缺原始见证则不签发级联令牌。
        put("generation", row.entityGeneration)
        if (deletion.witnessed) put("versionToken", row.versionToken)
        put("deletedAt", row.updatedAt)
    }

    /** 同时转发多代知识，不把兼容用的令牌标签当成实际观察。 */
    private fun observations() = canonical(buildJsonObject {
        put("schemaVersion", MERGED_METADATA_VERSION)
        put("genesisBaselines", JsonArray(lane.observed.map { JsonPrimitive(it) }))
        put("entityCount", members.size)
    })

    /** 同合并输入的无向别名和因果观察只保留一份，损坏的非空元数据不得当作无观察。 */
    private fun causalMetadata(): String {
        val roots = listOf(lane.local, lane.target).map { metadata(it.wire.causalMetadataJson) }
        val aliases = roots.flatMap { it["aliasEdges"]?.jsonArray.orEmpty() }
            .associateBy(::canonical).toSortedMap().values
        val observed = mutableMapOf<String, MutableSet<String>>()
        for (root in roots) {
            for ((domain, ids) in root["observedGenesisBaselinesByLane"]?.jsonObject.orEmpty()) {
                observed.getOrPut(domain) { sortedSetOf() }.addAll(SyncGenesisObservations.baselines(ids.toString()))
            }
        }
        observed.getOrPut(lane.name) { sortedSetOf() }.addAll(lane.observed)
        return canonical(buildJsonObject {
            put("schemaVersion", MERGED_METADATA_VERSION)
            put("crossDbCutId", requireNotNull(lane.local.bundle.crossDbCutId))
            put("capturedAt", lane.now)
            put("aliasEdges", JsonArray(aliases.toList()))
            put("observedGenesisBaselinesByLane", json.encodeToJsonElement(observed))
        })
    }

    private fun metadata(raw: String) = if (raw.isBlank()) JsonObject(emptyMap()) else json.parseToJsonElement(raw).jsonObject
    private fun canonical(value: JsonElement) = SyncOperationCanonicalizer.canonicalValue(value)

    private companion object {
        /** 合并包使用历史 V2 因果元数据结构，实体载荷仍是 V1。 */
        const val MERGED_METADATA_VERSION = 2
    }
}
