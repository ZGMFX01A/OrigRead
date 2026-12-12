package me.ash.reader.infrastructure.backup

import me.ash.reader.infrastructure.sync.core.unboundMutations
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.ash.reader.domain.model.account.Account
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.domain.model.account.AccountTypeConverters
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.model.group.Group
import me.ash.reader.domain.repository.AccountDao
import me.ash.reader.domain.repository.FeedDao
import me.ash.reader.domain.repository.GroupDao
import me.ash.reader.domain.service.AccountService
import me.ash.reader.infrastructure.ai.AiSettings
import me.ash.reader.infrastructure.backup.webdav.ConfigurationChangeNotifier
import me.ash.reader.infrastructure.translation.TranslationSettings
import me.ash.reader.ui.ext.dataStore
import me.ash.reader.ui.ext.getDefaultGroupId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.CALLS_REAL_METHODS
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

class ConfigurationSubscriptionRestoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context = mock<Context>()
    private val accountService = mock<AccountService>()
    private val accountDao = mock<AccountDao>()
    private val feedDao = mock<FeedDao>()
    private val groupDao = mock<GroupDao>()
    private val service = ConfigurationBackupService(
        context = context, accountService = accountService, accountDao = accountDao, groupDao = groupDao, feedDao = feedDao,
        websiteRuleRepository = mock(), jsonRuleRepository = mock(), articleFilterRepository = mock(),
        websiteParsePreferenceRepository = mock(), rssHubSettingsRepository = mock(), rssHubSubscriptionRepository = mock(),
        translationSettingsRepository = mock(), aiSettingsRepository = mock(), editionBackupExtension = mock(),
        syncMutations = unboundMutations(),
    )
    private val backup = SubscriptionBackup(
        sourceAccountId = 1,
        groups = listOf(BackupGroup("old-group", "New group")),
        feeds = listOf(
            BackupFeed("old-feed", "Renamed", url = "https://example.com/feed", groupId = "old-group", isNotification = true),
            BackupFeed("missing-feed", "Missing", url = "https://missing.example/feed", groupId = "old-group"),
        ),
    )

    @Test
    fun invalidLocalRestoreDoesNotReadOrMutateAccountState() = runBlocking {
        val content = Json.encodeToString(
            envelope().copy(encryptedSecrets = ConfigurationBackupCrypto.encrypt("{}", "correct-password")),
        )
        val error = runCatching { service.restoreBackup(content, "wrong-password", 7) }.exceptionOrNull()
        assertEquals("备份密码错误或凭据数据已损坏", error?.message)
        org.junit.Assert.assertFalse(ConfigurationChangeNotifier.isSuppressed())
        verifyNoInteractions(accountService, accountDao, groupDao, feedDao)
    }

    @Test
    fun restoreResultCountsMatchedRemoteSubscriptionsRatherThanAllBackupEntries() = runBlocking {
        val target = Account(7, "Remote", AccountType.FreshRSS)
        val feed = Feed("7\$server-feed", "Server name", null, "https://example.com/feed", "7\$server-group", 7)
        whenever(accountDao.queryById(7)).thenReturn(target)
        whenever(feedDao.queryAll(7)).thenReturn(listOf(feed))

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { temporary.root.resolve("settings.preferences_pb") }
        try {
            mockStatic(Class.forName("me.ash.reader.ui.ext.DataStoreExtKt"), CALLS_REAL_METHODS).use { accessor ->
                accessor.`when`<DataStore<Preferences>> { context.dataStore }.thenReturn(store)
                val prepared = service.validateRestoreInput(Json.encodeToString(envelope()), "")
                assertEquals(1, service.applyPreparedRestore(prepared, targetAccountId = 7).restoredSubscriptions)
            }
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
    }

    private fun envelope() = ConfigurationBackup(
        sourceVersion = "test", createdAtEpochMillis = 1L, subscriptions = backup,
        preferences = JsonObject(emptyMap()), websiteRules = JsonObject(emptyMap()), jsonRules = JsonObject(emptyMap()),
        articleFilters = JsonObject(emptyMap()), websiteParsePreferences = JsonObject(emptyMap()), rssHub = RssHubBackup(),
        translation = TranslationSettings().toBackup(), ai = AiSettings().toBackup(),
    )

    @Test fun `remote configurations update existing feeds without inserting feeds or groups`() = runBlocking {
        listOf(AccountType.Fever, AccountType.GoogleReader, AccountType.FreshRSS, AccountType.Feedly, AccountType.Inoreader).forEach { type ->
            val accountId = type.id + 10
            val feed = Feed("$accountId\$server-feed", "Server name", null, "https://example.com/feed", "$accountId\$server-group", accountId)
            whenever(accountDao.queryById(accountId)).thenReturn(Account(accountId, "Remote", type))
            whenever(feedDao.queryAll(accountId)).thenReturn(listOf(feed))
            assertEquals(mapOf("old-feed" to feed.id), service.restoreSubscriptions(backup, accountId))
            verify(feedDao).update(feed.copy(isNotification = true))
        }
        verify(feedDao, never()).insert(any())
        verifyNoInteractions(groupDao, accountService)
    }

    @Test fun `local account still creates missing subscriptions and maps ids`() = runBlocking {
        val accountId = 7
        val default = Group(accountId.getDefaultGroupId(), "Default", accountId)
        whenever(accountDao.queryById(accountId)).thenReturn(Account(accountId, "Local", AccountTypeConverters().toAccountType(AccountType.Local.id)))
        whenever(groupDao.queryAll(accountId)).thenReturn(listOf(default))
        whenever(feedDao.queryAll(accountId)).thenReturn(emptyList())
        val result = service.restoreSubscriptions(backup, accountId)
        assertEquals(2, result.size)
        assertNotEquals("old-feed", result.getValue("old-feed"))
        val groups = argumentCaptor<Array<Group>>()
        verify(groupDao).insert(*groups.capture())
        assertEquals(accountId, groups.firstValue.single().accountId)
        verifyNoInteractions(accountService)
    }

    @Test fun `account settings respect explicit target`() = runBlocking {
        val target = Account(7, "Target", AccountType.FreshRSS)
        whenever(accountDao.queryById(7)).thenReturn(target)
        val settings = AccountSettingsBackup(syncOnStart = true).toValidatedSettings()
        service.restoreAccountSettings(settings, 7)
        verify(accountDao).update(target.copy(syncOnStart = settings.syncOnStart))
        verifyNoInteractions(accountService)
    }

    @Test fun `legacy call falls back to current account`() = runBlocking {
        whenever(accountService.getCurrentAccountId()).thenReturn(9)
        whenever(accountDao.queryById(9)).thenReturn(Account(9, "Remote", AccountType.Fever))
        whenever(feedDao.queryAll(9)).thenReturn(emptyList())
        assertEquals(emptyMap<String, String>(), service.restoreSubscriptions(backup))
        verify(accountService).getCurrentAccountId()
        verifyNoInteractions(groupDao)
        verify(feedDao, never()).insert(any())
    }
}
