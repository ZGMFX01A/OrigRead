package me.ash.reader.ui.page.settings.sync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import me.ash.reader.R
import me.ash.reader.infrastructure.sync.core.ActivePairingSession
import me.ash.reader.infrastructure.sync.core.LanNetworkDiagnostics

/** 页面级对话框入口只把当前状态和意图分发给独立表单。 */
@Composable
internal fun SyncSettingsDialogHost(model: SyncSettingsContentState, actions: SyncSettingsPageActions, context: Context) {
    PairingSessionDialogs(model, actions)
    if (actions.localState.showManualConnectDialog) ManualConnectionDialog(actions, model.actionState)
    if (actions.localState.showDiagnosticsDialog) NetworkDiagnosticsDialog(model.managerState.networkDiagnostics, actions)
    if (actions.localState.showAddCloudDialog) CloudEndpointDialog(model, actions)
    if (actions.localState.showPermissionRationaleDialog) NetworkPermissionDialog(context, actions)
}

/** 配对状态只决定确认验证码或等待对端这两种已有交互。 */
@Composable
private fun PairingSessionDialogs(model: SyncSettingsContentState, actions: SyncSettingsPageActions) {
    val session = model.managerState.activePairingSession ?: return
    when (session.status) {
        WAITING_CONFIRMATION -> PairingConfirmationDialog(session, model.advancedMode, actions)
        WAITING_PEER -> WaitingForPeerDialog(session, actions)
    }
}

/** 双端确认阶段展示 SAS、设备指纹和明确的确认/拒绝动作。 */
@Composable
private fun PairingConfirmationDialog(session: ActivePairingSession, advanced: Boolean, actions: SyncSettingsPageActions) {
    Dialog(onDismissRequest = { actions.intents.cancelPairing(session.sessionId, USER_CANCELLED) }) {
        Card(modifier = Modifier.fillMaxWidth().padding(16.dp), shape = RoundedCornerShape(16.dp)) {
            Column(modifier = Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                PairingDialogHeading()
                SasCode(session.sasCode)
                PairingPeerDetails(session, advanced)
                PairingDecisionButtons(session, actions)
            }
        }
    }
}

/** 安全验证提示与用户动作要求。 */
@Composable
private fun PairingDialogHeading() {
    androidx.compose.material3.Icon(Icons.Outlined.Security, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(36.dp))
    Spacer(modifier = Modifier.size(8.dp))
    Text("确认配对安全代码", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
    Spacer(modifier = Modifier.size(4.dp))
    Text(
        "请核对对方屏幕上的验证码与指纹是否一致",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.outline,
        textAlign = TextAlign.Center,
    )
    Spacer(modifier = Modifier.size(16.dp))
}

/** 用醒目的等宽文本显示双方需核对的短认证码。 */
@Composable
private fun SasCode(value: String) {
    Box(
        modifier = Modifier.clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.primaryContainer).padding(horizontal = 24.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(value, style = MaterialTheme.typography.headlineMedium.copy(letterSpacing = 4.sp, fontWeight = FontWeight.Bold), color = MaterialTheme.colorScheme.onPrimaryContainer, fontFamily = FontFamily.Monospace)
    }
    Spacer(modifier = Modifier.size(16.dp))
}

/** 高级模式显示双方指纹；简洁模式只说明正在连接的设备。 */
@Composable
private fun PairingPeerDetails(session: ActivePairingSession, advanced: Boolean) {
    Column(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.5f)).padding(12.dp),
    ) {
        Text(
            if (advanced) "对端设备: ${session.remoteDisplayName} (${session.remotePlatform})" else "正在连接 ${session.remoteDisplayName}",
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
        )
        if (advanced) PairingFingerprints(session)
    }
    Spacer(modifier = Modifier.size(20.dp))
}

/** 两端指纹在确认前完整展示。 */
@Composable
private fun PairingFingerprints(session: ActivePairingSession) {
    Spacer(modifier = Modifier.size(4.dp))
    Text("对端指纹: ${session.remoteFingerprint}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.outline)
    Spacer(modifier = Modifier.size(4.dp))
    Text("本机指纹: ${session.localFingerprint}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.outline)
}

/** 用户确认一致或明确拒绝不一致验证码。 */
@Composable
private fun PairingDecisionButtons(session: ActivePairingSession, actions: SyncSettingsPageActions) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(modifier = Modifier.weight(1f), onClick = { actions.intents.cancelPairing(session.sessionId, SAS_MISMATCH) }) {
            androidx.compose.material3.Icon(Icons.Outlined.Close, null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(4.dp))
            Text("不一致")
        }
        Button(modifier = Modifier.weight(1f), onClick = { actions.intents.confirmPairing(session.sessionId) }) {
            androidx.compose.material3.Icon(Icons.Outlined.Check, null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(4.dp))
            Text("确认一致")
        }
    }
}

/** 本机确认已经发送时显示对端确认结果和重试入口。 */
@Composable
private fun WaitingForPeerDialog(session: ActivePairingSession, actions: SyncSettingsPageActions) {
    Dialog(onDismissRequest = { actions.intents.cancelPairing(session.sessionId, USER_CANCELLED) }) {
        Card(modifier = Modifier.fillMaxWidth().padding(16.dp), shape = RoundedCornerShape(16.dp)) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text("等待对方完成配对确认", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.size(8.dp))
                PeerConfirmationStatus(session)
                WaitingForPeerActions(session, actions)
            }
        }
    }
}

/** 对端确认失败原因优先于等待中的常规说明。 */
@Composable
private fun PeerConfirmationStatus(session: ActivePairingSession) {
    val failure = session.failureMessage?.takeIf { it.isNotBlank() }
    Text(
        failure ?: "本机确认已发送；在双方确认且授权数据成功保存前，不会显示配对完成。",
        style = MaterialTheme.typography.bodySmall,
        color = if (failure == null) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.error,
    )
    Spacer(modifier = Modifier.size(16.dp))
}

/** 等待阶段允许取消或重新发送确认。 */
@Composable
private fun WaitingForPeerActions(session: ActivePairingSession, actions: SyncSettingsPageActions) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(modifier = Modifier.weight(1f), onClick = { actions.intents.cancelPairing(session.sessionId, USER_CANCELLED) }) { Text("取消") }
        Button(modifier = Modifier.weight(1f), onClick = { actions.intents.confirmPairing(session.sessionId) }) { Text("重试确认") }
    }
}

/** 手动连接的输入表单使用局部状态，页面关闭时随对话框一并销毁。 */
@Composable
private fun ManualConnectionDialog(actions: SyncSettingsPageActions, state: SyncSettingsActionState) {
    val form = remember { ManualConnectionForm() }
    Dialog(onDismissRequest = { actions.localState.showManualConnectDialog = false }) {
        Card(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                ManualConnectionHeading()
                ManualConnectionFields(form)
                ManualConnectionButtons(form, actions, state)
            }
        }
    }
}

/** 手动连接地址的用途说明。 */
@Composable
private fun ManualConnectionHeading() {
    Text("手动连接局域网设备", style = MaterialTheme.typography.titleMedium)
    Spacer(modifier = Modifier.size(4.dp))
    Text("当 mDNS 被防火墙或路由隔离时，可直接输入对端 IP / 主机名", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
    Spacer(modifier = Modifier.size(12.dp))
}

/** 主机、端口和可选设备备注。 */
@Composable
private fun ManualConnectionFields(form: ManualConnectionForm) {
    OutlinedTextField(value = form.host, onValueChange = { form.host = it }, label = { Text("IP 地址或主机名 (如 192.168.1.10)") }, modifier = Modifier.fillMaxWidth())
    Spacer(modifier = Modifier.size(8.dp))
    OutlinedTextField(
        value = form.port,
        onValueChange = { form.port = it },
        label = { Text("监听端口 (如 $DEFAULT_LAN_PORT)") },
        isError = form.parsedPort == null,
        supportingText = { if (form.parsedPort == null) Text("请输入 1 到 $MAX_LAN_PORT 之间的端口") },
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(modifier = Modifier.size(8.dp))
    OutlinedTextField(value = form.displayName, onValueChange = { form.displayName = it }, label = { Text("设备备注名称 (可选)") }, modifier = Modifier.fillMaxWidth())
}

/** 端口非法时明确提示，不把用户提交的地址静默换成默认端口。 */
@Composable
private fun ManualConnectionButtons(form: ManualConnectionForm, actions: SyncSettingsPageActions, state: SyncSettingsActionState) {
    val port = form.parsedPort
    val host = form.host.trim()
    val busy = port != null && SettingsAction.ManualConnection(host, port) in state.activeActions
    Spacer(modifier = Modifier.size(16.dp))
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { actions.localState.showManualConnectDialog = false }) { Text(stringResource(R.string.cancel)) }
        Button(
            enabled = host.isNotEmpty() && port != null && !busy,
            onClick = {
                val accepted = actions.intents.connectManual(host, requireNotNull(port), form.displayName.trim())
                if (accepted) actions.localState.showManualConnectDialog = false
            },
        ) { Text("探测并连接") }
    }
}

/** 手动连接表单值在对话框组合期间保持。 */
private class ManualConnectionForm {
    var host by mutableStateOf("")
    var port by mutableStateOf(DEFAULT_LAN_PORT.toString())
    val parsedPort get() = port.trim().toIntOrNull()?.takeIf { it in 1..MAX_LAN_PORT }
    var displayName by mutableStateOf("")
}

/** 网络诊断独立呈现当前网络接口、权限和 VPN 状态。 */
@Composable
private fun NetworkDiagnosticsDialog(diagnostics: LanNetworkDiagnostics?, actions: SyncSettingsPageActions) {
    Dialog(onDismissRequest = { actions.localState.showDiagnosticsDialog = false }) {
        Card(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("网络环境诊断", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.size(12.dp))
                NetworkDiagnosticsDetails(diagnostics)
                TextButton(modifier = Modifier.align(Alignment.End), onClick = { actions.localState.showDiagnosticsDialog = false }) { Text("关闭") }
            }
        }
    }
}

/** 展示管理器返回的诊断值，不自行探测或覆盖其结果。 */
@Composable
private fun NetworkDiagnosticsDetails(diagnostics: LanNetworkDiagnostics?) {
    if (diagnostics == null) {
        Text("尚未获取网络诊断信息")
        return
    }
    Text("网络连接类型: ${diagnostics.networkType}", style = MaterialTheme.typography.bodyMedium)
    Spacer(modifier = Modifier.size(4.dp))
    Text(
        "局域网权限 (ACCESS_LOCAL_NETWORK): ${if (diagnostics.hasLocalNetworkPermission) "已授权" else "被拒绝"}",
        style = MaterialTheme.typography.bodyMedium,
        color = if (diagnostics.hasLocalNetworkPermission) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
    )
    Spacer(modifier = Modifier.size(4.dp))
    Text("VPN 状态: ${if (diagnostics.isVpnActive) "激活中 (可能屏蔽组播发现)" else "未开启"}", style = MaterialTheme.typography.bodyMedium)
    Spacer(modifier = Modifier.size(4.dp))
    Text("主网络接口: ${diagnostics.selectedInterface ?: "无"}", style = MaterialTheme.typography.bodyMedium)
    Spacer(modifier = Modifier.size(4.dp))
    Text("本机 IPv4: ${diagnostics.ipv4Addresses.joinToString(", ").ifBlank { "无" }}", style = MaterialTheme.typography.bodyMedium)
    diagnostics.diagnosticMessage?.let { Text("诊断建议: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
}

/** 云端点编辑始终绑定当前页面的账号与空间快照。 */
@Composable
private fun CloudEndpointDialog(model: SyncSettingsContentState, actions: SyncSettingsPageActions) {
    val settings = model.endpointSettings
    val editingId = actions.localState.editingCloudEndpointId
    val endpoint = settings.endpoints?.firstOrNull { it.endpointId == editingId }
    val dismiss = { actions.localState.showAddCloudDialog = false }
    if (settings.endpoints == null || (editingId != null && endpoint == null)) {
        // 编辑期间端点被移除或读取失败时，不能把旧表单当作新增配置。
        AlertDialog(
            onDismissRequest = dismiss,
            text = { Text(settings.errorMessage ?: "原端点已不存在，请重新选择。") },
            confirmButton = { TextButton(onClick = dismiss) { Text("关闭") } },
        )
        return
    }
    SyncCloudDialog(
        SyncCloudForm(settings.scope, endpoint, SettingsAction.Endpoint(editingId) in model.actionState.activeActions),
        onSave = { url, token ->
            val accepted = actions.intents.saveEndpoint(SyncSettingsEndpointEdit(url, token), settings.scope, editingId)
            if (accepted) dismiss()
        },
        onDismiss = dismiss,
    )
}

/** 权限说明仅引导用户进入系统应用设置，不替代权限状态回读。 */
@Composable
private fun NetworkPermissionDialog(context: Context, actions: SyncSettingsPageActions) {
    Dialog(onDismissRequest = { actions.localState.showPermissionRationaleDialog = false }) {
        Card(modifier = Modifier.fillMaxWidth().padding(16.dp), shape = RoundedCornerShape(16.dp)) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text("需要局域网访问权限", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.size(8.dp))
                Text(
                    "Android 17+ 需要局域网访问权限（ACCESS_LOCAL_NETWORK）才能发现和连接局域网中的其他设备以完成多端同步。请在系统设置中授予该权限。",
                    style = MaterialTheme.typography.bodyMedium,
                )
                PermissionDialogButtons(context, actions)
            }
        }
    }
}

/** 关闭说明或打开应用权限页面。 */
@Composable
private fun PermissionDialogButtons(context: Context, actions: SyncSettingsPageActions) {
    Spacer(modifier = Modifier.size(16.dp))
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = { actions.localState.showPermissionRationaleDialog = false }) { Text(stringResource(R.string.cancel)) }
        Button(onClick = {
            actions.localState.showPermissionRationaleDialog = false
            openApplicationSettings(context)
        }) { Text("前往设置") }
    }
}

/** 直接打开当前应用的系统详情页，等待页面恢复后由生命周期刷新权限。 */
private fun openApplicationSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.fromParts("package", context.packageName, null)
    }
    context.startActivity(intent)
}

/** 等待本机用户核对的配对会话状态。 */
private const val WAITING_CONFIRMATION = "WAITING_CONFIRMATION"
/** 等待对端完成确认的配对会话状态。 */
private const val WAITING_PEER = "WAITING_PEER"
/** 用户主动关闭配对流程时的持久取消原因。 */
private const val USER_CANCELLED = "USER_CANCELLED"
/** 用户明确指出两端安全代码不一致时的原因。 */
private const val SAS_MISMATCH = "SAS_MISMATCH"
/** 手动连接表单沿用的 LAN 监听默认端口。 */
private const val DEFAULT_LAN_PORT = 8787
/** LAN 的 TLS 端口固定为引导端口加一，最大值与 SyncPairing.formatLanTlsUrl 一致。 */
private const val MAX_LAN_PORT = 65_534
