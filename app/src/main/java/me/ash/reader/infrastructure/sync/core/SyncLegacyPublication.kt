package me.ash.reader.infrastructure.sync.core

/** Cloud 的历史补齐与 GC 共用已持久化快照发布路径，晋升失败必须向上传递。 */
internal class SyncLegacyPublication(
    private val peer: SyncSessionPeer,
    private val genesis: SyncGenesisSnapshotService,
    private val output: Output,
) {
    class Output(val blobs: SyncSnapshotBlobs, val push: SyncLogPush, val auth: SyncSessionAuthority)

    /** 先合并已验证目标，后推送 cut 产生的日志；只有实际历史缺口才走 OWNER 接受。 */
    suspend fun recover(lanes: Set<String>, target: SyncSnapshotBundleWire?) {
        val cut = genesis.run(peer.account, peer.space, now = peer.now)
        val coverage = target?.coverage?.filterKeys { it in lanes }
        val original = genesis.exportStreamManifest(cut.snapshotBundleId, lanes)
        val merge = coverage != null && !coverageDominates(original.coverage, coverage)
        val source = if (merge) {
            genesis.mergeRecoverySnapshot(cut.snapshotBundleId, checkNotNull(target), lanes, peer.now).snapshotBundleId
        } else cut.snapshotBundleId
        val preview = if (merge) genesis.exportStreamManifest(source, lanes) else original
        if (coverage != null && !coverageDominates(preview.coverage, coverage)) {
            throw SyncRebaseUnsafeException("REBASE_UNSAFE: causal LocalRecoverySnapshot merge did not dominate the target Snapshot")
        }
        output.push.push()
        if (coverageDominates(output.push.refresh(), preview.coverage)) {
            publish(source, lanes, preview)
            return
        }
        check(SyncSnapshotClass.BOOTSTRAP_RECOVERY.name in peer.capabilities.snapshotClasses) {
            "REBASE_UNSAFE: endpoint cannot accept a recovery Snapshot for rewound history"
        }
        val acceptance = output.auth.accept(preview.snapshotBundleId, coverage)
        val promoted = genesis.promoteToBootstrapRecoveryPersisted(source, acceptance.authObjectId, peer.now, lanes)
        val published = publish(promoted, lanes)
        peer.session.acceptRecoverySnapshot(published, acceptance)
    }

    /** 晋升、发布均完成才向维护返回可压缩的 ID。 */
    suspend fun publishGc(working: String, lanes: Set<String>, checkpoint: String): String {
        val promoted = genesis.promoteToGcBaselinePersisted(working, checkpoint, peer.now, lanes)
        return publish(promoted, lanes)
    }

    /** 旧单包在全部附件就绪后一次发布，流式先发附件再逐片提交。 */
    private suspend fun publish(
        source: String,
        lanes: Set<String>,
        preview: SyncSnapshotStreamManifestWire? = null,
    ): String {
        if (!peer.capabilities.streamingSnapshots) {
            val wire = genesis.exportWire(source, lanes)
            for (shard in wire.shards) output.blobs.upload(SyncSnapshotBlobIndex.fromShard(shard))
            peer.session.pushSnapshot(wire)
            return wire.snapshotBundleId
        }
        val manifest = preview ?: genesis.exportStreamManifest(source, lanes)
        for (descriptor in manifest.shardDescriptors) {
            val shard = genesis.exportStreamShard(manifest.sourceSnapshotBundleId, descriptor.replicationLaneId)
            output.blobs.upload(SyncSnapshotBlobIndex.fromShard(shard))
        }
        peer.session.pushSnapshotStreamManifest(manifest)
        for (descriptor in manifest.shardDescriptors) {
            val shard = genesis.exportStreamShard(manifest.sourceSnapshotBundleId, descriptor.replicationLaneId)
            peer.session.pushSnapshotStreamShard(manifest.snapshotBundleId, shard)
        }
        peer.session.commitSnapshotStream(manifest.snapshotBundleId)
        return manifest.snapshotBundleId
    }
}
