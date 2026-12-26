package me.ash.reader.infrastructure.sync.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.core.content.PermissionChecker
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import okhttp3.OkHttpClient

/**
 * 局域网网络诊断与环境状态。
 *
 * @property hasLocalNetworkPermission 是否具备局域网访问权限（Android 17+ ACCESS_LOCAL_NETWORK）
 * @property networkType 当前网络类型：WIFI, ETHERNET, CELLULAR, VPN, NONE
 * @property isWifiOrEthernet 当前是否连接了 Wi-Fi 或以太网
 * @property isVpnActive 是否激活了 VPN
 * @property isLocalNetworkAvailable 局域网传输是否可用
 * @property ipv4Addresses 本机活跃局域网 IPv4 地址列表
 * @property ipv6Addresses 本机活跃局域网 IPv6 地址列表
 * @property selectedInterface 选中的主网络接口名称
 * @property diagnosticMessage 诊断说明或告警
 */
data class LanNetworkDiagnostics(
    val hasLocalNetworkPermission: Boolean = true,
    val networkType: String = "NONE",
    val isWifiOrEthernet: Boolean = false,
    val isVpnActive: Boolean = false,
    val isLocalNetworkAvailable: Boolean = false,
    val ipv4Addresses: List<String> = emptyList(),
    val ipv6Addresses: List<String> = emptyList(),
    val selectedInterface: String? = null,
    val diagnosticMessage: String? = null,
    /** 首项为选中网络，Android 在相同接口和地址重新连接时仍会分配新句柄。 */
    val networkHandles: List<Long> = emptyList(),
) {
    /** 文案变化或系统枚举地址的顺序变化不应使监听器重启。 */
    internal val route: LanNetworkDiagnostics get() = copy(
        diagnosticMessage = null, ipv4Addresses = ipv4Addresses.sorted(), ipv6Addresses = ipv6Addresses.sorted(),
    )
}

/** 进程生命周期决定监听准入，系统网络回调只请求重采样，不能覆盖前后台状态。 */
@Singleton
class LanNetworkMonitor @Inject constructor(@ApplicationContext private val context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val refresh = Mutex()
    @Volatile private var registrationFailure: String? = null
    private val _diagnostics = MutableStateFlow(refreshDiagnostics())
    val diagnostics: StateFlow<LanNetworkDiagnostics> = _diagnostics.asStateFlow()
    private val _appForeground = MutableStateFlow(false)
    val appForeground: StateFlow<Boolean> = _appForeground.asStateFlow()

    private val processObserver = object : DefaultLifecycleObserver {
        private var entering: Job? = null

        /** 进程已经在前台时，增加观察者也会收到 onStart。 */
        override fun onStart(owner: LifecycleOwner) {
            entering = scope.launch(Dispatchers.Main.immediate) {
                updateDiagnostics()
                _appForeground.value = true
            }
        }

        /** 后台服务或可见的系统窗口不代表用户仍在使用同步页面。 */
        override fun onStop(owner: LifecycleOwner) {
            entering?.cancel()
            _appForeground.value = false
            changes.trySend(Unit)
        }
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { changes.trySend(Unit) }
        override fun onLost(network: Network) { changes.trySend(Unit) }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { changes.trySend(Unit) }
        override fun onLinkPropertiesChanged(network: Network, properties: android.net.LinkProperties) {
            changes.trySend(Unit)
        }
    }
    private var monitoring = false

    init {
        scope.launch { for (change in changes) updateDiagnostics() }
        scope.launch(Dispatchers.Main.immediate) {
            ProcessLifecycleOwner.get().lifecycle.addObserver(processObserver)
        }
        startMonitoring()
    }

    /** 权限检查与发现使用同一 AppOps 结果，旧 target 也可能被用户撤销。 */
    fun checkLocalNetworkPermission(): Boolean {
        if (Build.VERSION.SDK_INT < LOCAL_NETWORK_PERMISSION_API) return true
        return try {
            PermissionChecker.checkSelfPermission(context, LOCAL_NETWORK_PERMISSION) == PermissionChecker.PERMISSION_GRANTED
        } catch (failure: RuntimeException) {
            // 系统权限检查故障不能被当作已授权，保留异常用于定位。
            android.util.Log.e("OrigReadSync", "Local network permission check failed", failure)
            false
        }
    }

    /** 同时感知无互联网的 LAN 以及 VPN 启停，不能只监听默认互联网连接。 */
    @Synchronized
    fun startMonitoring() {
        val connectivity = manager ?: return
        if (monitoring) return
        val request = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        try {
            connectivity.registerNetworkCallback(request, callback)
            monitoring = true
            registrationFailure = null
        } catch (error: RuntimeException) {
            // 系统不接受监听请求时保留真实故障，不改用语义不同的默认网络监听。
            android.util.Log.e("OrigReadSync", "LAN network callback registration failed", error)
            registrationFailure = "LAN network callback registration failed: ${error.message ?: error.javaClass.simpleName}"
        }
        changes.trySend(Unit)
    }

    /** 成功注销后再清除登记状态，避免重复注册同一回调。 */
    @Synchronized
    fun stopMonitoring() {
        if (!monitoring) return
        checkNotNull(manager).unregisterNetworkCallback(callback)
        monitoring = false
    }

    /** 手动刷新和系统回调串行采样并发布，避免先发后至的诊断覆盖新网络。 */
    suspend fun updateDiagnostics(): LanNetworkDiagnostics = withContext(Dispatchers.IO) {
        refresh.withLock { refreshDiagnostics().also { _diagnostics.value = it } }
    }

    /** 同轮诊断只查询一次网络清单、能力及地址，系统查询异常保留真实原因。 */
    fun refreshDiagnostics(): LanNetworkDiagnostics = try {
        val snapshot = LanNetworks(manager).diagnostics(checkLocalNetworkPermission())
        val failure = registrationFailure
        if (failure == null) snapshot else snapshot.copy(
            diagnosticMessage = listOfNotNull(snapshot.diagnosticMessage, failure).joinToString("; "),
        )
    } catch (error: RuntimeException) {
        // 暂时无法读取网络时撤下失效地址，保留错误而非报告设备没有联网。
        android.util.Log.e("OrigReadSync", "LAN diagnostics failed", error)
        LanNetworkDiagnostics(diagnosticMessage = error.message ?: error.javaClass.simpleName)
    }

    fun currentLanNetwork(): Network? = LanNetworks(manager).primary

    fun currentLanNetworkForHost(host: String): Network? = LanNetworks(manager).networkFor(host)

    /** DNS 与 TCP 必须走同一网络；没有可绑定的 LAN 时保留原客户端的网络选择。 */
    fun bindLanClient(baseClient: OkHttpClient, remoteHost: String? = null): OkHttpClient {
        val networks = LanNetworks(manager)
        val network = remoteHost?.let(networks::networkFor) ?: networks.primary ?: return baseClient
        return baseClient.newBuilder()
            .socketFactory(network.socketFactory)
            .dns { hostname -> network.getAllByName(hostname).toList() }
            .build()
    }

    private companion object {
        /** Android 引入局域网运行时权限的 API 版本。 */
        const val LOCAL_NETWORK_PERMISSION_API = 37
        /** 旧编译 SDK 未定义该权限常量。 */
        const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
    }
}
