package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** 本机和远端都必须是已核实的原始分片。只在此处从传输结构切换到安装器使用的逻辑结构。 */
internal class RecoveryLane(
    val bundle: SyncSnapshotBundleWire,
    val wire: SyncSnapshotShardWire,
    val evidence: Evidence,
) {
    /** 原包已验签的临时字段和别名关系只适用于本侧。 */
    data class Evidence(val verified: VerifiedRecoveryFields, val aliases: Set<ReaderEntityKey>)

    val name = wire.replicationLaneId
    val source = LegacySnapshotLane(SyncSnapshotWireCodec.toInternalShard(bundle.snapshotBundleId, bundle.syncSpaceId, wire))
    val observed = SyncGenesisObservations.baselines(wire.genesisCoverageJson)
    val frontier get() = bundle.coverage[name].orEmpty()

    /** 旧端未设包级 ID 时只接受本分片唯一的真实基线；不能凭空生成版本来源。 */
    fun baseline(): String = bundle.genesisBaselineId ?: observed.singleOrNull()
        ?: throw SyncRebaseUnsafeException("REBASE_UNSAFE: cannot determine original Genesis baseline for $name")

    /** 单包的本机结构与跨端通用结构走安装器同一个解码器，尤其不能用默认值覆盖显式 null。 */
    fun entities(): List<RecoveryEntity> {
        val root = source.root
        if (root is JsonArray || root.jsonObject.containsKey("entities")) return source.entities.map(::generic)
        return when (name) {
            "LIBRARY", "ARTICLE_STATE" -> nativeReader()
            "CONFIG" -> filterRules(root.jsonObject)
            "CORE_META" -> emptyList() // Android 的 CORE 仅含原始映射，不是可重签的远端业务实体。
            else -> throw SnapshotCorruptedError("Missing Snapshot entities for $name")
        }
    }

    /** 通用实体使用已签名的字段原文，不能经过有损的本地产品行转换。 */
    private fun generic(row: JsonObject): RecoveryEntity {
        val type = requireNotNull(row.stringValue("entityType"))
        val id = requireNotNull(row.stringValue("entitySyncId"))
        return entity(type, id, row.getValue("fields").jsonObject)
    }

    /** 专用旧表只有寄存器列名，输出 ENTITY 时转回协议列名。 */
    private fun nativeReader(): List<RecoveryEntity> = LegacyFieldValues(source).entityValues().map { (key, fields) ->
        val type = key.substringBefore(':')
        val values = fields.entries.filterNot { it.value == JsonNull && it.key in PARENT_GENERATIONS }
            .associate { (field, value) -> legacyEntityField(type, field) to value }
        entity(type, key.substringAfter(':'), JsonObject(values))
    }

    /** R10 的配置专用结构沿用旧规则标识；不存在显式 ID 的值由原始位置决定。 */
    private fun filterRules(root: JsonObject): List<RecoveryEntity> =
        root.getValue("rules").jsonArray.mapIndexed { index, rule ->
            val fields = rule.jsonObject
            entity("filter_rule", fields.stringValue("id") ?: "legacy-filter-rule-$index", fields)
        }

    private companion object {
        /** Android 专用结构中的可空父代次表示旧端未发送，不额外制造清空代次的寄存器。 */
        val PARENT_GENERATIONS = setOf("feedGeneration", "groupGeneration")
    }

    private fun entity(type: String, id: String, fields: JsonObject) =
        RecoveryEntity(ReaderEntityKey(bundle.syncSpaceId, type, id, source.generation(type, id)), fields)
}

/** 恢复合并中的每个业务行只属于一个空间、类型、同步 ID 和代次。 */
internal data class RecoveryEntity(val key: ReaderEntityKey, val fields: JsonObject) {
    val identity get() = "${key.type}:${key.id}"

    /** 按 wire 的列名重新生成通用实体；Reader 本地 ID 永不进入快照。 */
    fun encode() = buildJsonObject {
        put("entityType", key.type)
        put("entitySyncId", key.id)
        put("generation", key.generation)
        put("fields", fields)
    }
}
