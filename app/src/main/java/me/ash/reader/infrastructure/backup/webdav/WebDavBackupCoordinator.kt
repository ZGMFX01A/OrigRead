package me.ash.reader.infrastructure.backup.webdav

import androidx.work.WorkManager
import androidx.work.await
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ash.reader.domain.model.account.Account
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.domain.repository.AccountDao
import me.ash.reader.domain.service.AccountService
import me.ash.reader.domain.service.SyncWorker
import me.ash.reader.domain.service.WidgetUpdateWorker
import me.ash.reader.infrastructure.backup.ConfigurationBackupService
import me.ash.reader.infrastructure.backup.ConfigurationBackupSummary
import me.ash.reader.infrastructure.backup.ConfigurationRestoreResult
import me.ash.reader.infrastructure.backup.configurationTransferMutex
import me.ash.reader.infrastructure.preference.SyncIntervalPreference

sealed interface WebDavBackupExecutionResult {
    data class Uploaded(
        val fileName: String,
        val snapshotTimeEpochMs: Long,
        val usedFallbackDirectPut: Boolean,
    ) : WebDavBackupExecutionResult

    data object SkippedUnchanged : WebDavBackupExecutionResult
}

data class PendingWebDavRestore(
    val snapshot: WebDavRemoteSnapshot,
    val rawContent: String,
    val summary: ConfigurationBackupSummary,
) {
    override fun toString(): String = "PendingWebDavRestore"
}

/** 串行化本机的 WebDAV 操作，防止设置、远端操作和上传基线交错。 */
@Singleton
class WebDavBackupCoordinator internal constructor(
    private val settingsRepository: WebDavBackupSettingsRepository,
    private val client: WebDavClient,
    private val backupService: ConfigurationBackupService,
    private val accountService: AccountService,
    private val accountDao: AccountDao,
    private val scheduler: WebDavAutoBackupScheduler,
    // null 表示恢复后的同步方式是手动，需要取消周期任务。
    private val refreshPeriodicSync: (Account?) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Inject
    constructor(
        settingsRepository: WebDavBackupSettingsRepository,
        client: WebDavClient,
        backupService: ConfigurationBackupService,
        accountService: AccountService,
        accountDao: AccountDao,
        workManager: WorkManager,
        scheduler: WebDavAutoBackupScheduler,
    ) : this(settingsRepository, client, backupService, accountService, accountDao, scheduler, { account ->
        SyncWorker.migrateLegacyPeriodicWork(workManager)
        if (account == null) {
            SyncWorker.cancelPeriodicWork(workManager)
            WidgetUpdateWorker.cancelPeriodicWork(workManager)
        } else {
            SyncWorker.enqueuePeriodicWork(account = account, workManager = workManager)
            WidgetUpdateWorker.enqueuePeriodicWork(
                workManager = workManager,
                syncInterval = account.syncInterval,
                syncOnlyWhenCharging = account.syncOnlyWhenCharging,
                syncOnlyOnWiFi = account.syncOnlyOnWiFi,
            )
        }
    })

    private val operationMutex = Mutex()

    suspend fun resolveBackupAccountId(): Int {
        val boundId = settingsRepository.current().boundAccountId
        if (boundId != null) {
            if (accountDao.queryById(boundId) == null) {
                settingsRepository.invalidateWriteVerification()
                throw invalidConfig("已绑定的备份账户已删除，请重新选择备份账户")
            }
            return boundId
        }
        return accountDao.queryAll().firstOrNull { it.type.id == AccountType.Local.id }?.id
            ?: accountService.getCurrentAccountId()
    }

    suspend fun resolveDefaultRestoreAccountId(): Int {
        val currentId = accountService.getCurrentAccountId()
        val localAccounts = accountDao.queryAll().filter { it.type.id == AccountType.Local.id }
        return if (localAccounts.any { it.id == currentId }) currentId
        else localAccounts.firstOrNull()?.id ?: currentId
    }

    suspend fun saveAndTestConnection(
        directoryUrl: String,
        username: String,
        draftPassword: String?,
        boundAccountId: Int?,
    ): WebDavConnectionTestResult = operationMutex.withLock {
        val config = saveConnection(directoryUrl, username, draftPassword, boundAccountId)
        testConnection(config)
    }

    suspend fun createRemoteDirectory(
        directoryUrl: String,
        username: String,
        draftPassword: String?,
        boundAccountId: Int?,
    ): WebDavConnectionTestResult = operationMutex.withLock {
        val config = saveConnection(directoryUrl, username, draftPassword, boundAccountId)
        settingsRepository.invalidateWriteVerification()
        val createdUrl = trackingConnectionErrors { client.createDirectory(config) }
        testConnection(config.copy(directoryUrl = createdUrl.toString()))
    }

    suspend fun clearConnection(): Unit = operationMutex.withLock {
        settingsRepository.clearConnection()
        scheduler.cancelPending().await()
    }

    suspend fun setAutoBackupEnabled(enabled: Boolean): Unit = operationMutex.withLock {
        if (enabled) {
            if (!settingsRepository.current().connectionVerifiedWrite) {
                throw invalidConfig("请先测试连接并确认目录可写")
            }
            savedConnection()
            settingsRepository.setAutoBackupEnabled(true)
            scheduler.scheduleImmediate()
        } else {
            settingsRepository.setAutoBackupEnabled(false)
            scheduler.cancelPending().await()
        }
    }

    suspend fun setAutoBackupWifiOnly(wifiOnly: Boolean) = operationMutex.withLock {
        val settings = settingsRepository.current()
        if (settings.autoBackupWifiOnly != wifiOnly) {
            settingsRepository.setAutoBackupWifiOnly(wifiOnly)
            if (settings.autoBackupEnabled) scheduler.scheduleDebounced()
        }
    }

    suspend fun backupNow(
        trigger: WebDavBackupTrigger = WebDavBackupTrigger.MANUAL,
        skipIfUnchanged: Boolean = false,
        expectedConnectionGeneration: Long? = null,
        autoWorkSlot: Int = 0,
        autoWorkId: UUID? = null,
    ): WebDavBackupExecutionResult = operationMutex.withLock {
        val settings = settingsRepository.current()
        val automatic = trigger == WebDavBackupTrigger.AUTO
        if (automatic && (!settings.autoBackupEnabled || !settings.connectionVerifiedWrite ||
                (expectedConnectionGeneration != null && expectedConnectionGeneration != settings.connectionGeneration))
        ) {
            return@withLock WebDavBackupExecutionResult.SkippedUnchanged
        }

        if (automatic && !scheduler.beginAutoBackup(autoWorkSlot, autoWorkId)) {
            return@withLock WebDavBackupExecutionResult.SkippedUnchanged
        }
        try {
            val revision = scheduler.currentChangeRevision()
            val now = clock()
            val (config, uploaded) = try {
                val config = connectionConfig(settings.directoryUrl, settings.username)
                val rawJson = configurationTransferMutex.withLock {
                    backupService.exportBackup(accountId = resolveBackupAccountId(), includeSecrets = false)
                }
                val contentHash = WebDavContentFingerprint.compute(rawJson)
                if (skipIfUnchanged && contentHash == settings.lastUploadedContentHash) {
                    scheduler.acknowledgeBackup(revision)
                    return@withLock WebDavBackupExecutionResult.SkippedUnchanged
                }

                val fileName = WebDavSnapshotNaming.generateSnapshotFileName(now, trigger, settings.installationId)
                val upload = trackingConnectionErrors {
                    client.uploadSnapshot(config, fileName, rawJson.toByteArray(Charsets.UTF_8))
                }
                settingsRepository.recordBackupSuccess(now, trigger, contentHash)
                scheduler.acknowledgeBackup(revision)
                config to WebDavBackupExecutionResult.Uploaded(fileName, now, upload.usedFallbackDirectPut)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                settingsRepository.recordBackupFailure(now, error.message ?: "WebDAV 备份失败")
                throw error
            }

            cleanOrphanUploads(config, now)
            if (automatic) {
                pruneOldAutoSnapshots(config, settings.installationId, settings.autoRetentionCount)
            }
            uploaded
        } finally {
            if (automatic) scheduler.finishAutoBackup()
        }
    }

    suspend fun listRemoteSnapshots(): List<WebDavRemoteSnapshot> = operationMutex.withLock {
        val settings = settingsRepository.current()
        trackingConnectionErrors {
            client.listSnapshots(connectionConfig(settings.directoryUrl, settings.username), settings.installationId)
        }
    }

    suspend fun inspectRemoteSnapshot(snapshot: WebDavRemoteSnapshot): PendingWebDavRestore = operationMutex.withLock {
        val raw = trackingConnectionErrors { client.downloadSnapshot(savedConnection(), snapshot.fileName) }
        PendingWebDavRestore(snapshot, raw, backupService.inspectBackup(raw))
    }

    suspend fun restoreRemoteSnapshot(
        pending: PendingWebDavRestore,
        password: String = "",
        targetAccountId: Int,
    ): ConfigurationRestoreResult {
        val prepared = backupService.validateRestoreInput(pending.rawContent, password)
        return operationMutex.withLock {
            configurationTransferMutex.withLock {
                var hadPendingBeforeRestore = false
                try {
                    ConfigurationChangeNotifier.suppressWhile {
                        val (hadPending, cancellation) = scheduler.cancelPendingForRestore()
                        hadPendingBeforeRestore = hadPending
                        cancellation.await()
                        val result = backupService.restorePreparedBackup(prepared, targetAccountId)
                        if (targetAccountId == accountService.getCurrentAccountId()) {
                            accountDao.queryById(targetAccountId)?.let { account ->
                                // 只刷新周期任务，不执行账户的启动即同步策略。
                                refreshPeriodicSync(account.takeUnless { it.syncInterval.value == SyncIntervalPreference.Manually.value })
                            }
                        }
                        if (!hadPendingBeforeRestore) {
                            try {
                                val currentBackup = backupService.exportBackup(
                                    accountId = resolveBackupAccountId(), includeSecrets = false,
                                )
                                settingsRepository.updateUploadedHashBaseline(WebDavContentFingerprint.compute(currentBackup))
                            } catch (error: CancellationException) {
                                throw error
                            } catch (_: Exception) {
                                // 恢复已完成；基线仅用于下次备份去重。
                            }
                        }
                        result
                    }
                } finally {
                    if (hadPendingBeforeRestore) scheduler.scheduleDebounced()
                }
            }
        }
    }

    suspend fun deleteRemoteSnapshot(fileName: String) = operationMutex.withLock {
        trackingConnectionErrors { client.deleteFile(savedConnection(), fileName) }
    }

    private suspend inline fun <T> trackingConnectionErrors(block: () -> T): T = try {
        block()
    } catch (error: WebDavException) {
        if (error.category == WebDavErrorCategory.AUTH || error.category == WebDavErrorCategory.NOT_FOUND) {
            settingsRepository.invalidateWriteVerification()
        }
        throw error
    }

    private suspend fun cleanOrphanUploads(config: WebDavConnectionConfig, now: Long) {
        val orphans = try {
            trackingConnectionErrors { client.listOrphanTempFiles(config, olderThanEpochMs = now - 24 * 60 * 60 * 1000L) }
        } catch (_: WebDavException) {
            return
        }
        for (file in orphans) {
            try {
                trackingConnectionErrors { client.deleteFile(config, file) }
            } catch (_: WebDavException) {
                // 单个临时文件清理失败，不影响其他文件及已完成的备份。
            }
        }
    }

    private suspend fun pruneOldAutoSnapshots(
        config: WebDavConnectionConfig,
        installationId: String,
        retentionCount: Int,
    ) {
        val snapshots = try {
            trackingConnectionErrors { client.listSnapshotsForRetention(config, installationId) }
        } catch (_: WebDavException) {
            return
        }
        for (snapshot in WebDavSnapshotNaming.selectSnapshotsToPrune(snapshots, retentionCount)) {
            try {
                trackingConnectionErrors { client.deleteFile(config, snapshot.fileName) }
            } catch (_: WebDavException) {
                // 已成功上传；继续尝试清理其他本机自动快照。
            }
        }
    }

    private suspend fun testConnection(config: WebDavConnectionConfig): WebDavConnectionTestResult {
        settingsRepository.invalidateWriteVerification()
        val result = client.testConnection(config)
        if (result is WebDavConnectionTestResult.ReadWriteOk) {
            val saved = settingsRepository.current()
            if (result.normalizedUrl != saved.directoryUrl) scheduler.cancelPending().await()
            settingsRepository.markConnectionVerified(result.normalizedUrl)
            if (settingsRepository.current().hasPendingAutoBackup) scheduler.scheduleDebounced()
        }
        return result
    }

    private suspend fun saveConnection(
        directoryUrl: String,
        username: String,
        draftPassword: String?,
        boundAccountId: Int?,
    ): WebDavConnectionConfig {
        val previous = settingsRepository.current()
        if (draftPassword.isNullOrBlank() &&
            !previous.canReusePassword(directoryUrl, username, client::normalizeDirectoryUrl)
        ) {
            throw invalidConfig("更改服务器地址或用户名后，请重新输入应用密码")
        }
        val config = connectionConfig(directoryUrl, username, draftPassword)
        settingsRepository.saveConnection(config.directoryUrl, config.username, draftPassword, boundAccountId = boundAccountId)
        if (settingsRepository.current().connectionGeneration != previous.connectionGeneration) {
            scheduler.cancelPending().await()
        }
        return config
    }

    private fun savedConnection(): WebDavConnectionConfig = settingsRepository.current().let {
        connectionConfig(it.directoryUrl, it.username)
    }

    private fun connectionConfig(
        directoryUrl: String,
        username: String,
        draftPassword: String? = null,
    ): WebDavConnectionConfig {
        val normalizedUrl = client.normalizeDirectoryUrl(directoryUrl).toString()
        val normalizedUser = username.trim()
        if (normalizedUser.isBlank()) throw invalidConfig("请先填写 WebDAV 用户名")
        val password = draftPassword?.takeUnless(String::isBlank) ?: when (val result = settingsRepository.readPassword()) {
            is WebDavPasswordReadResult.Present -> result.password
            WebDavPasswordReadResult.Missing -> throw invalidConfig("请先填写 WebDAV 应用密码")
            is WebDavPasswordReadResult.Unreadable -> throw invalidConfig("已保存的 WebDAV 密码无法读取，请重新输入并保存")
        }
        return WebDavConnectionConfig(normalizedUrl, normalizedUser, password)
    }

    private fun invalidConfig(message: String) = WebDavException(WebDavErrorCategory.INVALID_CONFIG, null, message)
}
