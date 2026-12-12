package me.ash.reader.infrastructure.backup.webdav

import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class WebDavAutoBackupScheduler @Inject internal constructor(
    private val workManager: WorkManager,
    private val settingsRepository: WebDavBackupSettingsRepository,
) {
    private var running = false
    private var pendingFollowUp = false
    private var nextSlot: Int? = null
    private var changeRevision = 0L

    @Suppress("UNUSED_PARAMETER")
    @Synchronized
    fun onConfigurationChanged(reason: String) {
        if (ConfigurationChangeNotifier.isSuppressed() || !settingsRepository.current().autoBackupEnabled) return
        changeRevision++
        settingsRepository.setPendingAutoBackup(true)
        scheduleDebounced()
    }

    fun scheduleDebounced() = schedule(DEBOUNCE_DELAY_SECONDS)

    fun scheduleImmediate() = schedule(0)

    @Synchronized
    fun cancelPending(): Operation {
        settingsRepository.invalidateScheduledAutoWork()
        return workManager.cancelAllWorkByTag(AUTO_BACKUP_TAG)
    }

    /** Capture pending state under the same monitor as configuration-change scheduling. */
    @Synchronized
    internal fun cancelPendingForRestore() =
        settingsRepository.current().hasPendingAutoBackup to cancelPending()

    @Synchronized
    internal fun beginAutoBackup(slot: Int, workId: UUID? = null): Boolean {
        if (workId != null && !settingsRepository.isCurrentAutoWork(workId)) return false
        running = true
        // The current Worker has not returned its result when finishAutoBackup runs.
        // REPLACE in the other slot cannot cancel that Worker.
        nextSlot = 1 - slot
        return true
    }

    @Synchronized
    fun finishAutoBackup() {
        running = false
        if (pendingFollowUp) {
            pendingFollowUp = false
            scheduleDebounced()
        }
    }

    @Synchronized
    fun currentChangeRevision(): Long = changeRevision

    @Synchronized
    fun acknowledgeBackup(revision: Long) {
        if (revision == changeRevision) settingsRepository.setPendingAutoBackup(false)
    }

    @Synchronized
    private fun schedule(delaySeconds: Long) {
        val settings = settingsRepository.current()
        if (!settings.autoBackupEnabled || !settings.connectionVerifiedWrite || !isConnectionReady(settings)) return
        if (running) {
            pendingFollowUp = true
            return
        }
        val slot = nextSlot ?: settingsRepository.currentAutoWorkSlot()
        val networkType = if (settings.autoBackupWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        val request = OneTimeWorkRequestBuilder<WebDavAutoBackupWorker>()
            .setInputData(workDataOf(
                KEY_CONNECTION_GENERATION to settings.connectionGeneration,
                KEY_WORK_SLOT to slot,
            ))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(networkType).build())
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_DELAY_SECONDS, TimeUnit.SECONDS)
            .addTag(AUTO_BACKUP_TAG)
            .build()
        val name = if (slot == 0) UNIQUE_AUTO_BACKUP_WORK else FOLLOW_UP_AUTO_BACKUP_WORK
        // Persist the current request before enqueueing so a replaced or retried Worker
        // cannot start with stale constraints, even after the process restarts.
        settingsRepository.recordScheduledAutoWork(request.id, slot)
        workManager.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, request)
    }

    companion object {
        /** 待执行的防抖任务按槽位替换，不替换正在收尾的 Worker。 */
        const val UNIQUE_AUTO_BACKUP_WORK = "WEBDAV_AUTO_BACKUP_WORK"

        internal const val FOLLOW_UP_AUTO_BACKUP_WORK = "WEBDAV_AUTO_BACKUP_FOLLOW_UP"
        internal const val KEY_CONNECTION_GENERATION = "connection_generation"
        internal const val KEY_WORK_SLOT = "work_slot"

        /** 用于标识 WebDAV 自动备份任务。 */
        const val AUTO_BACKUP_TAG = "WEBDAV_AUTO_BACKUP_TAG"

        /** 连续修改合并：最后一次修改后至少等待 30 秒，不保证准点执行。 */
        const val DEBOUNCE_DELAY_SECONDS = 30L

        /** 可重试错误的指数退避起点。 */
        const val BACKOFF_DELAY_SECONDS = 30L
    }
}

internal fun isConnectionReady(settings: WebDavBackupSettings): Boolean {
    if (settings.username.isBlank() || !settings.hasPassword || settings.passwordUnreadable) return false
    return try {
        normalizeWebDavDirectoryUrl(settings.directoryUrl)
        true
    } catch (_: WebDavException) {
        false
    }
}
