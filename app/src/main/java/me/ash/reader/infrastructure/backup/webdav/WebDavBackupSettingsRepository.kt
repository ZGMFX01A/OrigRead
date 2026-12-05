package me.ash.reader.infrastructure.backup.webdav

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.GeneralSecurityException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.ash.reader.infrastructure.translation.SecureSecretStore

internal interface WebDavPasswordStore {
    fun read(): String?
    fun write(password: String)
    fun clear()
}

/** WebDAV 连接与备份状态留在本机，不进入可移植配置；密码只由 Keystore 加密存储。 */
@Singleton
class WebDavBackupSettingsRepository internal constructor(
    private val preferences: SharedPreferences,
    private val passwordStore: WebDavPasswordStore,
) {
    @Inject
    constructor(@ApplicationContext context: Context, secretStore: SecureSecretStore) : this(
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
        object : WebDavPasswordStore {
            override fun read(): String = secretStore.get(SECRET_KEY_PASSWORD)
            override fun write(password: String) = secretStore.put(SECRET_KEY_PASSWORD, password)
            override fun clear() = secretStore.remove(SECRET_KEY_PASSWORD)
        },
    )

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<WebDavBackupSettings> = _settings.asStateFlow()

    @Synchronized
    fun current(): WebDavBackupSettings = _settings.value

    @Synchronized
    fun readPassword(): WebDavPasswordReadResult = readStoredPassword().also { result ->
        _settings.value = current().withPasswordStatus(result)
    }

    /** 留空表示沿用现有密码；只有显式清除才会删除已保存的凭据。 */
    @Synchronized
    fun saveConnection(
        directoryUrl: String,
        username: String,
        newPassword: String?,
        clearPassword: Boolean = false,
        boundAccountId: Int? = current().boundAccountId,
    ) {
        val previous = current()
        val passwordChanged = !newPassword.isNullOrBlank() &&
            (readStoredPassword() as? WebDavPasswordReadResult.Present)?.password != newPassword
        val passwordStatus = when {
            clearPassword -> {
                passwordStore.clear()
                WebDavPasswordReadResult.Missing
            }
            !newPassword.isNullOrBlank() -> {
                passwordStore.write(newPassword)
                WebDavPasswordReadResult.Present(newPassword)
            }
            else -> null
        }
        val sameTarget = previous.directoryUrl == directoryUrl && previous.username == username &&
            previous.boundAccountId == boundAccountId && !clearPassword && !passwordChanged
        val updated = previous.copy(
            directoryUrl = directoryUrl,
            username = username,
            boundAccountId = boundAccountId,
        ).let { if (sameTarget) it else it.withInvalidatedConnection() }
        updateSettings { if (passwordStatus == null) updated else updated.withPasswordStatus(passwordStatus) }
    }

    @Synchronized
    fun setBoundAccountId(accountId: Int?) = updateSettings {
        if (it.boundAccountId == accountId) it
        else it.copy(boundAccountId = accountId).withInvalidatedConnection()
    }

    @Synchronized
    fun setAutoBackupEnabled(enabled: Boolean) = updateSettings {
        it.copy(autoBackupEnabled = enabled, hasPendingAutoBackup = enabled && it.hasPendingAutoBackup)
    }

    @Synchronized
    fun setPendingAutoBackup(pending: Boolean) = updateSettings {
        it.copy(hasPendingAutoBackup = pending && it.autoBackupEnabled)
    }

    @Synchronized
    fun markConnectionVerified(directoryUrl: String) = updateSettings {
        val target = if (it.directoryUrl == directoryUrl) it
            else it.copy(directoryUrl = directoryUrl).withInvalidatedConnection()
        target.copy(connectionVerifiedWrite = true, lastErrorMessage = null, lastErrorAtEpochMs = null)
    }

    @Synchronized
    fun invalidateWriteVerification() = updateSettings { it.copy(connectionVerifiedWrite = false) }

    @Synchronized
    internal fun currentAutoWorkSlot(): Int = preferences.getInt(KEY_AUTO_WORK_SLOT, 0)

    @Synchronized
    internal fun isCurrentAutoWork(id: UUID): Boolean =
        preferences.getString(KEY_AUTO_WORK_ID, null) == id.toString()

    @Synchronized
    internal fun recordScheduledAutoWork(id: UUID, slot: Int) {
        preferences.edit().putString(KEY_AUTO_WORK_ID, id.toString()).putInt(KEY_AUTO_WORK_SLOT, slot).apply()
    }

    @Synchronized
    internal fun invalidateScheduledAutoWork() {
        preferences.edit().remove(KEY_AUTO_WORK_ID).apply()
    }

    @Synchronized
    fun setAutoBackupWifiOnly(wifiOnly: Boolean) = updateSettings { it.copy(autoBackupWifiOnly = wifiOnly) }

    @Synchronized
    fun setAutoRetentionCount(count: Int) =
        updateSettings { it.copy(autoRetentionCount = count.coerceIn(AUTO_RETENTION_RANGE)) }

    @Synchronized
    fun recordBackupSuccess(epochMs: Long, trigger: WebDavBackupTrigger, contentHash: String) =
        updateSettings {
            it.copy(
                lastSuccessAtEpochMs = epochMs,
                lastSuccessTrigger = trigger,
                lastUploadedContentHash = contentHash,
                lastErrorMessage = null,
                lastErrorAtEpochMs = null,
            )
        }

    @Synchronized
    fun updateUploadedHashBaseline(contentHash: String) =
        updateSettings { it.copy(lastUploadedContentHash = contentHash) }

    @Synchronized
    fun recordBackupFailure(epochMs: Long, message: String) =
        updateSettings { it.copy(lastErrorMessage = message, lastErrorAtEpochMs = epochMs) }

    @Synchronized
    fun clearLastError() = updateSettings { it.copy(lastErrorMessage = null, lastErrorAtEpochMs = null) }

    @Synchronized
    fun clearConnection() {
        passwordStore.clear()
        updateSettings {
            it.withPasswordStatus(WebDavPasswordReadResult.Missing).copy(
                directoryUrl = "",
                username = "",
                autoBackupEnabled = false,
                hasPendingAutoBackup = false,
            ).withInvalidatedConnection()
        }
    }

    /** 成功、失败与去重基线均只描述当前备份目标。 */
    private fun WebDavBackupSettings.withInvalidatedConnection() = copy(
        connectionGeneration = connectionGeneration + 1,
        connectionVerifiedWrite = false,
        lastSuccessAtEpochMs = null,
        lastSuccessTrigger = null,
        lastErrorMessage = null,
        lastErrorAtEpochMs = null,
        lastUploadedContentHash = null,
    )

    private fun loadSettings(): WebDavBackupSettings {
        val values = preferences.all
        val installationId = values[KEY_INSTALLATION_ID] as? String ?: randomWebDavHex(8).also {
            preferences.edit().putString(KEY_INSTALLATION_ID, it).apply()
        }
        return WebDavBackupSettings(
            directoryUrl = (values[KEY_DIRECTORY_URL] as? String).orEmpty(),
            username = (values[KEY_USERNAME] as? String).orEmpty(),
            boundAccountId = values[KEY_BOUND_ACCOUNT_ID] as? Int,
            autoBackupEnabled = values[KEY_AUTO_ENABLED] == true,
            autoBackupWifiOnly = values[KEY_AUTO_WIFI_ONLY] == true,
            autoRetentionCount =
                (values[KEY_AUTO_RETENTION_COUNT] as? Int ?: DEFAULT_AUTO_RETENTION_COUNT).coerceIn(AUTO_RETENTION_RANGE),
            installationId = installationId,
            lastSuccessAtEpochMs = values[KEY_LAST_SUCCESS_AT] as? Long,
            lastSuccessTrigger = WebDavBackupTrigger.entries.firstOrNull { it.name == values[KEY_LAST_SUCCESS_TRIGGER] },
            lastErrorMessage = values[KEY_LAST_ERROR] as? String,
            lastErrorAtEpochMs = values[KEY_LAST_ERROR_AT] as? Long,
            lastUploadedContentHash = values[KEY_LAST_UPLOADED_HASH] as? String,
            hasPendingAutoBackup = values[KEY_PENDING_AUTO_BACKUP] == true,
            connectionGeneration = values[KEY_CONNECTION_GENERATION] as? Long ?: 0L,
            connectionVerifiedWrite = values[KEY_CONNECTION_VERIFIED_WRITE] == true,
        ).withPasswordStatus(readStoredPassword())
    }

    private fun readStoredPassword(): WebDavPasswordReadResult = try {
        val password = passwordStore.read()
        if (password.isNullOrBlank()) WebDavPasswordReadResult.Missing else WebDavPasswordReadResult.Present(password)
    } catch (error: GeneralSecurityException) {
        WebDavPasswordReadResult.Unreadable(error)
    } catch (error: RuntimeException) {
        // 包括损坏密文触发的 IllegalArgumentException；不吞掉 Error。
        WebDavPasswordReadResult.Unreadable(error)
    }

    private fun WebDavBackupSettings.withPasswordStatus(result: WebDavPasswordReadResult) =
        copy(
            hasPassword = result !is WebDavPasswordReadResult.Missing,
            passwordUnreadable = result is WebDavPasswordReadResult.Unreadable,
        )

    /** 由同步的公开入口调用，普通设置落盘后再发布状态。 */
    private fun updateSettings(transform: (WebDavBackupSettings) -> WebDavBackupSettings) {
        val updated = transform(current())
        preferences.edit()
            .putString(KEY_DIRECTORY_URL, updated.directoryUrl)
            .putString(KEY_USERNAME, updated.username)
            .putBoolean(KEY_AUTO_ENABLED, updated.autoBackupEnabled)
            .putBoolean(KEY_PENDING_AUTO_BACKUP, updated.hasPendingAutoBackup)
            .putLong(KEY_CONNECTION_GENERATION, updated.connectionGeneration)
            .putBoolean(KEY_CONNECTION_VERIFIED_WRITE, updated.connectionVerifiedWrite)
            .putBoolean(KEY_AUTO_WIFI_ONLY, updated.autoBackupWifiOnly)
            .putInt(KEY_AUTO_RETENTION_COUNT, updated.autoRetentionCount)
            .putString(KEY_LAST_SUCCESS_TRIGGER, updated.lastSuccessTrigger?.name)
            .putString(KEY_LAST_ERROR, updated.lastErrorMessage)
            .putString(KEY_LAST_UPLOADED_HASH, updated.lastUploadedContentHash)
            .apply {
                updated.boundAccountId?.let { putInt(KEY_BOUND_ACCOUNT_ID, it) } ?: remove(KEY_BOUND_ACCOUNT_ID)
                updated.lastSuccessAtEpochMs?.let { putLong(KEY_LAST_SUCCESS_AT, it) } ?: remove(KEY_LAST_SUCCESS_AT)
                updated.lastErrorAtEpochMs?.let { putLong(KEY_LAST_ERROR_AT, it) } ?: remove(KEY_LAST_ERROR_AT)
            }
            .apply()
        _settings.value = updated
    }

    private companion object {
        // 独立的私有偏好文件与加密密码键，均不属于可移植配置。
        const val PREFERENCES_NAME = "webdav_backup_settings"
        const val SECRET_KEY_PASSWORD = "webdav_backup_password"

        // 连接与本机安装标识。
        const val KEY_DIRECTORY_URL = "directory_url"
        const val KEY_USERNAME = "username"
        const val KEY_BOUND_ACCOUNT_ID = "bound_account_id"
        const val KEY_INSTALLATION_ID = "installation_id"

        // 自动备份偏好与可接受的保留份数。
        const val KEY_AUTO_ENABLED = "auto_enabled"
        const val KEY_PENDING_AUTO_BACKUP = "has_pending_auto_backup"
        const val KEY_AUTO_WORK_ID = "auto_work_id"
        const val KEY_AUTO_WORK_SLOT = "auto_work_slot"
        const val KEY_CONNECTION_GENERATION = "connection_generation"
        const val KEY_CONNECTION_VERIFIED_WRITE = "connection_verified_write"
        const val KEY_AUTO_WIFI_ONLY = "auto_wifi_only"
        const val KEY_AUTO_RETENTION_COUNT = "auto_retention_count"
        val AUTO_RETENTION_RANGE = 1..50

        // 备份健康状态与内容去重基线。
        const val KEY_LAST_SUCCESS_AT = "last_success_at"
        const val KEY_LAST_SUCCESS_TRIGGER = "last_success_trigger"
        const val KEY_LAST_ERROR = "last_error"
        const val KEY_LAST_ERROR_AT = "last_error_at"
        const val KEY_LAST_UPLOADED_HASH = "last_uploaded_hash"
    }
}
