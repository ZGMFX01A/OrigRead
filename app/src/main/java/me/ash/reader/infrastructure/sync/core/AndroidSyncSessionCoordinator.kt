package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import javax.inject.Singleton
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 本轮日志的读写端共用协商范围、业务投影与同一个对端历史。 */
internal class SyncSessionLogs(val view: SyncRemoteWindow, val push: SyncLogPush, val pull: SyncLogPull)

/** 负责将当前会话接入真实 Inbox、Outbox、签名器和持久游标。 */
class SyncLogEndpoints @Inject constructor(
    private val database: AndroidDatabase,
    internal val capture: SyncLocalCapture,
    internal val inbox: SyncSessionInbox,
) {
    @Inject lateinit var remote: SyncRemoteApplyCoordinator

    internal class Channels(
        val authority: SyncSessionAuthority,
        val blobs: SyncOperationBlobs,
        val progress: SyncSessionProgressLog,
    )

    /** 获得远端向量后才可初始化该历史的推送前缀。 */
    internal fun connect(peer: SyncSessionPeer, view: SyncRemoteWindow, channels: Channels): SyncSessionLogs {
        val output = SyncLogPush.Output(
            database = database, capture = capture, authority = channels.authority,
            blobs = channels.blobs, progress = channels.progress,
        )
        val cursor = SyncPullCursor(database.syncPeerCursorDao(), peer)
        val input = SyncLogPull.Input(
            cursor = cursor, remote = remote, inbox = inbox, blobs = channels.blobs,
            authority = channels.authority, progress = channels.progress,
        )
        return SyncSessionLogs(view, SyncLogPush(peer, view, output), SyncLogPull(peer, view, input))
    }
}

/** LAN 与 Cloud 的共用会话顺序；连接准入和关闭由出站任务持有，分页消费期只属于本轮。 */
@Singleton
class AndroidSyncSessionCoordinator @Inject constructor(
    private val handshake: SyncSessionHandshake,
    private val endpoints: SyncLogEndpoints,
    private val snapshots: SyncSessionSnapshots,
) {
    @Inject lateinit var resources: SyncBlobResources
    @Inject lateinit var maintenance: SyncStableMaintenance

    /** 即使没有在线端点也执行本地维护。 */
    suspend fun maintainLocal(space: String, now: Long = System.currentTimeMillis()) = maintenance.local(space, now)

    /** 先授权与恢复本机安装，再处理日志和快照；维护产生的新引用也须在释放消费租约前处理。 */
    suspend fun run(
        syncSpaceId: String,
        session: SyncEndpointSession,
        options: SyncSessionOptions = SyncSessionOptions(),
    ): AndroidSyncSessionRunResult {
        val peer = handshake.open(syncSpaceId, session, options)
        val auth = handshake.authority(peer, endpoints.remote)
        auth.exchange()
        val progress = SyncSessionProgressLog(peer)
        val tail = SyncSessionTail(peer, snapshots, endpoints.inbox)
        tail.resume(endpoints.capture)
        // 只允许原始安装恢复成功后读取 Feed、清理孤立配置和执行本机维护。
        options.prepareAfterRecovery?.invoke(peer.space)
        endpoints.inbox.preflight(peer, progress)
        endpoints.capture.prepare(peer)
        val view = SyncRemoteWindow(peer, peer.logPolicy)
        view.refresh()
        progress.report("PREPARING")

        val io = SyncSessionBlobIO(peer, resources, SyncSessionBlobIO.Events(view, progress, auth))
        val operations = SyncOperationBlobs(view, resources.business, io)
        val logs = endpoints.connect(peer, view, SyncLogEndpoints.Channels(auth, operations, progress))
        val links = SyncSessionSnapshots.Links(blobs = SyncSnapshotBlobs(resources.business, io), auth = auth,
            push = logs.push, progress = progress, tailReady = { tail.canFinishDelivery(view, progress) })
        val exchange = snapshots.open(peer, view, links)
        val paged = exchange as? SyncPagedExchange
        return withSyncRelease({ paged?.release() }) {
            logs.push.push()
            // 临时日志范围不能用于生成或接管持久分页根。
            if (paged != null && !options.sharedConfigDeferred) tail.observe(paged, logs)
            logs.pull.pull { baseline -> tail.recover(baseline, exchange, logs) }
            logs.pull.apply()
            tail.activate(view, progress)

            val publication = SyncStableMaintenance.Publication(auth = auth, exchange = exchange, push = logs.push, progress = progress) {
                operations.flushUploads(auth)
                paged?.flush()
            }
            publication.flush()
            operations.flushDownloads(auth)
            logs.pull.apply()
            // 历史正文补齐依赖共享配置表中的投影待办，正常日志附件仍由上面的队列处理。
            if (!options.sharedConfigDeferred) SyncReferencedBlobRefill(resources, io).run(peer, view)
            progress.report("FINALIZING")
            val status = maintenance.online(peer, view, publication)
            progress.result(view, status)
        }
    }
}
