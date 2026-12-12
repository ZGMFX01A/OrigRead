package me.ash.reader.infrastructure.sync.core

/** 本机 tail 只消费真实安装 ID；无本机安装的 Cloud 发布不能覆盖此前未激活的 journal。 */
internal class SyncSessionTail(
    private val peer: SyncSessionPeer,
    private val snapshots: SyncSessionSnapshots,
    private val inbox: SyncSessionInbox,
) {
    private var installed: String? = null

    /** 其他业务处理前先恢复上轮投影断点。 */
    suspend fun resume(capture: SyncLocalCapture) {
        installed = snapshots.resume(peer, capture)
    }

    /** 初始合并与历史恢复共用本机安装槽，后一次成功安装取代之前的目标。 */
    suspend fun observe(paged: SyncPagedExchange, push: SyncLogPush) {
        val merged = paged.observe() ?: return
        installed = merged
        push.refresh()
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
    suspend fun activate(view: SyncRemoteWindow, moreWork: Boolean) {
        val id = installed ?: return
        if (moreWork) return
        inbox.requireTail(peer, view)
        snapshots.activate(peer, view, id)
    }
}
