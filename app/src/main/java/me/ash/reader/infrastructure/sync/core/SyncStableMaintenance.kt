package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.core.SyncMaintenanceSchedule.Outcome
import me.ash.reader.infrastructure.sync.core.SyncMaintenanceSchedule.Window

/** 离线压缩只依赖本机已有稳定基线；在线压缩还必须等当前发布与正文消费成功。 */
class SyncStableMaintenance @Inject constructor(
    private val database: AndroidDatabase,
    private val schedule: SyncMaintenanceSchedule,
    private val gc: SyncStableGcCoordinator,
) {
    @Inject lateinit var ledger: AndroidSyncAuthLedgerService
    @Inject lateinit var retention: SyncPagedSnapshotRetention
    @Inject lateinit var genesis: SyncGenesisSnapshotService

    internal class Publication(
        val auth: SyncSessionAuthority,
        val exchange: SyncSnapshotExchange,
        val push: SyncLogPush,
        val progress: SyncSessionProgressLog,
        val flush: suspend () -> Unit,
    )

    /** 不依赖网络交付；对已发布稳定基线复核当前 checkpoint 后交正式压缩器。 */
    internal suspend fun local(space: String, now: Long) {
        schedule.run(Window(space, now, local = true)) {
            val binding = database.syncRuntimeDao().findBindingBySpace(space)
            if (binding?.lifecycleState != SyncSpaceLifecycleState.ACTIVE.name) return@run Outcome.SKIPPED
            retention.collectUnused(space, now)
            val device = database.syncRuntimeDao().findDeviceIdentity() ?: return@run Outcome.COMPLETED
            val baseline = database.syncGenesisDao().findLatestOwnedPagedBundle(space, device.deviceId, "GC_BASELINE")
                ?: return@run Outcome.COMPLETED
            // DAO 的物理顺序不等于授权签发顺序，统一由账本按 AUTH_ORDER 选择证明。
            val checkpoint = ledger.getAuthLedger(space).authStabilityCheckpointId
            if (checkpoint != null && baseline.authStabilityCheckpointId == checkpoint) {
                gc.compact(baseline.snapshotBundleId, now)
            }
            Outcome.COMPLETED
        }
    }

    /** 维护机会只对应本次成功交付，无证明与晋升失败分别返回等待和原始错误。 */
    internal suspend fun online(peer: SyncSessionPeer, view: SyncRemoteWindow, output: Publication): String {
        val options = peer.options
        if (output.progress.moreWork || !options.automaticMaintenance && !options.allowStableGc) return "UP_TO_DATE"
        val window = Window(peer.space, peer.now, forced = options.allowStableGc)
        val result = schedule.run(window) {
            if (!output.auth.isOwner()) return@run Outcome.PENDING
            if (SyncSnapshotClass.GC_BASELINE.name !in peer.capabilities.snapshotClasses ||
                !view.lanes.containsAll(coreLanes)) return@run Outcome.SKIPPED
            // 日志收口刚尝试过签发；零前缀不会产生证明，不能为每次轮询重新做完整 Genesis。
            // 此处不消费每日机会，后续有真实历史推进时仍可立即维护。
            if (ledger.getAuthLedger(peer.space).authStabilityCheckpointId == null) return@run Outcome.PENDING
            publish(peer, view.lanes, output)
        }
        return if (result == Outcome.PENDING) "AUTH_STABILITY_PENDING" else "UP_TO_DATE"
    }

    /** 捕获可能新增日志和延迟附件；不足以收口时禁止压缩，保留后续工作。 */
    private suspend fun publish(peer: SyncSessionPeer, lanes: Set<String>, output: Publication): Outcome {
        check(database.syncRuntimeDao().findBindingBySpace(peer.space)?.localAccountId == peer.account) {
            "Stable GC requires the original local Sync Space binding"
        }
        val working = if (peer.paged) {
            genesis.runPaged(SyncGenesisSnapshotService.PagedRunOptions(peer.account, peer.space, now = peer.now))
        } else genesis.run(peer.account, peer.space, now = peer.now)
        output.push.push()
        output.flush()
        if (output.progress.moreWork) return Outcome.SKIPPED
        val checkpoint = output.auth.stableId() ?: return Outcome.PENDING
        // 核心和扩展范围各有消费者，完整范围不能代替核心范围。
        if (lanes != coreLanes) output.exchange.publishGc(working.snapshotBundleId, coreLanes, checkpoint)
        val published = output.exchange.publishGc(working.snapshotBundleId, lanes, checkpoint)
        output.flush()
        currentCoroutineContext().ensureActive()
        gc.compact(published, peer.now)
        gc.sweepUnreferencedBlobs(peer.space, peer.negotiation.localDeviceId, SyncStableGcCoordinator.Sweep(now = peer.now))
        return Outcome.COMPLETED
    }

    companion object {
        /** 所有核心客户端都可以安装的稳定范围。 */
        private val coreLanes = setOf(
            SyncReplicationLane.CORE_META.wireName,
            SyncReplicationLane.LIBRARY.wireName,
            SyncReplicationLane.ARTICLE_STATE.wireName,
            SyncReplicationLane.CONFIG.wireName,
            SyncReplicationLane.AUTH.wireName,
        )
    }
}
