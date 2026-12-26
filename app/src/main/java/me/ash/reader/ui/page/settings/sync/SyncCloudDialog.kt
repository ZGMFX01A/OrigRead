package me.ash.reader.ui.page.settings.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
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
internal fun SyncCloudDialog(form: SyncCloudForm, onSave: (String, String) -> Unit, onDismiss: () -> Unit) {
    var url by remember(form.scope, form.endpoint) { mutableStateOf(form.endpoint?.baseUrl.orEmpty()) }
    var tokenEdit by remember(form.scope, form.endpoint) { mutableStateOf<ProxyTokenEdit?>(null) }
    val address = remember(url) { normalizedAddress(url) }
    val token = tokenEdit?.forAddress(address) ?: form.savedToken(address)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("同步服务器") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("服务器地址") },
                    placeholder = { Text("http://192.168.1.10:18787") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                when {
                    !form.hasSpace -> Text("请先启用本地同步，或与已有空间的设备配对。")
                    address == null && url.isNotBlank() -> Text("请输入 HTTP 或 HTTPS 地址，不要包含账号、参数或片段。")
                    address?.startsWith("http://") == true -> Text("HTTP 不加密同步内容和代理令牌。公网建议使用 HTTPS。")
                    else -> Text("支持 HTTP 和 HTTPS。省略协议时使用 HTTPS。")
                }
                OutlinedTextField(
                    value = token,
                    onValueChange = { tokenEdit = ProxyTokenEdit(address, it) },
                    label = { Text("代理令牌（可选）") },
                    supportingText = { Text("请勿填写服务器初始化令牌。") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            TextButton(enabled = form.hasSpace && !form.saving && address != null, onClick = { onSave(requireNotNull(address), token.trim()) }) {
                Text("保存")
            }
        },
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
