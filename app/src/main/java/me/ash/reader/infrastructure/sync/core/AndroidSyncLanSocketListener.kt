package me.ash.reader.infrastructure.sync.core

import android.util.Log
import java.io.IOException
import java.net.BindException
import java.net.ServerSocket
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 端口、TLS 身份和工作线程池同生共灭。业务请求只使用其建立时所属的监听实例。 */
@Singleton
class AndroidSyncLanSocketListener @Inject constructor(
    private val database: AndroidDatabase,
    private val signingKeys: SyncDeviceSigningKeyStore,
    private val requests: SyncLanRequests,
) {
    private val writer = SyncLanResponseWriter(signingKeys)
    @Volatile private var running: Running? = null
    internal var tlsServerIdentityProvider: ((String) -> AndroidSyncLanServerIdentity)? = null

    val boundPort: Int get() = running?.bootstrap?.localPort ?: 0
    val tlsPort: Int get() = running?.secure?.localPort ?: 0

    /** 先恢复已绑定空间和证书，任何一步失败都不会发布半开的监听器。 */
    @Synchronized
    fun start(port: Int = 0): Int {
        running?.let { return it.bootstrap.localPort }
        val device = runBlocking {
            val id = checkNotNull(database.syncRuntimeDao().findDeviceIdentity()?.deviceId) { "Sync Device Identity is not initialized" }
            warmUpTrustedPeers()
            id
        }
        val identity = tlsServerIdentityProvider?.invoke(device) ?: signingKeys.lanTlsServerIdentity(device)
        val server = LanServer(device, identity)
        val (bootstrap, secure) = bindPortPair(port, identity.sslContext)
        val pool = SyncLanConnectionPool { socket, tls -> handle(LanConnection(server, socket, tls)) }
        val instance = Running(bootstrap, secure, pool)
        try {
            pool.listen(bootstrap, tls = false)
            pool.listen(secure, tls = true)
            running = instance
            return bootstrap.localPort
        } catch (error: Throwable) {
            // 初始化中止时同时关闭两个端口与工作池，清理错误不得掩盖启动原因。
            instance.use { throw error }
        }
    }

    /** 仅在配对事务成功后登记；撤销、换钥在后续请求中按持久记录核对。 */
    fun registerPeer(syncSpaceId: String, deviceId: String, key: SyncPeerKey) =
        requests.register(syncSpaceId, deviceId, key)

    /** 重启后恢复已绑定空间的设备，不能以空缓存代替读取失败。 */
    suspend fun warmUpTrustedPeers() {
        for (device in database.syncTrustedDeviceDao().listTrustedForSyncBindings()) {
            registerPeer(device.syncSpaceId, device.deviceId, SyncPeerKey(device.staticPublicKey, "ACTIVE", device.authEpoch))
        }
    }

    /** 生命周期由 LAN 运行时串行管理；等待旧请求退出时不占用监听器的登记锁。 */
    fun stop() {
        val previous = synchronized(this) {
            val current = running ?: return
            running = null
            current
        }
        previous.close()
    }

    /** 线程池持有并最终关闭 socket，响应失败不能在同一流上重写另一份状态行。 */
    private fun handle(connection: LanConnection) {
        val socket = connection.socket
        try {
            socket.soTimeout = SOCKET_TIMEOUT_MS
            if (connection.tls) (socket as SSLSocket).startHandshake()
            requests.process(connection) { writer.send(connection, it) }
        } catch (cancelled: CancellationException) {
            // 独立连接在此结束，不能把取消传播到 Android 线程未捕获异常处理器。
            Log.i("SyncLan", "LAN 请求已取消", cancelled)
        } catch (failure: IOException) {
            // 停机关闭连接是预期终止；对端断线或 TLS 失败须保留可定位的原因。
            if (!socket.isClosed) Log.w("SyncLan", "LAN 连接中断", failure)
        } catch (failure: Exception) {
            // 证书与签名故障仅中断本次连接，绝不重写已发送的响应或降级到未签名输出。
            Log.e("SyncLan", "LAN 请求未能完成", failure)
        }
    }

    /** 只有自动选择端口且相邻端口被占用时才另选一对；错误配置与 TLS 故障不重试。 */
    private fun bindPortPair(port: Int, context: SSLContext): Pair<ServerSocket, SSLServerSocket> {
        require(port in 0 until MAX_PORT) { "LAN bootstrap port must be between 0 and 65534" }
        val attempts = if (port == 0) AUTO_PORT_CHOICES else 1
        repeat(attempts) { index ->
            val bootstrap = ServerSocket(port, LISTEN_BACKLOG)
            try {
                if (bootstrap.localPort == MAX_PORT) throw BindException("No adjacent TLS port")
                return bootstrap to secureSocket(context, bootstrap.localPort + 1)
            } catch (failure: BindException) {
                // 端口是系统分配且相邻端口被占用时，释放本次端口再选择下一对。
                if (index + 1 == attempts) bootstrap.use { throw failure }
                bootstrap.close()
            } catch (failure: Throwable) {
                // 非占用错误必须带原始原因退出。
                bootstrap.use { throw failure }
            }
        }
        error("No LAN port pair selected")
    }

    /** 保持原有协议集合和应用层设备签名认证，不要求自建证书。 */
    private fun secureSocket(context: SSLContext, port: Int): SSLServerSocket {
        val socket = context.serverSocketFactory.createServerSocket(port, LISTEN_BACKLOG) as SSLServerSocket
        try {
            socket.useClientMode = false
            socket.needClientAuth = false
            val versions = socket.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
            require("TLSv1.2" in versions) { "TLS 1.2 is unavailable from the Android TLS provider" }
            socket.enabledProtocols = versions.toTypedArray()
            return socket
        } catch (failure: Throwable) {
            // TLS 初始化未完成时，端口尚未转移给监听实例。
            socket.use { throw failure }
        }
    }

    private class Running(
        val bootstrap: ServerSocket,
        val secure: SSLServerSocket,
        val pool: SyncLanConnectionPool,
    ) : AutoCloseable {
        /** 无论哪个端口关闭失败都释放线程池，保留首个异常和其余关闭错误。 */
        override fun close() {
            pool.use { secure.use { bootstrap.close() } }
        }
    }

    private companion object {
        /** 保留现有连接空闲超时，不改变同步业务任务的生命周期。 */
        const val SOCKET_TIMEOUT_MS = 15_000
        /** 最高 TCP 端口只能用作相邻的 TLS 端口。 */
        const val MAX_PORT = 65_535
        /** 既有自动端口选择预算；手动指定端口只尝试一次。 */
        const val AUTO_PORT_CHOICES = 32
        /** 每个监听端口的内核连接等待队列。 */
        const val LISTEN_BACKLOG = 32
    }
}
