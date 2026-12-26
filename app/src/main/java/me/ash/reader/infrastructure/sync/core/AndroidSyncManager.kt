package me.ash.reader.infrastructure.sync.core

import android.content.Context
import androidx.room.withTransaction
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.domain.service.AccountService
import me.ash.reader.infrastructure.db.AndroidDatabase
import okhttp3.OkHttpClient

/**
 * 同步所处的细化生命周期/业务阶段。
 */
enum class SyncStatusPhase {
    IDLE,
    DISCOVERING,
    PAIRING,
    WAITING_CONFIRMATION,
    AUTHORIZING,
    CONNECTING,
    NEGOTIATING,
    SYNCING_OPERATIONS,
    SYNCING_SNAPSHOT,
    SYNCING_BLOBS,
    APPLYING,
    COMPLETED,
    /** 正常完成有限批次，后续轮次继续处理积压。 */
    MORE_WORK,
    /** 业务交换完成，等待 OWNER 提供稳定授权历史以允许维护压缩。 */
    AUTH_STABILITY_PENDING,
    FAILED,
}

/**
 * 同步管理器整体状态数据载体。
 *
 * @property isLanEnabled 局域网同步与广播是否处于激活状态
 * @property lanPort 本地局域网监听端口（激活时非空）
 * @property isDiscovering 当前是否正在执行局域网设备扫描
 * @property discoveredPeers 局域网内扫描到的对等端列表
 * @property isSyncing 当前是否正在进行反熵同步
 * @property lastSyncSummary 最近一次同步运行摘要结果
 * @property lastError 最近一次运行异常错误描述
 * @property deviceId 本机设备身份 ID
 * @property syncSpaceId 本机当前绑定的同步空间 ID
 * @property phase 当前所处的细化同步阶段
 * @property networkDiagnostics 当前局域网诊断信息
 * @property trustedDevices 当前同步空间下已受信任的设备列表
 * @property activePairingSession 当前正在进行的配对会话（若有）
 */
data class SyncManagerState(
    val localAccountId: Int? = null,
    val isLanRequested: Boolean = false,
    val isLanEnabled: Boolean = false,
    val lanPort: Int? = null,
    val isDiscovering: Boolean = false,
    val discoveredPeers: List<AndroidSyncDiscoveredPeer> = emptyList(),
    val isSyncing: Boolean = false,
    val lastSyncSummary: AndroidSyncRunSummary? = null,
    val lastError: String? = null,
    val deviceId: String? = null,
    val syncSpaceId: String? = null,
    val syncSpaceLifecycleState: String? = null,
    val phase: SyncStatusPhase = SyncStatusPhase.IDLE,
    val networkDiagnostics: LanNetworkDiagnostics? = null,
    val trustedDevices: List<SyncTrustedDeviceEntity> = emptyList(),
    val activePairingSession: ActivePairingSession? = null,
)

/** 设置操作固定使用发起时的本机账户与绑定空间。 */
internal data class AndroidSyncSettingsScope(val localAccountId: Int?, val syncSpaceId: String?)

/**
 * Android 多端同步生命周期与前台操作管理器。
 *
 * 遵循 R11-R13 规范：
 * 1. 统一管理局域网 HTTP Socket 监听与 mDNS/NSD 服务广播的启停生命周期；
 * 2. 调度局域网对等端发现、手动 IP 连接与诊断监控；
 * 3. 驱动 Authenticated Interactive Pairing、Durable Trust 持久化与单 OWNER 授权闭环；
 * 4. 作为用户操作入口（如设置中心手动立即同步、扫描配对）的核心调度者。
 */
@Singleton
class AndroidSyncManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: AndroidDatabase,
    private val lanListener: AndroidSyncLanSocketListener,
    private val registry: AndroidSyncEndpointRegistry,
    private val keyStore: SyncDeviceSigningKeyStore,
    // 构造期间的身份加载协程必须先拥有账户依赖，字段注入会与协程启动竞争。
    private val accountService: AccountService,
    val networkMonitor: LanNetworkMonitor? = null,
    private val pairingCoordinator: AndroidSyncPairingCoordinator? = null,
    private val authLedgerService: AndroidSyncAuthLedgerService? = null,
    private val httpClient: OkHttpClient? = null,
) {
    @Inject lateinit var manualPairingProbe: SyncManualPairingProbe
    @Inject lateinit var genesisSnapshotService: SyncGenesisSnapshotService

    constructor(
        context: Context,
        database: AndroidDatabase,
        lanListener: AndroidSyncLanSocketListener,
        registry: AndroidSyncEndpointRegistry,
        keyStore: SyncDeviceSigningKeyStore,
        accountService: AccountService,
    ) : this(context, database, lanListener, registry, keyStore, accountService, null, null, null, null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal var advertisementProvider: AndroidNsdAdvertisementProvider? = null

    /**
     * 主动刷新局域网诊断与网络权限探测状态 (B01, U01.1)
     */
    suspend fun refreshNetworkDiagnostics() {
        networkMonitor?.updateDiagnostics()
    }
    internal var discoveryProvider: AndroidNsdDiscoveryProvider? = null

    private fun getAdvertisement(): AndroidNsdAdvertisementProvider {
        return advertisementProvider ?: AndroidNsdAdvertisementProvider(context).also { advertisementProvider = it }
    }

    private fun getDiscovery(): AndroidNsdDiscoveryProvider {
        return discoveryProvider ?: AndroidNsdDiscoveryProvider(context).also { discoveryProvider = it }
    }

    private val lanPreferences = SyncLanPreference(context)
    private val initialLanRequested = lanPreferences.requested

    private val _syncState = MutableStateFlow(
        SyncManagerState(isLanRequested = initialLanRequested),
    )
    val syncState: StateFlow<SyncManagerState> = _syncState.asStateFlow()

    // 只串行更新手动请求计数和界面状态，网络执行权由各端点独立管理。
    private val manualStateLock = Any()
    private var manualRequests = 0
    private val lanRequested = AtomicBoolean(initialLanRequested)
    // 用户意图按调用顺序排队到清理完成；网络变化只取生命周期锁，不等待远端暂停。
    private val lanIntentMutex = Mutex()
    private val lanLifecycleMutex = Mutex()
    private var lastLanNetworkSignature: String? = null
    private var reconnectJob: Job? = null

    init {
        scope.launch {
            loadDeviceIdentity()
            refreshTrustedDevices()
        }

        if (pairingCoordinator == null) {
            scope.launch {
                accountService.currentAccountIdFlow.distinctUntilChanged().collect { accountId ->
                    if (accountId != null) {
                        loadDeviceIdentity()
                        refreshTrustedDevices()
                    }
                }
            }
        }

        // 监听网络环境变化
        networkMonitor?.let { monitor ->
            scope.launch {
                combine(monitor.diagnostics, monitor.appForeground) { diag, foreground -> diag to foreground }
                    .collect { (diag, foreground) ->
                    _syncState.update { current ->
                        val peers = if (diag.isLocalNetworkAvailable) current.discoveredPeers else emptyList()
                        current.copy(
                            networkDiagnostics = diag,
                            discoveredPeers = peers,
                            lastError = if (!diag.isLocalNetworkAvailable && diag.diagnosticMessage != null) {
                                diag.diagnosticMessage
                            } else current.lastError,
                        )
                    }
                    reconcileLanRuntime(diag, foreground)
                }
            }
        }

        // 监听配对会话流
        pairingCoordinator?.let { coordinator ->
            scope.launch {
                // 账户变化也会重选会话；旧账户迟到的确认不能覆盖当前账户页面。
                combine(accountService.currentAccountIdFlow, coordinator.activeSessionsFlow) { accountId, sessions ->
                    accountId to sessions
                }.collect { (accountId, sessions) ->
                    if (accountId != null) {
                        loadDeviceIdentity()
                        publishPairingSessions(accountId, sessions)
                        refreshTrustedDevices()
                    }
                }
            }
        }
    }

    /** 仅发布当前账户的配对状态，并在状态写入时复核账户未切换。 */
    private fun publishPairingSessions(accountId: Int, sessions: List<ActivePairingSession>) {
        _syncState.update { current ->
            if (current.localAccountId != accountId || accountService.getCurrentAccountId() != accountId) current
            else current.withPairingSessions(sessions.filter { it.localAccountId == accountId })
        }
    }

    /**
     * 刷新本机设备与空间绑定信息。
     */
    suspend fun loadDeviceIdentity() {
        val device = database.syncRuntimeDao().findDeviceIdentity()
        // 首次安装后的 STAGING 仍是当前账户的真实绑定，必须展示以便继续 tail 恢复。
        val accountId = accountService.getCurrentAccountId()
        val binding = database.syncRuntimeDao().findBinding(accountId)
        _syncState.update {
            // 查询期间可能已切换账户，迟到结果不能回退当前空间。
            if (accountService.getCurrentAccountId() != accountId) return@update it
            it.copy(
                localAccountId = accountId,
                deviceId = device?.deviceId,
                syncSpaceId = binding?.syncSpaceId,
                syncSpaceLifecycleState = binding?.lifecycleState,
                trustedDevices = if (it.localAccountId == accountId && it.syncSpaceId == binding?.syncSpaceId) it.trustedDevices else emptyList(),
                activePairingSession = if (it.localAccountId == accountId && it.syncSpaceId == binding?.syncSpaceId) it.activePairingSession else null,
                lastError = if (it.localAccountId == accountId && it.syncSpaceId == binding?.syncSpaceId) it.lastError else null,
            )
        }
    }

    /**
     * Explicitly activates Sync for the current Local Account through the full Genesis cutover.
     * This mirrors Desktop activateGenesis() and deliberately stays separate from LAN/pairing.
     */
    suspend fun activateGenesis(): SyncGenesisCutoverResult = withContext(Dispatchers.IO) {
        _syncState.update { it.copy(phase = SyncStatusPhase.SYNCING_SNAPSHOT, lastError = null) }
        try {
            val accountId = accountService.getCurrentAccountId()
            val account = requireNotNull(database.accountDao().queryById(accountId)) {
                "Current account does not exist"
            }
            require(account.type.id == AccountType.Local.id) {
                "Multi-device Sync can only be activated for a Local Account"
            }
            val result = genesisSnapshotService.runPaged(SyncGenesisSnapshotService.PagedRunOptions(localAccountId = accountId))
            loadDeviceIdentity()
            refreshTrustedDevices()
            _syncState.update { it.copy(phase = SyncStatusPhase.COMPLETED, lastError = null) }
            result
        } catch (failure: Throwable) {
            // 初始化失败保留完整堆栈；UI 的短错误信息不足以定位数据库/密钥/固定视图阶段。
            android.util.Log.e("OrigReadSync", "Genesis activation failed", failure)
            _syncState.update {
                it.copy(
                    phase = SyncStatusPhase.FAILED,
                    lastError = failure.message ?: failure.javaClass.simpleName,
                )
            }
            throw failure
        }
    }

    /**
     * 刷新已受信任设备列表。
     */
    suspend fun refreshTrustedDevices(): List<SyncTrustedDeviceEntity> {
        val before = _syncState.value
        val spaceId = before.syncSpaceId
        val list = if (spaceId == null) emptyList() else database.syncTrustedDeviceDao().listBySpace(spaceId)
        _syncState.update {
            if (it.localAccountId == before.localAccountId && it.syncSpaceId == spaceId) it.copy(trustedDevices = list) else it
        }
        return list
    }

    /**
     * 切换局域网同步监听与广播状态。
     *
     * @param enabled true 开启监听与广播；false 停止并释放资源
     */
    fun setLanSyncEnabled(enabled: Boolean): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        // 返回 Job 前先取得或排队等待公平锁，不能让 IO 调度顺序反转连续点击。
        lanIntentMutex.withLock {
            // 只在调用线程登记顺序，持久化、网络和停机工作交回管理器的 IO 调度器。
            yield()
            applyLanIntent(enabled)
        }
    }

    /** 在释放本次开关的执行权之前发布失败，不让旧错误覆盖下一次开关结果。 */
    private suspend fun applyLanIntent(enabled: Boolean) {
        try {
            changeLanPreference(enabled)
        } catch (t: Exception) {
            // 用户取消切换时保留取消语义，普通启停错误显示给前台。
            if (t is CancellationException) throw t
            _syncState.update { it.copy(lastError = t.message ?: "Failed to toggle LAN") }
        }
    }

    /** 持久开关表达用户意图；前后台和网络变化只影响监听器本次运行。 */
    private suspend fun changeLanPreference(enabled: Boolean) {
        lanPreferences.requested = enabled
        lanRequested.set(enabled)
        _syncState.update { it.copy(isLanRequested = enabled) }
        if (!enabled) {
            // 远端暂停允许取消；已持久关闭后，必须取得生命周期锁并完成本地停机。
            withSyncRelease({ lanLifecycleMutex.withLock { finishLanShutdown(null) } }) {
                pairingCoordinator?.stop()
                registry.pauseLanSnapshots()
            }
            return
        }
        if (networkMonitor == null) {
            lanLifecycleMutex.withLock { startLanRuntime(null) }
        } else {
            val diag = networkMonitor.updateDiagnostics()
            reconcileLanRuntime(diag, networkMonitor.appForeground.value)
        }
    }

    private suspend fun reconcileLanRuntime(diag: LanNetworkDiagnostics, appForeground: Boolean) {
        lanLifecycleMutex.withLock {
            val requested = lanRequested.get()
            val networkSignature =
                listOf(
                    diag.networkType,
                    diag.selectedInterface.orEmpty(),
                    diag.ipv4Addresses.sorted().joinToString(","),
                    diag.ipv6Addresses.sorted().joinToString(","),
                    diag.isVpnActive.toString(),
                ).joinToString("|")
            val runtimeAllowed = requested && appForeground && diag.isLocalNetworkAvailable
            if (!runtimeAllowed) {
                if (_syncState.value.isLanEnabled) {
                    stopLanRuntime(
                        when {
                            !requested -> null
                            !appForeground -> "LAN listener paused while OrigRead is in the background"
                            else -> diag.diagnosticMessage ?: "LAN listener paused because local network is unavailable"
                        },
                    )
                }
                lastLanNetworkSignature = networkSignature
                return
            }

            val networkChanged =
                _syncState.value.isLanEnabled &&
                    lastLanNetworkSignature != null &&
                    lastLanNetworkSignature != networkSignature
            if (networkChanged) {
                stopLanRuntime(null)
            }
            if (!_syncState.value.isLanEnabled) {
                startLanRuntime(networkSignature)
            } else {
                lastLanNetworkSignature = networkSignature
            }
        }
    }

    private suspend fun startLanRuntime(networkSignature: String?) {
        loadDeviceIdentity()
        val deviceId = requireNotNull(_syncState.value.deviceId) {
            "Sync Device Identity is not initialized"
        }
        val port = lanListener.start(0)
        if (lanRequested.get()) pairingCoordinator?.opened(lanListener.tlsPort)
        val registered =
            runCatching {
                getAdvertisement().register(
                    port = port,
                    deviceId = deviceId,
                    displayName = "OrigRead Android",
                    syncSpaceIds = emptyList(),
                    tls = true,
                    fingerprint = null,
                )
            }.getOrDefault(false)
        lastLanNetworkSignature = networkSignature
        _syncState.update {
            it.copy(
                isLanRequested = lanRequested.get(),
                isLanEnabled = true,
                lanPort = port,
                lastError = if (registered) null else "NSD advertisement registration failed",
            )
        }
        startLanReconnect()
    }

    /** 回前台/换网后先重查已信任设备地址，再同步；离线或停止 listener 时取消整个轮次。 */
    private suspend fun startLanReconnect() {
        reconnectJob?.cancelAndJoin()
        reconnectJob = scope.launch { pollLan() }
    }

    /** 自动重连独占退避状态；停止或换网后新轮次重新计算间隔。 */
    private suspend fun pollLan() {
        var retryMs = RECONNECT_INITIAL_MS
        while (currentCoroutineContext().isActive && _syncState.value.isLanEnabled) {
            val nextDelay = try {
                val interval = reconnectLanOnce()
                retryMs = RECONNECT_INITIAL_MS
                interval
            } catch (cancelled: CancellationException) {
                // 停止或换网取消不进入失败退避，等待所有者完成清理再重新发现。
                throw cancelled
            } catch (failure: Exception) {
                // 重连失败明确显示在诊断状态，使用原退避策略避免离线设备造成发现风暴。
                _syncState.update { it.copy(lastError = failure.message) }
                val delayMs = retryMs
                retryMs = minOf(RECONNECT_MAX_MS, retryMs * RECONNECT_FACTOR)
                delayMs
            }
            delay(nextDelay)
        }
    }

    /** 只有已信任设备才触发自动发现；积压和空闲沿用不同的轮询间隔。 */
    private suspend fun reconnectLanOnce(): Long {
        refreshTrustedDevices()
        if (_syncState.value.trustedDevices.none { it.trustState == "TRUSTED" }) return RECONNECT_INTERVAL_MS
        discoverLanPeers()
        val summary = registry.syncLan()
        check(summary.completed) { "LAN automatic sync failed: ${summary.failedEndpointIds}" }
        return if (summary.moreWork) RECONNECT_INITIAL_MS else RECONNECT_INTERVAL_MS
    }

    /** 等旧轮次完全退出后再释放监听和广播，避免换网后两轮并存。 */
    private suspend fun stopLanRuntime(reason: String?) {
        withSyncRelease({ finishLanShutdown(reason) }) { pairingCoordinator?.stop() }
    }

    /** 等待配对锁、轮询或重连期间被取消，也必须注销广播并关闭监听器。 */
    private suspend fun finishLanShutdown(reason: String?) {
        withSyncRelease({
            withSyncRelease({ stopLanListener(reason) }) { advertisementProvider?.unregister() }
        }) {
            reconnectJob?.cancelAndJoin()
            reconnectJob = null
        }
    }

    /** 停机时清除旧端口和发现结果，停止失败由上层报告。 */
    private fun stopLanListener(reason: String?) {
        try {
            lanListener.stop()
        } finally {
            _syncState.update {
                it.copy(
                    isLanRequested = lanRequested.get(),
                    isLanEnabled = false,
                    lanPort = null,
                    discoveredPeers = emptyList(),
                    lastError = reason ?: it.lastError,
                )
            }
        }
    }

    private companion object {
        // 自动发现与反熵间隔、失败退避范围，限制离线重试对局域网的负担。
        const val RECONNECT_FACTOR = 2
        const val RECONNECT_INITIAL_MS = 5_000L
        const val RECONNECT_MAX_MS = 60_000L
        const val RECONNECT_INTERVAL_MS = 30_000L
    }

    /**
     * 执行局域网设备扫描。
     *
     * @param timeoutMs 发现超时时间（毫秒）
     * @return 发现的对等设备列表
     */
    suspend fun discoverLanPeers(timeoutMs: Long = 2_000L): List<AndroidSyncDiscoveredPeer> {
        _syncState.update { it.copy(isDiscovering = true, phase = SyncStatusPhase.DISCOVERING) }
        val discovered = try {
            getDiscovery().discover(timeoutMs)
        } catch (cancelled: CancellationException) {
            // 页面或服务已停止，保留取消信号。
            throw cancelled
        } catch (error: Exception) {
            // 手动发现显示诊断；生命周期取消必须传播，不能进入旧轮次的后续同步。
            AndroidSyncDiscoveryResult(peers = emptyList(), diagnosticMessage = error.message)
        } finally {
            _syncState.update {
                it.copy(
                    isDiscovering = false,
                    phase = if (it.phase == SyncStatusPhase.DISCOVERING) SyncStatusPhase.IDLE else it.phase
                )
            }
        }

        // 临时发现标识只排除本机广播，对端授权仍由后续签名挑战与 AUTH 决定。
        val result = discovered.copy(peers = discovered.peers.filterNot {
            it.deviceId == advertisementProvider?.discoveryId
        })
        _syncState.update {
            it.copy(
                discoveredPeers = result.peers,
                lastError = result.diagnosticMessage,
            )
        }

        val probeErrors = probeDiscoveredPeers(result.peers)
        if (probeErrors.isNotEmpty()) {
            _syncState.update { current -> current.copy(lastError = (listOfNotNull(result.diagnosticMessage) + probeErrors).joinToString("; ")) }
        }

        return result.peers
    }

    /** 逐个验证广播候选；单台设备离线不掩盖错误，也不阻止其他设备更新。 */
    private suspend fun probeDiscoveredPeers(peers: List<AndroidSyncDiscoveredPeer>): List<String> =
        withContext(Dispatchers.IO) {
            val errors = mutableListOf<String>()
            val trusted = _syncState.value.trustedDevices
            for (peer in peers) {
                currentCoroutineContext().ensureActive()
                try {
                    probeDiscoveredPeer(peer, trusted)
                } catch (failure: Exception) {
                    // 生命周期取消必须向上传播；其余对端故障逐台显示地址和原因。
                    if (failure is CancellationException) throw failure
                    errors += "${peer.host}:${peer.port}: ${failure.message ?: failure.javaClass.simpleName}"
                }
            }
            errors
        }

    /** 匿名广播只提供地址；签名挑战、固定 TLS 和现有设备身份必须同时成立。 */
    private suspend fun probeDiscoveredPeer(peer: AndroidSyncDiscoveredPeer, trusted: List<SyncTrustedDeviceEntity>) {
        val client = checkNotNull(networkMonitor).bindLanClient(checkNotNull(httpClient), peer.host)
        val url = SyncPairing.formatLanTlsUrl(peer.host, peer.port)
        SyncLanTlsTransport.connect(client, url).use { tls ->
            val known = trusted.firstOrNull { it.deviceId == tls.identity.deviceId }
            if (known != null) {
                check(known.trustState == "TRUSTED") { "LAN peer trust has been revoked" }
                check(known.staticPublicKey == tls.identity.publicKeySpkiBase64) {
                    "LAN peer identity key changed; re-pair this device before syncing"
                }
            }
            requireLanHealth(tls)
            if (known != null) updateDiscoveredEndpoint(known, url)
        }
    }

    /** 发现只更新仍受信任的本空间端点，并保留用户设置的禁用状态。 */
    private suspend fun updateDiscoveredEndpoint(device: SyncTrustedDeviceEntity, url: String) {
        database.withTransaction {
            val key = SyncLanEndpointKey(device.syncSpaceId, device.deviceId)
            val trusted = database.syncTrustedDeviceDao().find(device.syncSpaceId, device.deviceId)
            check(trusted?.trustState == "TRUSTED" && trusted.staticPublicKey == device.staticPublicKey) {
                "LAN peer authorization changed during discovery"
            }
            val existing = registry.list().firstOrNull { key.matches(it) }
            if (existing?.baseUrl != url) {
                registry.save(AndroidSyncEndpointConfig(
                    endpointId = existing?.endpointId ?: key.legacy, syncSpaceId = device.syncSpaceId,
                    baseUrl = url, transport = "LAN", enabled = existing?.enabled ?: true,
                ))
            }
            database.syncTrustedDeviceDao().updateLastSeen(device.syncSpaceId, device.deviceId, System.currentTimeMillis())
        }
    }

    /** 归属检查失败也要发布当前账户能看到的诊断，不能误作探测成功。 */
    private suspend fun beginManualPairing(coordinator: AndroidSyncPairingCoordinator, account: Int): PairingIntent {
        val selection = accountService.committedSelection.value
        return try {
            coordinator.begin(account)
        } catch (error: Exception) {
            // LAN 未启动、账户不受支持或没有有效绑定时，探测尚未开始也要向当前页面显示原因。
            if (error is CancellationException) throw error
            _syncState.update { current ->
                if (selection != accountService.committedSelection.value || account != accountService.getCurrentAccountId()) current
                else current.copy(phase = SyncStatusPhase.FAILED, lastError = error.message ?: error.javaClass.simpleName)
            }
            throw error
        }
    }

    /** 手动连接在第一次网络探测前固定账户和绑定；未知设备再进入交互式配对。 */
    suspend fun connectManualPeer(host: String, port: Int, displayName: String? = null): AndroidSyncDiscoveredPeer {
        val account = accountService.getCurrentAccountId()
        val coordinator = checkNotNull(pairingCoordinator) { "Pairing coordinator is not available" }
        val intent = beginManualPairing(coordinator, account)
        val target = PairingTarget(host, port, displayName)
        val candidate = try {
            withContext(Dispatchers.IO) {
                val lan = checkNotNull(networkMonitor).bindLanClient(checkNotNull(httpClient), host)
                manualPairingProbe.probe(target, lan, intent)
            }
        } catch (failure: Exception) {
            // 已切换账户时仅向原调用方传播失败，不覆盖新账户诊断。
            if (failure is CancellationException) throw failure
            _syncState.update { current ->
                if (!coordinator.current(intent)) current else current.copy(
                    lastError = "PEER_UNREACHABLE: $host:$port — ${failure.message ?: failure.javaClass.simpleName}",
                )
            }
            throw failure
        }
        check(coordinator.current(intent)) { "Pairing context changed" }
        val peer = candidate.peer
        _syncState.update { current ->
            if (!coordinator.current(intent)) return@update current
            val others = current.discoveredPeers.filterNot { it.deviceId == peer.deviceId || (it.host == host && it.port == port) }
            current.copy(discoveredPeers = others + peer, lastError = null)
        }
        if (!candidate.trusted) {
            initiate(target, account, intent)
        }
        return peer
    }

    /**
     * 发起对对等端的交互式配对（Authenticated Interactive Pairing）。
     */
    suspend fun initiatePairing(host: String, port: Int): ActivePairingSession? =
        initiate(PairingTarget(host, port), accountService.getCurrentAccountId())

    /** 发现与手动输入共用账户归属和错误发布逻辑。 */
    private suspend fun initiate(
        target: PairingTarget,
        accountId: Int,
        manual: PairingIntent? = null,
    ): ActivePairingSession {
        val coordinator = pairingCoordinator ?: error("Pairing coordinator is not available")
        _syncState.update {
            if (accountService.getCurrentAccountId() == accountId) it.copy(phase = SyncStatusPhase.PAIRING, lastError = null) else it
        }
        return try {
            // 只由会话流发布配对结果，避免旧动作返回时覆盖较新的会话。
            coordinator.initiate(target, manual ?: coordinator.begin(accountId))
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            // 失败归属握手发起账户，保留原始异常但不污染新账户的状态。
            _syncState.update {
                if (accountService.getCurrentAccountId() != accountId) return@update it
                it.copy(
                    phase = SyncStatusPhase.FAILED,
                    lastError = "Pairing failed: ${t.message}",
                )
            }
            throw t
        }
    }

    /**
     * 用户点击确认双方显示的代码一致。
     */
    suspend fun confirmPairing(sessionId: String): ActivePairingSession? {
        val coordinator = pairingCoordinator ?: return null
        val accountId = accountService.getCurrentAccountId()
        return try {
            val session = coordinator.confirmSession(sessionId)
            refreshTrustedDevices()
            session
        } catch (t: Throwable) {
            // 确认失败的迟到响应只更新原账户，异常仍向调用者暴露。
            _syncState.update {
                if (accountService.getCurrentAccountId() == accountId && it.activePairingSession?.sessionId == sessionId) {
                    it.copy(lastError = "Confirm failed: ${t.message}")
                } else it
            }
            throw t
        }
    }

    /**
     * 用户取消配对。
     */
    suspend fun cancelPairing(sessionId: String, reason: String = "USER_CANCELLED") {
        // 取消状态由同一会话流发布；不能在等待外部通知后清空后来打开的会话。
        pairingCoordinator?.cancelSession(sessionId, reason)
    }

    /**
     * 撤销受信任设备（R11-G / R11-H）。
     * 严格遵循 R10 单 OWNER 规则：只有 OWNER 设备有权限创建 MEMBER_REVOKE 并写入 AUTH Ledger。
     */
    suspend fun revokeTrustedDevice(deviceId: String): Boolean = withContext(Dispatchers.IO) {
        val spaceId = _syncState.value.syncSpaceId ?: return@withContext false
        val localDevice = database.syncRuntimeDao().findDeviceIdentity() ?: return@withContext false

        val ledger = checkNotNull(authLedgerService) { "AUTH ledger is unavailable" }
        try {
            // AUTH、信任投影、目标端点和游标必须共同提交；锁顺序与配对写入相同。
            database.syncProjectionMutex.withLock {
                database.withTransaction {
                    val head = ledger.getAuthLedger(spaceId).objects.lastOrNull()
                    check(head != null && head.ownerDeviceId == localDevice.deviceId) {
                        "AUTH_FAILED: Only the Sync Space OWNER can revoke members"
                    }
                    val coverage = database.syncInboxDao().listCoverage(spaceId)
                    val revoke = PairingRevocation(head, deviceId).signed(coverage, keyStore)
                    ledger.appendAuthObjects(spaceId, listOf(revoke), refreshPeerCache = false)
                    removePairedEndpoint(spaceId, deviceId)
                }
                ledger.refreshPeerAuthorizationCache(spaceId)
            }
        } catch (failure: Exception) {
            // 授权写入失败不继续移除端点；保留原始错误并限定为当前空间的诊断。
            if (failure is CancellationException) throw failure
            _syncState.update { current ->
                if (current.syncSpaceId != spaceId) current else current.copy(lastError = failure.message ?: failure.javaClass.simpleName)
            }
            return@withContext false
        }
        refreshTrustedDevices()
        true
    }

    /** 删除和游标清理使用同一事务，不能按设备 ID 的子串删除其他空间或相近设备。 */
    private suspend fun removePairedEndpoint(space: String, device: String) {
        database.withTransaction {
            val key = SyncLanEndpointKey(space, device)
            for (endpoint in registry.list().filter { key.matches(it) }) registry.remove(endpoint.endpointId)
        }
    }

    /**
     * 忘记/移除本地受信任设备端点配置。
     */
    suspend fun forgetTrustedDevice(deviceId: String) = withContext(Dispatchers.IO) {
        val spaceId = _syncState.value.syncSpaceId ?: return@withContext
        database.syncTrustedDeviceDao().delete(spaceId, deviceId)
        removePairedEndpoint(spaceId, deviceId)
        refreshTrustedDevices()
    }

    /**
     * 手动触发全量对等端与云端同步反熵。
     *
     * @return 同步执行摘要
     */
    suspend fun syncNow(): AndroidSyncRunSummary {
        synchronized(manualStateLock) {
            manualRequests++
            if (manualRequests == 1) {
                _syncState.update { it.copy(isSyncing = true, phase = SyncStatusPhase.CONNECTING, lastError = null) }
            }
        }
        var summary: AndroidSyncRunSummary? = null
        var failure: Exception? = null
        try {
            // 每个请求都要获得能覆盖本次调用前写入的结果；排队由 registry 按端点负责。
            val result = registry.syncAll { progress ->
                _syncState.update { it.copy(phase = progressPhase(progress.stage)) }
            }
            summary = result
            return result
        } catch (cancelled: CancellationException) {
            // 取消等待者不得覆盖仍在执行的手动任务状态。
            throw cancelled
        } catch (error: Exception) {
            // 本地执行或历史错误需要同时对前台和调用者可见。
            failure = error
            throw error
        } finally {
            finishManualSync(summary, failure)
        }
    }

    /** 手动请求全部退出时才发布终态，避免旧轮次覆盖后续轮次的进行中状态。 */
    private fun finishManualSync(summary: AndroidSyncRunSummary?, failure: Exception?) {
        synchronized(manualStateLock) {
            manualRequests--
            _syncState.update { it.manualResult(summary, failure) }
        }
    }

    /** 有其他请求时只记录最后实际完成的摘要，取消本身不伪造失败或成功。 */
    private fun SyncManagerState.manualResult(summary: AndroidSyncRunSummary?, failure: Exception?): SyncManagerState =
        when {
            manualRequests != 0 -> copy(lastSyncSummary = summary ?: lastSyncSummary)
            summary != null -> copy(
                isSyncing = false,
                lastSyncSummary = summary,
                phase = resultPhase(summary),
                lastError = if (summary.completed) null else "Sync partially failed: ${summary.failedEndpointIds}",
            )
            failure != null -> copy(
                isSyncing = false,
                phase = SyncStatusPhase.FAILED,
                lastError = failure.message ?: "Sync execution failed",
            )
            else -> copy(isSyncing = false, phase = SyncStatusPhase.IDLE)
        }

    /** 协议进度转为前台阶段，连接及准备均沿用连接中状态。 */
    private fun progressPhase(stage: String): SyncStatusPhase = when (stage) {
        "NEGOTIATING" -> SyncStatusPhase.NEGOTIATING
        "AUTHORIZING" -> SyncStatusPhase.AUTHORIZING
        "SYNCING_SNAPSHOT" -> SyncStatusPhase.SYNCING_SNAPSHOT
        "SYNCING_BLOBS" -> SyncStatusPhase.SYNCING_BLOBS
        "SYNCING_OPERATIONS" -> SyncStatusPhase.SYNCING_OPERATIONS
        "FINALIZING" -> SyncStatusPhase.APPLYING
        else -> SyncStatusPhase.CONNECTING
    }

    /** 业务失败优先于续跑，授权稳定等待不等同于业务失败。 */
    private fun resultPhase(summary: AndroidSyncRunSummary): SyncStatusPhase = when {
        !summary.completed -> SyncStatusPhase.FAILED
        summary.moreWork -> SyncStatusPhase.MORE_WORK
        summary.authStabilityPending -> SyncStatusPhase.AUTH_STABILITY_PENDING
        else -> SyncStatusPhase.COMPLETED
    }

    /**
     * 保存或更新同步端点配置（如自建云端服务器）。
     */
    suspend fun saveEndpoint(config: AndroidSyncEndpointConfig) {
        registry.save(config)
    }

    /**
     * 获取所有已配置的端点。
     */
    suspend fun listEndpoints(): List<AndroidSyncEndpointConfig> = registry.list()

    /** 账户和绑定任一变化时先发空作用域，再查询新空间，旧列表不能跨账户留屏。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal fun observeSettingsScope(): Flow<AndroidSyncSettingsScope> =
        accountService.currentAccountIdFlow.flatMapLatest { accountId ->
            if (accountId == null) flowOf(AndroidSyncSettingsScope(null, null))
            else flow {
                emit(AndroidSyncSettingsScope(accountId, null))
                emitAll(
                    database.syncRuntimeDao().observeBinding(accountId)
                        .map { binding -> AndroidSyncSettingsScope(accountId, binding?.syncSpaceId) }
                        .distinctUntilChanged(),
                )
            }
        }

    /** 设置页端点查询同时复核账户和绑定，避免旧查询在账户切换后重新发布。 */
    internal suspend fun listEndpointsForSettings(scope: AndroidSyncSettingsScope): List<AndroidSyncEndpointConfig> {
        val accountId = scope.localAccountId ?: return emptyList()
        val space = scope.syncSpaceId ?: return emptyList()
        if (accountService.getCurrentAccountId() != accountId) return emptyList()
        if (database.syncRuntimeDao().findBinding(accountId)?.syncSpaceId != space) return emptyList()
        val endpoints = registry.listForSpace(space)
        if (accountService.getCurrentAccountId() != accountId) return emptyList()
        if (database.syncRuntimeDao().findBinding(accountId)?.syncSpaceId != space) return emptyList()
        return endpoints
    }

    /** 端点写入只能使用页面持有的同一账户绑定，注册表事务再验证端点空间归属。 */
    internal suspend fun saveEndpointForSettings(config: AndroidSyncEndpointConfig, scope: AndroidSyncSettingsScope) {
        val accountId = requireNotNull(scope.localAccountId) { "No active local account" }
        require(scope.syncSpaceId == config.syncSpaceId) { "Sync endpoint space changed while editing" }
        check(accountService.getCurrentAccountId() == accountId) { "Local account changed while editing the endpoint" }
        registry.saveForAccount(config, accountId)
    }

    /** 设置页移除时由账户绑定限定目标，不能只凭其他空间的端点 ID 操作。 */
    internal suspend fun removeEndpointForSettings(endpointId: String, scope: AndroidSyncSettingsScope) {
        val accountId = requireNotNull(scope.localAccountId) { "No active local account" }
        check(scope.syncSpaceId != null) { "No Sync Space is bound to the local account" }
        check(accountService.getCurrentAccountId() == accountId) { "Local account changed while removing the endpoint" }
        check(registry.removeForAccount(endpointId, accountId)) { "Sync endpoint no longer belongs to the bound space" }
    }

    /** 跟随当前账户和持久绑定观察历史；切换时先清除旧账户显示，再接收新空间查询。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun observeRunHistory(limit: Int): Flow<List<SyncRunHistoryEntity>> =
        accountService.currentAccountIdFlow.flatMapLatest { accountId -> observeHistoryForAccount(accountId, limit) }

    /** 账户变化会取消旧绑定查询，只有同步空间身份变化才重建历史订阅。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeHistoryForAccount(accountId: Int?, limit: Int): Flow<List<SyncRunHistoryEntity>> = flow {
        emit(emptyList())
        if (accountId == null) return@flow
        val spaces = database.syncRuntimeDao().observeBinding(accountId)
            .map { it?.syncSpaceId }.distinctUntilChanged()
        emitAll(spaces.flatMapLatest { space -> observeHistoryForSpace(space, limit) })
    }

    /** 新空间首次读取前清除旧列表；没有绑定时明确显示空历史。 */
    private fun observeHistoryForSpace(space: String?, limit: Int): Flow<List<SyncRunHistoryEntity>> =
        if (space == null) flowOf(emptyList()) else flow {
            emit(emptyList())
            emitAll(registry.observeRunHistory(space, limit).distinctUntilChanged())
        }

    suspend fun listRunHistory(limit: Int = 100): List<SyncRunHistoryEntity> {
        val syncSpaceId = _syncState.value.syncSpaceId
            ?: database.syncRuntimeDao().findBinding(accountService.getCurrentAccountId())?.syncSpaceId
            ?: return emptyList()
        return registry.listRunHistory(syncSpaceId, limit)
    }

    /**
     * 移除指定端点。
     */
    suspend fun removeEndpoint(endpointId: String) {
        registry.remove(endpointId)
    }

    /**
     * 注册对等端公钥与信任。
     */
    fun registerPeer(syncSpaceId: String, deviceId: String, publicKeySpkiBase64: String) {
        lanListener.registerPeer(
            syncSpaceId = syncSpaceId,
            deviceId = deviceId,
            key = SyncPeerKey(publicKeySpkiBase64 = publicKeySpkiBase64, status = "ACTIVE"),
        )
    }
}
