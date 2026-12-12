package me.ash.reader.infrastructure.sync.core

import android.content.Context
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.domain.service.AccountService
import me.ash.reader.infrastructure.db.AndroidDatabase
import okhttp3.OkHttpClient
import okhttp3.Request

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
    val phase: SyncStatusPhase = SyncStatusPhase.IDLE,
    val networkDiagnostics: LanNetworkDiagnostics? = null,
    val trustedDevices: List<SyncTrustedDeviceEntity> = emptyList(),
    val activePairingSession: ActivePairingSession? = null,
)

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
        val localSessions = sessions.filter { it.localAccountId == accountId }
        val active = localSessions.firstOrNull { it.status in setOf("WAITING_CONFIRMATION", "WAITING_PEER") }
            ?: localSessions.firstOrNull { it.status == "CONFIRMED" }
        val failure = localSessions.firstOrNull { !it.failureMessage.isNullOrBlank() }?.failureMessage
        _syncState.update { current ->
            if (current.localAccountId != accountId || accountService.getCurrentAccountId() != accountId) current
            else current.copy(
                activePairingSession = active,
                lastError = failure ?: if (active?.status == "CONFIRMED") null else current.lastError,
                phase = when {
                    active?.status in setOf("WAITING_CONFIRMATION", "WAITING_PEER") -> SyncStatusPhase.WAITING_CONFIRMATION
                    active?.status == "CONFIRMED" -> SyncStatusPhase.COMPLETED
                    current.isSyncing || current.isDiscovering -> current.phase
                    else -> SyncStatusPhase.IDLE
                },
            )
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
            withSyncRelease({ lanLifecycleMutex.withLock { stopLanRuntime(null) } }) {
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
        reconnectJob?.cancelAndJoin()
        reconnectJob = null
        // 广播注销失败也必须关闭监听；两个错误同时发生时保留原始原因。
        withSyncRelease({ stopLanListener(reason) }) { advertisementProvider?.unregister() }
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
            throw cancelled
        } catch (error: Throwable) {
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

        // A signed public challenge identifies the candidate, then all probing continues over its
        // per-peer pinned TLS channel. Discovery metadata is never used as a trust decision.
        val trusted = _syncState.value.trustedDevices
        val probeErrors = mutableListOf<String>()
        if (result.peers.isNotEmpty()) withContext(Dispatchers.IO) {
            val rawClient = httpClient ?: OkHttpClient()
            for (peer in result.peers) {
                currentCoroutineContext().ensureActive()
                var tlsPeer: AndroidSyncPinnedLanClient? = null
                try {
                    val client = networkMonitor?.bindLanClient(rawClient, peer.host) ?: rawClient
                    tlsPeer = SyncLanTlsTransport.connect(client, SyncPairing.formatLanTlsUrl(peer.host, peer.port))
                    val matched = trusted.firstOrNull { it.deviceId == tlsPeer.identity.deviceId }
                    if (matched != null) {
                        check(matched.trustState == "TRUSTED") { "LAN peer trust has been revoked" }
                        check(matched.staticPublicKey == tlsPeer.identity.publicKeySpkiBase64) {
                            "LAN peer identity key changed; re-pair this device before syncing"
                        }
                    }
                    val healthUrl = "${tlsPeer.baseUrl}/healthz"
                    tlsPeer.client.consumeSyncResponse(Request.Builder().url(healthUrl).get().build()) { response ->
                        val body = response.body?.string().orEmpty()
                        check(response.isSuccessful) { "LAN health check failed: HTTP ${response.code} $body" }
                        val health = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                            .parseToJsonElement(body).jsonObject
                        check(health["ok"]?.jsonPrimitive?.content == "true" &&
                            health["protocol"]?.jsonPrimitive?.content == "origread-sync-v1") {
                            "LAN peer returned an invalid health response"
                        }
                    }
                    if (matched != null) {
                        val endpointId = "lan:${matched.deviceId}"
                        val existing = registry.list().firstOrNull { it.endpointId == endpointId }
                        val newUrl = SyncPairing.formatLanTlsUrl(peer.host, peer.port)
                        if (existing == null || existing.baseUrl != newUrl || existing.syncSpaceId != matched.syncSpaceId) {
                            registry.save(
                                AndroidSyncEndpointConfig(
                                    endpointId = endpointId,
                                    syncSpaceId = matched.syncSpaceId,
                                    baseUrl = newUrl,
                                    transport = "LAN",
                                    enabled = existing?.enabled ?: true,
                                )
                            )
                        }
                        database.syncTrustedDeviceDao().updateLastSeen(
                            matched.syncSpaceId,
                            matched.deviceId,
                            System.currentTimeMillis(),
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    probeErrors += "${peer.host}:${peer.port}: ${failure.message ?: failure.javaClass.simpleName}"
                } finally {
                    tlsPeer?.close()
                }
            }
        }
        if (probeErrors.isNotEmpty()) {
            _syncState.update { current -> current.copy(lastError = (listOfNotNull(result.diagnosticMessage) + probeErrors).joinToString("; ")) }
        }

        return result.peers
    }

    /**
     * 手动输入 IP / 主机名及端口进行设备探测并加入对等端候选。
     * 遵循 R11-K 规范与 B22：手动地址探测后，若为未信任设备，自动发起交互式配对与 SAS 握手；若已信任则支持直连。
     */
    suspend fun connectManualPeer(host: String, port: Int, displayName: String? = null): AndroidSyncDiscoveredPeer = withContext(Dispatchers.IO) {
        require(host.isNotBlank()) { "Host must not be blank" }
        require(port in 1..65_534) { "LAN bootstrap port must be between 1 and 65534" }

        val rawClient = httpClient ?: OkHttpClient()
        val client = networkMonitor?.bindLanClient(rawClient, host) ?: rawClient
        val tlsPeer = try {
            SyncLanTlsTransport.connect(client, SyncPairing.formatLanTlsUrl(host, port))
        } catch (failure: Throwable) {
            _syncState.update { it.copy(lastError = "PEER_UNREACHABLE: $host:$port — ${failure.message ?: failure.javaClass.simpleName}") }
            throw failure
        }
        val known = _syncState.value.trustedDevices.firstOrNull { it.deviceId == tlsPeer.identity.deviceId }
        if (known?.trustState == "TRUSTED" && known.staticPublicKey != tlsPeer.identity.publicKeySpkiBase64) {
            tlsPeer.close()
            val message = "LAN peer identity key changed; confirm a new pairing before syncing"
            _syncState.update { it.copy(lastError = message) }
            error(message)
        }
        try {
            tlsPeer.client.newCall(Request.Builder().url("${tlsPeer.baseUrl}/healthz").get().build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                check(response.isSuccessful) { "LAN health check failed: HTTP ${response.code} $body" }
                val health = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                    .parseToJsonElement(body).jsonObject
                check(health["ok"]?.jsonPrimitive?.content == "true" &&
                    health["protocol"]?.jsonPrimitive?.content == "origread-sync-v1") {
                    "LAN peer returned an invalid health response"
                }
            }
        } catch (failure: Throwable) {
            tlsPeer.close()
            _syncState.update { it.copy(lastError = "PEER_UNREACHABLE: $host:$port — ${failure.message ?: failure.javaClass.simpleName}") }
            throw failure
        }

        val name = displayName?.ifBlank { null } ?: "Manual-Peer-$port"
        val devId = tlsPeer.identity.deviceId
        val peer = AndroidSyncDiscoveredPeer(
            endpointId = "manual:$host:$port",
            deviceId = devId,
            displayName = name,
            host = host,
            port = port,
            tls = true,
            syncSpaceIds = emptyList(),
            fingerprint = SyncPairing.deviceFingerprint(tlsPeer.identity.publicKeySpkiBase64),
        )

        _syncState.update { current ->
            val existing = current.discoveredPeers.filterNot {
                it.deviceId == devId || (it.host == host && it.port == port)
            }
            current.copy(
                discoveredPeers = existing + peer,
                lastError = null,
            )
        }

        // 修复 B22: 检查是否已在当前空间受信任；若未信任，自动发起 SAS 配对握手
        val trusted = _syncState.value.trustedDevices
        val currentKnown = trusted.firstOrNull { it.deviceId == devId }
        val isTrusted = currentKnown?.trustState == "TRUSTED" && currentKnown.staticPublicKey == tlsPeer.identity.publicKeySpkiBase64
        if (isTrusted && currentKnown != null) {
            registry.save(
                AndroidSyncEndpointConfig(
                    endpointId = "lan:${currentKnown.deviceId}",
                    syncSpaceId = currentKnown.syncSpaceId,
                    baseUrl = tlsPeer.baseUrl,
                    transport = "LAN",
                    enabled = true,
                )
            )
        }
        tlsPeer.close()
        if (!isTrusted && pairingCoordinator != null) {
            // 配对入口负责按账户发布错误，外层不得把迟到错误重新写入另一账户。
            initiatePairing(host, port)
        }

        peer
    }

    /**
     * 发起对对等端的交互式配对（Authenticated Interactive Pairing）。
     */
    suspend fun initiatePairing(host: String, port: Int): ActivePairingSession? {
        val coordinator = pairingCoordinator ?: error("Pairing coordinator is not available")
        val accountId = accountService.getCurrentAccountId()
        _syncState.update { it.copy(phase = SyncStatusPhase.PAIRING, lastError = null) }
        return try {
            val session = coordinator.initiatePairing(host, port)
            // 网络握手返回时账户可能已改变，统一通过隔离后的会话发布入口。
            publishPairingSessions(accountId, listOf(session))
            session
        } catch (t: Throwable) {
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
                if (accountService.getCurrentAccountId() == accountId) it.copy(lastError = "Confirm failed: ${t.message}") else it
            }
            throw t
        }
    }

    /**
     * 用户取消配对。
     */
    suspend fun cancelPairing(sessionId: String, reason: String = "USER_CANCELLED") {
        val accountId = accountService.getCurrentAccountId()
        pairingCoordinator?.cancelSession(sessionId, reason)
        _syncState.update {
            if (accountService.getCurrentAccountId() != accountId) return@update it
            it.copy(
                activePairingSession = null,
                phase = SyncStatusPhase.IDLE,
            )
        }
    }

    /**
     * 撤销受信任设备（R11-G / R11-H）。
     * 严格遵循 R10 单 OWNER 规则：只有 OWNER 设备有权限创建 MEMBER_REVOKE 并写入 AUTH Ledger。
     */
    suspend fun revokeTrustedDevice(deviceId: String): Boolean = withContext(Dispatchers.IO) {
        val spaceId = _syncState.value.syncSpaceId ?: return@withContext false
        val localDevice = database.syncRuntimeDao().findDeviceIdentity() ?: return@withContext false

        var currentEpoch = 0L
        val authSvc = authLedgerService
        if (authSvc != null) {
            // 验证本机是否是 OWNER
            val page = authSvc.getAuthLedger(spaceId)
            val head = page.objects.lastOrNull()
            if (head?.ownerDeviceId != localDevice.deviceId) {
                _syncState.update { it.copy(lastError = "AUTH_FAILED: Only the Sync Space OWNER can revoke members") }
                return@withContext false
            }
            currentEpoch = head.authEpoch

            // 构造合规的 revokeCutoffByActorLane（修复 B11）
            val currentCoverage = database.syncInboxDao().listCoverage(spaceId)
            val cutoff: SyncCoverage = currentCoverage.groupBy { it.replicationLaneId }.mapValues { (_, rows) ->
                rows.associate { it.actorIncarnationId to it.retainedPrefix }.filterValues { it > 0L }
            }.filterValues { it.isNotEmpty() }

            // 签发并写入 MEMBER_REVOKE
            val payloadJson = SyncOperationCanonicalizer.canonicalJson(
                kotlinx.serialization.json.buildJsonObject {
                    put("targetDeviceId", deviceId)
                }.toString()
            )
            val revokeObject = SyncAuthWireCodec.sign(
                SyncAuthProtocolObject(
                    authObjectId = "pending",
                    syncSpaceId = spaceId,
                    authEpoch = head.authEpoch,
                    authSequence = head.authSequence + 1L,
                    objectType = SyncAuthObjectType.MEMBER_REVOKE,
                    authorDeviceId = localDevice.deviceId,
                    ownerDeviceId = head.ownerDeviceId,
                    targetDeviceId = deviceId,
                    revokeCutoffByActorLane = cutoff,
                    payloadJson = payloadJson,
                    payloadHash = "pending",
                    signingDigest = "pending",
                    authorSignature = "pending",
                ),
                keyStore,
            )
            val appended = runCatching {
                authSvc.appendAuthObjects(spaceId, listOf(revokeObject))
                true
            }.onFailure { e ->
                android.util.Log.e("AndroidSyncManager", "Failed to append MEMBER_REVOKE", e)
            }.getOrDefault(false)

            if (!appended) {
                _syncState.update { it.copy(lastError = "Failed to issue MEMBER_REVOKE") }
                return@withContext false
            }
        }

        // 更新本地持久化信任记录状态（修复 B11：使用正确的 authEpoch 纪元号而非系统毫秒时间戳）
        val now = System.currentTimeMillis()
        database.syncTrustedDeviceDao().updateTrustState(
            syncSpaceId = spaceId,
            deviceId = deviceId,
            state = "REVOKED",
            authEpoch = currentEpoch,
            lastSeenAt = now,
        )

        // 从端点注册表中移除对应端点
        val endpoints = registry.list()
        endpoints.filter { it.endpointId.contains(deviceId) }.forEach {
            registry.remove(it.endpointId)
        }

        refreshTrustedDevices()
        true
    }

    /**
     * 忘记/移除本地受信任设备端点配置。
     */
    suspend fun forgetTrustedDevice(deviceId: String) = withContext(Dispatchers.IO) {
        val spaceId = _syncState.value.syncSpaceId ?: return@withContext
        database.syncTrustedDeviceDao().delete(spaceId, deviceId)
        val endpoints = registry.list()
        endpoints.filter { it.endpointId.contains(deviceId) }.forEach {
            registry.remove(it.endpointId)
        }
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
