package me.ash.reader.infrastructure.sync.core

/** 恢复的唯一交付物是与其分片前缀严格相符的待发布结果。 */
internal data class SyncMergedRecoverySnapshot(
    val shards: List<SyncSnapshotShardWire>,
    val coverage: SyncCoverage,
)

/** 输入均已验签，合并不持有数据库事务。跨域关系裁决必须在任何一个域开始序列化之前完成。 */
internal object SyncSnapshotRecoveryMergeEngine {
    data class Selection(val lanes: Set<String>, val now: Long, val verified: VerifiedRecoveryFields = VerifiedRecoveryFields())

    /** 原始 AUTH 仅可由本机正式账本发布；外部历史先交由授权链校验。 */
    fun merge(
        local: SyncSnapshotBundleWire,
        target: SyncSnapshotBundleWire,
        scope: Selection,
    ): SyncMergedRecoverySnapshot {
        require(local.syncSpaceId == target.syncSpaceId) {
            "REBASE_UNSAFE: cannot merge Snapshots from different Sync Spaces"
        }
        val left = sources(local, scope.lanes)
        val right = sources(target, scope.lanes, scope.verified)
        val lanes = scope.lanes.sorted().map { name ->
            RecoveryLanePair(left.getValue(name), right.getValue(name), scope.now)
        }
        val graph = RecoveryGraph(lanes)
        graph.reconcile()
        val shards = lanes.map { RecoveryShardWriter(it, graph).write() }
        return SyncMergedRecoverySnapshot(shards, SyncSnapshotWireCodec.coverageFromShards(shards))
    }

    /** 只读取协商范围，不能把被暂停的域并入当前恢复，也不能用不存在的域发布空状态。 */
    private fun sources(bundle: SyncSnapshotBundleWire, selected: Set<String>, verified: VerifiedRecoveryFields = VerifiedRecoveryFields()): Map<String, RecoveryLane> {
        val rows = bundle.shards.filter { it.replicationLaneId in selected }
        val core = rows.singleOrNull { it.replicationLaneId == SyncReplicationLane.CORE_META.wireName }
        val evidence = RecoveryLane.Evidence(verified, aliases(bundle.syncSpaceId, core))
        val sources = rows.associate { it.replicationLaneId to RecoveryLane(bundle, it, evidence) }
        require(sources.keys == selected && sources.size == rows.size) {
            "REBASE_UNSAFE: recovery Snapshot has missing or duplicate lanes"
        }
        return sources
    }

    /** 单包别名边仅在 CORE_META；按原包、原代次标识共享显示列，不能把目标别名套到本机独立旧值上。 */
    private fun aliases(space: String, core: SyncSnapshotShardWire?): Set<ReaderEntityKey> = buildSet {
        if (core == null) return@buildSet
        for (edge in LegacyReaderAliases.decode(core.causalMetadataJson)) {
            add(ReaderEntityKey(space, edge.targetEntityType, edge.leftSyncId, edge.leftGeneration))
            add(ReaderEntityKey(space, edge.targetEntityType, edge.rightSyncId, edge.rightGeneration))
        }
    }
}
