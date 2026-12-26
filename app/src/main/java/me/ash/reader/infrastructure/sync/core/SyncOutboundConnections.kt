package me.ash.reader.infrastructure.sync.core

import java.net.URI
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.ash.reader.infrastructure.db.AndroidDatabase
import okhttp3.OkHttpClient

/** 同一 LAN 身份同时用于历史显示和签名挑战，云端没有预置设备身份。 */
internal fun SyncEndpointEntity.pairedDeviceId(): String? =
    if (transport.equals("LAN", true)) lanDeviceId(syncSpaceId, endpointId)?.takeIf { it.isNotBlank() } else null

/** suspend 版资源作用域：取消也完成关闭，关闭异常不能覆盖原始错误。 */
internal suspend fun <T> withSyncRelease(release: suspend () -> Unit, execute: suspend () -> T): T {
    var primary: Throwable? = null
    try {
        return execute()
    } catch (error: Throwable) {
        // 原异常退出作用域后继续抛出，关闭异常附在该异常上。
        primary = error
        throw error
    } finally {
        try {
            withContext(NonCancellable) { release() }
        } catch (close: Throwable) {
            // 成功路径关闭失败不能写入成功历史；已有异常时保留两者。
            reportReleaseFailure(primary, close)
        }
    }
}

/** 单独标识关闭故障，不能把 OkHttp 附带的其他线路错误误判为本机清理故障。 */
private fun reportReleaseFailure(primary: Throwable?, close: Throwable) {
    if (primary is CancellationException || primary is SyncRunBoundaryFailure) {
        primary.addSuppressed(close)
        return
    }
    if (primary != null) {
        primary.addSuppressed(SyncRunBoundaryFailure("SYNC_RELEASE", close))
        return
    }
    if (close is CancellationException || close !is Exception) throw close
    throw SyncRunBoundaryFailure("SYNC_RELEASE", close)
}

/** LAN 挑战、固定证书客户端和在线时间均属于一次连接，不复用其他设备的凭据。 */
class SyncLanPeerConnector @Inject constructor(
    private val database: AndroidDatabase,
    private val networkMonitor: LanNetworkMonitor,
) {
    /** 在同一个 IO 上下文取得并释放 TLS，避免切换调度器返回时取消导致资源失去所有者。 */
    internal suspend fun <T> connect(
        endpoint: SyncEndpointEntity,
        client: OkHttpClient,
        execute: suspend (OkHttpClient, SyncConfirmedIdentity) -> T,
    ): T = withContext(Dispatchers.IO) {
        val device = endpoint.pairedDeviceId() ?: error("LAN endpoint has no paired device identity")
        val trusted = database.syncTrustedDeviceDao()
        val peer = trusted.find(endpoint.syncSpaceId, device)
            ?: error("LAN endpoint has no durable trust record; pair this device again")
        check(peer.trustState == "TRUSTED") { "LAN peer trust is revoked; pair this device again before syncing" }
        // 挑战只接受与持久配对设备、公钥完全匹配的应答。
        val tls = SyncLanTlsTransport.connect(
            baseClient = networkMonitor.bindLanClient(client, URI(endpoint.baseUrl).host),
            secureBaseUrl = endpoint.baseUrl,
            expectedPublicKeySpkiBase64 = peer.staticPublicKey,
            expectedDeviceId = peer.deviceId,
        )
        withSyncRelease({ tls.close() }) {
            trusted.updateLastSeen(peer.syncSpaceId, peer.deviceId, System.currentTimeMillis())
            execute(tls.client, SyncConfirmedIdentity(peer.deviceId, peer.staticPublicKey))
        }
    }
}

/** 暂停和登记在同一短临界区交接；网络握手、协议请求和远程暂停都不持有此锁。 */
internal class SyncLanSessions(private val requested: () -> Boolean) {
    private val active = mutableSetOf<AndroidSyncHttpEndpointSession>()
    private var current = Ticket()

    /** 每次关停作废整代票据，避免关闭后马上重开让旧连接误入新轮次。 */
    fun pause(): List<AndroidSyncHttpEndpointSession> = synchronized(active) {
        current = Ticket()
        active.toList()
    }

    /** 轮次选取端点时保留当前代次；关闭期间不再接受 LAN 任务。 */
    fun ticket(): Ticket? = synchronized(active) { current.takeIf { requested() } }

    inner class Ticket internal constructor() {
        /** 排队和准备可能跨越关停，进入下一阶段前重新确认。 */
        fun checkCurrent() = synchronized(active) {
            check(this === current && requested()) { "LAN sync was stopped" }
        }

        /** TLS 返回后与暂停快照互斥：要么暂停能看到该会话，要么协议不会启动。 */
        fun register(session: AndroidSyncHttpEndpointSession) = synchronized(active) {
            checkCurrent()
            active.add(session)
        }

        /** 解除登记不能与暂停方遍历集合交错。 */
        fun remove(session: AndroidSyncHttpEndpointSession) = synchronized(active) { active.remove(session) }
    }
}

/** 建连和释放的唯一所有者；LAN 停止只通知尚未退出作用域的 LAN 会话。 */
@Singleton
class SyncOutboundConnections @Inject constructor(
    private val client: OkHttpClient,
    private val signingKeys: SyncDeviceSigningKeyStore,
    private val lan: SyncLanPeerConnector,
) {
    /** 云端禁用重定向，签名、代理凭据和业务载荷只能发往原地址。 */
    internal suspend fun <T> run(
        target: SyncOutboundTarget,
        deviceId: String,
        execute: suspend (SyncEndpointSession) -> T,
    ): T {
        val endpoint = target.endpoint
        val ticket = target.lan
        val open: suspend (OkHttpClient, SyncConfirmedIdentity?) -> T = { transport, peer ->
            val session = AndroidSyncHttpEndpointSession(
                client = transport,
                baseUrl = endpoint.baseUrl,
                syncSpaceId = endpoint.syncSpaceId,
                deviceId = deviceId,
                accessToken = endpoint.accessToken,
                signingKeys = signingKeys,
                authenticatedLanPeer = peer,
            )
            withSyncRelease({
                ticket?.remove(session)
                session.close()
            }) {
                ticket?.register(session)
                currentCoroutineContext().ensureActive()
                ticket?.checkCurrent()
                execute(session)
            }
        }
        if (endpoint.transport.equals("LAN", true)) {
            checkNotNull(ticket).checkCurrent()
            return lan.connect(endpoint, client, open)
        }
        return open(client.newBuilder().followRedirects(false).followSslRedirects(false).build(), null)
    }
}
