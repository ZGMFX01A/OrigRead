package me.ash.reader.infrastructure.backup.webdav

import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import me.ash.reader.infrastructure.storage.SettingsTestEnvironment
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

class WebDavAutoBackupSchedulerTest {
    private val workManager = mock<WorkManager>()
    private val repository = mock<WebDavBackupSettingsRepository>()
    private val scheduler = WebDavAutoBackupScheduler(workManager, repository)
    private val configured = WebDavBackupSettings(
        installationId = "deadbeef", directoryUrl = "https://example.com/backup/",
        username = "alice", hasPassword = true, autoBackupEnabled = true,
        connectionVerifiedWrite = true, connectionGeneration = 42L,
    )

    @Test
    fun disabledOrIncompleteConnectionDoesNotEnqueue() {
        listOf(
            configured.copy(autoBackupEnabled = false),
            configured.copy(connectionVerifiedWrite = false),
            configured.copy(directoryUrl = ""),
            configured.copy(directoryUrl = "http://example.com"),
            configured.copy(username = ""),
            configured.copy(hasPassword = false),
            configured.copy(passwordUnreadable = true),
        ).forEach { settings ->
            whenever(repository.current()).thenReturn(settings)
            scheduler.onConfigurationChanged("pref:theme")
        }
        verifyNoInteractions(workManager)
    }

    @Test
    fun changesReplaceUniqueWorkWithDelayAndCurrentNetworkConstraint() {
        whenever(repository.current()).thenReturn(configured)
        scheduler.onConfigurationChanged("group_added")
        whenever(repository.current()).thenReturn(configured.copy(autoBackupWifiOnly = true))
        scheduler.onConfigurationChanged("feed_added")

        val requests = argumentCaptor<OneTimeWorkRequest>()
        verify(workManager, org.mockito.kotlin.times(2)).enqueueUniqueWork(
            eq(WebDavAutoBackupScheduler.UNIQUE_AUTO_BACKUP_WORK), eq(ExistingWorkPolicy.REPLACE), requests.capture(),
        )
        assertRequest(requests.firstValue, 30_000L, NetworkType.CONNECTED)
        assertRequest(requests.secondValue, 30_000L, NetworkType.UNMETERED)
    }

    @Test
    fun firstBackupHasNoDelayAndBothSlotsCanBeCancelledByTag() {
        whenever(repository.current()).thenReturn(configured.copy(autoBackupWifiOnly = true))
        scheduler.scheduleImmediate()
        scheduler.cancelPending()

        val request = argumentCaptor<OneTimeWorkRequest>()
        verify(workManager).enqueueUniqueWork(
            eq(WebDavAutoBackupScheduler.UNIQUE_AUTO_BACKUP_WORK), eq(ExistingWorkPolicy.REPLACE), request.capture(),
        )
        assertRequest(request.firstValue, 0L, NetworkType.UNMETERED)
        verify(workManager).cancelAllWorkByTag(WebDavAutoBackupScheduler.AUTO_BACKUP_TAG)
    }

    @Test
    fun changesDuringAutoBackupLeaveDirtyStateAndEnqueueOneFollowUpWithoutReplacingRunningSlot() {
        whenever(repository.current()).thenReturn(configured)
        scheduler.beginAutoBackup(0)
        val exportedRevision = scheduler.currentChangeRevision()
        scheduler.onConfigurationChanged("first")
        scheduler.onConfigurationChanged("second")
        scheduler.acknowledgeBackup(exportedRevision)
        verifyNoInteractions(workManager)
        verify(repository, org.mockito.kotlin.times(2)).setPendingAutoBackup(true)
        verify(repository, org.mockito.kotlin.never()).setPendingAutoBackup(false)

        scheduler.finishAutoBackup()
        val request = argumentCaptor<OneTimeWorkRequest>()
        verify(workManager).enqueueUniqueWork(
            eq(WebDavAutoBackupScheduler.FOLLOW_UP_AUTO_BACKUP_WORK), eq(ExistingWorkPolicy.REPLACE), request.capture(),
        )
        assertRequest(request.firstValue, 30_000L, NetworkType.CONNECTED)
        assertEquals(1, request.firstValue.workSpec.input.getInt(WebDavAutoBackupScheduler.KEY_WORK_SLOT, -1))

        scheduler.acknowledgeBackup(scheduler.currentChangeRevision())
        verify(repository).setPendingAutoBackup(false)
    }

    @Test
    fun processRestartReplacesQueuedFollowUpAndRejectsOldWorkWithStaleConstraints() {
        val preferences = SettingsTestEnvironment().preferences
        val passwordStore = WebDavBackupSettingsRepositoryTest.MemoryPasswordStore()
        val originalRepository = WebDavBackupSettingsRepository(preferences, passwordStore)
        originalRepository.saveConnection(configured.directoryUrl, configured.username, "secret")
        originalRepository.markConnectionVerified(configured.directoryUrl)
        originalRepository.setAutoBackupEnabled(true)
        val beforeRestart = WebDavAutoBackupScheduler(workManager, originalRepository)
        beforeRestart.beginAutoBackup(0)
        beforeRestart.onConfigurationChanged("changed during upload")
        beforeRestart.finishAutoBackup()

        val reloaded = WebDavBackupSettingsRepository(preferences, passwordStore)
        reloaded.setAutoBackupWifiOnly(true)
        val afterRestart = WebDavAutoBackupScheduler(workManager, reloaded)
        afterRestart.onConfigurationChanged("more changes")
        val requests = argumentCaptor<OneTimeWorkRequest>()
        verify(workManager, org.mockito.kotlin.times(2)).enqueueUniqueWork(
            eq(WebDavAutoBackupScheduler.FOLLOW_UP_AUTO_BACKUP_WORK), eq(ExistingWorkPolicy.REPLACE), requests.capture(),
        )
        assertEquals(NetworkType.CONNECTED, requests.firstValue.workSpec.constraints.requiredNetworkType)
        assertEquals(NetworkType.UNMETERED, requests.secondValue.workSpec.constraints.requiredNetworkType)
        assertFalse(afterRestart.beginAutoBackup(1, requests.firstValue.id))
        assertTrue(afterRestart.beginAutoBackup(1, requests.secondValue.id))
    }

    private fun assertRequest(request: OneTimeWorkRequest, delayMillis: Long, network: NetworkType) {
        assertEquals(delayMillis, request.workSpec.initialDelay)
        assertEquals(42L, request.workSpec.input.getLong(WebDavAutoBackupScheduler.KEY_CONNECTION_GENERATION, -1L))
        assertEquals(network, request.workSpec.constraints.requiredNetworkType)
        assertEquals(BackoffPolicy.EXPONENTIAL, request.workSpec.backoffPolicy)
        assertEquals(30_000L, request.workSpec.backoffDelayDuration)
        assertEquals(WebDavAutoBackupWorker::class.java.name, request.workSpec.workerClassName)
        assertTrue(WebDavAutoBackupScheduler.AUTO_BACKUP_TAG in request.tags)
    }
}
