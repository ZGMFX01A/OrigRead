package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.encodeToString

/** 旧协议只要求核心元数据和授权域必选，其他域遵从协商结果。 */
private val REQUIRED_SNAPSHOT_LANES = listOf(
    SyncReplicationLane.CORE_META.wireName,
    SyncReplicationLane.AUTH.wireName,
)

/** 新域不能在旧安装器中被宣告已恢复。 */
private val SUPPORTED_SNAPSHOT_LANES =
    SyncReplicationLane.entries.map(SyncReplicationLane::wireName).toSet()

/** 安装前一次固定账户、时间及所选域；分片读取和尾部覆盖向量来自同一份描述符。 */
internal class LegacyInstallScope(
    val input: LegacySnapshotInput,
    target: SnapshotInstallTarget,
    val binding: SyncLocalSpaceBindingEntity,
) {
    val bundle = input.bundle
    val space = bundle.syncSpaceId
    val account = target.accountId
    val now = target.now
    val manifestLanes = input.descriptors.map { it.replicationLaneId }.toSet()
    val lanes = target.selectedLanes?.toSet() ?: manifestLanes
    val coverage = snapshotCoverage(input.descriptors, lanes)
    private val json = legacySnapshotJson

    /** 只在进入断点前检查整份清单。暂停域不物化，但也必须通过摘要验证。 */
    fun verify() {
        require(bundle.snapshotBundleId.isNotBlank()) { "Snapshot bundleId must not be blank" }
        require(space.isNotBlank()) { "Snapshot syncSpaceId must not be blank" }
        require(manifestLanes.size == input.descriptors.size) { "Duplicate snapshot lane" }
        if (manifestLanes.any { it !in SUPPORTED_SNAPSHOT_LANES }) {
            throw SyncRebaseUnsafeException("REBASE_UNSAFE: snapshot contains an unsupported lane")
        }
        check(binding.syncSpaceId == space) {
            "Snapshot bundle syncSpaceId $space does not match binding ${binding.syncSpaceId}"
        }
        if (bundle.rootHash.isBlank() || bundle.replicationPolicyHash.isBlank()) {
            throw SyncRebaseUnsafeException("Cannot rebase onto snapshot with empty rootHash or replicationPolicyHash")
        }
        requireLanes()
        verifyRoot()
    }

    /** 全量清单缺失必需域属于损坏；本次选择暂停必需域则不能执行 rebase。 */
    private fun requireLanes() {
        for (lane in REQUIRED_SNAPSHOT_LANES) {
            if (lane !in manifestLanes) throw SnapshotCorruptedError("Missing required core shard: $lane")
            if (lane !in lanes) {
                throw SyncRebaseUnsafeException("REBASE_UNSAFE: required core Snapshot lane is paused or unsupported: $lane")
            }
        }
        if (!manifestLanes.containsAll(lanes)) {
            throw SyncRebaseUnsafeException("REBASE_UNSAFE: selected Snapshot lanes are not present in the signed manifest")
        }
    }

    /** 根摘要的描述符顺序独立于传输和安装顺序。 */
    private fun verifyRoot() {
        val sortedDescriptors = input.descriptors.sortedBy(GenesisShardDescriptor::replicationLaneId)
        val descriptorsJson = json.encodeToString(sortedDescriptors)
        val bundleMaterial = GenesisBundleHashMaterial(
            schemaVersion = bundle.schemaVersion,
            snapshotEpoch = bundle.snapshotEpoch,
            crossDbCutId = bundle.crossDbCutId,
            replicationPolicyHash = bundle.replicationPolicyHash,
            requiredCoreShardIdsJson = bundle.requiredCoreShardIdsJson,
            shardDescriptorsJson = descriptorsJson,
        )
        val expectedRootHash = SyncGenesisCodec.hashCanonicalJson(json.encodeToString(bundleMaterial))
        if (bundle.rootHash != expectedRootHash) {
            throw SnapshotCorruptedError(
                "Bundle rootHash mismatch: expected $expectedRootHash, got ${bundle.rootHash}",
            )
        }
    }

    /** 每个域只解码一次 frontier，校验和发布共用同一份前缀。 */
    private fun snapshotCoverage(
        descriptors: List<GenesisShardDescriptor>,
        presentLanes: Set<String>,
    ): SyncCoverage =
        descriptors
            .asSequence()
            .filter { it.replicationLaneId in presentLanes }
            .associate { descriptor ->
                val actors =
                    try {
                        SyncGenesisCodec.decodeFrontiers(descriptor.frontierByActorJson)[descriptor.replicationLaneId]
                            ?: emptyMap()
                    } catch (error: Exception) {
                        // 损坏的前缀不能当成尚未观察的历史。
                        throw SnapshotCorruptedError(
                            "Corrupted Snapshot frontier in lane ${descriptor.replicationLaneId}: ${error.message}"
                        )
                    }
                descriptor.replicationLaneId to actors
            }
            .filterValues { it.isNotEmpty() }
}
