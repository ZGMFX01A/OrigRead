package me.ash.reader.ui.page.settings.backup

import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import java.text.DateFormat
import java.util.Date
import me.ash.reader.R
import me.ash.reader.domain.model.account.Account
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.infrastructure.backup.webdav.PendingWebDavRestore
import me.ash.reader.infrastructure.backup.webdav.WebDavBackupSettings
import me.ash.reader.infrastructure.backup.webdav.WebDavBackupTrigger
import me.ash.reader.infrastructure.backup.webdav.WebDavConnectionTestResult
import me.ash.reader.infrastructure.backup.webdav.WebDavRemoteSnapshot
import me.ash.reader.infrastructure.backup.webdav.WebDavSnapshotKind
import me.ash.reader.infrastructure.backup.webdav.canReusePassword
import me.ash.reader.ui.component.base.Banner
import me.ash.reader.ui.component.base.DisplayText
import me.ash.reader.ui.component.base.FeedbackIconButton
import me.ash.reader.ui.component.base.OrigReadScaffold
import me.ash.reader.ui.ext.collectAsStateValue
import me.ash.reader.ui.component.base.OrigReadSwitch
import me.ash.reader.ui.page.settings.SettingItem

@Composable
fun WebDavBackupPage(onBack: () -> Unit, viewModel: WebDavBackupViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val settings = viewModel.settings.collectAsStateValue()
    val state = viewModel.state.collectAsStateValue()
    val accounts = viewModel.accounts.collectAsStateValue()
    var directoryUrl by rememberSaveable(settings.directoryUrl) { mutableStateOf(settings.directoryUrl) }
    var username by rememberSaveable(settings.username) { mutableStateOf(settings.username) }
    var boundAccountId by rememberSaveable(settings.boundAccountId) { mutableStateOf(settings.boundAccountId) }
    // 密码草稿只在内存中，不进入可保存的界面状态，也不从设置回填。
    var password by remember { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }
    var snapshotToDelete by remember { mutableStateOf<WebDavRemoteSnapshot?>(null) }
    val readOnly = state.connectionResult is WebDavConnectionTestResult.ReadOnly
    val canReusePassword = settings.canReusePassword(directoryUrl, username)
    val boundAccountDeleted = boundAccountId != null && accounts.none { it.id == boundAccountId }
    val hasUnsavedChanges = directoryUrl != settings.directoryUrl || username != settings.username ||
        boundAccountId != settings.boundAccountId || password.isNotBlank()
    val connectionHint = webDavConnectionHint(settings)
        ?: if (hasUnsavedChanges) stringResource(R.string.webdav_backup_save_changes) else null
    val enabled = !state.isWorking

    fun save(createDirectory: Boolean) {
        viewModel.saveConnection(directoryUrl, username, password, boundAccountId, createDirectory) {
            val saved = viewModel.settings.value
            directoryUrl = saved.directoryUrl
            username = saved.username
            password = ""
        }
    }

    OrigReadScaffold(
        navigationIcon = {
            FeedbackIconButton(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = stringResource(R.string.back),
                onClick = onBack,
            )
        },
        content = {
            LazyColumn {
                item {
                    DisplayText(
                        text = stringResource(R.string.webdav_backup_title),
                        desc = stringResource(R.string.webdav_backup_desc),
                    )
                }
                item {
                    Banner(
                        title = stringResource(R.string.webdav_backup_privacy_title),
                        desc = stringResource(R.string.webdav_backup_privacy_desc),
                        descMaxLines = Int.MAX_VALUE,
                    )
                }
                item {
                    Column(
                        Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(stringResource(R.string.webdav_backup_connection), style = MaterialTheme.typography.titleMedium)
                        OutlinedTextField(
                            value = directoryUrl,
                            onValueChange = { directoryUrl = it; viewModel.resetConnectionResult() },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = enabled,
                            singleLine = true,
                            label = { Text(stringResource(R.string.webdav_backup_url)) },
                            supportingText = { Text(stringResource(R.string.webdav_backup_url_examples)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        )
                        OutlinedTextField(
                            value = username,
                            onValueChange = { username = it; viewModel.resetConnectionResult() },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = enabled,
                            singleLine = true,
                            label = { Text(stringResource(R.string.webdav_backup_username)) },
                        )
                        val unreadable = canReusePassword && settings.passwordUnreadable && password.isBlank()
                        val passwordPlaceholder = when {
                            canReusePassword && settings.hasPassword && !settings.passwordUnreadable ->
                                R.string.webdav_backup_password_saved
                            !canReusePassword && settings.username.isNotBlank() -> R.string.webdav_backup_password_reenter
                            else -> null
                        }
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it; viewModel.resetConnectionResult() },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = enabled,
                            singleLine = true,
                            isError = unreadable,
                            label = { Text(stringResource(R.string.webdav_backup_app_password)) },
                            placeholder = if (passwordPlaceholder != null) {
                                { Text(stringResource(passwordPlaceholder)) }
                            } else null,
                            supportingText = if (unreadable) {
                                { Text(stringResource(R.string.webdav_backup_password_unreadable)) }
                            } else null,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        )
                        if (accounts.size > 1) {
                            Text(stringResource(R.string.webdav_backup_bound_account), style = MaterialTheme.typography.labelLarge)
                            WebDavAccountPicker(
                                accounts = accounts,
                                selected = accounts.firstOrNull { it.id == boundAccountId },
                                enabled = enabled,
                                defaultLabel = stringResource(R.string.webdav_backup_account_default),
                                missingSelectionLabel = if (boundAccountDeleted) {
                                    stringResource(R.string.webdav_backup_bound_account_deleted)
                                } else null,
                            ) { boundAccountId = it }
                        }
                        Button(enabled = enabled, onClick = { save(false) }) {
                            Text(stringResource(R.string.webdav_backup_test))
                        }
                        if (settings.directoryUrl.isNotBlank() || settings.hasPassword) {
                            TextButton(enabled = enabled, onClick = { confirmClear = true }) {
                                Text(stringResource(R.string.webdav_backup_clear))
                            }
                        }
                        if (state.isWorking && !state.showSnapshots) LinearProgressIndicator(Modifier.fillMaxWidth())
                        state.connectionResult?.let {
                            ConnectionFeedback(it, enabled, onCreateDirectory = { save(true) })
                        }
                        if (!state.showSnapshots && state.error != null && settings.lastErrorMessage != state.error) {
                            WebDavError(R.string.webdav_backup_action_failed, state.error)
                        }
                    }
                }
                item {
                    Column(
                        Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(stringResource(R.string.webdav_backup_status), style = MaterialTheme.typography.titleMedium)
                        Text(
                            settings.lastSuccessAtEpochMs?.let { time ->
                                val trigger = when (settings.lastSuccessTrigger) {
                                    WebDavBackupTrigger.MANUAL -> stringResource(R.string.webdav_backup_manual)
                                    WebDavBackupTrigger.AUTO -> stringResource(R.string.webdav_backup_auto)
                                    null -> stringResource(R.string.unknown)
                                }
                                stringResource(R.string.webdav_backup_last_success, formatWebDavTime(time), trigger)
                            } ?: stringResource(R.string.webdav_backup_never),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        settings.lastErrorMessage?.let { error ->
                            val time = settings.lastErrorAtEpochMs?.let(::formatWebDavTime)
                                ?: stringResource(R.string.unknown)
                            Text(
                                stringResource(R.string.webdav_backup_last_error, time, error),
                                color = MaterialTheme.colorScheme.error,
                            )
                            TextButton(enabled = enabled, onClick = viewModel::dismissBackupError) {
                                Text(stringResource(R.string.webdav_backup_dismiss_error))
                            }
                        }
                    }
                }
                item {
                    SettingItem(
                        enabled = enabled && connectionHint == null && !readOnly,
                        title = stringResource(R.string.webdav_backup_now),
                        desc = connectionHint ?: if (readOnly) stringResource(R.string.webdav_backup_read_only)
                            else stringResource(R.string.webdav_backup_now_desc),
                        icon = Icons.Outlined.CloudUpload,
                        onClick = {
                            viewModel.backupNow { uploaded ->
                                val message = if (uploaded.usedFallbackDirectPut) R.string.webdav_backup_uploaded_direct
                                    else R.string.webdav_backup_uploaded
                                Toast.makeText(context, context.getString(message), Toast.LENGTH_LONG).show()
                            }
                        },
                    )
                }
                item {
                    SettingItem(
                        enabled = enabled && connectionHint == null,
                        title = stringResource(R.string.webdav_backup_manage),
                        desc = connectionHint ?: stringResource(R.string.webdav_backup_manage_desc),
                        icon = Icons.Outlined.Restore,
                        onClick = viewModel::openSnapshots,
                    )
                }
                item {
                    Text(
                        stringResource(R.string.webdav_backup_auto_section),
                        Modifier.padding(start = 24.dp, top = 16.dp, end = 24.dp, bottom = 4.dp),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                item {
                    val canToggle = enabled && (settings.autoBackupEnabled || (settings.connectionVerifiedWrite && connectionHint == null))
                    val toggle = {
                        viewModel.setAutoBackupEnabled(!settings.autoBackupEnabled) {
                            Toast.makeText(context, context.getString(R.string.webdav_backup_auto_scheduled), Toast.LENGTH_LONG).show()
                        }
                    }
                    SettingItem(
                        enabled = canToggle,
                        title = stringResource(R.string.webdav_backup_auto_enabled),
                        desc = when {
                            !settings.autoBackupEnabled && connectionHint != null -> connectionHint
                            !settings.connectionVerifiedWrite -> stringResource(R.string.webdav_backup_test_write_first)
                            else -> stringResource(R.string.webdav_backup_auto_debounce)
                        },
                        onClick = toggle,
                    ) {
                        OrigReadSwitch(activated = settings.autoBackupEnabled, enable = canToggle, onClick = toggle)
                    }
                }
                item {
                    val canToggle = enabled && settings.autoBackupEnabled
                    val toggle = { viewModel.setAutoBackupWifiOnly(!settings.autoBackupWifiOnly) }
                    SettingItem(
                        enabled = canToggle,
                        title = stringResource(R.string.webdav_backup_auto_wifi_only),
                        desc = stringResource(R.string.webdav_backup_auto_wifi_only_description),
                        onClick = toggle,
                    ) {
                        OrigReadSwitch(activated = settings.autoBackupWifiOnly, enable = canToggle, onClick = toggle)
                    }
                }
                item {
                    Column(
                        Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        state.autoBackupError?.let { WebDavError(R.string.webdav_backup_action_failed, it) }
                        Text(
                            stringResource(R.string.webdav_backup_auto_retention, settings.autoRetentionCount),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                item { Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars)) }
            }
        },
    )

    if (confirmClear) {
        WebDavConfirmDialog(
            title = stringResource(R.string.webdav_backup_clear),
            message = stringResource(R.string.webdav_backup_clear_confirm),
            action = stringResource(R.string.webdav_backup_clear),
            onDismiss = { confirmClear = false },
            onConfirm = {
                confirmClear = false
                viewModel.clearConnection {
                    directoryUrl = ""
                    username = ""
                    password = ""
                }
            },
        )
    }

    val pending = state.pendingRestore
    val deleting = snapshotToDelete
    when {
        pending != null -> key(pending.snapshot.fileName) {
            RestoreSnapshotDialog(
                pending = pending,
                accounts = accounts,
                state = state,
                onSelectAccount = viewModel::selectRestoreAccount,
                onDismiss = viewModel::dismissRestore,
                onRestore = { backupPassword ->
                    viewModel.restore(backupPassword) { count ->
                        Toast.makeText(
                            context,
                            context.getString(R.string.configuration_backup_restore_success, count),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                },
            )
        }
        deleting != null -> WebDavConfirmDialog(
            title = stringResource(R.string.webdav_backup_delete),
            message = stringResource(R.string.webdav_backup_delete_confirm, deleting.fileName),
            action = stringResource(R.string.webdav_backup_delete),
            onDismiss = { snapshotToDelete = null },
            onConfirm = {
                snapshotToDelete = null
                viewModel.deleteSnapshot(deleting.fileName)
            },
        )
        state.showSnapshots -> SnapshotListDialog(
            state = state,
            readOnly = readOnly,
            onDismiss = viewModel::closeSnapshots,
            onRefresh = viewModel::refreshSnapshots,
            onInspect = viewModel::inspectSnapshot,
            onDelete = { snapshotToDelete = it },
        )
    }
}

@Composable
private fun webDavConnectionHint(settings: WebDavBackupSettings): String? = when {
    settings.passwordUnreadable -> stringResource(R.string.webdav_backup_password_unreadable)
    settings.directoryUrl.isBlank() || settings.username.isBlank() || !settings.hasPassword ->
        stringResource(R.string.webdav_backup_complete_connection)
    else -> null
}

@Composable
private fun ConnectionFeedback(
    result: WebDavConnectionTestResult,
    enabled: Boolean,
    onCreateDirectory: () -> Unit,
) {
    when (result) {
        is WebDavConnectionTestResult.ReadWriteOk ->
            Text(stringResource(R.string.webdav_backup_read_write_ok), color = MaterialTheme.colorScheme.primary)
        is WebDavConnectionTestResult.ReadOnly ->
            Text(stringResource(R.string.webdav_backup_read_only), color = MaterialTheme.colorScheme.tertiary)
        is WebDavConnectionTestResult.DirectoryNotFound -> {
            Text(stringResource(R.string.webdav_backup_directory_missing), color = MaterialTheme.colorScheme.tertiary)
            OutlinedButton(enabled = enabled, onClick = onCreateDirectory) {
                Text(stringResource(R.string.webdav_backup_create_directory))
            }
        }
        is WebDavConnectionTestResult.NotADirectory ->
            Text(stringResource(R.string.webdav_backup_not_directory), color = MaterialTheme.colorScheme.error)
        is WebDavConnectionTestResult.AuthFailed ->
            WebDavError(R.string.webdav_backup_auth_failed, result.detail)
        is WebDavConnectionTestResult.Failed ->
            WebDavError(R.string.webdav_backup_connection_failed, result.detail)
    }
}

@Composable
private fun SnapshotListDialog(
    state: WebDavBackupUiState,
    readOnly: Boolean,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onInspect: (WebDavRemoteSnapshot) -> Unit,
    onDelete: (WebDavRemoteSnapshot) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.webdav_backup_snapshots)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.isWorking) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.error?.let { WebDavError(R.string.webdav_backup_action_failed, it) }
                val snapshots = state.snapshots
                if (snapshots?.isEmpty() == true) {
                    Text(stringResource(R.string.webdav_backup_snapshots_empty))
                } else if (!snapshots.isNullOrEmpty()) {
                    LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        items(snapshots, key = { it.fileName }) { snapshot ->
                            SnapshotRow(snapshot, !state.isWorking, readOnly, onInspect, onDelete)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !state.isWorking, onClick = onRefresh) {
                Text(stringResource(R.string.webdav_backup_refresh))
            }
        },
        dismissButton = {
            TextButton(enabled = !state.isWorking, onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun SnapshotRow(
    snapshot: WebDavRemoteSnapshot,
    enabled: Boolean,
    readOnly: Boolean,
    onInspect: (WebDavRemoteSnapshot) -> Unit,
    onDelete: (WebDavRemoteSnapshot) -> Unit,
) {
    val context = LocalContext.current
    val time = snapshot.createdAtEpochMs.takeIf { it != 0L }?.let(::formatWebDavTime)
        ?: stringResource(R.string.webdav_backup_unknown_time)
    val kind = stringResource(when (snapshot.kind) {
        WebDavSnapshotKind.MANUAL -> R.string.webdav_backup_manual
        WebDavSnapshotKind.AUTO -> R.string.webdav_backup_auto
        WebDavSnapshotKind.EXTERNAL -> R.string.webdav_backup_external
    })
    val device = stringResource(when {
        snapshot.isCurrentInstallation -> R.string.webdav_backup_this_device
        snapshot.installationId != null -> R.string.webdav_backup_other_device
        else -> R.string.webdav_backup_unknown_device
    })
    val size = snapshot.sizeBytes?.let { Formatter.formatFileSize(context, it) }
        ?: stringResource(R.string.webdav_backup_unknown_size)
    SettingItem(
        enabled = enabled,
        title = time,
        desc = stringResource(R.string.webdav_backup_snapshot_metadata, kind, device, size, snapshot.fileName),
        onClick = { onInspect(snapshot) },
        action = if (readOnly) null else {
            {
                FeedbackIconButton(
                    imageVector = Icons.Outlined.Delete,
                    contentDescription = stringResource(R.string.webdav_backup_delete),
                    enabled = enabled,
                    onClick = { onDelete(snapshot) },
                )
            }
        },
    )
}

@Composable
private fun RestoreSnapshotDialog(
    pending: PendingWebDavRestore,
    accounts: List<Account>,
    state: WebDavBackupUiState,
    onSelectAccount: (Int) -> Unit,
    onDismiss: () -> Unit,
    onRestore: (String) -> Unit,
) {
    var password by remember { mutableStateOf("") }
    val summary = pending.summary
    val target = accounts.firstOrNull { it.id == state.restoreAccountId }
    val enabled = !state.isWorking
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.configuration_backup_restore_confirm_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val time = summary.createdAtEpochMillis.takeIf { it > 0 }?.let(::formatWebDavTime)
                    ?: pending.snapshot.createdAtEpochMs.takeIf { it != 0L }?.let(::formatWebDavTime)
                    ?: stringResource(R.string.webdav_backup_unknown_time)
                Text(stringResource(R.string.webdav_backup_snapshot_time, time))
                Text(stringResource(
                    R.string.configuration_backup_restore_summary, summary.sourceVersion, summary.groupCount, summary.subscriptionCount,
                ))
                Text(stringResource(R.string.webdav_backup_restore_target), style = MaterialTheme.typography.titleSmall)
                if (accounts.size > 1) {
                    WebDavAccountPicker(accounts, target, enabled) { id -> id?.let(onSelectAccount) }
                } else {
                    Text(target?.let { webDavAccountLabel(it) } ?: stringResource(R.string.webdav_backup_choose_account))
                }
                if (target != null) {
                    val isLocal = target.type.id == AccountType.Local.id
                    Text(
                        stringResource(if (isLocal) R.string.configuration_backup_merge_notice else R.string.webdav_backup_restore_remote_warning),
                        color = if (isLocal) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    )
                }
                if (summary.containsEncryptedSecrets) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = enabled,
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        label = { Text(stringResource(R.string.configuration_backup_password)) },
                        supportingText = { Text(stringResource(R.string.configuration_backup_restore_password_desc)) },
                    )
                }
                state.error?.let { WebDavError(R.string.configuration_backup_restore_failed, it) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = enabled && target != null && (!summary.containsEncryptedSecrets || password.isNotEmpty()),
                onClick = { onRestore(password) },
            ) {
                if (state.isWorking) CircularProgressIndicator(Modifier.size(18.dp))
                else Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = {
            TextButton(enabled = enabled, onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun WebDavAccountPicker(
    accounts: List<Account>,
    selected: Account?,
    enabled: Boolean,
    defaultLabel: String? = null,
    missingSelectionLabel: String? = null,
    onSelect: (Int?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(enabled = enabled, onClick = { expanded = true }) {
            Text(selected?.let { webDavAccountLabel(it) } ?: missingSelectionLabel ?: defaultLabel ?: stringResource(R.string.webdav_backup_choose_account))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (defaultLabel != null) {
                DropdownMenuItem(
                    text = { Text(defaultLabel) },
                    onClick = { expanded = false; onSelect(null) },
                )
            }
            for (account in accounts) {
                DropdownMenuItem(
                    text = { Text(webDavAccountLabel(account)) },
                    onClick = { expanded = false; onSelect(account.id) },
                )
            }
        }
    }
}

@Composable
private fun webDavAccountLabel(account: Account): String =
    stringResource(R.string.webdav_backup_account_label, account.name, account.type.toDesc(LocalContext.current))

@Composable
private fun WebDavError(messageRes: Int, detail: String) {
    Text(
        text = if (detail.isBlank()) stringResource(R.string.webdav_backup_unexpected_error) else stringResource(messageRes, detail),
        color = MaterialTheme.colorScheme.error,
    )
}

@Composable
private fun WebDavConfirmDialog(
    title: String,
    message: String,
    action: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(action) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

internal fun formatWebDavTime(epochMs: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(epochMs))
