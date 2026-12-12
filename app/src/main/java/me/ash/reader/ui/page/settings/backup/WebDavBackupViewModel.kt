package me.ash.reader.ui.page.settings.backup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.ash.reader.domain.service.AccountService
import me.ash.reader.infrastructure.backup.webdav.PendingWebDavRestore
import me.ash.reader.infrastructure.backup.webdav.WebDavBackupCoordinator
import me.ash.reader.infrastructure.backup.webdav.WebDavBackupExecutionResult
import me.ash.reader.infrastructure.backup.webdav.WebDavBackupSettingsRepository
import me.ash.reader.infrastructure.backup.webdav.WebDavConnectionTestResult
import me.ash.reader.infrastructure.backup.webdav.WebDavRemoteSnapshot
import me.ash.reader.infrastructure.di.IODispatcher

internal data class WebDavBackupUiState(
    val isWorking: Boolean = false,
    val connectionResult: WebDavConnectionTestResult? = null,
    val error: String? = null,
    val autoBackupError: String? = null,
    val showSnapshots: Boolean = false,
    val snapshots: List<WebDavRemoteSnapshot>? = null,
    val pendingRestore: PendingWebDavRestore? = null,
    val restoreAccountId: Int? = null,
)

@HiltViewModel
class WebDavBackupViewModel @Inject constructor(
    private val coordinator: WebDavBackupCoordinator,
    private val settingsRepository: WebDavBackupSettingsRepository,
    accountService: AccountService,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {
    val settings = settingsRepository.settings
    val accounts = accountService.getAccounts().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    private val _state = MutableStateFlow(WebDavBackupUiState())
    internal val state = _state.asStateFlow()

    fun resetConnectionResult() {
        _state.update { it.copy(connectionResult = null, error = null) }
    }

    fun saveConnection(
        directoryUrl: String,
        username: String,
        password: String,
        accountId: Int?,
        createDirectory: Boolean,
        onSaved: () -> Unit,
    ) {
        if (!createDirectory) resetConnectionResult()
        execute(operation = {
            if (createDirectory) coordinator.createRemoteDirectory(directoryUrl, username, password, accountId)
            else coordinator.saveAndTestConnection(directoryUrl, username, password, accountId)
        }) { result ->
            _state.update { it.copy(connectionResult = result) }
            onSaved()
        }
    }

    fun clearConnection(onCleared: () -> Unit) = execute(coordinator::clearConnection) {
        resetConnectionResult()
        onCleared()
    }

    fun setAutoBackupEnabled(enabled: Boolean, onEnabledScheduled: () -> Unit) =
        execute({ coordinator.setAutoBackupEnabled(enabled) }, autoBackupAction = true) {
            if (enabled) onEnabledScheduled()
        }

    fun setAutoBackupWifiOnly(wifiOnly: Boolean) =
        execute({ coordinator.setAutoBackupWifiOnly(wifiOnly) }, autoBackupAction = true) {}

    fun dismissBackupError() = settingsRepository.clearLastError()

    fun backupNow(onUploaded: (WebDavBackupExecutionResult.Uploaded) -> Unit) =
        execute({ coordinator.backupNow() }) { result ->
            if (result is WebDavBackupExecutionResult.Uploaded) onUploaded(result)
        }

    fun openSnapshots() {
        if (_state.value.isWorking) return
        _state.update { it.copy(showSnapshots = true) }
        refreshSnapshots()
    }

    fun closeSnapshots() {
        if (_state.value.isWorking) return
        _state.update { it.copy(showSnapshots = false, snapshots = null, error = null) }
    }

    fun refreshSnapshots() = execute(coordinator::listRemoteSnapshots) { snapshots ->
        _state.update { it.copy(snapshots = snapshots) }
    }

    fun inspectSnapshot(snapshot: WebDavRemoteSnapshot) = execute({
        coordinator.inspectRemoteSnapshot(snapshot) to coordinator.resolveDefaultRestoreAccountId()
    }) { (pending, targetAccountId) ->
        _state.update { it.copy(pendingRestore = pending, restoreAccountId = targetAccountId) }
    }

    fun selectRestoreAccount(id: Int) {
        _state.update { it.copy(restoreAccountId = id) }
    }

    fun dismissRestore() {
        if (_state.value.isWorking) return
        _state.update { it.copy(pendingRestore = null, restoreAccountId = null, error = null) }
    }

    fun restore(password: String, onRestored: (Int) -> Unit) {
        val pending = _state.value.pendingRestore ?: return
        val accountId = _state.value.restoreAccountId ?: return
        execute({ coordinator.restoreRemoteSnapshot(pending, password, accountId) }) { result ->
            _state.update {
                it.copy(pendingRestore = null, restoreAccountId = null, showSnapshots = false, snapshots = null)
            }
            onRestored(result.restoredSubscriptions)
        }
    }

    fun deleteSnapshot(fileName: String) = execute({ coordinator.deleteRemoteSnapshot(fileName) }) {
        _state.update { it.copy(snapshots = it.snapshots?.filterNot { snapshot -> snapshot.fileName == fileName }) }
    }

    /** 所有操作共用忙碌状态，取消不会被当作用户可见错误。 */
    private fun <T> execute(
        operation: suspend () -> T,
        autoBackupAction: Boolean = false,
        onSuccess: (T) -> Unit,
    ) {
        if (_state.value.isWorking) return
        _state.update { it.copy(isWorking = true, error = null, autoBackupError = null) }
        viewModelScope.launch {
            val result = try {
                Result.success(withContext(ioDispatcher) { operation() })
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Result.failure(error)
            } finally {
                _state.update { it.copy(isWorking = false) }
            }
            result.fold(
                onSuccess = onSuccess,
                onFailure = { error ->
                    _state.update {
                        val detail = error.message.orEmpty()
                        if (autoBackupAction) it.copy(autoBackupError = detail) else it.copy(error = detail)
                    }
                },
            )
        }
    }
}
