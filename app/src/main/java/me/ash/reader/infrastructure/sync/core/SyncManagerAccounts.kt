package me.ash.reader.infrastructure.sync.core

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.ash.reader.domain.service.AccountService
import me.ash.reader.infrastructure.db.AndroidDatabase

/**
 * 同步所处的细化生命周期/业务阶段。
 */
enum class SyncStatusPhase {
    /** 当前没有前台任务。 */
    IDLE,
    /** 用户正在搜索局域网设备。 */
    DISCOVERING,
    /** 已发起交互式握手。 */
    PAIRING,
    /** 等待双方核对配对码。 */
    WAITING_CONFIRMATION,
    /** 正在核验设备授权。 */
    AUTHORIZING,
    /** 正在准备或连接端点。 */
    CONNECTING,
    /** 正在协商同步范围。 */
    NEGOTIATING,
    /** 正在交换增量操作。 */
    SYNCING_OPERATIONS,
    /** 正在生成或传输快照。 */
    SYNCING_SNAPSHOT,
    /** 正在传输正文等二进制对象。 */
    SYNCING_BLOBS,
    /** 正在应用本轮变更。 */
    APPLYING,
    /** 本轮已结束且没有待处理的积压。 */
    COMPLETED,
    /** 正常完成有限批次，后续轮次继续处理积压。 */
    MORE_WORK,
    /** 业务交换完成，等待 OWNER 提供稳定授权历史以允许维护压缩。 */
    AUTH_STABILITY_PENDING,
    /** 当前前台动作失败，详情由对应诊断提供。 */
    FAILED,
}

/** 首次捕获可能先于页面订阅失败，错误归属预分配的空间和发起账户的选择代次。 */
class SyncGenesisFailure internal constructor(internal val scope: AndroidSyncSettingsScope, val message: String)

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
 * @property genesisFailure 初始化失败的原始目标和原因，重试时清除
 * @property deviceId 本机设备身份 ID
 * @property syncSpaceId 本机当前绑定的同步空间 ID
 * @property syncSpaceLifecycleState 本机首次捕获与接收安装的持久阶段
 * @property selectionGeneration 已加载的账户选择代次，同账号切回也不沿用旧结果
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
    /** 取自当前空间签名账本，不从本机配对记录推断管理权限。 */
    val isOwner: Boolean = false,
    val syncSpaceId: String? = null,
    val syncSpaceLifecycleState: String? = null,
    val selectionGeneration: Long? = null,
    val phase: SyncStatusPhase = SyncStatusPhase.IDLE,
    val networkDiagnostics: LanNetworkDiagnostics? = null,
    val trustedDevices: List<SyncTrustedDeviceEntity> = emptyList(),
    val activePairingSession: ActivePairingSession? = null,
    val genesisFailure: SyncGenesisFailure? = null,
)

/** 当前账户的绑定、授权和配对状态。所有异步查询按发起时的账户选择代次发布。 */
@Singleton
class SyncManagerAccounts @Inject constructor(
    internal val database: AndroidDatabase,
    internal val accountService: AccountService,
    @ApplicationContext context: Context,
) {
    @Inject lateinit var ledger: AndroidSyncAuthLedgerService
    internal val preferences = SyncLanPreference(context)
    internal val state = MutableStateFlow(SyncManagerState(isLanRequested = preferences.requested))

    /** 当前账户变化与配对流共用同一轮身份刷新，避免启动时重复加载并覆盖新会话。 */
    internal fun observe(scope: CoroutineScope, coordinator: AndroidSyncPairingCoordinator) {
        scope.launch {
            combine(accountService.currentAccountIdFlow, coordinator.activeSessionsFlow) { account, _ ->
                account
            }.collect { account ->
                if (account == null) return@collect
                loadDeviceIdentity()
                publishPairingSessions(account, coordinator)
                refreshTrustedDevices()
            }
        }
    }

    /** 设备发现和授权操作固定在发起时已加载的账户绑定。 */
    internal fun currentScope(): AndroidSyncSettingsScope? {
        val current = state.value
        val account = current.localAccountId ?: return null
        return AndroidSyncSettingsScope(account, current.syncSpaceId, requireNotNull(current.selectionGeneration))
    }

    /** 身份查询可能跨越停机或重新握手，发布时只读当前会话，不能重放查询前缓存的配对码。 */
    private fun publishPairingSessions(accountId: Int, coordinator: AndroidSyncPairingCoordinator) {
        state.update { current ->
            if (current.localAccountId != accountId || accountService.getCurrentAccountId() != accountId) return@update current
            val visible = coordinator.activeSessionsFlow.value.filter { it.localAccountId == accountId }
            if (visible.isEmpty() && current.activePairingSession == null) current else current.withPairingSessions(visible)
        }
    }

    /**
     * 刷新本机设备与空间绑定信息。
     */
    suspend fun loadDeviceIdentity() {
        val generation = accountService.committedSelection.value.generation
        val accountId = accountService.getCurrentAccountId()
        val device = database.syncRuntimeDao().findDeviceIdentity()
        val binding = database.syncRuntimeDao().findBinding(accountId)
        val scope = AndroidSyncSettingsScope(accountId, binding?.syncSpaceId, generation)
        val isOwner = binding != null && device != null &&
            ledger.findActiveGrant(binding.syncSpaceId, device.deviceId)?.isOwner == true
        state.update {
            // 即使切回相同 ID，上一代的授权、错误和捕获进度也不能成为新页面的状态。
            if (!scope.isCurrent(accountService)) return@update it
            val sameAccount = it.matchesSelection(scope)
            val sameSpace = sameAccount && it.syncSpaceId == scope.syncSpaceId
            // 失败时页面可能仍停留在空绑定；只有实际创建的目标空间能接收这次失败。
            val failure = it.failureAt(scope, sameSpace)
            it.copy(
                localAccountId = accountId,
                selectionGeneration = generation,
                deviceId = device?.deviceId,
                isOwner = isOwner,
                syncSpaceId = scope.syncSpaceId,
                syncSpaceLifecycleState = binding?.lifecycleState,
                discoveredPeers = if (sameAccount) it.discoveredPeers else emptyList(),
                trustedDevices = if (sameSpace) it.trustedDevices else emptyList(),
                activePairingSession = if (sameSpace) it.activePairingSession else null,
                genesisFailure = failure,
                lastError = if (sameSpace) it.lastError else failure?.message,
                phase = it.phaseAfterBinding(sameAccount, failure),
            )
        }
    }

    /** 同一账号重新登录或切回也需要重新加载状态。 */
    private fun SyncManagerState.matchesSelection(scope: AndroidSyncSettingsScope): Boolean =
        localAccountId == scope.localAccountId && selectionGeneration == scope.selectionGeneration

    /** 新建空间的失败在空绑定和已分配的目标之间迁移一次。 */
    private fun SyncManagerState.failureAt(scope: AndroidSyncSettingsScope, sameSpace: Boolean): SyncGenesisFailure? =
        genesisFailure?.takeIf { sameSpace || it.scope == scope }

    /** 切换绑定时丢弃不属于新目标的失败阶段，仍在运行的同步保持原进度。 */
    private fun SyncManagerState.phaseAfterBinding(sameAccount: Boolean, failure: SyncGenesisFailure?): SyncStatusPhase =
        if (isSyncing || (sameAccount && genesisFailure == failure)) phase else SyncStatusPhase.IDLE

    /**
     * 刷新已受信任设备列表。
     */
    suspend fun refreshTrustedDevices(): List<SyncTrustedDeviceEntity> {
        val before = state.value
        val spaceId = before.syncSpaceId
        val list = if (spaceId == null) emptyList() else database.syncTrustedDeviceDao().listBySpace(spaceId)
        state.update {
            if (it.localAccountId == before.localAccountId && it.selectionGeneration == before.selectionGeneration &&
                it.syncSpaceId == spaceId
            ) it.copy(trustedDevices = list) else it
        }
        return list
    }

    /** 切换账户先撤下旧页面；同一账号切出再切回也不能复用原表单和授权回调。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal fun observeSettingsScope(): Flow<AndroidSyncSettingsScope?> =
        combine(accountService.currentAccountIdFlow, accountService.committedSelection) { account, selection ->
            selection.copy(accountId = selection.accountId ?: account)
        }.distinctUntilChanged().flatMapLatest { selection ->
            flow {
                emit(null)
                val account = selection.accountId ?: return@flow
                emitAll(observeAccountBinding(account, selection.generation))
            }
        }

    /** 首次订阅及绑定阶段改变时同步身份，避免用未加载的空状态触发新建 Genesis。 */
    private fun observeAccountBinding(account: Int, generation: Long): Flow<AndroidSyncSettingsScope> =
        database.syncRuntimeDao().observeBinding(account)
            .map { it?.syncSpaceId to it?.lifecycleState }
            .distinctUntilChanged()
            .onEach {
                loadDeviceIdentity()
                refreshTrustedDevices()
            }
            .map { (space, _) -> AndroidSyncSettingsScope(account, space, generation) }
            .distinctUntilChanged()
}
