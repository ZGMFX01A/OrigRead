package me.ash.reader.infrastructure.backup.webdav

import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.Operation
import androidx.work.WorkManager
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import me.ash.reader.domain.model.account.Account
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.domain.repository.AccountDao
import me.ash.reader.domain.service.AccountService
import me.ash.reader.infrastructure.backup.ConfigurationBackupService
import me.ash.reader.infrastructure.backup.ConfigurationBackupSummary
import me.ash.reader.infrastructure.backup.ConfigurationRestoreResult
import me.ash.reader.infrastructure.backup.PreparedConfigurationRestore
import me.ash.reader.infrastructure.backup.configurationTransferMutex
import me.ash.reader.infrastructure.preference.SyncIntervalPreference
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.spy
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class WebDavBackupCoordinatorTest {
    private val server = MockWebServer()
    private val service = mock<ConfigurationBackupService>()
    private val accounts = mock<AccountService>()
    private val dao = mock<AccountDao>()
    private val scheduled = mutableListOf<Account?>()
    private val preferences = WebDavBackupSettingsRepositoryTest.MemoryPreferences()
    private val passwordStore = WebDavBackupSettingsRepositoryTest.MemoryPasswordStore()
    private val repository = WebDavBackupSettingsRepository(preferences.store, passwordStore)
    private val scheduler = spy(WebDavAutoBackupScheduler(mock<WorkManager>(), repository))
    private val prepared = mock<PreparedConfigurationRestore>()
    private val now = 1_800_000_000_000L
    private val raw = """{"createdAtEpochMillis":1,"preferences":{"enabled":true}}"""
    private val hash = WebDavContentFingerprint.compute(raw)
    private val coordinator = WebDavBackupCoordinator(
        repository, WebDavClient(OkHttpClient(), allowInsecureHttpForTest = true), service, accounts, dao, scheduler,
        clock = { now }, refreshPeriodicSync = { scheduled.add(it) },
    )

    @Before
    fun setUp() = runTest {
        val cancellation = mock<ListenableFuture<Operation.State.SUCCESS>> {
            on { isDone }.thenReturn(true)
            on { get() }.thenReturn(Operation.SUCCESS)
        }
        val operation = mock<Operation> { on { result }.thenReturn(cancellation) }
        doReturn(operation).whenever(scheduler).cancelPending()
        server.start()
        repository.saveConnection(server.url("/backup/").toString(), "alice", "private-secret", boundAccountId = 7)
        whenever(accounts.getCurrentAccountId()).thenReturn(9)
        whenever(dao.queryById(7)).thenReturn(Account(id = 7, name = "Backup", type = AccountType.Local))
        whenever(service.exportBackup(7, false, "")).thenReturn(raw)
        whenever(service.validateRestoreInput(raw, "")).thenReturn(prepared)
        whenever(service.validateRestoreInput(raw, "pass")).thenReturn(prepared)
    }

    @After
    fun tearDown() {
        ConfigurationChangeNotifier.setListener(null)
        server.shutdown()
    }

    @Test
    fun uploadUsesBoundAccountAndPersistsSuccess() = runTest {
        enableVerifiedAutoBackup()
        repository.setPendingAutoBackup(true)
        repository.recordBackupFailure(1, "old failure")
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(201))
        // 清理临时文件失败不影响正式快照和结果。
        server.enqueue(MockResponse().setResponseCode(500))

        val result = coordinator.backupNow() as WebDavBackupExecutionResult.Uploaded

        verify(service).exportBackup(7, false, "")
        assertEquals(raw, server.takeRequest().body.readUtf8())
        assertEquals(server.url("/backup/${result.fileName}").toString(), server.takeRequest().getHeader("Destination"))
        assertEquals(now, result.snapshotTimeEpochMs)
        assertFalse(result.usedFallbackDirectPut)
        val saved = repository.current()
        assertEquals(now, saved.lastSuccessAtEpochMs)
        assertEquals(WebDavBackupTrigger.MANUAL, saved.lastSuccessTrigger)
        assertEquals(hash, saved.lastUploadedContentHash)
        assertNull(saved.lastErrorMessage)
        assertNull(saved.lastErrorAtEpochMs)
        assertFalse(saved.hasPendingAutoBackup)
    }

    @Test
    fun unchangedContentSkipsAllNetworkRequests() = runTest {
        enableVerifiedAutoBackup()
        repository.setPendingAutoBackup(true)
        repository.updateUploadedHashBaseline(hash)
        whenever(service.exportBackup(7, false, "")).thenReturn(raw.replace(":1", ":2"))

        assertEquals(WebDavBackupExecutionResult.SkippedUnchanged, coordinator.backupNow(skipIfUnchanged = true))
        assertEquals(0, server.requestCount)
        assertNull(repository.current().lastSuccessAtEpochMs)
        assertFalse(repository.current().hasPendingAutoBackup)
    }

    @Test
    fun uploadFailurePersistsSanitizedMessage() = runTest {
        enableVerifiedAutoBackup()
        server.enqueue(MockResponse().setResponseCode(403).setBody("Echo: private-secret"))
        server.enqueue(MockResponse().setResponseCode(204))

        expectFailure<WebDavException> { coordinator.backupNow() }

        assertEquals("WebDAV 权限不足（HTTP 403）", repository.current().lastErrorMessage)
        assertFalse(repository.current().connectionVerifiedWrite)
        assertEquals(now, repository.current().lastErrorAtEpochMs)
        assertNull(repository.current().lastSuccessAtEpochMs)
    }

    @Test
    fun cancellationPropagatesWithoutRecordingFailure() = runTest {
        repository.recordBackupFailure(1, "previous failure")
        val cancellation = CancellationException("cancelled")
        whenever(service.exportBackup(7, false, "")).thenThrow(cancellation)

        assertSame(cancellation, expectFailure<CancellationException> { coordinator.backupNow() })
        assertEquals("previous failure", repository.current().lastErrorMessage)
        assertEquals(1L, repository.current().lastErrorAtEpochMs)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun restorePassesTargetAndRefreshesBaselineAndCurrentAccountPeriodicWork() = runTest {
        val snapshot = WebDavRemoteSnapshot("external.json", "/backup/external.json", WebDavSnapshotKind.EXTERNAL, 0, null, null, null, false)
        val summary = ConfigurationBackupSummary("1.0", now, 0, 0, false)
        server.enqueue(MockResponse().setBody(raw))
        whenever(service.inspectBackup(raw)).thenReturn(summary)
        val pending = coordinator.inspectRemoteSnapshot(snapshot)
        assertEquals(summary, pending.summary)
        val restored = mock<ConfigurationRestoreResult>()
        val updated = Account(id = 9, name = "Current", type = AccountType.FreshRSS,
            syncInterval = SyncIntervalPreference.values.first { it != SyncIntervalPreference.Manually })
        val changes = mutableListOf<String>()
        ConfigurationChangeNotifier.setListener { changes.add(it) }
        whenever(service.restorePreparedBackup(prepared, 9)).thenAnswer {
            assertTrue(ConfigurationChangeNotifier.isSuppressed())
            ConfigurationChangeNotifier.notifyChanged("during restore")
            restored
        }
        whenever(dao.queryById(9)).thenReturn(updated)
        repository.updateUploadedHashBaseline("previous")

        assertSame(restored, coordinator.restoreRemoteSnapshot(pending, "pass", 9))
        inOrder(scheduler, service, dao) {
            verify(service).validateRestoreInput(raw, "pass")
            verify(scheduler).cancelPending()
            verify(service).restorePreparedBackup(prepared, 9)
            verify(dao).queryById(9)
        }
        assertEquals(hash, repository.current().lastUploadedContentHash)
        assertEquals(listOf(updated), scheduled)
        assertTrue(changes.isEmpty())
        assertFalse(ConfigurationChangeNotifier.isSuppressed())
        enableVerifiedAutoBackup()
        assertEquals(WebDavBackupExecutionResult.SkippedUnchanged, coordinator.backupNow(WebDavBackupTrigger.AUTO, true))
        assertEquals(1, server.requestCount) // 恢复预览的 GET，没有上传。

        whenever(dao.queryById(9)).thenReturn(updated.copy(syncInterval = SyncIntervalPreference.Manually))
        coordinator.restoreRemoteSnapshot(pending, targetAccountId = 9)
        assertEquals(listOf(updated, null), scheduled)

        whenever(service.restorePreparedBackup(prepared, 7)).thenReturn(restored)
        coordinator.restoreRemoteSnapshot(pending, targetAccountId = 7)
        assertEquals(listOf(updated, null), scheduled)
    }

    @Test
    fun enablingValidatesPasswordAndConnectionThenSchedulesImmediately() = runTest {
        repository.saveConnection("", "alice", null, clearPassword = true)
        assertEquals(WebDavErrorCategory.INVALID_CONFIG, expectFailure<WebDavException> {
            coordinator.setAutoBackupEnabled(true)
        }.category)
        repository.saveConnection(server.url("/backup/").toString(), "alice", null)
        assertEquals(WebDavErrorCategory.INVALID_CONFIG, expectFailure<WebDavException> {
            coordinator.setAutoBackupEnabled(true)
        }.category)
        assertFalse(repository.current().autoBackupEnabled)
        verifyNoInteractions(scheduler)

        repository.saveConnection(server.url("/backup/").toString(), "alice", "private-secret")
        assertEquals("请先测试连接并确认目录可写", expectFailure<WebDavException> {
            coordinator.setAutoBackupEnabled(true)
        }.message)
        repository.markConnectionVerified(repository.current().directoryUrl)
        coordinator.setAutoBackupEnabled(true)
        assertTrue(repository.current().autoBackupEnabled)
        verify(scheduler).scheduleImmediate()

        coordinator.setAutoBackupWifiOnly(true)
        assertTrue(repository.current().autoBackupWifiOnly)
        verify(scheduler).scheduleDebounced()
        coordinator.setAutoBackupEnabled(false)
        assertFalse(repository.current().autoBackupEnabled)
        coordinator.clearConnection()
        assertFalse(repository.current().hasPassword)
        verify(scheduler, times(2)).cancelPending()
    }

    @Test
    fun autoUploadOnlyPrunesOldAutomaticSnapshotsFromThisInstallation() = runTest {
        enableVerifiedAutoBackup()
        repository.setAutoRetentionCount(1)
        val installation = repository.current().installationId
        val other = if (installation == "deadbeef") "feedbeef" else "deadbeef"
        val oldest = WebDavSnapshotNaming.generateSnapshotFileName(now - 3_000, WebDavBackupTrigger.AUTO, installation)
        val older = WebDavSnapshotNaming.generateSnapshotFileName(now - 2_000, WebDavBackupTrigger.AUTO, installation)
        val latest = WebDavSnapshotNaming.generateSnapshotFileName(now, WebDavBackupTrigger.AUTO, installation)
        val manual = WebDavSnapshotNaming.generateSnapshotFileName(now - 3_000, WebDavBackupTrigger.MANUAL, installation)
        val foreign = WebDavSnapshotNaming.generateSnapshotFileName(now - 3_000, WebDavBackupTrigger.AUTO, other)
        server.enqueue(MockResponse().setResponseCode(201)) // PUT
        server.enqueue(MockResponse().setResponseCode(201)) // MOVE
        server.enqueue(MockResponse().setResponseCode(500)) // orphan scan
        val newerManualSnapshots = List(200) { index ->
            WebDavSnapshotNaming.generateSnapshotFileName(
                now + 1_000, WebDavBackupTrigger.MANUAL, installation, index.toString(16).padStart(6, '0'),
            )
        }
        server.enqueue(snapshotListing(oldest, latest, manual, older, foreign, "external.json", *newerManualSnapshots.toTypedArray()))
        server.enqueue(MockResponse().setResponseCode(403)) // 删除第一份失败仍继续。
        server.enqueue(MockResponse().setResponseCode(204))

        assertTrue(coordinator.backupNow(WebDavBackupTrigger.AUTO) is WebDavBackupExecutionResult.Uploaded)
        val requests = List(server.requestCount) { server.takeRequest() }
        assertEquals(listOf("/backup/$older", "/backup/$oldest"),
            requests.filter { it.method == "DELETE" }.map { it.path })
        assertEquals(now, repository.current().lastSuccessAtEpochMs)
        assertNull(repository.current().lastErrorMessage)
    }

    @Test
    fun autoRetentionListingFailureDoesNotInvalidateCompletedUpload() = runTest {
        enableVerifiedAutoBackup()
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(403))

        assertTrue(coordinator.backupNow(WebDavBackupTrigger.AUTO) is WebDavBackupExecutionResult.Uploaded)
        assertEquals(WebDavBackupTrigger.AUTO, repository.current().lastSuccessTrigger)
        assertNull(repository.current().lastErrorMessage)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun failedPreflightLeavesPendingWorkAndBaselineUntouched() = runTest {
        enableVerifiedAutoBackup()
        repository.setPendingAutoBackup(true)
        repository.updateUploadedHashBaseline("previous")
        val wrongPassword = IllegalArgumentException("wrong password")
        whenever(service.validateRestoreInput(raw, "wrong")).thenAnswer {
            assertFalse(ConfigurationChangeNotifier.isSuppressed())
            throw wrongPassword
        }
        assertSame(wrongPassword, expectFailure<IllegalArgumentException> {
            coordinator.restoreRemoteSnapshot(pendingRestore(), "wrong", 9)
        })
        verifyNoInteractions(scheduler)
        verify(service, never()).restorePreparedBackup(prepared, 9)
        assertTrue(repository.current().hasPendingAutoBackup)
        assertEquals("previous", repository.current().lastUploadedContentHash)
    }

    @Test
    fun failedCommitOnlyReschedulesExistingPendingWorkAfterSuppression() = runTest {
        enableVerifiedAutoBackup()
        val failure = IllegalStateException("restore rolled back")
        whenever(service.restorePreparedBackup(prepared, 9)).thenThrow(failure)
        doAnswer {
            assertFalse(ConfigurationChangeNotifier.isSuppressed())
            null
        }.whenever(scheduler).scheduleDebounced()

        assertSame(failure, expectFailure<IllegalStateException> {
            coordinator.restoreRemoteSnapshot(pendingRestore(), targetAccountId = 9)
        })
        verify(scheduler, never()).scheduleDebounced()

        repository.setPendingAutoBackup(true)
        assertSame(failure, expectFailure<IllegalStateException> {
            coordinator.restoreRemoteSnapshot(pendingRestore(), targetAccountId = 9)
        })
        verify(scheduler).scheduleDebounced()
        assertTrue(repository.current().hasPendingAutoBackup)
    }

    @Test
    fun successfulRestoreRetainsPreviousBaselineWhenLocalChangesAreWaitingToUpload() = runTest {
        enableVerifiedAutoBackup()
        repository.setPendingAutoBackup(true)
        repository.updateUploadedHashBaseline("previous")
        val restored = mock<ConfigurationRestoreResult>()
        whenever(service.restorePreparedBackup(prepared, 7)).thenReturn(restored)
        assertSame(restored, coordinator.restoreRemoteSnapshot(pendingRestore(), targetAccountId = 7))
        assertEquals("previous", repository.current().lastUploadedContentHash)
        assertTrue(repository.current().hasPendingAutoBackup)
        verify(scheduler).scheduleDebounced()
        verify(service, never()).exportBackup(7, false, "")
    }

    @Test
    fun blankPasswordCannotReadOldCredentialsOrContactDifferentOriginOrUsername() = runTest {
        val before = passwordStore.reads
        for ((url, user) in listOf(
            server.url("/backup/").toString() to "bob",
            server.url("/backup/").newBuilder().port(server.port + if (server.port == 65535) -1 else 1).build().toString() to "alice",
            server.url("/backup/").newBuilder().scheme("https").build().toString() to "alice",
            server.url("/backup/").newBuilder().host("different.example").build().toString() to "alice",
        )) {
            val error = expectFailure<WebDavException> { coordinator.saveAndTestConnection(url, user, " ", 7) }
            assertEquals(WebDavErrorCategory.INVALID_CONFIG, error.category)
            assertEquals("更改服务器地址或用户名后，请重新输入应用密码", error.message)
        }

        assertEquals(before, passwordStore.reads)
        assertEquals(0, server.requestCount)
        verifyNoInteractions(scheduler)

        server.enqueue(MockResponse().setResponseCode(404))
        val result = coordinator.saveAndTestConnection(server.url("/new-path/").toString(), " alice ", "", 7)
        assertTrue(result is WebDavConnectionTestResult.DirectoryNotFound)
        assertEquals("Basic YWxpY2U6cHJpdmF0ZS1zZWNyZXQ=", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun retargetingCancelsOldWorkRejectsStaleGenerationAndSavesWritableCanonicalUrl() = runTest {
        enableVerifiedAutoBackup()
        val generation = repository.current().connectionGeneration
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/canonical/"))
        server.enqueue(MockResponse().setResponseCode(207).setBody(
            """<multistatus xmlns="DAV:"><response><href>/canonical/</href><propstat><prop><resourcetype><collection/></resourcetype></prop><status>HTTP/1.1 200 OK</status></propstat></response></multistatus>"""
        ))
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(204))

        val result = coordinator.saveAndTestConnection(server.url("/new/").toString(), "alice", null, 7)
        assertEquals(WebDavConnectionTestResult.ReadWriteOk(server.url("/canonical/").toString()), result)
        assertEquals(server.url("/canonical/").toString(), repository.current().directoryUrl)
        assertTrue(repository.current().connectionVerifiedWrite)
        verify(scheduler, times(2)).cancelPending()

        assertEquals(WebDavBackupExecutionResult.SkippedUnchanged,
            coordinator.backupNow(WebDavBackupTrigger.AUTO, expectedConnectionGeneration = generation))
        verify(service, never()).exportBackup(7, false, "")
        assertEquals(4, server.requestCount)
    }

    @Test
    fun newUnverifiedTargetCannotUploadEvenWithCurrentGeneration() = runTest {
        enableVerifiedAutoBackup()
        server.enqueue(MockResponse().setResponseCode(404))
        coordinator.saveAndTestConnection(server.url("/new/").toString(), "alice", null, 7)
        val settings = repository.current()
        assertFalse(settings.connectionVerifiedWrite)
        assertEquals(WebDavBackupExecutionResult.SkippedUnchanged,
            coordinator.backupNow(WebDavBackupTrigger.AUTO, expectedConnectionGeneration = settings.connectionGeneration))
        verify(service, never()).exportBackup(7, false, "")
        verify(scheduler).cancelPending()
        assertEquals(1, server.requestCount)
    }

    @Test
    fun configurationChangeDuringUploadDoesNotReplaceWorkerOrClearPendingChange() = runTest {
        val url = "https://dav.example/backup/"
        repository.saveConnection(url, "alice", null, boundAccountId = 7)
        enableVerifiedAutoBackup()
        val workManager = mock<WorkManager>()
        val uploadScheduler = WebDavAutoBackupScheduler(workManager, repository)
        val client = mock<WebDavClient>()
        val uploading = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        whenever(client.normalizeDirectoryUrl(url)).thenReturn(url.toHttpUrl())
        whenever(client.listOrphanTempFiles(any(), any())).thenReturn(emptyList())
        whenever(client.listSnapshotsForRetention(any(), any())).thenReturn(emptyList())
        whenever(client.uploadSnapshot(any(), any(), any())).doSuspendableAnswer {
            uploading.complete(Unit)
            finish.await()
            WebDavUploadResult(usedFallbackDirectPut = false)
        }
        val uploader = WebDavBackupCoordinator(
            repository, client, service, accounts, dao, uploadScheduler,
            clock = { now }, refreshPeriodicSync = {},
        )
        val backup = async { uploader.backupNow(WebDavBackupTrigger.AUTO) }

        uploading.await()
        try {
            uploadScheduler.onConfigurationChanged("first change")
            uploadScheduler.onConfigurationChanged("second change")
            assertTrue(repository.current().hasPendingAutoBackup)
            verifyNoInteractions(workManager)
        } finally {
            finish.complete(Unit)
        }
        assertTrue(backup.await() is WebDavBackupExecutionResult.Uploaded)
        assertTrue(repository.current().hasPendingAutoBackup)
        verify(workManager).enqueueUniqueWork(
            eq(WebDavAutoBackupScheduler.FOLLOW_UP_AUTO_BACKUP_WORK), eq(ExistingWorkPolicy.REPLACE), any<OneTimeWorkRequest>(),
        )
    }

    @Test
    fun removedExplicitAccountDoesNotBackUpAnotherAccount() = runTest {
        enableVerifiedAutoBackup()
        whenever(dao.queryById(7)).thenReturn(null)
        val error = expectFailure<WebDavException> {
            coordinator.backupNow(WebDavBackupTrigger.AUTO)
        }
        assertEquals("已绑定的备份账户已删除，请重新选择备份账户", error.message)
        assertFalse(error.isRetryable)
        assertEquals(error.message, repository.current().lastErrorMessage)
        verify(accounts, never()).getCurrentAccountId()
        verify(dao, never()).queryAll()
        assertEquals(0, server.requestCount)
    }

    private fun pendingRestore() = PendingWebDavRestore(
        WebDavRemoteSnapshot("external.json", "/backup/external.json", WebDavSnapshotKind.EXTERNAL, 0, null, null, null, false),
        raw, ConfigurationBackupSummary("1.0", now, 0, 0, true),
    )

    private fun enableVerifiedAutoBackup() {
        repository.markConnectionVerified(repository.current().directoryUrl)
        repository.setAutoBackupEnabled(true)
    }

    @Test
    fun backupWaitsForEditionTransferBeforeCapturingConfiguration() = runTest {
        enableVerifiedAutoBackup()
        repository.updateUploadedHashBaseline(hash)
        val finishTransfer = CompletableDeferred<Unit>()
        val transfer = launch(start = CoroutineStart.UNDISPATCHED) {
            configurationTransferMutex.withLock { finishTransfer.await() }
        }
        val backup = async(start = CoroutineStart.UNDISPATCHED) {
            coordinator.backupNow(WebDavBackupTrigger.AUTO, skipIfUnchanged = true)
        }
        try {
            assertFalse(backup.isCompleted)
            verify(service, never()).exportBackup(7, false, "")
        } finally {
            finishTransfer.complete(Unit)
        }
        transfer.join()
        assertEquals(WebDavBackupExecutionResult.SkippedUnchanged, backup.await())
        assertEquals(0, server.requestCount)
    }

    private fun snapshotListing(vararg fileNames: String): MockResponse =
        MockResponse().setResponseCode(207).setBody(
            fileNames.joinToString("", "<multistatus xmlns=\"DAV:\">", "</multistatus>") { name ->
                "<response><href>/backup/$name</href><propstat><prop><resourcetype/></prop>" +
                    "<status>HTTP/1.1 200 OK</status></propstat></response>"
            },
        )

    private suspend inline fun <reified T : Exception> expectFailure(operation: () -> Unit): T {
        try {
            operation()
        } catch (error: Exception) {
            if (error is T) return error
            throw error
        }
        throw AssertionError("Expected ${T::class.simpleName}")
    }
}
