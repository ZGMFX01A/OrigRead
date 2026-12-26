package me.ash.reader.ui.page.settings.sync

import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.PermissionChecker
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import me.ash.reader.infrastructure.sync.core.AndroidSyncSettingsScope
import me.ash.reader.infrastructure.sync.core.SyncManagerState
import me.ash.reader.infrastructure.sync.core.SyncSpaceLifecycleState
import me.ash.reader.infrastructure.sync.core.SyncStatusPhase
import me.ash.reader.infrastructure.sync.core.SyncSettingsDevice

/** 多端同步设置页面；页面只组合状态、意图和专属对话框。 */
@Composable
internal fun SyncSettingsPage(
    onBack: () -> Unit,
    viewModel: SyncSettingsViewModel = hiltViewModel(),
) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    // 停止时连同 Compose 缓存一起撤下，重新进入前不能短暂展示上个账号的表单。
    if (!lifecycle.isAtLeast(Lifecycle.State.STARTED)) return
    val settings by viewModel.settings.collectAsStateWithLifecycle(SyncSettingsLoad.Loading)
    when (val page = settings) {
        SyncSettingsLoad.Loading, is SyncSettingsLoad.Failed -> SyncSettingsPending(onBack, page, viewModel::retrySettings)
        is SyncSettingsLoad.Ready -> key(page.endpointSettings.scope) {
            BoundSettingsPage(page, viewModel, onBack)
        }
    }
}

/** 一个组合只拥有一个账户和空间；权限回调与表单随该组合一同销毁。 */
@Composable
private fun BoundSettingsPage(page: SyncSettingsLoad.Ready, viewModel: SyncSettingsViewModel, onBack: () -> Unit) {
    val actionState by viewModel.actionState.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    val localState = remember(context) {
        val preferences = context.getSharedPreferences(UI_PREFERENCES, Context.MODE_PRIVATE)
        SyncSettingsPageLocalState(preferences.getBoolean(ADVANCED_MODE_KEY, false)) { enabled ->
            preferences.edit().putBoolean(ADVANCED_MODE_KEY, enabled).apply()
        }
    }
    val requestPermission = rememberLocalNetworkPermissionRequest(context, localState)
    val actions = remember(viewModel, localState, requestPermission) {
        SyncSettingsPageActions(viewModel, localState, requestPermission)
    }
    val model = SyncSettingsContentState(page, localState.advancedMode, actionState)
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refreshDiagnostics() }
    StartSimpleSyncActions(model, localState, actions)
    SyncSettingsScaffold(model, actions, onBack)
    SyncSettingsDialogHost(model, actions, context)
}

/** 简洁模式在首次使用时初始化；Genesis 捕获中断则由原持久会话续跑。 */
@Composable
private fun StartSimpleSyncActions(
    model: SyncSettingsContentState,
    localState: SyncSettingsPageLocalState,
    actions: SyncSettingsPageActions,
) {
    val state = model.managerState
    LaunchedEffect(model.advancedMode, state.deviceId, state.syncSpaceId, state.syncSpaceLifecycleState) {
        if (model.advancedMode) return@LaunchedEffect
        val recovery = model.recovery
        if (recovery != null && recovery.kind != RecoveryKind.RECEIVE) {
            // 中断可自动续跑；本次已明确失败时保留原因，等用户点击重试。
            if (!localState.simpleGenesisRequested && !recovery.busy && state.genesisFailure == null) {
                recovery.start(actions.intents, model.endpointSettings.scope)
            }
            localState.simpleGenesisRequested = true
            return@LaunchedEffect
        }
        startSimpleDiscovery(model, localState, actions)
    }
}

/** 只在设备身份已可用于配对时启动发现，不把 STAGING 当成本机 Genesis。 */
private fun startSimpleDiscovery(
    model: SyncSettingsContentState,
    localState: SyncSettingsPageLocalState,
    actions: SyncSettingsPageActions,
) {
    if (model.managerState.deviceId == null || model.managerState.syncSpaceId == null) return
    if (localState.simpleDiscoveryStarted) return
    actions.requestLocalNetworkPermission {
        localState.simpleDiscoveryStarted = true
        if (!model.managerState.isLanRequested) actions.intents.toggleLan(true)
        actions.intents.scanLan()
    }
}

/** 申请 Android 17 局域网权限，并把授权后的单次用户意图交回页面状态。 */
@Composable
private fun rememberLocalNetworkPermissionRequest(
    context: Context,
    localState: SyncSettingsPageLocalState,
): ((() -> Unit) -> Unit) {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val pending = localState.pendingPermissionAction
        localState.pendingPermissionAction = null
        if (granted) pending?.invoke() else localState.showPermissionRationaleDialog = true
    }
    return remember(context, localState, launcher) {
        { onGranted: () -> Unit ->
            if (Build.VERSION.SDK_INT < ANDROID_17_API_LEVEL) onGranted()
            else {
                val permission = LOCAL_NETWORK_PERMISSION
                val granted = PermissionChecker.checkSelfPermission(context, permission) ==
                    PermissionChecker.PERMISSION_GRANTED
                if (granted) onGranted()
                else if (context.applicationInfo.targetSdkVersion < ANDROID_17_API_LEVEL) {
                    localState.showPermissionRationaleDialog = true
                } else {
                    localState.pendingPermissionAction = onGranted
                    launcher.launch(permission)
                }
            }
        }
    }
}

/** 由绑定生命周期确定恢复事件；接收安装只能通过同步继续，不能进入本机捕获。 */
internal enum class RecoveryKind {
    /** 没有本机身份或尚未绑定。 */
    INITIALIZE,
    /** 已有本机初始化会话，按原会话续跑。 */
    RESUME,
    /** 等待对端快照的剩余日志安装。 */
    RECEIVE,
}

/** 两种模式共享同一个恢复事件和在途判定。 */
internal data class SyncSettingsRecovery(val kind: RecoveryKind, val busy: Boolean) {
    /** 只根据持久阶段选择真实业务意图，不由按钮文字推断动作。 */
    fun start(intents: SyncSettingsPageIntents, scope: AndroidSyncSettingsScope) {
        if (kind == RecoveryKind.RECEIVE) intents.syncNow() else intents.activateGenesis(scope)
    }
}

/** 先判定真实的接收或捕获阶段；不能仅凭设备和空间 ID 认定初始化已完成。 */
internal fun syncSettingsRecovery(state: SyncManagerState, actions: SyncSettingsActionState): SyncSettingsRecovery? {
    val kind = when (state.syncSpaceLifecycleState) {
        SyncSpaceLifecycleState.REBASE_PREPARE.name, SyncSpaceLifecycleState.STAGING.name -> RecoveryKind.RECEIVE
        SyncSpaceLifecycleState.PREPARING.name, SyncSpaceLifecycleState.GENESIS_CAPTURING.name -> RecoveryKind.RESUME
        else -> if (state.deviceId == null || state.syncSpaceId == null) RecoveryKind.INITIALIZE else return null
    }
    val busy = if (kind == RecoveryKind.RECEIVE) {
        state.isSyncing || SettingsAction.Sync in actions.activeActions
    } else {
        state.phase == SyncStatusPhase.SYNCING_SNAPSHOT || actions.genesis != null
    }
    return SyncSettingsRecovery(kind, busy)
}

/** 账户级界面状态；异步账户切换时清除所有旧空间表单和待授权动作。 */
internal class SyncSettingsPageLocalState(
    initialAdvancedMode: Boolean,
    private val persistMode: (Boolean) -> Unit,
) {
    var advancedMode by mutableStateOf(initialAdvancedMode)
        private set
    var showAddCloudDialog by mutableStateOf(false)
    var showManualConnectDialog by mutableStateOf(false)
    var showDiagnosticsDialog by mutableStateOf(false)
    var showPermissionRationaleDialog by mutableStateOf(false)
    var editingCloudEndpointId by mutableStateOf<String?>(null)
    var pendingPermissionAction by mutableStateOf<(() -> Unit)?>(null)
    var simpleGenesisRequested by mutableStateOf(false)
    var simpleDiscoveryStarted by mutableStateOf(false)

    /** 同步更新即刻显示和下次进入时的界面偏好。 */
    fun changeMode(advanced: Boolean) {
        advancedMode = advanced
        persistMode(advanced)
    }
}

/** 绑定快照和界面模式共同决定可见区段及恢复动作。 */
internal data class SyncSettingsContentState(
    val page: SyncSettingsLoad.Ready,
    val advancedMode: Boolean,
    val actionState: SyncSettingsActionState,
) {
    val managerState get() = page.managerState
    val endpointSettings get() = page.endpointSettings
    val recovery = syncSettingsRecovery(page.managerState, actionState)
}

/** 权限申请和表单由界面负责，协议意图直接交给状态层。 */
internal data class SyncSettingsPageActions(
    val intents: SyncSettingsPageIntents,
    val localState: SyncSettingsPageLocalState,
    val requestLocalNetworkPermission: ((() -> Unit) -> Unit),
)

/** 设置视图发出的业务意图，不读取或修改底层协议对象。 */
internal interface SyncSettingsPageIntents {
    fun activateGenesis(scope: AndroidSyncSettingsScope)
    fun toggleLan(enabled: Boolean)
    fun scanLan()
    fun connectManual(host: String, port: Int, displayName: String?): Boolean
    fun initiatePairing(host: String, port: Int)
    fun confirmPairing(sessionId: String)
    fun cancelPairing(sessionId: String, reason: String)
    fun revokeTrustedDevice(target: SyncSettingsDevice)
    fun forgetTrustedDevice(target: SyncSettingsDevice)
    fun syncNow()
    fun saveEndpoint(edit: SyncSettingsEndpointEdit, scope: AndroidSyncSettingsScope, endpointId: String?): Boolean
    fun removeEndpoint(endpointId: String, scope: AndroidSyncSettingsScope)
    fun clearActionError()
    fun retrySettings()
}

/** Android 17 首次要求运行时局域网权限的 API 级别。 */
private const val ANDROID_17_API_LEVEL = 37
/** 局域网发现和手动连接共用的 Android 运行时权限。 */
private const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
/** 简洁/高级模式沿用已有设置页私有偏好文件。 */
private const val UI_PREFERENCES = "origread_sync_ui"
/** 简洁/高级模式的持久化键。 */
private const val ADVANCED_MODE_KEY = "advanced_mode"
