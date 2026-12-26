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

internal data class SyncCloudForm(
    val endpoint: AndroidSyncEndpointConfig?,
    val hasSpace: Boolean,
    val scope: AndroidSyncSettingsScope? = null,
)

/** 地址由用户选择协议，提示明文传输的影响，不要求自建 NAS 配置域名或证书。 */
@Composable
internal fun SyncCloudDialog(form: SyncCloudForm, onSave: (String, String) -> Unit, onDismiss: () -> Unit) {
    val formKey = form.scope to form.endpoint?.endpointId
    var url by remember(formKey, form.endpoint?.baseUrl) { mutableStateOf(form.endpoint?.baseUrl.orEmpty()) }
    var token by remember(formKey, form.endpoint?.baseUrl) { mutableStateOf(form.endpoint?.accessToken.orEmpty()) }
    val address = remember(url) {
        try {
            SyncCloudAddress.normalize(url)
        } catch (_: IllegalArgumentException) {
            // 地址还在编辑时仅展示格式提示，保存与实际连接使用相同校验。
            null
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("同步服务器") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { updated ->
                        if (normalizedAddress(updated) != normalizedAddress(url)) token = ""
                        url = updated
                    },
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
                    value = token, onValueChange = { token = it }, label = { Text("代理令牌（可选）") },
                    supportingText = { Text("请勿填写服务器初始化令牌。") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            TextButton(enabled = form.hasSpace && address != null, onClick = { onSave(requireNotNull(address), token.trim()) }) {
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
        null
    }
