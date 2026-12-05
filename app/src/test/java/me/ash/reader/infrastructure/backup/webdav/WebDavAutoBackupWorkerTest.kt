package me.ash.reader.infrastructure.backup.webdav

import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

class WebDavAutoBackupWorkerTest {
    private val repository = mock<WebDavBackupSettingsRepository>()
    private val coordinator = mock<WebDavBackupCoordinator>()
    private val parameters = mock<WorkerParameters>()
    private val generation = 42L
    private val slot = 1
    private val workId = UUID.randomUUID()
    private val worker = WebDavAutoBackupWorker(mock(), parameters, repository, coordinator)

    @org.junit.Before
    fun stubWorkerInput() {
        whenever(parameters.id).thenReturn(workId)
        whenever(parameters.inputData).thenReturn(workDataOf(
            WebDavAutoBackupScheduler.KEY_CONNECTION_GENERATION to generation,
            WebDavAutoBackupScheduler.KEY_WORK_SLOT to slot,
        ))
    }
    private val disabled = WebDavBackupSettings(installationId = "deadbeef")
    private val enabled = disabled.copy(autoBackupEnabled = true)

    @Test
    fun disabledWorkReturnsSuccessWithoutCallingCoordinator() = runTest {
        whenever(repository.current()).thenReturn(disabled)
        assertEquals(Result.success(), worker.doWork())
        verifyNoInteractions(coordinator)
    }

    @Test
    fun uploadedSnapshotReturnsSuccess() = runTest {
        whenever(repository.current()).thenReturn(enabled)
        whenever(coordinator.backupNow(WebDavBackupTrigger.AUTO, true, generation, slot, workId))
            .thenReturn(WebDavBackupExecutionResult.Uploaded("snapshot.json", 1L, false))
        assertEquals(Result.success(), worker.doWork())
        verify(coordinator).backupNow(WebDavBackupTrigger.AUTO, true, generation, slot, workId)
    }

    @Test
    fun unchangedSnapshotReturnsSuccess() = runTest {
        whenever(repository.current()).thenReturn(enabled)
        whenever(coordinator.backupNow(WebDavBackupTrigger.AUTO, true, generation, slot, workId))
            .thenReturn(WebDavBackupExecutionResult.SkippedUnchanged)
        assertEquals(Result.success(), worker.doWork())
        verify(coordinator).backupNow(WebDavBackupTrigger.AUTO, true, generation, slot, workId)
    }

    @Test
    fun permanentAndUnknownFailuresDoNotRetry() {
        val failures = listOf(
            WebDavErrorCategory.AUTH to 401,
            WebDavErrorCategory.AUTH to 403,
            WebDavErrorCategory.NOT_FOUND to 404,
            WebDavErrorCategory.INVALID_CONFIG to null,
            WebDavErrorCategory.SECURITY_BLOCKED to null,
            WebDavErrorCategory.PAYLOAD_TOO_LARGE to null,
            WebDavErrorCategory.PROTOCOL to null,
        )
        failures.forEach { (category, code) ->
            assertEquals(Result.failure(), classifyAutoBackupFailure(WebDavException(category, code, "failure"), 0))
        }
        assertEquals(Result.failure(), classifyAutoBackupFailure(IllegalStateException("failure"), 0))
    }

    @Test
    fun transientFailuresRetryUntilAttemptLimit() {
        listOf(
            WebDavErrorCategory.NETWORK to null,
            WebDavErrorCategory.RATE_LIMITED to 429,
            WebDavErrorCategory.SERVER_ERROR to 500,
        ).forEach { (category, code) ->
            val error = WebDavException(category, code, "temporary failure")
            for (attempt in 0..2) assertEquals(Result.retry(), classifyAutoBackupFailure(error, attempt))
            assertEquals(Result.failure(), classifyAutoBackupFailure(error, 3))
        }
    }

    @Test
    fun cancellationPropagates() = runTest {
        whenever(repository.current()).thenReturn(enabled)
        val cancelled = CancellationException("work cancelled")
        whenever(coordinator.backupNow(WebDavBackupTrigger.AUTO, true, generation, slot, workId)).thenThrow(cancelled)
        assertSame(cancelled, runCatching { worker.doWork() }.exceptionOrNull())
    }
}
