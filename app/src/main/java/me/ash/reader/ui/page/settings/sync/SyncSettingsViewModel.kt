package me.ash.reader.ui.page.settings.sync

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.ash.reader.infrastructure.sync.core.AndroidSyncEndpointConfig
import me.ash.reader.infrastructure.sync.core.AndroidSyncManager
import me.ash.reader.infrastructure.sync.core.AndroidSyncSettingsScope
import me.ash.reader.infrastructure.sync.core.SyncManagerState
import me.ash.reader.infrastructure.sync.core.SyncRunHistoryEntity
import me.ash.reader.infrastructure.sync.core.SyncSettingsDevice

/** 多端同步设置界面的状态与用户意图入口。 */
@HiltViewModel
internal class SyncSettingsViewModel @Inject constructor(
    private val syncManager: AndroidSyncManager,
) : ViewModel(), SyncSettingsPageIntents {
    private val reload = MutableStateFlow(0L)
    private var owner: AndroidSyncSettingsScope? = null
    private val actions = MutableStateFlow(SyncSettingsActionState())
    val actionState = actions.asStateFlow()

    // 页面停止订阅时取消整条 Room 链；账户切换后端点、历史和身份必须来自同一个绑定。
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val settings: Flow<SyncSettingsLoad> = reload.flatMapLatest {
        syncManager.observeSettingsScope().flatMapLatest selection@{ scope ->
            if (scope == null) return@selection flowOf(SyncSettingsLoad.Loading)
            if (owner != scope) {
                owner = scope
                // 首次捕获在后台结束时已没有在途动作，仍应展示同一目标和选择代次的失败原因。
                val continuing = actions.value.genesis?.takeIf { it.target.bound == scope }
                val failure = syncManager.syncState.value.genesisFailure?.takeIf { it.scope == scope }
                actions.value = SyncSettingsActionState(setOfNotNull(continuing), failure?.message)
            }
            observeSettings(scope)
        }.catch { failure ->
            // 绑定或历史读取失败不能伪装成首次启用，也不能捕获协程取消。
            emit(SyncSettingsLoad.Failed(failure.settingsMessage()))
        }
    }

    /** 等待身份与持久绑定一致后再展示，旧查询不参与新账户的投影。 */
    private fun observeSettings(scope: AndroidSyncSettingsScope): Flow<SyncSettingsLoad> =
        combine(
            syncManager.syncState,
            observeEndpoints(scope),
            syncManager.observeHistoryForSpace(scope.syncSpaceId, HISTORY_DISPLAY_LIMIT),
        ) { state, endpoints, history ->
            if (state.localAccountId != scope.localAccountId || state.syncSpaceId != scope.syncSpaceId ||
                state.selectionGeneration != scope.selectionGeneration ||
                !syncManager.isCurrentSettingsAccount(scope)
            ) SyncSettingsLoad.Loading
            else SyncSettingsLoad.Ready(state, endpoints, history)
        }

    /** 读取失败与未配置是两种不同状态，前者仍可使用局域网与诊断。 */
    private fun observeEndpoints(scope: AndroidSyncSettingsScope): Flow<SyncSettingsEndpointState> =
        syncManager.observeCloudEndpoints(scope)
            .map { SyncSettingsEndpointState(scope, it) }
            .onStart { emit(SyncSettingsEndpointState(scope, null)) }
            .catch { failure ->
                // 端点错误仅作用于服务器区段，不清除同空间的历史和身份。
                emit(SyncSettingsEndpointState(scope, null, failure.settingsMessage()))
            }

    /** 用户明确重试时重新建立失败的查询，不进行后台重试。 */
    override fun retrySettings() {
        reload.update { it.inc() }
    }

    /** 返回设置页时重新探测权限和网络状态，身份与历史由绑定订阅负责。 */
    fun refreshDiagnostics() = launchAction(SettingsAction.Refresh) {
        syncManager.refreshNetworkDiagnostics()
    }

    /** 启动或续跑本机 Genesis；失败和取消保持可见，不伪装成已完成。 */
    override fun activateGenesis(scope: AndroidSyncSettingsScope) {
        if (scope != owner || actions.value.genesis != null) return
        val failure = syncManager.syncState.value.genesisFailure
        if (failure != null && actions.value.errorMessage == failure.message) clearActionError()
        val action = SettingsAction.Genesis(AndroidSyncManager.GenesisTarget(scope))
        launchAction(action) { syncManager.activateGenesis(action.target) }
    }

    /** 切换局域网监听与 NSD 广播状态。 */
    override fun toggleLan(enabled: Boolean) {
        syncManager.setLanSyncEnabled(enabled)
    }

    /** 触发局域网对等设备扫描。 */
    override fun scanLan() {
        launchAction(SettingsAction.Discovery) { syncManager.discoverLanPeers() }
    }

    /** 手动连接只在请求已受理时关闭当前表单。 */
    override fun connectManual(host: String, port: Int, displayName: String?): Boolean =
        launchAction(SettingsAction.ManualConnection(host, port)) {
            syncManager.connectManualPeer(host, port, displayName)
        }

    /** 对候选设备发起配对握手。 */
    override fun initiatePairing(host: String, port: Int) {
        launchAction(SettingsAction.Pairing(host, port)) { syncManager.initiatePairing(host, port) }
    }

    /** 用户确认双方 SAS 一致后由会话流发布配对结果。 */
    override fun confirmPairing(sessionId: String) {
        launchAction(SettingsAction.Confirm(sessionId)) { syncManager.confirmPairing(sessionId) }
    }

    /** 用户取消配对。 */
    override fun cancelPairing(sessionId: String, reason: String) {
        launchAction(SettingsAction.Cancel(sessionId)) { syncManager.cancelPairing(sessionId, reason) }
    }

    /** 同设备的撤销与遗忘互斥；不同目标由各自的授权事务处理。 */
    override fun revokeTrustedDevice(target: SyncSettingsDevice) {
        launchAction(SettingsAction.Device(target.device.id)) { syncManager.revokeTrustedDevice(target) }
    }

    /** 遗忘沿用列表项的原始授权和绑定，不从新账户重取设备。 */
    override fun forgetTrustedDevice(target: SyncSettingsDevice) {
        launchAction(SettingsAction.Device(target.device.id)) { syncManager.forgetTrustedDevice(target) }
    }

    /** 手动触发反熵同步。 */
    override fun syncNow() {
        launchAction(SettingsAction.Sync) { syncManager.syncNow() }
    }

    /** 保存端点时保留页面启动时的账户和绑定空间，不从异步新状态拼接旧 ID。 */
    override fun saveEndpoint(edit: SyncSettingsEndpointEdit, scope: AndroidSyncSettingsScope, endpointId: String?): Boolean {
        if (scope != owner) return false
        return launchAction(SettingsAction.Endpoint(endpointId)) {
            val space = requireNotNull(scope.syncSpaceId) { "No Sync Space is bound to the local account" }
            val newConfig = AndroidSyncEndpointConfig(
                syncSpaceId = space,
                baseUrl = edit.url,
                accessToken = edit.accessToken?.ifBlank { null },
            )
            val config = endpointId?.let { newConfig.copy(endpointId = it) } ?: newConfig
            syncManager.saveEndpointForSettings(config, scope, edit.setupToken)
        }
    }

    /** 移除端点时使用页面作用域，由管理器和注册表再次验证账户归属。 */
    override fun removeEndpoint(endpointId: String, scope: AndroidSyncSettingsScope) {
        launchAction(SettingsAction.Endpoint(endpointId)) { syncManager.removeEndpointForSettings(endpointId, scope) }
    }

    /** 用户收起错误提示时只清理当前页面动作结果。 */
    override fun clearActionError() {
        actions.update { it.copy(errorMessage = null) }
    }

    /** 按操作目标单飞；迟到动作不能改写新账户的错误提示或移除新账户的进行中标记。 */
    private fun launchAction(action: SettingsAction, block: suspend () -> Unit): Boolean {
        val origin = owner
        if (action in actions.value.activeActions) return false
        actions.update { it.copy(activeActions = it.activeActions + action) }
        viewModelScope.launch {
            try {
                block()
            } catch (failure: Exception) {
                // 协程取消交还调用方；其余错误只发布在发起动作的页面。
                val message = failure.settingsMessage()
                if (ownsAction(origin, action)) actions.update { it.copy(errorMessage = message) }
            } finally {
                if (ownsAction(origin, action)) actions.update { it.copy(activeActions = it.activeActions - action) }
            }
        }
        return true
    }

    /** 首次捕获按同一个请求实例结算；其他动作仍严格限定在发起时的页面。 */
    private fun ownsAction(origin: AndroidSyncSettingsScope?, action: SettingsAction): Boolean =
        if (action is SettingsAction.Genesis) action === actions.value.genesis else origin == owner

    private companion object {
        /** 设置页展示最近十次运行，不额外加载不可见的记录。 */
        const val HISTORY_DISPLAY_LIMIT = 10
    }
}

/** 取消与非业务异常不降级成界面提示，空错误信息保留真实异常类型。 */
private fun Throwable.settingsMessage(): String {
    if (this is CancellationException || this !is Exception) throw this
    return message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName
}

/** 页面只在身份、端点和历史指向同一账户时发布完整快照。 */
internal sealed interface SyncSettingsLoad {
    data object Loading : SyncSettingsLoad
    data class Failed(val message: String) : SyncSettingsLoad
    data class Ready(
        val managerState: SyncManagerState,
        val endpointSettings: SyncSettingsEndpointState,
        val history: List<SyncRunHistoryEntity>,
    ) : SyncSettingsLoad
}

/** 空列表代表未配置；尚在读取或读取失败时不能提供新增、编辑或删除入口。 */
internal data class SyncSettingsEndpointState(
    val scope: AndroidSyncSettingsScope,
    val endpoints: List<AndroidSyncEndpointConfig>?,
    val errorMessage: String? = null,
)

/** 由云端点编辑表单提交的地址和新令牌。 */
internal class SyncSettingsEndpointEdit(val url: String, val accessToken: String?, val setupToken: String? = null)

/** 页面动作进度与可见错误由状态层维护。 */
internal data class SyncSettingsActionState(
    val activeActions: Set<SettingsAction> = emptySet(),
    val errorMessage: String? = null,
) {
    val genesis get() = activeActions.firstNotNullOfOrNull { it as? SettingsAction.Genesis }
}

/** 按用户意图区分在途操作，两个页面模式共用同一进度。 */
internal sealed interface SettingsAction {
    /** 诊断与权限状态刷新。 */
    data object Refresh : SettingsAction
    /** 本机 Genesis 首次捕获或原会话续跑。 */
    class Genesis(val target: AndroidSyncManager.GenesisTarget) : SettingsAction
    /** 局域网发现。 */
    data object Discovery : SettingsAction
    /** 手动连接主机与引导端口。 */
    data class ManualConnection(val host: String, val port: Int) : SettingsAction
    /** 发起指定对端配对。 */
    data class Pairing(val host: String, val port: Int) : SettingsAction
    /** 确认指定会话。 */
    data class Confirm(val sessionId: String) : SettingsAction
    /** 取消指定会话。 */
    data class Cancel(val sessionId: String) : SettingsAction
    /** 撤销或忘记同一份设备授权。 */
    data class Device(val id: String) : SettingsAction
    /** 手动同步。 */
    data object Sync : SettingsAction
    /** 原端点的修改与删除互斥；空 ID 对应当前新增表单。 */
    data class Endpoint(val id: String?) : SettingsAction
}
