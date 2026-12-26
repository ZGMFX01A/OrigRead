package me.ash.reader.infrastructure.sync.core

/** 本机 tail 只消费真实安装 ID；无本机安装的 Cloud 发布不能覆盖此前未激活的 journal。 */
internal class SyncSessionTail(
    private val peer: SyncSessionPeer,
    private val snapshots: SyncSessionSnapshots,
    private val inbox: SyncSessionInbox,
) {
    private var installed: String? = null
    // 已有待激活回执时，未见的 Genesis 留给下一轮按当时的签名视图判断。
    private var observationPending = false

    /** 正文结束后对端前缀可能又推进；未收口时保留持久交付承诺，下一轮仍按原端点追尾。 */
    suspend fun canFinishDelivery(view: SyncRemoteWindow, progress: SyncSessionProgressLog): Boolean {
        if (progress.moreWork) return false
        if (inbox.tailProblem(peer, view) == null) return true
        progress.deferRemainder()
        return false
    }

    /** 其他业务处理前先恢复上轮投影断点。 */
    suspend fun resume(capture: SyncLocalCapture) {
        installed = snapshots.resume(peer, capture)
    }

    /** 初始合并与历史恢复共用本机安装槽，后一次成功安装取代之前的目标。 */
    suspend fun observe(paged: SyncPagedExchange, logs: SyncSessionLogs) {
        val result = paged.observe {
            // 安装排队期间对端可能已推进，只有当前范围的日志全部收到且无待应用项才能先激活。
            logs.push.refresh()
            inbox.tailProblem(peer, logs.view) == null
        } ?: return
        if (result.staged == null && !result.arriving) return
        installed = result.staged ?: installed
        observationPending = result.mergeRequired
        if (!observationPending) logs.push.refresh()
    }

    /** 基线缺失先安装，普通历史回退先反向补日志；两条路径都不能遗漏本机 preview。 */
    suspend fun recover(baseline: Boolean, exchange: SyncSnapshotExchange, logs: SyncSessionLogs): SyncCoverage {
        snapshots.requireBinding(peer)
        if (baseline) installed = exchange.baseline(logs.view.lanes) ?: installed
        logs.push.refresh()
        logs.push.push()
        if (!baseline && peer.options.allowStableGc) {
            installed = exchange.rewind(logs.view.lanes) ?: installed
            // 反向发布可能替换对端基线，不能把发布前用于判断是否接受的向量作为最终拉取目标。
            return logs.push.refresh()
        }
        return logs.view.coverage.retained
    }

    /** 只有全部尾部已接收、已应用且未用尽预算，才能将 STAGING 绑定切回 ACTIVE。 */
    suspend fun activate(view: SyncRemoteWindow, progress: SyncSessionProgressLog) {
        if (progress.moreWork) return
        val id = installed
        if (id == null) {
            // 刚接收同根 FULL 但尚未安装，没有本机 ID 可激活；本轮也不能提前宣称完成。
            if (observationPending) progress.deferRemainder()
            return
        }
        inbox.tailProblem(peer, view)?.let { error(it) }
        snapshots.activate(peer, view, id)
        // 本机尾部已落地，不代表未见域完成。使用现有续跑信号，不延时猜测下一次安装。
        if (observationPending) progress.deferRemainder()
    }
}
