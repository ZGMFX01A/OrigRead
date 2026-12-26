package me.ash.reader.infrastructure.sync.core

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.ext.SdkExtensions
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/** 与桌面端约定的 DNS-SD 服务类型。 */
internal const val ORIGREAD_NSD_TYPE = "_origread-sync._tcp"
/** 手动扫描与重连沿用相同的默认发现窗口。 */
internal const val DEFAULT_DISCOVERY_MS = 2_000L
/** TCP 端口广播和解析共用的有效范围。 */
internal val LAN_PORT_RANGE = 1..65_535

data class AndroidSyncDiscoveredPeer(
    val endpointId: String,
    val deviceId: String,
    val displayName: String,
    val host: String,
    val port: Int,
    val tls: Boolean,
    val syncSpaceIds: List<String>,
    val fingerprint: String?,
)

data class AndroidSyncDiscoveryResult(
    val peers: List<AndroidSyncDiscoveredPeer>,
    val diagnosticCode: String? = null,
    val diagnosticMessage: String? = null,
)

/** 一次发现对应一个监听和一个串行解析循环，计时、解析均归调用协程所有。 */
@Singleton
class AndroidNsdDiscoveryProvider @Inject constructor(
    @ApplicationContext context: Context,
    private val network: LanNetworkMonitor,
) {
    private val manager = context.getSystemService(NsdManager::class.java)
    private val resolver by lazy { NsdServiceResolver(checkNotNull(manager), canStopResolution()) }

    /** 服务解析停止接口由 T 扩展提供，旧设备仍要等系统回调。 */
    private fun canStopResolution(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= STOP_RESOLUTION_EXTENSION

    /** 权限拒绝、服务缺失和平台调用故障各自保留原诊断，取消继续向上传播。 */
    suspend fun discover(timeoutMs: Long = DEFAULT_DISCOVERY_MS): AndroidSyncDiscoveryResult {
        if (!network.checkLocalNetworkPermission()) return permissionDenied(null)
        val nsd = manager ?: return AndroidSyncDiscoveryResult(
            emptyList(), "PEER_UNREACHABLE", "NsdManager is not available on this device",
        )
        val scan = NsdScan()
        return try {
            nsd.discoverServices(ORIGREAD_NSD_TYPE, NsdManager.PROTOCOL_DNS_SD, scan)
            withSyncRelease({ scan.stop(nsd) }) {
                scan.collect(resolver, timeoutMs.coerceIn(DISCOVERY_WINDOW_MS))
            }
        } catch (error: SecurityException) {
            // 权限可能在检查后被撤回，保留系统拒绝原因。
            permissionDenied(error.message)
        } catch (error: Exception) {
            // 仅把系统故障转为扫描诊断，保留已解析的候选。
            if (error is CancellationException) throw error
            scan.result("PEER_UNREACHABLE", error.message ?: error.javaClass.simpleName)
        }
    }

    private fun permissionDenied(message: String?) = AndroidSyncDiscoveryResult(
        emptyList(), "PERMISSION_DENIED", message ?: "Local network permission (ACCESS_LOCAL_NETWORK) is denied",
    )

    private companion object {
        /** Android NSD 开始支持停止单次解析的扩展版本。 */
        const val STOP_RESOLUTION_EXTENSION = 7
        /** 保留现有可配置扫描窗口，不给调用者叠加额外等待。 */
        val DISCOVERY_WINDOW_MS = 300L..10_000L
    }
}

/** 监听器只拥有本轮事件和候选，结束后没有悬挂的 Handler 定时任务或独立线程。 */
internal class NsdScan : NsdManager.DiscoveryListener {
    private val queue = Channel<NsdServiceInfo>(Channel.UNLIMITED)
    private val services = NsdCandidates()
    @Volatile private var startFailure: Int? = null
    private var resolutionError: String? = null

    /** 同一时刻只解析一个服务，丢失或被替换的服务不能被迟到回调复活。 */
    suspend fun collect(resolver: NsdServiceResolver, timeoutMs: Long): AndroidSyncDiscoveryResult {
        withTimeoutOrNull(timeoutMs) {
            for (service in queue) {
                if (!services.present(service)) continue
                val result = resolver.resolve(service)
                if (result.info != null) services.resolved(service, result.info)
                else resolutionError = result.error
                if (result.blocked) break
            }
        }
        startFailure?.let { return failedToStart(it) }
        resolutionError?.let { return result("RESOLUTION_FAILED", it) }
        val peers = services.peers()
        return if (peers.isEmpty()) {
            AndroidSyncDiscoveryResult(peers, "DISCOVERY_EMPTY", "No OrigRead Sync peer was found on the local network")
        } else AndroidSyncDiscoveryResult(peers)
    }

    /** 先封闭本地队列，失败启动的监听已由系统移除，不能再次停止。 */
    fun stop(manager: NsdManager) {
        queue.cancel()
        if (startFailure == null) manager.stopServiceDiscovery(this)
    }

    fun result(code: String, message: String) = AndroidSyncDiscoveryResult(services.peers(), code, message)

    /** 诊断保留 Android 原错误码，内部错误不得误报为权限拒绝。 */
    private fun failedToStart(errorCode: Int): AndroidSyncDiscoveryResult {
        val code = when (errorCode) {
            NsdManager.FAILURE_INTERNAL_ERROR -> "INTERNAL_ERROR"
            NsdManager.FAILURE_ALREADY_ACTIVE -> "ALREADY_ACTIVE"
            NsdManager.FAILURE_MAX_LIMIT -> "MAX_LIMIT_REACHED"
            else -> "DISCOVERY_FAILED"
        }
        return result(code, "Android NSD discovery failed to start: code $errorCode ($code)")
    }

    override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
        startFailure = errorCode
        queue.close()
    }

    override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
        Log.e("OrigReadSync", "NSD stop discovery failed: $errorCode")
    }

    override fun onDiscoveryStarted(serviceType: String) = Unit
    override fun onDiscoveryStopped(serviceType: String) = Unit

    /** 先登记服务，再交给串行解析循环，以便对端离开时立即作废其在途结果。 */
    override fun onServiceFound(info: NsdServiceInfo) {
        if (!info.serviceType.orEmpty().contains(ORIGREAD_NSD_TYPE, ignoreCase = true)) return
        services.found(info)
        queue.trySend(info)
    }

    override fun onServiceLost(info: NsdServiceInfo) = services.lost(info)
}
