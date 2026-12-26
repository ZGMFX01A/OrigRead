package me.ash.reader.ui.page.settings.sync

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.ash.reader.infrastructure.sync.core.AndroidSyncEndpointConfig
import me.ash.reader.infrastructure.sync.core.AndroidSyncManager
import me.ash.reader.infrastructure.sync.core.AndroidSyncSettingsScope
import me.ash.reader.infrastructure.sync.core.SyncManagerState
import me.ash.reader.infrastructure.sync.core.SyncRunHistoryEntity

/** 多端同步设置界面的状态与用户意图入口。 */
@HiltViewModel
class SyncSettingsViewModel @Inject constructor(
    private val syncManager: AndroidSyncManager,
) : ViewModel(), androidx.lifecycle.DefaultLifecycleObserver {
    val syncState: StateFlow<SyncManagerState> = syncManager.syncState

    private val endpointRefresh = MutableStateFlow(0L)
    val endpointSettings: StateFlow<SyncSettingsEndpointState> = combine(
        syncManager.observeSettingsScope(),
        endpointRefresh,
    ) { scope, _ ->
        SyncSettingsEndpointState(scope, syncManager.listEndpointsForSettings(scope))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 0), EMPTY_ENDPOINT_SETTINGS)

    private val _actionState = MutableStateFlow(SyncSettingsActionState())
    val actionState: StateFlow<SyncSettingsActionState> = _actionState.asStateFlow()

    // 页面不在前台时停止 Room 历史观察，重新订阅会按账户和绑定空间重新查询。
    val runHistory: StateFlow<List<SyncRunHistoryEntity>> = syncManager.observeRunHistory(HISTORY_PAGE_SIZE)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 0), emptyList())

    init {
        refreshDiagnostics()
    }

    /** 页面重新进入时刷新当前身份、诊断、端点与可信设备。 */
    override fun onResume(owner: androidx.lifecycle.LifecycleOwner) {
        refreshDiagnostics()
    }

    /** 诊断刷新由 ViewModel 管理取消和错误，旧账户查询不能写回新页面状态。 */
    fun refreshDiagnostics() = launchAction(SettingsAction.REFRESH) {
        syncManager.loadDeviceIdentity()
        syncManager.networkMonitor?.updateDiagnostics()
        endpointRefresh.update { it.inc() }
        syncManager.refreshTrustedDevices()
    }

    /** 重载当前账户绑定空间中的端点。 */
    fun loadEndpoints() {
        endpointRefresh.update { it.inc() }
    }

    /** 刷新当前空间受信任设备状态。 */
    fun refreshTrustedDevices() = launchAction(SettingsAction.REFRESH) {
        syncManager.refreshTrustedDevices()
    }

    /** 启动或续跑本机 Genesis；失败和取消保持可见，不伪装成已完成。 */
    fun activateGenesis() = launchAction(SettingsAction.GENESIS) {
        syncManager.activateGenesis()
        loadEndpoints()
        syncManager.refreshTrustedDevices()
    }

    /** 切换局域网监听与 NSD 广播状态。 */
    fun toggleLan(enabled: Boolean) {
        syncManager.setLanSyncEnabled(enabled)
    }

    /** 触发局域网对等设备扫描。 */
    fun scanLan() = launchAction(SettingsAction.DISCOVERY) {
        syncManager.discoverLanPeers()
    }

    /** 手动输入 IP / 主机名及端口连接设备。 */
    fun connectManual(host: String, port: Int, displayName: String? = null) =
        launchAction(SettingsAction.MANUAL_CONNECTION) {
            syncManager.connectManualPeer(host, port, displayName)
        }

    /** 对候选设备发起配对握手。 */
    fun initiatePairing(host: String, port: Int) = launchAction(SettingsAction.PAIRING) {
        syncManager.initiatePairing(host, port)
    }

    /** 用户确认双方 SAS 一致后刷新由配对写入的端点和设备。 */
    fun confirmPairing(sessionId: String) = launchAction(SettingsAction.PAIRING_CONFIRMATION) {
        syncManager.confirmPairing(sessionId)
        loadEndpoints()
        syncManager.refreshTrustedDevices()
    }

    /** 用户取消配对。 */
    fun cancelPairing(sessionId: String, reason: String = USER_CANCELLED) =
        launchAction(SettingsAction.PAIRING_CANCELLATION) {
            syncManager.cancelPairing(sessionId, reason)
        }

    /** 撤销受信任设备后刷新当前空间端点。 */
    fun revokeTrustedDevice(deviceId: String) = launchAction(SettingsAction.TRUSTED_DEVICE) {
        check(syncManager.revokeTrustedDevice(deviceId)) { "Trusted device could not be revoked" }
        loadEndpoints()
    }

    /** 忘记已撤销的本地设备记录。 */
    fun forgetTrustedDevice(deviceId: String) = launchAction(SettingsAction.TRUSTED_DEVICE) {
        syncManager.forgetTrustedDevice(deviceId)
        loadEndpoints()
    }

    /** 手动触发反熵同步。 */
    fun syncNow() = launchAction(SettingsAction.SYNC) {
        syncManager.syncNow()
        loadEndpoints()
    }

    /** 保存端点时保留页面启动时的账户和绑定空间，不从异步新状态拼接旧 ID。 */
    fun saveEndpoint(url: String, accessToken: String?, scope: AndroidSyncSettingsScope, endpointId: String? = null) =
        launchAction(SettingsAction.ENDPOINT) {
            val space = requireNotNull(scope.syncSpaceId) { "No Sync Space is bound to the local account" }
            val newConfig = AndroidSyncEndpointConfig(
                syncSpaceId = space,
                baseUrl = url,
                accessToken = accessToken?.ifBlank { null },
            )
            val config = endpointId?.let { newConfig.copy(endpointId = it) } ?: newConfig
            syncManager.saveEndpointForSettings(config, scope)
            loadEndpoints()
        }

    /** 移除端点时使用页面作用域，由管理器和注册表再次验证账户归属。 */
    fun removeEndpoint(endpointId: String, scope: AndroidSyncSettingsScope) =
        launchAction(SettingsAction.ENDPOINT) {
            syncManager.removeEndpointForSettings(endpointId, scope)
            loadEndpoints()
        }

    /** 用户收起错误提示时只清理当前页面动作结果。 */
    fun clearActionError() {
        _actionState.update { it.copy(errorMessage = null) }
    }

    /** 同类动作单飞；取消由 ViewModel scope 传播，异常则进入页面状态。 */
    private fun launchAction(action: SettingsAction, block: suspend () -> Unit) {
        if (action in _actionState.value.activeActions) return
        _actionState.update { it.copy(activeActions = it.activeActions + action, errorMessage = null) }
        viewModelScope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _actionState.update { it.copy(errorMessage = failure.message ?: failure.javaClass.simpleName) }
            } finally {
                _actionState.update { it.copy(activeActions = it.activeActions - action) }
            }
        }
    }

    internal enum class SettingsAction {
        /** 诊断、账户和设备状态刷新。 */
        REFRESH,
        /** 本机 Genesis 首次捕获或原会话续跑。 */
        GENESIS,
        /** 局域网发现。 */
        DISCOVERY,
        /** 手动连接候选设备。 */
        MANUAL_CONNECTION,
        /** 发起配对。 */
        PAIRING,
        /** 确认配对。 */
        PAIRING_CONFIRMATION,
        /** 取消配对。 */
        PAIRING_CANCELLATION,
        /** 撤销或忘记可信设备。 */
        TRUSTED_DEVICE,
        /** 手动同步。 */
        SYNC,
        /** 保存或删除云端点。 */
        ENDPOINT,
    }

    companion object {
        /** 设置页历史窗口仅约束展示数量，不限制持久历史或同步次数。 */
        private const val HISTORY_PAGE_SIZE = 50
        /** 取消配对的默认原因码沿用已有协议值。 */
        private const val USER_CANCELLED = "USER_CANCELLED"
        /** 页面初次订阅前显示的空端点范围。 */
        private val EMPTY_ENDPOINT_SETTINGS = SyncSettingsEndpointState(
            AndroidSyncSettingsScope(localAccountId = null, syncSpaceId = null),
            emptyList(),
        )
    }
}

/** 当前设置范围和该范围内端点的一个完整投影。 */
internal data class SyncSettingsEndpointState(
    val scope: AndroidSyncSettingsScope,
    val endpoints: List<AndroidSyncEndpointConfig>,
)

/** 页面动作进度与可见错误由状态层维护。 */
internal data class SyncSettingsActionState(
    val activeActions: Set<SyncSettingsViewModel.SettingsAction> = emptySet(),
    val errorMessage: String? = null,
)
