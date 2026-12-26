package me.ash.reader.ui.page.settings.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import me.ash.reader.R
import me.ash.reader.infrastructure.sync.core.AndroidSyncDiscoveredPeer
import me.ash.reader.infrastructure.sync.core.AndroidSyncEndpointConfig
import me.ash.reader.infrastructure.sync.core.SyncManagerState
import me.ash.reader.infrastructure.sync.core.SyncRunHistoryEntity
import me.ash.reader.infrastructure.sync.core.SyncStatusPhase
import me.ash.reader.infrastructure.sync.core.SyncSettingsDevice
import me.ash.reader.infrastructure.sync.core.SyncTrustedDeviceEntity
import me.ash.reader.ui.component.base.DisplayText
import me.ash.reader.ui.component.base.FeedbackIconButton
import me.ash.reader.ui.component.base.OrigReadScaffold
import me.ash.reader.ui.component.base.OrigReadSwitch
import me.ash.reader.ui.page.settings.SettingItem

/** 尚未获得可信绑定时只显示加载或读取错误，始终允许返回。 */
@Composable
internal fun SyncSettingsPending(onBack: () -> Unit, page: SyncSettingsLoad, retry: () -> Unit) {
    OrigReadScaffold(navigationIcon = {
        FeedbackIconButton(
            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
            contentDescription = stringResource(R.string.back),
            onClick = onBack,
        )
    }) {
        if (page is SyncSettingsLoad.Failed) SettingsReadFailure(page.message, retry)
        else CircularProgressIndicator(modifier = Modifier.padding(24.dp))
    }
}

/** 读取失败时保留真实错误并允许显式重新查询，不显示尚未配置的入口。 */
@Composable
private fun SettingsReadFailure(message: String, retry: () -> Unit) {
    Row(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(message, modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
        TextButton(onClick = retry) { Text("重新加载") }
    }
}

/** Scaffold 负责页面外框，模式列表负责各自可见的业务区段。 */
@Composable
internal fun SyncSettingsScaffold(model: SyncSettingsContentState, actions: SyncSettingsPageActions, onBack: () -> Unit) {
    OrigReadScaffold(
        navigationIcon = {
            FeedbackIconButton(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = stringResource(R.string.back),
                onClick = onBack,
            )
        },
        actions = {
            TextButton(onClick = { actions.localState.changeMode(!model.advancedMode) }) {
                Text(if (model.advancedMode) "简洁模式" else "高级模式")
            }
        },
        content = {
            LazyColumn {
                item { SyncSettingsHeader(model.advancedMode) }
                addActionErrorItem(model, actions)
                if (model.advancedMode) addAdvancedSettingsItems(model, actions) else addSimpleSettingsItems(model, actions)
                item { Spacer(modifier = Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars)) }
            }
        },
    )
}

/** 页面标题说明当前默认配置路径，不在内容区重复叠加说明。 */
@Composable
private fun SyncSettingsHeader(advanced: Boolean) {
    DisplayText(
        text = stringResource(R.string.origread_sync),
        desc = if (advanced) "高级诊断与同步配置" else "自动发现附近设备，也可连接自己的同步服务器",
    )
}

/** 简洁模式保留初始化/恢复、附近设备和单个云端点配置。 */
private fun LazyListScope.addSimpleSettingsItems(model: SyncSettingsContentState, actions: SyncSettingsPageActions) {
    val state = model.managerState
    model.recovery?.let { recovery -> item { GenesisRecoveryCard(recovery, model, actions.intents) } }
    item { SimpleLanHeader(state, actions) }
    val trusted = state.trustedDevices.filter { it.trustState == TRUSTED_STATE }
    items(trusted, key = { "trusted-${it.deviceId}" }) { SimpleTrustedDeviceCard(it, state.isSyncing, actions.intents::syncNow) }
    val nearby = state.discoveredPeers.filterNot { peer -> trusted.any { it.deviceId == peer.deviceId } }
    items(nearby, key = { "nearby-${it.deviceId}-${it.host}-${it.port}" }) { SimpleNearbyPeerCard(it, actions) }
    if (trusted.isEmpty() && nearby.isEmpty()) item { EmptyNearbyDevicesCard(state.isDiscovering) }
    addCloudEndpointItems(model, actions)
    if (state.phase == SyncStatusPhase.FAILED && !state.lastError.isNullOrBlank()) item { SimpleSyncFailureCard(actions) }
}

/** 简洁模式里的 Genesis 续跑与接收安装恢复采用不同动作。 */
@Composable
private fun GenesisRecoveryCard(recovery: SyncSettingsRecovery, model: SyncSettingsContentState, intents: SyncSettingsPageIntents) {
    val error = model.managerState.lastError
    val title = when {
        recovery.kind == RecoveryKind.RECEIVE -> "正在恢复接收的初始数据"
        error.isNullOrBlank() -> "正在准备多设备同步"
        else -> "多设备同步初始化失败"
    }
    val description = when (recovery.kind) {
        RecoveryKind.RECEIVE -> "初始数据安装尚未完成，继续同步可恢复剩余数据。"
        RecoveryKind.RESUME -> "将继续使用原初始化会话，不会重新创建同步空间。"
        RecoveryKind.INITIALIZE -> if (error.isNullOrBlank()) "首次使用会自动完成初始化，无需手动配置。"
            else "可以重试，或进入高级模式查看详细原因。"
    }
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            if (recovery.busy) CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
            Spacer(modifier = Modifier.width(if (recovery.busy) 12.dp else 0.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
            }
            if (!recovery.busy) TextButton(onClick = { recovery.start(intents, model.endpointSettings.scope) }) {
                Text(recoveryLabel(recovery.kind, advanced = false))
            }
        }
    }
}

/** 简洁模式使用短按钮名，高级模式明确说明将续跑捕获还是恢复接收。 */
@Composable
private fun recoveryLabel(kind: RecoveryKind, advanced: Boolean): String = when (kind) {
    RecoveryKind.RECEIVE -> if (advanced) "继续恢复已接收数据" else "继续恢复"
    RecoveryKind.RESUME -> if (advanced) "继续初始化同步空间" else "继续初始化"
    RecoveryKind.INITIALIZE -> if (advanced) stringResource(R.string.origread_sync_activate) else "重试"
}

/** 附近设备扫描入口。 */
@Composable
private fun SimpleLanHeader(state: SyncManagerState, actions: SyncSettingsPageActions) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("局域网设备", style = MaterialTheme.typography.titleMedium)
        TextButton(onClick = {
            actions.requestLocalNetworkPermission {
                if (!state.isLanRequested) actions.intents.toggleLan(true)
                actions.intents.scanLan()
            }
        }) { Text(if (state.isDiscovering) "搜索中…" else "重新扫描") }
    }
}

/** 已信任设备的快捷同步入口。 */
@Composable
private fun SimpleTrustedDeviceCard(device: SyncTrustedDeviceEntity, isSyncing: Boolean, onSync: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(device.displayName, style = MaterialTheme.typography.titleSmall)
                Text("${device.platform} · 已连接", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            OutlinedButton(onClick = onSync, enabled = !isSyncing, contentPadding = ButtonDefaults.TextButtonContentPadding) {
                Text(if (isSyncing) "同步中" else "同步")
            }
        }
    }
}

/** 未信任的发现结果仅提供显式配对入口。 */
@Composable
private fun SimpleNearbyPeerCard(peer: AndroidSyncDiscoveredPeer, actions: SyncSettingsPageActions) {
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(peer.displayName, style = MaterialTheme.typography.titleSmall)
                Text("附近设备", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
            }
            Button(onClick = { actions.intents.initiatePairing(peer.host, peer.port) }, contentPadding = ButtonDefaults.TextButtonContentPadding) {
                Text("连接")
            }
        }
    }
}

/** 空发现状态保留扫描进度和局域网说明。 */
@Composable
private fun EmptyNearbyDevicesCard(isDiscovering: Boolean) {
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            if (isDiscovering) CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
            Spacer(modifier = Modifier.width(if (isDiscovering) 12.dp else 0.dp))
            Column {
                Text(if (isDiscovering) "正在查找附近的 OrigRead 设备" else "暂未发现附近设备", style = MaterialTheme.typography.titleSmall)
                Text("请确保另一台设备与本机处于同一局域网。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
            }
        }
    }
}

/** 两种模式共用一次按空间筛选的查询；加载和失败都不等同于没有配置。 */
private fun LazyListScope.addCloudEndpointItems(model: SyncSettingsContentState, actions: SyncSettingsPageActions) {
    val settings = model.endpointSettings
    val endpoints = settings.endpoints
    if (!model.advancedMode) item { PaddingHeader("服务器同步") }
    when {
        settings.errorMessage != null -> item { SettingsReadFailure(settings.errorMessage, actions.intents::retrySettings) }
        endpoints == null -> item { CircularProgressIndicator(modifier = Modifier.padding(16.dp)) }
        model.advancedMode -> {
            item { AddCloudEndpointItem(actions, advanced = true) }
            items(endpoints, key = { it.endpointId }) { AdvancedCloudEndpointCard(it, model, actions) }
        }
        endpoints.isEmpty() -> item { AddCloudEndpointItem(actions, advanced = false) }
        else -> item { SimpleCloudEndpointCard(endpoints.first(), model.managerState, actions) }
    }
}

/** 添加云端点入口。 */
@Composable
private fun AddCloudEndpointItem(actions: SyncSettingsPageActions, advanced: Boolean) {
    SettingItem(
        title = if (advanced) stringResource(R.string.origread_sync_cloud_endpoint) else "配置同步服务器",
        desc = if (advanced) "配置自建 Durable Cloud 同步服务器" else "填写域名或静态 IP、端口和密钥即可",
        icon = Icons.Outlined.Add,
        onClick = { showCloudEndpointForm(actions, null) },
    )
}

/** 当前云端点地址及编辑、同步动作。 */
@Composable
private fun SimpleCloudEndpointCard(
    endpoint: AndroidSyncEndpointConfig,
    state: SyncManagerState,
    actions: SyncSettingsPageActions,
) {
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text("已连接同步服务器", style = MaterialTheme.typography.titleSmall)
            Spacer(modifier = Modifier.height(4.dp))
            Text(endpoint.baseUrl, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.outline)
            Spacer(modifier = Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = actions.intents::syncNow, enabled = !state.isSyncing) {
                    Text(if (state.isSyncing) "同步中…" else "立即同步")
                }
                OutlinedButton(onClick = { showCloudEndpointForm(actions, endpoint.endpointId) }) { Text("更改配置") }
            }
        }
    }
}

/** 简洁模式初始化失败提示。 */
@Composable
private fun SimpleSyncFailureCard(actions: SyncSettingsPageActions) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.25f)),
    ) {
        Row(modifier = Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("同步暂时不可用", style = MaterialTheme.typography.titleSmall)
                Text("可进入高级模式查看详细诊断信息。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
            }
            TextButton(onClick = { actions.localState.changeMode(true) }) { Text("查看详情") }
        }
    }
}

/** 高级模式展示身份、监听、发现、信任、端点和运行历史。 */
private fun LazyListScope.addAdvancedSettingsItems(model: SyncSettingsContentState, actions: SyncSettingsPageActions) {
    item { AdvancedIdentityCard(model, actions) }
    item { AdvancedLanListenerItem(model.managerState, actions) }
    item { AdvancedDiscoveryItem(model.managerState, actions) }
    items(model.managerState.discoveredPeers, key = { "advanced-peer-${it.deviceId}-${it.host}-${it.port}" }) {
        AdvancedDiscoveredPeerCard(it, model.managerState, actions)
    }
    item { AdvancedConnectionActions(actions) }
    addTrustedDeviceItems(model, actions)
    addCloudEndpointItems(model, actions)
    item { AdvancedSyncNowItem(model.managerState, actions) }
    addRunHistoryItems(model.page.history)
}

/** 本机身份摘要与生命周期对应的恢复动作。 */
@Composable
private fun AdvancedIdentityCard(model: SyncSettingsContentState, actions: SyncSettingsPageActions) {
    val state = model.managerState
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("本机身份", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                Text(PHASE_LABELS.getValue(state.phase), color = phaseColor(state.phase), style = MaterialTheme.typography.labelMedium)
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text("设备 ID: ${state.deviceId ?: "未初始化"}", style = MaterialTheme.typography.bodyMedium)
            Spacer(modifier = Modifier.height(4.dp))
            Text("同步空间: ${state.syncSpaceId ?: "未绑定"}", style = MaterialTheme.typography.bodyMedium)
            model.recovery?.let { IdentityRecoveryAction(it, model, actions.intents) }
            state.lastError?.takeIf { it.isNotBlank() }?.let { IdentityErrorText(it) }
        }
    }
}

/** STAGING 只续跑接收安装；本机捕获状态才重新进入原 Genesis 执行器。 */
@Composable
private fun IdentityRecoveryAction(recovery: SyncSettingsRecovery, model: SyncSettingsContentState, intents: SyncSettingsPageIntents) {
    Spacer(modifier = Modifier.height(12.dp))
    OutlinedButton(onClick = { recovery.start(intents, model.endpointSettings.scope) }, enabled = !recovery.busy) {
        if (recovery.busy) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
        Spacer(modifier = Modifier.width(if (recovery.busy) 8.dp else 0.dp))
        Text(recoveryLabel(recovery.kind, advanced = true))
    }
}

/** 身份错误留在身份卡片内，错误内容由管理器提供。 */
@Composable
private fun IdentityErrorText(error: String) {
    Spacer(modifier = Modifier.height(8.dp))
    Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

/** 局域网监听开关和运行状态。 */
@Composable
private fun AdvancedLanListenerItem(state: SyncManagerState, actions: SyncSettingsPageActions) {
    SettingItem(
        title = stringResource(R.string.origread_sync_lan_listener),
        desc = when {
            state.isLanEnabled -> "监听运行中，端口: ${state.lanPort}"
            state.isLanRequested -> "局域网同步已开启，当前因后台、权限或网络状态暂停监听"
            else -> stringResource(R.string.origread_sync_lan_listener_desc)
        },
        icon = Icons.Outlined.Lan,
        onClick = { actions.requestLocalNetworkPermission { actions.intents.toggleLan(!state.isLanRequested) } },
        action = {
            OrigReadSwitch(activated = state.isLanRequested) {
                actions.requestLocalNetworkPermission { actions.intents.toggleLan(!state.isLanRequested) }
            }
        },
    )
}

/** 局域网发现入口和当前扫描进度。 */
@Composable
private fun AdvancedDiscoveryItem(state: SyncManagerState, actions: SyncSettingsPageActions) {
    SettingItem(
        title = stringResource(R.string.origread_sync_discover),
        desc = if (state.isDiscovering) "正在扫描局域网..." else "发现局域网内的其他 OrigRead 节点",
        icon = Icons.Outlined.Devices,
        onClick = { actions.requestLocalNetworkPermission { actions.intents.scanLan() } },
        action = { if (state.isDiscovering) CircularProgressIndicator(modifier = Modifier.size(24.dp)) },
    )
}

/** 已发现设备卡片按当前信任状态提供同步或配对入口。 */
@Composable
private fun AdvancedDiscoveredPeerCard(peer: AndroidSyncDiscoveredPeer, state: SyncManagerState, actions: SyncSettingsPageActions) {
    val trusted = state.trustedDevices.any { it.deviceId == peer.deviceId && it.trustState == TRUSTED_STATE }
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(peer.displayName, style = MaterialTheme.typography.titleSmall)
                Text("地址: ${peer.host}:${peer.port}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
            }
            if (trusted) OutlinedButton(onClick = actions.intents::syncNow) { Text("立即同步") }
            else Button(onClick = { actions.intents.initiatePairing(peer.host, peer.port) }) { Text("发起配对") }
        }
    }
}

/** 手动连接和网络诊断入口。 */
@Composable
private fun AdvancedConnectionActions(actions: SyncSettingsPageActions) {
    Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(modifier = Modifier.weight(1f), onClick = { actions.localState.showManualConnectDialog = true }) {
            Icon(Icons.Outlined.Link, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("手动连接设备", style = MaterialTheme.typography.labelMedium)
        }
        OutlinedButton(modifier = Modifier.weight(1f), onClick = { actions.localState.showDiagnosticsDialog = true }) {
            Icon(Icons.Outlined.NetworkCheck, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("网络诊断", style = MaterialTheme.typography.labelMedium)
        }
    }
}

/** 可信设备区段仅在存在本地授权记录时出现。 */
private fun LazyListScope.addTrustedDeviceItems(model: SyncSettingsContentState, actions: SyncSettingsPageActions) {
    if (model.managerState.trustedDevices.isEmpty()) return
    item { PaddingHeader("配对设备") }
    items(model.managerState.trustedDevices, key = { "device-${it.deviceId}" }) { device ->
        val target = SyncSettingsDevice(model.endpointSettings.scope, device)
        val busy = SettingsAction.Device(device.id) in model.actionState.activeActions
        TrustedDeviceCard(target, busy, actions.intents)
    }
}

/** 可信设备卡片显示指纹、时间，并把撤销和遗忘动作交给 ViewModel。 */
@Composable
private fun TrustedDeviceCard(target: SyncSettingsDevice, busy: Boolean, intents: SyncSettingsPageIntents) {
    val device = target.device
    val revoked = device.trustState == REVOKED_STATE
    val pairedAt = SimpleDateFormat(PAIRED_TIME_PATTERN, Locale.getDefault()).format(Date(device.pairedAt))
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = if (revoked) MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f) else MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Row(modifier = Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            TrustedDeviceDetails(device, revoked, pairedAt)
            TrustedDeviceAction(target, busy, intents)
        }
    }
}

/** 可信设备标签、指纹和首次配对时间。 */
@Composable
private fun RowScope.TrustedDeviceDetails(device: SyncTrustedDeviceEntity, revoked: Boolean, pairedAt: String) {
    val status = when (device.trustState) {
        TRUSTED_STATE -> "已信任"
        REVOKED_STATE -> "已撤销"
        PENDING_PAIR_STATE -> "待重新配对"
        else -> device.trustState
    }
    Column(modifier = Modifier.weight(1f)) {
        Text(device.displayName, style = MaterialTheme.typography.titleSmall)
        Text(
            "[${device.platform}] $status",
            style = MaterialTheme.typography.labelSmall,
            color = if (revoked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary,
        )
        if (device.trustState == PENDING_PAIR_STATE) {
            Text("设备密钥已更换，请扫描附近设备或手动连接，重新核对配对码。", style = MaterialTheme.typography.bodySmall)
        }
        Text("指纹: ${device.fingerprint.take(FINGERPRINT_LABEL_LENGTH)}...", fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.outline)
        Text("配对时间: $pairedAt", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
    }
}

/** OWNER 撤销设备；已撤销记录只提供本机遗忘动作。 */
@Composable
private fun TrustedDeviceAction(target: SyncSettingsDevice, busy: Boolean, intents: SyncSettingsPageIntents) {
    if (target.device.trustState == REVOKED_STATE) FeedbackIconButton(
        enabled = !busy,
        imageVector = Icons.Outlined.Delete,
        contentDescription = "忘记",
        onClick = { intents.forgetTrustedDevice(target) },
    )
    else if (target.device.trustState == TRUSTED_STATE) OutlinedButton(
        enabled = !busy,
        onClick = { intents.revokeTrustedDevice(target) },
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
        contentPadding = ButtonDefaults.TextButtonContentPadding,
    ) { Text("撤销", style = MaterialTheme.typography.labelMedium) }
}

/** 云端点行只接受当前页面作用域下的删除意图。 */
@Composable
private fun AdvancedCloudEndpointCard(
    endpoint: AndroidSyncEndpointConfig,
    model: SyncSettingsContentState,
    actions: SyncSettingsPageActions,
) {
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(endpoint.baseUrl, style = MaterialTheme.typography.bodyMedium)
                Text("Space: ${endpoint.syncSpaceId}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
            }
            FeedbackIconButton(
                imageVector = Icons.Outlined.Delete,
                contentDescription = "删除端点",
                enabled = SettingsAction.Endpoint(endpoint.endpointId) !in model.actionState.activeActions,
                onClick = { actions.intents.removeEndpoint(endpoint.endpointId, model.endpointSettings.scope) },
            )
        }
    }
}

/** 高级模式立即同步入口及任务反馈。 */
@Composable
private fun AdvancedSyncNowItem(state: SyncManagerState, actions: SyncSettingsPageActions) {
    SettingItem(
        title = stringResource(R.string.origread_sync_now),
        desc = when {
            state.isSyncing -> "正在同步反熵..."
            state.lastSyncSummary != null -> "最近同步: 尝试 ${state.lastSyncSummary.attempted}，成功 ${state.lastSyncSummary.succeeded}"
            else -> "对所有已启用的端点立即触发同步"
        },
        icon = Icons.Outlined.Sync,
        onClick = actions.intents::syncNow,
        action = { if (state.isSyncing) CircularProgressIndicator(modifier = Modifier.size(24.dp)) },
    )
}

/** 运行历史按空间订阅，仅显示最近十条完整记录。 */
private fun LazyListScope.addRunHistoryItems(history: List<SyncRunHistoryEntity>) {
    if (history.isEmpty()) return
    item { PaddingHeader("同步运行历史") }
    items(history, key = { it.runId }) { SyncRunHistoryCard(it) }
}

/** 展示一次运行的阶段、计数、流量及真实错误。 */
@Composable
private fun SyncRunHistoryCard(run: SyncRunHistoryEntity) {
    val dateFormat = SimpleDateFormat(HISTORY_TIME_PATTERN, Locale.getDefault())
    val status = when (run.status) {
        SUCCESS_STATUS -> "成功"
        FAILURE_STATUS -> "失败"
        RUNNING_STATUS -> "进行中"
        else -> run.status
    }
    val background = if (run.status == FAILURE_STATUS) MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.25f)
    else MaterialTheme.colorScheme.surfaceContainerLow
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp), colors = CardDefaults.cardColors(containerColor = background)) {
        Column(modifier = Modifier.padding(12.dp)) {
            RunHistoryHeader(run, status, dateFormat)
            Spacer(modifier = Modifier.height(4.dp))
            Text("阶段: ${run.stage} · 重试: ${run.retryAttempt}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
            Text("操作 ↑${run.pushedOperations} ↓${run.pulledOperations} 应用 ${run.appliedOperations} 拒绝 ${run.rejectedOperations}", style = MaterialTheme.typography.bodySmall)
            Text("Blob ↑${formatSyncBytes(run.blobBytesSent)} ↓${formatSyncBytes(run.blobBytesReceived)}", style = MaterialTheme.typography.bodySmall)
            run.errorMessage?.takeIf { it.isNotBlank() }?.let {
                Text(listOfNotNull(run.errorCode, it).joinToString(": "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

/** 运行传输和结束状态的头部。 */
@Composable
private fun RunHistoryHeader(run: SyncRunHistoryEntity, status: String, dateFormat: SimpleDateFormat) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(listOfNotNull(run.transport, status).joinToString(" · "), style = MaterialTheme.typography.titleSmall)
        Text(dateFormat.format(Date(run.startedAt)), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
    }
}

/** 页面动作异常不被隐藏在 Manager 状态中，可由用户收起后重试。 */
private fun LazyListScope.addActionErrorItem(model: SyncSettingsContentState, actions: SyncSettingsPageActions) {
    val error = model.actionState.errorMessage ?: return
    item {
        Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(modifier = Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(error, modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = actions.intents::clearActionError) { Text("关闭") }
            }
        }
    }
}

/** 高级模式中点击列表条目后先记录 ID，弹窗保存时仍带当前账户作用域。 */
private fun showCloudEndpointForm(actions: SyncSettingsPageActions, endpointId: String?) {
    actions.localState.editingCloudEndpointId = endpointId
    actions.localState.showAddCloudDialog = true
}

/** 运行阶段只映射展示文案，不改变管理器的状态机。 */
private val PHASE_LABELS = mapOf(
    SyncStatusPhase.IDLE to "就绪",
    SyncStatusPhase.DISCOVERING to "扫描中",
    SyncStatusPhase.PAIRING to "配对中",
    SyncStatusPhase.WAITING_CONFIRMATION to "等待核对",
    SyncStatusPhase.AUTHORIZING to "授权中",
    SyncStatusPhase.CONNECTING to "正在连接",
    SyncStatusPhase.NEGOTIATING to "协商中",
    SyncStatusPhase.SYNCING_OPERATIONS to "同步操作集",
    SyncStatusPhase.SYNCING_SNAPSHOT to "同步快照",
    SyncStatusPhase.SYNCING_BLOBS to "传输媒体",
    SyncStatusPhase.APPLYING to "应用中",
    SyncStatusPhase.COMPLETED to "已完成",
    SyncStatusPhase.MORE_WORK to "本轮已完成，仍有内容待同步",
    SyncStatusPhase.AUTH_STABILITY_PENDING to "等待 OWNER 确认稳定历史",
    SyncStatusPhase.FAILED to "异常",
)

/** 失败状态使用错误色，其余阶段沿用强调色。 */
@Composable
private fun phaseColor(phase: SyncStatusPhase) = if (phase == SyncStatusPhase.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary

/** 分组标题。 */
@Composable
private fun PaddingHeader(title: String) {
    Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
}

/** 同步流量展示使用二进制单位。 */
private fun formatSyncBytes(value: Long): String = when {
    value >= MEBIBYTE -> String.format(Locale.US, "%.1f MiB", value / MEBIBYTE.toDouble())
    value >= KIBIBYTE -> String.format(Locale.US, "%.1f KiB", value / KIBIBYTE.toDouble())
    else -> "$value B"
}

/** 信任状态允许简洁模式显示已连接。 */
private const val TRUSTED_STATE = "TRUSTED"
/** 密钥变更需要重新核对设备，不能沿用原配对记录。 */
private const val PENDING_PAIR_STATE = "PROVISIONAL"
/** 已撤销状态只保留本机遗忘入口。 */
private const val REVOKED_STATE = "REVOKED"
/** 持久运行历史中的在途状态。 */
private const val RUNNING_STATUS = "RUNNING"
/** 持久运行历史中的成功状态。 */
private const val SUCCESS_STATUS = "SUCCEEDED"
/** 持久运行历史中的失败状态。 */
private const val FAILURE_STATUS = "FAILED"
/** 可信设备卡片展示的指纹前缀长度。 */
private const val FINGERPRINT_LABEL_LENGTH = 16
/** 同步历史开始时间的展示格式。 */
private const val HISTORY_TIME_PATTERN = "MM-dd HH:mm:ss"
/** 配对时间的展示格式。 */
private const val PAIRED_TIME_PATTERN = "MM-dd HH:mm"
/** 二进制 KiB 单位对应的字节数。 */
private const val KIBIBYTE = 1024L
/** 二进制 MiB 单位对应的字节数。 */
private const val MEBIBYTE = KIBIBYTE * KIBIBYTE
