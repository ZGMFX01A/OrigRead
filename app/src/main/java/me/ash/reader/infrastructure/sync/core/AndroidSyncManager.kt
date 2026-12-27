package me.ash.reader.infrastructure.sync.core

import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import me.ash.reader.domain.model.account.AccountType
import okhttp3.OkHttpClient

/** 设置页及设备联调共用入口。账户状态和 LAN 资源在管理器创建前注入，避免启动时竞态。 */
@Singleton
class AndroidSyncManager @Inject constructor(
    private val accounts: SyncManagerAccounts,
    private val registry: AndroidSyncEndpointRegistry,
    private val lan: SyncLanRuntime,
) {
    @Inject lateinit var settingsTrust: SyncSettingsTrust
    @Inject lateinit var manualPairingProbe: SyncManualPairingProbe
    @Inject lateinit var genesisSnapshotService: SyncGenesisSnapshotService
    @Inject lateinit var httpClient: OkHttpClient

    private val database = accounts.database
    private val accountService = accounts.accountService
    private val pairingCoordinator = lan.pairing
    private val _syncState = accounts.state
    private val manual = SyncManualRuns(registry, _syncState)
    private val handshakeLock = Any()
    private var handshake: Job? = null
    val networkMonitor = lan.monitor
    val syncState: StateFlow<SyncManagerState> = _syncState.asStateFlow()

    init {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        accounts.observe(scope, pairingCoordinator)
        lan.observe(scope)
    }

    /** 权限申请返回后重新采样当前网络。 */
    suspend fun refreshNetworkDiagnostics() {
        networkMonitor.updateDiagnostics()
    }

    fun setLanSyncEnabled(enabled: Boolean): Job = lan.setEnabled(enabled)

    suspend fun discoverLanPeers(timeoutMs: Long = DEFAULT_DISCOVERY_MS): List<AndroidSyncDiscoveredPeer> =
        lan.discover(timeoutMs)

    suspend fun loadDeviceIdentity() = accounts.loadDeviceIdentity()

    suspend fun refreshTrustedDevices(): List<SyncTrustedDeviceEntity> = accounts.refreshTrustedDevices()

    /** 非设置入口沿用当前账户初始化，在首次挂起前固定账户及其选择代次。 */
    suspend fun activateGenesis(): SyncGenesisCutoverResult {
        val generation = accountService.committedSelection.value.generation
        val account = accountService.getCurrentAccountId()
        val space = database.syncRuntimeDao().findBinding(account)?.syncSpaceId
        return activateGenesis(GenesisTarget(AndroidSyncSettingsScope(account, space, generation)))
    }

    /** 首次创建预先确定目标 ID，prepareSpace 在实际写入事务内拒绝并发换绑的空间。 */
    internal suspend fun activateGenesis(target: GenesisTarget): SyncGenesisCutoverResult = withContext(Dispatchers.IO) {
        val origin = target.origin
        val account = requireNotNull(database.accountDao().queryById(origin.localAccountId)) {
            "Current account does not exist"
        }
        require(account.type.id == AccountType.Local.id) { "Multi-device Sync can only be activated for a Local Account" }
        origin.requireBinding(database, accountService)
        publishGenesis(target, SyncStatusPhase.SYNCING_SNAPSHOT)
        try {
            val result = genesisSnapshotService.runPaged(
                SyncGenesisSnapshotService.PagedRunOptions(localAccountId = origin.localAccountId, syncSpaceId = target.space),
            )
            if (origin.isCurrent(accountService)) {
                loadDeviceIdentity()
                refreshTrustedDevices()
                publishGenesis(target, SyncStatusPhase.COMPLETED)
            }
            result
        } catch (cancelled: CancellationException) {
            // 取消不冒充失败；持久化捕获进度由原账户重新进入时继续。
            publishGenesis(target, SyncStatusPhase.IDLE)
            throw cancelled
        } catch (failure: Exception) {
            // 业务失败只告知发起账户，仍原样抛给调用方以保留堆栈。
            val message = failure.message?.takeIf { it.isNotBlank() } ?: failure.javaClass.simpleName
            publishGenesis(target, SyncStatusPhase.FAILED, message)
            throw failure
        }
    }

    /** 首次新建时允许从空绑定切到这一次分配的空间，续跑则始终限定原空间。 */
    internal class GenesisTarget(val origin: AndroidSyncSettingsScope) {
        val space = origin.syncSpaceId ?: UUID.randomUUID().toString()
        val bound = origin.copy(syncSpaceId = space)
    }

    /** 新建期间的绑定从空值变为预分配空间，只允许该目标和原选择代次更新进度。 */
    private fun publishGenesis(target: GenesisTarget, phase: SyncStatusPhase, error: String? = null) {
        _syncState.update { current ->
            val matches = current.localAccountId == target.origin.localAccountId &&
                current.selectionGeneration == target.origin.selectionGeneration &&
                (current.syncSpaceId == target.origin.syncSpaceId || current.syncSpaceId == target.space)
            if (!matches || !target.origin.isCurrent(accountService)) return@update current
            current.copy(phase = phase, lastError = error, genesisFailure = error?.let { SyncGenesisFailure(target.bound, it) })
        }
    }

    /** 归属检查失败也要发布当前账户能看到的诊断，不能误作探测成功。 */
    private suspend fun beginManualPairing(account: Int): PairingIntent {
        val selection = accountService.committedSelection.value
        return try {
            pairingCoordinator.begin(account)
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
        val intent = beginManualPairing(account)
        val target = PairingTarget(host, port, displayName)
        val candidate = manualCandidate(target, intent)
        check(pairingCoordinator.current(intent)) { "Pairing context changed" }
        val peer = candidate.peer
        _syncState.update { current ->
            if (!pairingCoordinator.current(intent)) return@update current
            val others = current.discoveredPeers.filterNot { it.deviceId == peer.deviceId || (it.host == host && it.port == port) }
            current.copy(discoveredPeers = others + peer, lastError = null)
        }
        if (!candidate.trusted) initiate(target, account, intent)
        return peer
    }

    /** 网络探测使用手动输入时捕获的配对上下文，错误也仅向这次操作发布。 */
    private suspend fun manualCandidate(target: PairingTarget, intent: PairingIntent): ManualPairingCandidate {
        val host = target.host
        val port = target.bootstrapPort
        return try {
            withContext(Dispatchers.IO) {
                val lan = networkMonitor.bindLanClient(httpClient, host)
                manualPairingProbe.probe(target, lan, intent)
            }
        } catch (failure: Exception) {
            // 已切换账户时仅向原调用方传播失败，不覆盖新账户诊断。
            if (failure is CancellationException) throw failure
            _syncState.update { current ->
                if (!pairingCoordinator.current(intent)) current else current.copy(
                    lastError = "PEER_UNREACHABLE: $host:$port — ${failure.message ?: failure.javaClass.simpleName}",
                )
            }
            throw failure
        }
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
        val selection = accountService.committedSelection.value
        val request = currentCoroutineContext().job
        synchronized(handshakeLock) {
            handshake = request
            _syncState.update {
                if (accountService.getCurrentAccountId() == accountId) it.copy(phase = SyncStatusPhase.PAIRING, lastError = null) else it
            }
        }
        return try {
            // 握手成功只由会话流发布，不能直接用迟到返回值覆盖新会话。
            pairingCoordinator.initiate(target, manual ?: pairingCoordinator.begin(accountId))
        } catch (error: Throwable) {
            // 尚未登记会话时没有流事件；仅原请求能撤下自己的配对中阶段。
            synchronized(handshakeLock) {
                if (handshake === request && selection == accountService.committedSelection.value) {
                    finishInterruptedPairing(accountId, error)
                }
            }
            throw error
        } finally {
            synchronized(handshakeLock) { if (handshake === request) handshake = null }
        }
    }

    /** 取消恢复当前会话或空闲状态，已经由新会话、其他操作或停机接管的阶段不回写。 */
    private fun finishInterruptedPairing(accountId: Int, error: Throwable) {
        _syncState.update {
            if (it.phase != SyncStatusPhase.PAIRING || accountService.getCurrentAccountId() != accountId) return@update it
            if (error is CancellationException) {
                val sessions = pairingCoordinator.activeSessionsFlow.value.filter { session -> session.localAccountId == accountId }
                it.withPairingSessions(sessions)
            } else {
                it.copy(phase = SyncStatusPhase.FAILED, lastError = "Pairing failed: ${error.message}")
            }
        }
    }

    /**
     * 用户点击确认双方显示的代码一致。
     */
    suspend fun confirmPairing(sessionId: String): ActivePairingSession? {
        val selection = accountService.committedSelection.value
        val accountId = accountService.getCurrentAccountId()
        return try {
            val session = pairingCoordinator.confirmSession(sessionId)
            refreshTrustedDevices()
            session
        } catch (t: Throwable) {
            // 确认失败的迟到响应只更新原账户，异常仍向调用者暴露。
            if (t is CancellationException) throw t
            _syncState.update {
                if (selection == accountService.committedSelection.value &&
                    accountService.getCurrentAccountId() == accountId && it.activePairingSession?.sessionId == sessionId
                ) {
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
        pairingCoordinator.cancelSession(sessionId, reason)
    }

    /** 非页面入口也先固定当前空间和设备记录，不在调度到 IO 后重新选择目标。 */
    private suspend fun currentTrustedDevice(deviceId: String): SyncSettingsDevice? {
        val scope = accounts.currentScope() ?: return null
        val space = scope.syncSpaceId ?: return null
        val device = database.syncTrustedDeviceDao().find(space, deviceId) ?: return null
        return SyncSettingsDevice(scope, device)
    }

    /** 非页面调用沿用找不到设备或授权被拒绝时返回 false 的契约。 */
    suspend fun revokeTrustedDevice(deviceId: String): Boolean {
        val target = currentTrustedDevice(deviceId) ?: return false
        return try {
            revokeTrustedDevice(target)
            true
        } catch (error: Exception) {
            // 保留原入口的布尔结果，诊断仅发布给原绑定；取消必须继续向上传播。
            if (error is CancellationException) throw error
            _syncState.update {
                if (it.syncSpaceId == target.scope.syncSpaceId && target.scope.isCurrent(accountService))
                    it.copy(lastError = error.message ?: error.javaClass.simpleName) else it
            }
            false
        }
    }

    /** 页面撤销保留事务错误的原始原因，交由发起页面显示。 */
    internal suspend fun revokeTrustedDevice(target: SyncSettingsDevice): Unit = withContext(Dispatchers.IO) {
        settingsTrust.revoke(target, accounts.ledger)
        if (target.scope.isCurrent(accountService)) refreshTrustedDevices()
    }

    /** 非页面入口按原设备 ID 解析当前授权记录。 */
    suspend fun forgetTrustedDevice(deviceId: String) {
        val target = currentTrustedDevice(deviceId) ?: return
        forgetTrustedDevice(target)
    }

    /** 只遗忘用户实际选择的已撤销授权。 */
    internal suspend fun forgetTrustedDevice(target: SyncSettingsDevice) {
        settingsTrust.forget(target)
        if (target.scope.isCurrent(accountService)) refreshTrustedDevices()
    }

    suspend fun syncNow(): AndroidSyncRunSummary = manual.syncNow()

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

    internal fun observeSettingsScope(): Flow<AndroidSyncSettingsScope?> = accounts.observeSettingsScope()

    /** 尚未绑定不能有云端点；已绑定时由 Room 按账户和空间订阅。 */
    internal fun observeCloudEndpoints(scope: AndroidSyncSettingsScope): Flow<List<AndroidSyncEndpointConfig>> =
        scope.syncSpaceId?.let { registry.observeCloudEndpoints(scope.localAccountId, it) } ?: flowOf(emptyList())

    /** 选择代次拦截 A→B→A 的旧表单，持久绑定仍由写事务复核。 */
    internal fun isCurrentSettingsAccount(scope: AndroidSyncSettingsScope): Boolean =
        scope.isCurrent(accountService)

    /** 先向空服务器提交签名根。初始化令牌只参与本次请求，不进入端点配置或运行历史。 */
    internal suspend fun saveEndpointForSettings(
        config: AndroidSyncEndpointConfig,
        scope: AndroidSyncSettingsScope,
        setupToken: String? = null,
    ) {
        require(scope.syncSpaceId == config.syncSpaceId) { "Sync endpoint space changed while editing" }
        if (!setupToken.isNullOrBlank()) {
            val history = accounts.ledger.getAuthLedger(config.syncSpaceId)
            val local = database.syncRuntimeDao().findDeviceIdentity()?.deviceId
            val root = history.objects.firstOrNull()
            check(root?.objectType == SyncAuthObjectType.SPACE_ROOT && root.authorDeviceId == local &&
                history.ownerDeviceId == local) { "请在创建该空间的 OWNER 设备上初始化服务器" }
            scope.requireBinding(database, accountService)
            httpClient.provisionSyncServer(SyncCloudAddress.normalize(config.baseUrl), root, setupToken)
        }
        // 初始化可能跨越账户切换；注册表还会在写事务中复核空间归属。
        check(isCurrentSettingsAccount(scope)) { "Local account changed while editing the endpoint" }
        registry.saveForAccount(config, scope.localAccountId)
    }

    /** 设置页移除时由账户绑定限定目标，不能只凭其他空间的端点 ID 操作。 */
    internal suspend fun removeEndpointForSettings(endpointId: String, scope: AndroidSyncSettingsScope) {
        check(isCurrentSettingsAccount(scope)) { "Local account changed while removing the endpoint" }
        check(registry.removeForAccount(endpointId, scope)) { "Sync endpoint no longer belongs to the bound space" }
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
    internal fun observeHistoryForSpace(space: String?, limit: Int): Flow<List<SyncRunHistoryEntity>> =
        if (space == null) flowOf(emptyList()) else flow {
            emit(emptyList())
            emitAll(registry.observeRunHistory(space, limit).distinctUntilChanged())
        }

    suspend fun listRunHistory(limit: Int = DEFAULT_HISTORY_LIMIT): List<SyncRunHistoryEntity> {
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
        lan.listener.registerPeer(
            syncSpaceId = syncSpaceId,
            deviceId = deviceId,
            key = SyncPeerKey(publicKeySpkiBase64 = publicKeySpkiBase64, status = "ACTIVE"),
        )
    }

    private companion object {
        /** 非页面入口默认返回最近一百次记录。 */
        const val DEFAULT_HISTORY_LIMIT = 100
    }
}
