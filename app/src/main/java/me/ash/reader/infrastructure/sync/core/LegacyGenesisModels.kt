package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.Serializable

/** V1 的强类型 Reader 状态与根摘要材料；字段顺序、默认值和可空性属于历史同步格式。 */
@Serializable
internal data class GenesisMappingSnapshot(
    val entityType: String,
    val syncId: String,
    val canonicalKey: String? = null,
    val generation: Long,
)

@Serializable
internal data class GenesisGroupSnapshot(
    val syncId: String,
    val name: String,
)

@Serializable
internal data class GenesisFeedSnapshot(
    val syncId: String,
    val groupSyncId: String,
    val groupGeneration: Long? = null,
    val name: String,
    val icon: String? = null,
    val url: String,
    val sourceType: String,
    val isNotification: Boolean,
    val isFullContent: Boolean,
    val isBrowser: Boolean,
)

@Serializable
internal data class GenesisArticleSnapshot(
    val syncId: String,
    val feedSyncId: String,
    val feedGeneration: Long? = null,
    val title: String,
    val author: String? = null,
    val link: String,
    val date: Long,
    val description: String = "",
    val contentHtml: String = "",
    val imageUrl: String? = null,
    val isUnread: Boolean,
    val isStarred: Boolean,
    val isReadLater: Boolean,
    val fullContentHash: String? = null,
)

@Serializable
internal data class GenesisFieldVersionSnapshot(
    val entitySyncId: String,
    val fieldId: String,
    val valueJson: String,
    val versionToken: String,
    val entityType: String? = null,
    val entityGeneration: Long? = null,
    val causalContextJson: String? = null,
    val logicalClock: Long? = null,
)

@Serializable
internal data class GenesisCoreState(
    val schemaVersion: Int = LEGACY_SNAPSHOT_VERSION,
    val genesisBaselineId: String,
    val mappings: List<GenesisMappingSnapshot>,
)

@Serializable
internal data class GenesisLibraryState(
    val schemaVersion: Int = LEGACY_SNAPSHOT_VERSION,
    val groups: List<GenesisGroupSnapshot>,
    val feeds: List<GenesisFeedSnapshot>,
)

@Serializable
internal data class GenesisArticleState(
    val schemaVersion: Int = LEGACY_SNAPSHOT_VERSION,
    val articles: List<GenesisArticleSnapshot>,
)

@Serializable
internal data class GenesisShardDescriptor(
    val replicationLaneId: String,
    val shardHash: String,
    val frontierByActorJson: String,
)

@Serializable
internal data class GenesisShardHashMaterial(
    val replicationLaneId: String,
    val frontierByActorJson: String,
    val entityStateJson: String,
    val fieldVersionStateJson: String,
    val causalMergeMetadataJson: String,
    val genesisCoverageJson: String,
    val deletionSummaryJson: String,
    val generationSummaryJson: String,
    val blobManifestIndexJson: String,
    val blobReferenceIndexJson: String,
)

@Serializable
internal data class GenesisBundleHashMaterial(
    val schemaVersion: Int,
    val snapshotEpoch: Long,
    val crossDbCutId: String,
    val replicationPolicyHash: String,
    val requiredCoreShardIdsJson: String,
    val shardDescriptorsJson: String,
)
