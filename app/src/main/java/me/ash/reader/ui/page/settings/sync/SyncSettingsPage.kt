package me.ash.reader.ui.page.settings.sync

import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.PermissionChecker
import androidx.lifecycle.compose.LocalLifecycleOwner
import me.ash.reader.infrastructure.sync.core.AndroidSyncSettingsScope
import me.ash.reader.infrastructure.sync.core.SyncManagerState
import me.ash.reader.infrastructure.sync.core.SyncSpaceLifecycleState

/** 多端同步设置页面；页面只组合状态、意图和专属对话框。 */
@Composable
fun SyncSettingsPage(
    onBack: () -> Unit,
    viewModel: SyncSettingsViewModel = androidx.hilt.navigation.compose.hiltViewModel(),
) {
    val managerState by viewModel.syncState.collectAsState()
    val endpointSettings by viewModel.endpointSettings.collectAsState()
    val history by viewModel.runHistory.collectAsState()
    val actionState by viewModel.actionState.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    val preferences = remember(context) { context.getSharedPreferences(UI_PREFERENCES, Context.MODE_PRIVATE) }
    val localState = remember { SyncSettingsPageLocalState(preferences.getBoolean(ADVANCED_MODE_KEY, false)) }
    val requestPermission = rememberLocalNetworkPermissionRequest(context, localState)
    val setAdvancedMode: (Boolean) -> Unit = { enabled ->
        localState.advancedMode = enabled
        preferences.edit().putBoolean(ADVANCED_MODE_KEY, enabled).apply()
    }
    val actions = remember(viewModel, localState, requestPermission, setAdvancedMode) {
        SyncSettingsPageActions(SyncSettingsController(viewModel, localState), requestPermission, setAdvancedMode)
    }
    val model = SyncSettingsContentState(
        managerState,
        endpointSettings,
        SyncSettingsScreenState(history, localState.advancedMode, actionState),
    )

    ObserveSyncSettingsLifecycle(viewModel)
    ResetSyncSettingsForScope(endpointSettings.scope, localState, viewModel)
    StartSimpleSyncActions(model, localState, actions)
    SyncSettingsScaffold(model, actions, onBack)
    SyncSettingsDialogHost(model, actions, context)
}

/** 页面退出时结束历史/设置订阅的生命周期回调。 */
@Composable
private fun ObserveSyncSettingsLifecycle(viewModel: SyncSettingsViewModel) {
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, viewModel) {
        owner.lifecycle.addObserver(viewModel)
        onDispose { owner.lifecycle.removeObserver(viewModel) }
    }
}

/** 账户或空间改变时销毁旧端点表单和权限回调。 */
@Composable
private fun ResetSyncSettingsForScope(
    scope: AndroidSyncSettingsScope,
    localState: SyncSettingsPageLocalState,
    viewModel: SyncSettingsViewModel,
) {
    LaunchedEffect(scope) {
        localState.resetForScope()
        viewModel.clearActionError()
    }
}

/** 简洁模式在首次使用时初始化；Genesis 捕获中断则由原持久会话续跑。 */
@Composable
private fun StartSimpleSyncActions(
    model: SyncSettingsContentState,
    localState: SyncSettingsPageLocalState,
    actions: SyncSettingsPageActions,
) {
    LaunchedEffect(model.advancedMode, model.managerState.localAccountId, model.managerState.syncSpaceId,
        model.managerState.syncSpaceLifecycleState) {
        if (!model.advancedMode && needsGenesisResume(model.managerState) && !localState.simpleGenesisRequested) {
            localState.simpleGenesisRequested = true
            actions.viewModel.activateGenesis()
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
    if (model.advancedMode || model.managerState.deviceId == null || model.managerState.syncSpaceId == null) return
    if (localState.simpleDiscoveryStarted) return
    actions.requestLocalNetworkPermission {
        localState.simpleDiscoveryStarted = true
        if (!model.managerState.isLanRequested) actions.viewModel.toggleLan(true)
        actions.viewModel.scanLan()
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

/** 初始化入口包含新建、Genesis 续跑和接收安装续跑三种真实生命周期。 */
private fun needsGenesisResume(state: SyncManagerState): Boolean =
    state.deviceId == null || state.syncSpaceId == null ||
        state.syncSpaceLifecycleState in setOf(
            SyncSpaceLifecycleState.PREPARING.name,
            SyncSpaceLifecycleState.GENESIS_CAPTURING.name,
        )

/** 账户级界面状态；异步账户切换时清除所有旧空间表单和待授权动作。 */
internal class SyncSettingsPageLocalState(initialAdvancedMode: Boolean) {
    var advancedMode by mutableStateOf(initialAdvancedMode)
    var showAddCloudDialog by mutableStateOf(false)
    var showManualConnectDialog by mutableStateOf(false)
    var showDiagnosticsDialog by mutableStateOf(false)
    var showPermissionRationaleDialog by mutableStateOf(false)
    var editingCloudEndpointId by mutableStateOf<String?>(null)
    var pendingPermissionAction by mutableStateOf<(() -> Unit)?>(null)
    var simpleGenesisRequested by mutableStateOf(false)
    var simpleDiscoveryStarted by mutableStateOf(false)

    /** 切换设置归属后不让旧表单或权限回调写入新账户。 */
    fun resetForScope() {
        showAddCloudDialog = false
        showManualConnectDialog = false
        showDiagnosticsDialog = false
        showPermissionRationaleDialog = false
        editingCloudEndpointId = null
        pendingPermissionAction = null
        simpleGenesisRequested = false
        simpleDiscoveryStarted = false
    }
}

/** 设置页面的数据投影。 */
internal data class SyncSettingsContentState(
    val managerState: SyncManagerState,
    val endpointSettings: SyncSettingsEndpointState,
    val screen: SyncSettingsScreenState,
) {
    val endpoints get() = endpointSettings.endpoints
    val history get() = screen.history
    val advancedMode get() = screen.advancedMode
    val actionState get() = screen.actionState
}

/** 页面模式、历史和动作提示。 */
internal data class SyncSettingsScreenState(
    val history: List<me.ash.reader.infrastructure.sync.core.SyncRunHistoryEntity>,
    val advancedMode: Boolean,
    val actionState: SyncSettingsActionState,
)

/** 同步意图与临时账户级表单状态。 */
internal data class SyncSettingsController(
    val viewModel: SyncSettingsViewModel,
    val localState: SyncSettingsPageLocalState,
)

/** 页面意图出口与短暂表单状态。 */
internal data class SyncSettingsPageActions(
    val controller: SyncSettingsController,
    val requestLocalNetworkPermission: ((() -> Unit) -> Unit),
    val setAdvancedMode: (Boolean) -> Unit,
) {
    val viewModel get() = controller.viewModel
    val localState get() = controller.localState
}

/** Android 17 首次要求运行时局域网权限的 API 级别。 */
private const val ANDROID_17_API_LEVEL = 37
/** 局域网发现和手动连接共用的 Android 运行时权限。 */
private const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
/** 简洁/高级模式沿用已有设置页私有偏好文件。 */
private const val UI_PREFERENCES = "origread_sync_ui"
/** 简洁/高级模式的持久化键。 */
private const val ADVANCED_MODE_KEY = "advanced_mode"
