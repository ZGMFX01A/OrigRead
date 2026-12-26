package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.encodeToString

/** 单包持久格式只包含既有协议字段，合并和安装侧复用同一份摘要材料。 */
internal class LegacyShardWriter(private val cut: SyncGenesisCut, private val metadata: LegacyShardMetadata) {
    data class State(val entities: String, val versions: String, val blobs: SyncBlobSnapshotIndexes)
    data class Author(val device: String, val createdAt: Long)

    /** 每个域的连续前缀、因果关系和删除代次都在此处固定，摘要与落库使用同一组字符串。 */
    fun shard(lane: SyncReplicationLane, state: State): SyncSnapshotShardEntity {
        val id = lane.wireName
        val (deleted, generations) = metadata.deletion(lane)
        val frontier = SyncGenesisCodec.encodeFrontiers(mapOf(id to cut.laneFrontiers[id].orEmpty()))
        val material = GenesisShardHashMaterial(
            replicationLaneId = id, frontierByActorJson = frontier,
            entityStateJson = state.entities, fieldVersionStateJson = state.versions, causalMergeMetadataJson = metadata.causal(lane),
            genesisCoverageJson = metadata.coverage(id),
            deletionSummaryJson = deleted, generationSummaryJson = generations,
            blobManifestIndexJson = state.blobs.manifestIndexJson, blobReferenceIndexJson = state.blobs.referenceIndexJson,
        )
        return SyncSnapshotShardEntity(
            snapshotBundleId = "genesis:v1:${cut.genesisBaselineId}", syncSpaceId = cut.syncSpaceId,
            replicationLaneId = id, frontierByActorJson = frontier, receivedCoverageSummaryJson = frontier,
            entityStateJson = material.entityStateJson, fieldVersionStateJson = material.fieldVersionStateJson,
            causalMergeMetadataJson = material.causalMergeMetadataJson, genesisCoverageJson = material.genesisCoverageJson,
            deletionSummaryJson = deleted, generationSummaryJson = generations,
            blobManifestIndexJson = material.blobManifestIndexJson, blobReferenceIndexJson = material.blobReferenceIndexJson,
            shardHash = SyncGenesisCodec.hashCanonicalJson(legacyJson.encodeToString(material)),
        )
    }

    companion object {
        /** 策略顺序与 V1 约定一致。根摘要只绑定协议要求的描述符，不能依赖设备本地字段。 */
        fun bundle(shards: List<SyncSnapshotShardEntity>, cut: SyncGenesisCut, author: Author): SyncSnapshotBundleEntity {
            val policy = SyncGenesisCodec.encodePolicy(
                lanes = LEGACY_SNAPSHOT_LANES.map { it.wireName },
                fieldPolicies = mapOf("isStarred" to SyncGenesisMergePolicy.STARRED_WINS.name,
                    "isUnread" to SyncGenesisMergePolicy.READ_WINS.name),
            )
            val descriptors = shards.map { GenesisShardDescriptor(it.replicationLaneId, it.shardHash, it.frontierByActorJson) }
                .sortedBy(GenesisShardDescriptor::replicationLaneId)
            val bundle = SyncSnapshotBundleEntity(
                snapshotBundleId = shards.first().snapshotBundleId, syncSpaceId = cut.syncSpaceId,
                snapshotClass = SyncSnapshotClass.WORKING.name, schemaVersion = LEGACY_SNAPSHOT_VERSION,
                snapshotEpoch = LEGACY_SNAPSHOT_EPOCH, crossDbCutId = cut.crossDbCutId,
                replicationPolicyHash = SyncGenesisCodec.hashCanonicalJson(policy),
                requiredCoreShardIdsJson = SyncGenesisCodec.encodeStringList(listOf("CORE_META", "AUTH")),
                shardDescriptorsJson = legacyJson.encodeToString(descriptors), rootHash = "",
                createdByDeviceId = author.device, createdAt = author.createdAt,
            )
            return bundle.copy(rootHash = SyncSnapshotWireCodec.bundleHash(bundle))
        }
    }
}
