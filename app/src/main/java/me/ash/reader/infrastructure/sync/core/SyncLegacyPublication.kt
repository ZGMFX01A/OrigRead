package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject

/** Cloud 的历史补齐与 GC 共用已持久化快照发布路径，晋升失败必须向上传递。 */
internal class SyncLegacyPublication(
    private val peer: SyncSessionPeer,
    private val sources: Sources,
    private val output: Output,
) {
    /** 只装配 Cloud 出站所需的捕获、合并、晋升和导出依赖，不持有会话状态。 */
    class Sources @Inject constructor(
        val genesis: SyncGenesisSnapshotService,
        val merge: LegacyRecoveryMerge,
        val promotion: LegacySnapshotPromotion,
    ) {
        @Inject lateinit var export: LegacySnapshotExport
    }

    class Output(
        val blobs: SyncSnapshotBlobs,
        val push: SyncLogPush,
        val auth: SyncSessionAuthority,
        val admit: suspend (SyncSnapshotBundleEntity?, Set<String>) -> Unit,
    )

    private class Delivery(val lanes: Set<String>, val authorize: suspend () -> Unit)

    /** 切点捕获和网络交换可能耗时很长，准入信息随原目标传到每个发布边界。 */
    suspend fun recover(lanes: Set<String>, target: SyncSnapshotBundleWire?, verified: VerifiedRecoveryFields = VerifiedRecoveryFields()) {
        val original = target?.let { SyncSnapshotWireCodec.toInternalBundle(it) }
        val delivery = Delivery(lanes) { output.admit(original, lanes) }
        delivery.authorize()
        val cut = sources.genesis.run(peer.account, peer.space, now = peer.now)
        val coverage = target?.coverage?.filterKeys { it in lanes }
        // 安装器明确要求恢复的目标可能含没有 Dot 的旧订阅，日志覆盖度不能证明已观察该基线。
        val source = if (target == null) cut.snapshotBundleId else sources.merge.persist(LegacyRecoveryMerge.Input(
            source = cut.snapshotBundleId, target = target, lanes = lanes, now = peer.now, authorize = delivery.authorize,
            verified = verified,
        ))
        val preview = sources.export.manifest(source, lanes)
        if (coverage != null && !coverageDominates(preview.coverage, coverage)) {
            throw SyncRebaseUnsafeException("REBASE_UNSAFE: causal LocalRecoverySnapshot merge did not dominate the target Snapshot")
        }
        output.push.push()
        if (coverageDominates(output.push.refresh(), preview.coverage)) {
            publish(delivery, preview.sourceSnapshotBundleId, preview)
            return
        }
        accept(delivery, preview, coverage)
    }

    /** 外部历史必须由本机 OWNER 在最终授权视图中接受，晋升时仍要检查证明是否最新。 */
    private suspend fun accept(delivery: Delivery, preview: SyncSnapshotStreamManifestWire, coverage: SyncCoverage?) {
        check(SyncSnapshotClass.BOOTSTRAP_RECOVERY.name in peer.capabilities.snapshotClasses) {
            "REBASE_UNSAFE: endpoint cannot accept a recovery Snapshot for rewound history"
        }
        val proof = output.auth.accept(preview.snapshotBundleId, coverage, delivery.authorize)
        val request = LegacySnapshotPromotion.Request(
            source = preview.sourceSnapshotBundleId, lanes = delivery.lanes, checkpoint = proof.authObjectId,
            now = peer.now, authorize = delivery.authorize,
        )
        val bundle = sources.promotion.promote(request, SyncSnapshotClass.BOOTSTRAP_RECOVERY)
        val published = publish(delivery, bundle)
        delivery.authorize()
        peer.session.acceptRecoverySnapshot(published, proof)
    }

    /** 晋升、发布均完成才向维护返回可压缩的 ID。 */
    suspend fun publishGc(working: String, lanes: Set<String>, checkpoint: String): String {
        val delivery = Delivery(lanes) { output.admit(null, lanes) }
        val request = LegacySnapshotPromotion.Request(
            source = working, lanes = lanes, checkpoint = checkpoint, now = peer.now, authorize = delivery.authorize,
        )
        val bundle = sources.promotion.promote(request, SyncSnapshotClass.GC_BASELINE)
        return publish(delivery, bundle)
    }

    /** 单包与流式都先发所需附件；长时间读取之后还要确认最新绑定，网络调用不持有业务锁。 */
    private suspend fun publish(delivery: Delivery, source: String, preview: SyncSnapshotStreamManifestWire? = null): String {
        if (!peer.capabilities.streamingSnapshots) {
            val wire = sources.export.wire(source, delivery.lanes)
            for (shard in wire.shards) {
                output.blobs.upload(SyncSnapshotBlobIndex.fromShard(shard), delivery.authorize)
            }
            delivery.authorize()
            peer.session.pushSnapshot(wire)
            return wire.snapshotBundleId
        }
        val manifest = preview ?: sources.export.manifest(source, delivery.lanes)
        for (descriptor in manifest.shardDescriptors) {
            val index = sources.export.blobs(manifest.sourceSnapshotBundleId, descriptor.replicationLaneId)
            output.blobs.upload(index, delivery.authorize)
        }
        delivery.authorize()
        peer.session.pushSnapshotStreamManifest(manifest)
        for (descriptor in manifest.shardDescriptors) {
            val shard = sources.export.shard(manifest.sourceSnapshotBundleId, descriptor.replicationLaneId)
            delivery.authorize()
            peer.session.pushSnapshotStreamShard(manifest.snapshotBundleId, shard)
        }
        delivery.authorize()
        peer.session.commitSnapshotStream(manifest.snapshotBundleId)
        return manifest.snapshotBundleId
    }
}
