package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.sync.identity.SyncEntityType

/** 格式 V1 的覆盖和跨库切点签名按该通道集合生成。 */
internal val LEGACY_SNAPSHOT_LANES =
    listOf(
        SyncReplicationLane.CORE_META,
        SyncReplicationLane.LIBRARY,
        SyncReplicationLane.ARTICLE_STATE,
        SyncReplicationLane.CONFIG,
        SyncReplicationLane.AI_HISTORY,
        SyncReplicationLane.AUTH,
    )

/** 每个域只携带自身的实体代次和删除见证。 */
internal fun snapshotEntityTypesForLane(lane: SyncReplicationLane): Set<String> =
    when (lane) {
        SyncReplicationLane.CORE_META ->
            setOf(SyncEntityType.ALIAS_EDGE.wireName)
        SyncReplicationLane.LIBRARY ->
            setOf(
                SyncEntityType.GROUP.wireName,
                SyncEntityType.FEED.wireName,
            )
        SyncReplicationLane.ARTICLE_STATE ->
            setOf(SyncEntityType.ARTICLE.wireName)
        SyncReplicationLane.CONFIG ->
            setOf(
                SyncEntityType.FILTER_RULE.wireName,
                SyncEntityType.WEBSITE_RULE.wireName,
                SyncEntityType.JSON_RULE.wireName,
                SyncEntityType.RSSHUB_SETTINGS.wireName,
                SyncEntityType.WEBSITE_PARSE_PREFERENCE.wireName,
                SyncEntityType.RSSHUB_SUBSCRIPTION_SOURCE.wireName,
            )
        SyncReplicationLane.AI_HISTORY ->
            setOf(
                SyncEntityType.CONVERSATION.wireName,
                SyncEntityType.CONVERSATION_ARTICLE.wireName,
                SyncEntityType.MESSAGE.wireName,
                SyncEntityType.TOOL_CALL.wireName,
                SyncEntityType.CONTEXT_REF.wireName,
                SyncEntityType.EVIDENCE_BLOCK.wireName,
                SyncEntityType.CITATION_REF.wireName,
                SyncEntityType.CITATION_ANNOTATION.wireName,
                SyncEntityType.CITATION_ANNOTATION_REF.wireName,
            )
        SyncReplicationLane.AUTH -> emptySet()
    }

/** 一次快照使用同一份别名、映射、删除事实和域前缀。 */
internal class LegacyShardMetadata(
    private val cut: SyncGenesisCut,
    private val mappings: LegacyMappings,
    private val state: State,
) {
    class State(
        val aliases: List<SyncAliasEdgePayloadV1>,
        val tombstones: List<SyncTombstoneEntity>,
        val extensions: List<LegacyEntity>,
        val observed: Map<String, List<String>>,
    )

    /** 每个已发布分片只登记本域已观察的基线。 */
    fun coverage(lane: String) = SyncGenesisCodec.encodeStringList(state.observed.getValue(lane))

    /** 整个分片共用的因果元数据；别名只放在 CORE_META。 */
    fun causal(lane: SyncReplicationLane): String {
        val value = buildJsonObject {
            put("schemaVersion", LEGACY_SNAPSHOT_VERSION)
            put("crossDbCutId", cut.crossDbCutId)
            put("genesisBaselineId", cut.genesisBaselineId)
            if (lane == SyncReplicationLane.CORE_META) put("aliasEdges", legacyJson.encodeToJsonElement(state.aliases))
            put("observedGenesisBaselinesByLane", legacyJson.encodeToJsonElement(state.observed))
        }
        return SyncOperationCanonicalizer.canonicalJson(value.toString())
    }

    /** 墓碑与代次按同一范围选择；最高已删代次不能被仍存在的低代次覆盖。 */
    fun deletion(lane: SyncReplicationLane): Pair<String, String> {
        val types = snapshotEntityTypesForLane(lane)
        val rows = state.tombstones.filter { it.entityType in types }
            .sortedWith(compareBy(SyncTombstoneEntity::entityType, SyncTombstoneEntity::entitySyncId))
        val generations = if (lane == SyncReplicationLane.AI_HISTORY) {
            state.extensions.associate { it.type + ":" + it.id to it.generation }
        } else {
            mappings.snapshots.filter { it.entityType in types }.associate { it.entityType + ":" + it.syncId to it.generation }
        }.toMutableMap()
        // V1 专用 Reader 实体没有代次列。无物理行的同代成员只补充代次，不伪造本机映射。
        for (member in mappings.members.values) {
            val key = member.key
            if (key.type in types) generations[key.type + ":" + key.id] = key.generation
        }
        for (row in rows) {
            val key = row.entityType + ":" + row.entitySyncId
            generations[key] = maxOf(generations[key] ?: 0L, row.entityGeneration)
        }
        val sorted: Map<String, Long> = generations.toSortedMap()
        val summary = SyncOperationCanonicalizer.canonicalJson(legacyJson.encodeToString(sorted))
        return tombstones(rows) to summary
    }

    /** 删除时间和原版本同时参与既有摘要，不能换成当前时刻。 */
    private fun tombstones(rows: List<SyncTombstoneEntity>): String {
        val value = buildJsonArray {
            for (row in rows) add(buildJsonObject {
                put("entityType", row.entityType)
                put("entitySyncId", row.entitySyncId)
                put("generation", row.entityGeneration)
                put("versionToken", row.versionToken)
                put("deletedAt", row.updatedAt)
            })
        }
        return SyncOperationCanonicalizer.canonicalJson(value.toString())
    }
}
