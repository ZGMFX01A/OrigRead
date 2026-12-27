package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import me.ash.reader.infrastructure.db.AndroidDatabase

/** Reader 和扩展域共用一条签名流水线。 */
class SyncLocalCapture @Inject constructor(
    private val builder: ReaderOperationBuilder,
    private val business: AndroidSyncBusinessApplier,
    private val signer: SyncOperationSigner,
) {
    @Inject lateinit var legacyJoin: SyncLegacyJoinAttachments

    /** 正常推送只准备有界批次，随后固定本次日志上界。 */
    internal suspend fun prepare(peer: SyncSessionPeer): Boolean {
        val reader = builder.buildPending(peer.space, peer.limit, peer.now)
        val extension = business.buildExtensionPendingOperations(peer.space, peer.limit, peer.now)
        val signed = signer.signPending(peer.space, peer.limit, peer.now)
        return reader + extension + signed > 0
    }

    /** 覆盖投影前完整构建并签名 Reader 和扩展库的草稿，主动与被动安装共用此流水线。 */
    internal suspend fun preserve(space: String, limit: Int, now: Long) {
        while (builder.buildPending(space, limit, now) > 0) { /* 捕获主库 */ }
        while (business.buildExtensionPendingOperations(space, limit, now) > 0) { /* 捕获扩展库 */ }
        while (signer.signPending(space, limit, now) > 0) { /* 签名完整尾部 */ }
    }
}

/** 按每一轮冻结的签名日志上界推送。稀疏 ACK 仅在本次远端历史内有效。 */
internal class SyncLogPush(
    private val peer: SyncSessionPeer,
    private val view: SyncRemoteWindow,
    private val output: Output,
) {
    class Output(
        val database: AndroidDatabase,
        val capture: SyncLocalCapture,
        val authority: SyncSessionAuthority,
        val blobs: SyncOperationBlobs,
        val progress: SyncSessionProgressLog,
    )

    private val acknowledged = mutableSetOf<String>()
    private var received = view.coverage.received

    /** 对端重放或安装基线后不能带入旧历史的稀疏回执。 */
    suspend fun refresh(): SyncCoverage {
        view.refresh()
        received = view.coverage.received
        acknowledged.clear()
        return view.scoped(view.coverage.retained)
    }

    /** 仅按远端明确声明的连续覆盖推进前缀，预算耗尽留待下一轮。 */
    suspend fun push() {
        val target = freeze()
        restoreJoin(target)
        var batches = 0
        while (true) {
            output.authority.checkpoint()
            val batch = SyncPushRanges.collect(output.database, SyncPushRanges.Options(
                peer.space, view.policy, received, peer.limit, acknowledged, target,
            ))
            if (batch.isEmpty()) break
            if (batches == SYNC_SESSION_BATCHES) {
                output.progress.deferRemainder()
                break
            }
            send(batch)
            batches++
        }
        // OWNER 收到尾日志才可能签发稳定证明。
        if (batches > 0) output.authority.exchange()
    }

    /** 只补同一远端历史已收齐而不再进入普通推送范围的旧附件，不能借此推进日志前缀。 */
    private suspend fun restoreJoin(target: SyncCoverage) {
        val lane = SyncReplicationLane.AI_HISTORY.wireName
        if (!view.policy.enabled(lane)) return
        val local = target[lane] ?: return
        val remote = received[lane] ?: return
        val bounds = local.mapValues { (actor, end) -> minOf(end, remote[actor] ?: 0L) }.filterValues { it > 0L }
        if (bounds.isEmpty()) return
        val destination = SyncLegacyJoinAttachments.Destination(peer, view.serverEpoch, output.blobs)
        output.capture.legacyJoin.restore(peer.space, bounds, destination)
    }

    /** 发送前完成必需附件，回执完整验证后才能更新计数和前缀。 */
    private suspend fun send(batch: List<SyncOperationEnvelope>) {
        output.blobs.upload(batch)
        output.progress.report("SYNCING_OPERATIONS")
        // 附件回执和进度通知都会挂起；发送日志前按实际批次重新核对授权和本机暂停域。
        output.authority.authorize(batch.mapTo(mutableSetOf()) { it.replicationLaneId }, view)
        val result = peer.session.pushOperations(batch)
        val valid = checkedReceipts(batch, result)
        acknowledged += valid
        received = result.coverage.received
        output.progress.acknowledged(valid)
        output.progress.report("SYNCING_OPERATIONS")
    }

    /** 只读查询签名日志上界，不跨网络请求持有数据库事务。 */
    private suspend fun freeze(): SyncCoverage {
        for (step in 1..SYNC_SESSION_BATCHES) {
            if (!output.capture.prepare(peer)) break
            if (step == SYNC_SESSION_BATCHES) output.progress.deferRemainder()
        }
        val database = output.database.openHelper.writableDatabase
        return database.query(SIGNED_TARGET, arrayOf(peer.space)).use { cursor ->
            val values = mutableMapOf<String, MutableMap<String, Long>>()
            val laneIndex = cursor.getColumnIndexOrThrow("replicationLaneId")
            val actorIndex = cursor.getColumnIndexOrThrow("actorIncarnationId")
            val sequenceIndex = cursor.getColumnIndexOrThrow("lastSequence")
            while (cursor.moveToNext()) {
                val lane = cursor.getString(laneIndex)
                val actor = cursor.getString(actorIndex)
                values.getOrPut(lane) { mutableMapOf() }[actor] = cursor.getLong(sequenceIndex)
            }
            values
        }
    }

    companion object {
        /** 按 actor 和域分别封口，持续写入不延长当前轮次。 */
        private const val SIGNED_TARGET = """SELECT replicationLaneId, actorIncarnationId, MAX(sequence) AS lastSequence
            FROM sync_operation_log WHERE syncSpaceId=? AND buildStatus='SIGNED'
            GROUP BY replicationLaneId, actorIncarnationId"""

        /** 接受和重复是互斥结果；批外、重复和缺失 ID 均不能驱动进度。 */
        internal fun checkedReceipts(batch: List<SyncOperationEnvelope>, result: SyncOperationBatchResult): List<String> {
            check(result.rejected.isEmpty()) { "Remote rejected operations: ${result.rejected.map { it.code }}" }
            val expected = batch.mapTo(mutableSetOf()) { it.operationId }
            val receipts = result.acceptedOperationIds + result.duplicateOperationIds
            for (id in receipts) check(expected.remove(id)) { "Remote acknowledged an unknown or repeated operation: $id" }
            check(expected.isEmpty()) { "Remote did not durably acknowledge the complete operation batch" }
            return receipts
        }
    }
}
