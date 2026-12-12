package me.ash.reader.infrastructure.backup.webdav

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException

@HiltWorker
class WebDavAutoBackupWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParams: WorkerParameters,
    private val settingsRepository: WebDavBackupSettingsRepository,
    private val coordinator: WebDavBackupCoordinator,
) : CoroutineWorker(context, workerParams) {
    override suspend fun doWork(): Result {
        if (!settingsRepository.current().autoBackupEnabled) return Result.success()
        return try {
            coordinator.backupNow(
                trigger = WebDavBackupTrigger.AUTO,
                skipIfUnchanged = true,
                expectedConnectionGeneration = inputData.getLong(WebDavAutoBackupScheduler.KEY_CONNECTION_GENERATION, -1L),
                autoWorkSlot = inputData.getInt(WebDavAutoBackupScheduler.KEY_WORK_SLOT, 0),
                autoWorkId = id,
            )
            Result.success()
        } catch (error: Exception) {
            classifyAutoBackupFailure(error, runAttemptCount)
        }
    }
}

internal const val MAX_AUTO_RETRY_ATTEMPTS = 3

internal fun classifyAutoBackupFailure(error: Throwable, runAttemptCount: Int): Result = when {
    error is CancellationException -> throw error
    error is WebDavException && error.isRetryable && runAttemptCount < MAX_AUTO_RETRY_ATTEMPTS -> Result.retry()
    else -> Result.failure()
}
