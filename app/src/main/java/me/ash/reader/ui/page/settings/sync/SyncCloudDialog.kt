package me.ash.reader.ui.page.settings.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import me.ash.reader.R
import me.ash.reader.infrastructure.sync.core.AndroidSyncEndpointConfig
import me.ash.reader.infrastructure.sync.core.AndroidSyncSettingsScope
import me.ash.reader.infrastructure.sync.core.SyncCloudAddress

/** 新增、编辑都持有不可变的原账户和空间，账号切换会重建输入框。 */
internal data class SyncCloudForm(
    val scope: AndroidSyncSettingsScope,
    val endpoint: AndroidSyncEndpointConfig?,
    val saving: Boolean,
    val isOwner: Boolean = false,
) {
    val hasSpace get() = scope.syncSpaceId != null

    /** 仅最终规范化地址相同时恢复旧令牌，允许先清空地址再粘贴同址。 */
    fun savedToken(address: String?): String {
        if (endpoint == null || address == null) return ""
        return if (normalizedAddress(endpoint.baseUrl) == address) endpoint.accessToken.orEmpty() else ""
    }
}

/** 显式输入（包括清空）优先于已存令牌，新输入也不能随地址变更发送给另一代理。 */
private data class ProxyTokenEdit(val address: String?, val value: String) {
    fun forAddress(current: String?): String = if (current == address) value else ""
}

/** 地址由用户选择协议，提示明文传输的影响，不要求自建 NAS 配置域名或证书。 */
@Composable
internal fun SyncCloudDialog(form: SyncCloudForm, onSave: (SyncSettingsEndpointEdit) -> Unit, onDismiss: () -> Unit) {
    var url by remember(form.scope, form.endpoint) { mutableStateOf(form.endpoint?.baseUrl.orEmpty()) }
    var tokenEdit by remember(form.scope, form.endpoint) { mutableStateOf<ProxyTokenEdit?>(null) }
    val address = remember(url) { normalizedAddress(url) }
    var setupToken by remember(form.scope, form.isOwner, address) { mutableStateOf("") }
    val token = tokenEdit?.forAddress(address) ?: form.savedToken(address)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.origread_sync_server)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text(stringResource(R.string.origread_sync_server_address)) },
                    placeholder = { Text("http://192.168.1.10:18787") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                when {
                    !form.hasSpace -> Text(stringResource(R.string.origread_sync_space_required))
                    address == null && url.isNotBlank() -> Text(stringResource(R.string.origread_sync_invalid_address))
                    address?.startsWith("http://") == true -> Text(stringResource(R.string.origread_sync_http_warning))
                    else -> Text(stringResource(R.string.origread_sync_protocol_hint))
                }
                if (form.isOwner) {
                    TokenField(stringResource(R.string.origread_sync_setup_token), setupToken) { setupToken = it }
                    Text(stringResource(R.string.origread_sync_setup_hint))
                }
                TokenField(stringResource(R.string.origread_sync_proxy_token), token) { tokenEdit = ProxyTokenEdit(address, it) }
                Text(if (setupToken.isNotBlank() && token.isNotBlank())
                    stringResource(R.string.origread_sync_proxy_setup_hint)
                else stringResource(R.string.origread_sync_proxy_hint))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            TextButton(enabled = form.hasSpace && !form.saving && address != null, onClick = {
                val edit = SyncSettingsEndpointEdit(requireNotNull(address), token.trim(), setupToken.trim().ifEmpty { null })
                setupToken = ""
                onSave(edit)
            }) {
                Text(stringResource(R.string.origread_sync_save))
            }
        },
    )
}

/** 两类令牌均隐藏输入内容，不写入可恢复的界面状态。 */
@Composable
private fun TokenField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) },
        singleLine = true, visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth(),
    )
}

/** 地址被编辑到另一规范化目标时，让令牌随新输入明确归属。 */
private fun normalizedAddress(value: String): String? =
    try {
        SyncCloudAddress.normalize(value)
    } catch (_: IllegalArgumentException) {
        // 地址还在编辑时展示格式提示，保存与实际连接使用相同校验。
        null
    }
