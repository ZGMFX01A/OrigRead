package me.ash.reader.infrastructure.backup.webdav

import android.content.Context
import android.content.SharedPreferences
import java.security.GeneralSecurityException
import me.ash.reader.infrastructure.translation.SecureSecretStore
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class WebDavBackupSettingsRepositoryTest {
    private val preferences = MemoryPreferences()
    private val secrets = MemoryPasswordStore()

    @Test
    fun normalSettingsUseDedicatedPreferencesAndPasswordUsesSecureStore() {
        val context = mock<Context>()
        val secureStore = mock<SecureSecretStore>()
        whenever(context.getSharedPreferences("webdav_backup_settings", Context.MODE_PRIVATE)).thenReturn(preferences.store)
        whenever(secureStore.get("webdav_backup_password")).thenReturn("")
        val repository = WebDavBackupSettingsRepository(context, secureStore)

        repository.saveConnection("https://dav.example/backup/", "alice", "private-password")

        verify(context).getSharedPreferences("webdav_backup_settings", Context.MODE_PRIVATE)
        verify(secureStore).put("webdav_backup_password", "private-password")
        assertFalse(preferences.values.containsValue("private-password"))
    }

    @Test
    fun savedPasswordAndInstallationSurviveConnectionEditsAndRepositoryRecreation() {
        val repository = repository()
        val installationId = repository.current().installationId
        assertTrue(installationId.matches(Regex("[0-9a-f]{8}")))
        assertEquals(10, repository.current().autoRetentionCount)
        repository.saveConnection("https://example.com/dav/", "old", "secret", boundAccountId = 7)
        repository.saveConnection("https://example.com/dav/", "new", null)
        repository.saveConnection("https://example.com/dav/", "new", "  ")
        repository.setAutoBackupEnabled(true)
        repository.setAutoBackupWifiOnly(true)
        repository.setAutoRetentionCount(999)
        repository.recordBackupFailure(11, "failed")

        val reopened = repository()
        assertEquals(repository.current(), reopened.current())
        assertEquals(installationId, reopened.current().installationId)
        assertEquals("new", reopened.current().username)
        assertEquals(7, reopened.current().boundAccountId)
        assertEquals(50, reopened.current().autoRetentionCount)
        assertEquals(WebDavPasswordReadResult.Present("secret"), reopened.readPassword())

        reopened.clearConnection()
        val cleared = repository().current()
        assertEquals("", cleared.directoryUrl)
        assertEquals("", cleared.username)
        assertFalse(cleared.autoBackupEnabled)
        assertFalse(cleared.hasPassword)
        assertNull(cleared.lastErrorMessage)
        assertNull(cleared.lastErrorAtEpochMs)
        assertEquals(installationId, cleared.installationId)
        assertNull(secrets.password)
    }

    @Test
    fun unreadablePasswordUpdatesStateAndCanBeReplacedOrCleared() {
        val repository = repository()
        repository.saveConnection("https://example.com/dav/", "user", "old")
        val cause = GeneralSecurityException("keystore")
        secrets.readError = cause
        assertEquals(WebDavPasswordReadResult.Unreadable(cause), repository.readPassword())
        assertTrue(repository.settings.value.passwordUnreadable)
        assertTrue(repository.settings.value.hasPassword)
        assertTrue(repository().current().passwordUnreadable)

        repository.saveConnection("https://example.com/dav/", "user", "replacement")
        assertFalse(repository.settings.value.passwordUnreadable)
        assertEquals(WebDavPasswordReadResult.Present("replacement"), repository.readPassword())
        repository.saveConnection("https://example.com/dav/", "user", null, clearPassword = true)
        assertEquals(WebDavPasswordReadResult.Missing, repository.readPassword())
    }

    @Test
    fun passwordReadRecoversRuntimeExceptionsButNeverSwallowsErrors() {
        val repository = repository()
        for (cause in listOf(IllegalArgumentException("bad data"), IllegalStateException("keystore offline"))) {
            secrets.readError = cause
            assertEquals(WebDavPasswordReadResult.Unreadable(cause), repository.readPassword())
        }
        val fatal = AssertionError("fatal")
        secrets.readError = fatal
        assertSame(fatal, assertThrows(AssertionError::class.java) { repository.readPassword() })
    }

    @Test
    fun backupHistoryAndRestoredBaselineHaveSeparateSemantics() {
        val repository = repository()
        repository.recordBackupFailure(100, "failure")
        repository.recordBackupSuccess(200, WebDavBackupTrigger.AUTO, "upload")
        repository.updateUploadedHashBaseline("restored")
        assertEquals(200L, repository.current().lastSuccessAtEpochMs)
        assertEquals(WebDavBackupTrigger.AUTO, repository.current().lastSuccessTrigger)
        assertEquals("restored", repository.current().lastUploadedContentHash)
        assertNull(repository.current().lastErrorMessage)
        assertNull(repository.current().lastErrorAtEpochMs)
        repository.recordBackupFailure(300, "failure again")
        assertEquals(300L, repository.current().lastErrorAtEpochMs)
        repository.clearLastError()
        assertEquals(200L, repository().current().lastSuccessAtEpochMs)
        assertNull(repository().current().lastErrorMessage)
    }

    @Test
    fun backupHistoryBelongsToTheSavedTarget() {
        val repository = repository()
        val url = "https://example.com/old/"
        repository.saveConnection(url, "alice", "secret", boundAccountId = 7)

        fun recordHistory() {
            repository.recordBackupSuccess(12, WebDavBackupTrigger.MANUAL, "hash")
            repository.recordBackupFailure(13, "failed")
        }

        fun assertNoHistory() {
            val saved = repository().current()
            assertNull(saved.lastSuccessAtEpochMs)
            assertNull(saved.lastSuccessTrigger)
            assertNull(saved.lastUploadedContentHash)
            assertNull(saved.lastErrorMessage)
            assertNull(saved.lastErrorAtEpochMs)
        }

        recordHistory()
        repository.saveConnection(url, "alice", "replacement", boundAccountId = 7)
        assertNoHistory()

        repository.saveConnection("https://example.com/new/", "alice", null, boundAccountId = 7)
        assertNoHistory()

        recordHistory()
        repository.setBoundAccountId(8)
        assertNoHistory()

        recordHistory()
        repository.clearConnection()
        assertNoHistory()
    }

    @Test
    fun pendingAndVerificationPersistAndCredentialsInvalidateTheGeneration() {
        val repository = repository()
        val url = "https://example.com/backup/"
        repository.saveConnection(url, "alice", "secret", boundAccountId = 7)
        repository.markConnectionVerified(url)
        repository.setAutoBackupEnabled(true)
        repository.setPendingAutoBackup(true)

        val verified = repository().current()
        assertTrue(verified.hasPendingAutoBackup)
        assertTrue(verified.connectionVerifiedWrite)
        repository.saveConnection(url, "alice", "secret")
        assertEquals(verified.connectionGeneration, repository.current().connectionGeneration)
        repository.saveConnection(url, "alice", "different")
        assertEquals(verified.connectionGeneration + 1, repository().current().connectionGeneration)
        assertFalse(repository().current().connectionVerifiedWrite)
        assertTrue(repository().current().hasPendingAutoBackup)

        repository.setAutoBackupEnabled(false)
        assertFalse(repository().current().hasPendingAutoBackup)
        repository.setAutoBackupEnabled(true)
        repository.setPendingAutoBackup(true)
        repository.clearConnection()
        assertFalse(repository().current().hasPendingAutoBackup)
        assertEquals(verified.connectionGeneration + 2, repository().current().connectionGeneration)
    }

    private fun repository() = WebDavBackupSettingsRepository(preferences.store, secrets)

    internal class MemoryPasswordStore : WebDavPasswordStore {
        var password: String? = null
        var readError: Throwable? = null
        var reads = 0

        override fun read(): String? {
            reads++
            readError?.let { throw it }
            return password
        }

        override fun write(password: String) {
            this.password = password
            readError = null
        }

        override fun clear() {
            password = null
            readError = null
        }
    }

    internal class MemoryPreferences {
        val values = mutableMapOf<String, Any>()
        val store = mock<SharedPreferences>()
        private val editor = mock<SharedPreferences.Editor>()

        init {
            whenever(store.all).thenAnswer { values.toMap() }
            whenever(store.edit()).thenReturn(editor)
            whenever(editor.putString(any(), anyOrNull())).thenAnswer { invocation ->
                val key = invocation.getArgument<String>(0)
                val value = invocation.getArgument<String?>(1)
                if (value == null) values.remove(key) else values[key] = value
                editor
            }
            whenever(editor.putBoolean(any(), any())).thenAnswer { invocation ->
                values[invocation.getArgument<String>(0)] = invocation.getArgument<Boolean>(1)
                editor
            }
            whenever(editor.putLong(any(), any())).thenAnswer { invocation ->
                values[invocation.getArgument<String>(0)] = invocation.getArgument<Long>(1)
                editor
            }
            whenever(editor.putInt(any(), any())).thenAnswer { invocation ->
                values[invocation.getArgument<String>(0)] = invocation.getArgument<Int>(1)
                editor
            }
            whenever(editor.remove(any())).thenAnswer { invocation ->
                values.remove(invocation.getArgument<String>(0))
                editor
            }
        }
    }
}
