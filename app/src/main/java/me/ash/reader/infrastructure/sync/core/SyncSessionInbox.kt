package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 预检、分页落库与尾部激活都从同一个 Inbox 读取业务事实。 */
class SyncSessionInbox @Inject constructor(
    private val database: AndroidDatabase,
    private val remote: SyncRemoteApplyCoordinator,
    private val reconciler: SyncExternalConfigReconciler,
) {
    /** 未完成安装先恢复；预检只按本机策略重放，不能因当前 Peer 暂停而丢失本机投影。 */
    internal suspend fun preflight(peer: SyncSessionPeer, progress: SyncSessionProgressLog) {
        project(peer, peer.logPolicy, progress)
        // 共享规则尚不可见时不能把半安装的配置反向捕获成本空间的新操作。
        if (peer.options.sharedConfigDeferred) progress.deferRemainder() else reconciler.reconcile(peer.space)
    }

    /** 业务失败直接中止，不将失败操作当作待依赖操作。 */
    internal suspend fun project(peer: SyncSessionPeer, policy: Map<String, String>, progress: SyncSessionProgressLog) {
        val request = SyncProjectionRequest(space = peer.space, limit = peer.limit, now = peer.now, policy = policy,
            sharedConfigDeferred = peer.options.sharedConfigDeferred)
        repeat(SYNC_SESSION_BATCHES) {
            val handler = peer.options.applyHandler
            val batch = if (handler == null) {
                remote.applyPendingWithBusinessApplier(request)
            } else {
                remote.applyPending(request, handler)
            }
            progress.projected(batch)
            check(batch.failedOperationIds.isEmpty()) { "Sync business application failed: ${batch.failedOperationIds}" }
            if (batch.appliedOperationIds.isEmpty()) return
        }
    }

    /** 已 ACK 日志不会重拉，反序段的必需原件可能在后续页；不以本页已应用数判断结束。 */
    internal suspend fun fetchPending(peer: SyncSessionPeer, view: SyncRemoteWindow, blobs: SyncOperationBlobs) {
        val request = SyncProjectionRequest(space = peer.space, limit = peer.limit, policy = view.policy)
        var page = pending(peer.space, view.paused, peer.limit)
        while (page.isNotEmpty()) {
            blobs.fetch(page.map { SyncOperationWireCodec.decode(it.operationJson) })
            if (page.size < peer.limit) return
            val last = page.last()
            val cursor = SyncInboxPosition(last.operationId, last.replicationLaneId, last.actorIncarnationId, last.sequence)
            page = database.syncInboxDao().listPendingPayloads(request.payloadAfter(cursor))
        }
    }

    /** ACK 后按当前持久状态批量筛选，历史拒绝重放不下载正文，保留原始传输顺序。 */
    internal suspend fun accepted(page: SyncOperationPage): List<SyncOperationEnvelope> {
        val ids = page.operations.map { it.operationId }
        val inbox = database.syncInboxDao()
        val admitted = ids.chunked(SQLITE_BIND_LIMIT).flatMap { inbox.admittedIds(it) }.toHashSet()
        return page.operations.filter { it.operationId in admitted }
    }

    /** 按当前域查询，避免无关暂停域阻塞已协商范围。 */
    private suspend fun pending(space: String, paused: List<String>, limit: Int): List<SyncInboxOperationEntity> {
        val dao = database.syncInboxDao()
        return if (paused.isEmpty()) dao.listPending(space, limit) else dao.listPendingAllowed(space, paused, limit)
    }

    /** 观察决策和激活前共用同一判据。查询失败直接传播，缺依赖和未收齐分别给出原因。 */
    internal suspend fun tailProblem(peer: SyncSessionPeer, view: SyncRemoteWindow): String? {
        if (pending(peer.space, view.paused, TAIL_PROBE).isNotEmpty()) {
            return "REBASE_UNSAFE: Snapshot Tail still contains deferred operations"
        }
        val received = remote.coverage(peer.space).received
        if (!coverageDominates(received, view.scoped(view.coverage.retained))) {
            return "REBASE_UNSAFE: Snapshot Tail replay is incomplete"
        }
        return null
    }

    companion object {
        /** 旧版 Android SQLite 单条语句支持的绑定参数数量。 */
        private const val SQLITE_BIND_LIMIT = 999
        /** 激活前只需确认是否仍存在一条待应用记录。 */
        private const val TAIL_PROBE = 1
    }
}
