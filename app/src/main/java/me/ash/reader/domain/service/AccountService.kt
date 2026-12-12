package me.ash.reader.domain.service

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import java.util.Date
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import me.ash.reader.R
import me.ash.reader.domain.model.account.Account
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.model.feed.SourceType
import me.ash.reader.domain.model.feed.normalizeRssReadingMode
import me.ash.reader.domain.model.group.Group
import me.ash.reader.domain.repository.AccountDao
import me.ash.reader.domain.repository.ArticleDao
import me.ash.reader.domain.repository.FeedDao
import me.ash.reader.domain.repository.GroupDao
import me.ash.reader.infrastructure.backup.webdav.ConfigurationChangeNotifier
import me.ash.reader.infrastructure.di.ApplicationScope
import me.ash.reader.infrastructure.preference.SettingsProvider
import me.ash.reader.infrastructure.sync.core.LibrarySyncMutationCapture
import me.ash.reader.infrastructure.sync.core.SyncRuntimeCoordinator
import me.ash.reader.ui.ext.DataStoreKey
import me.ash.reader.ui.ext.dataStore
import me.ash.reader.ui.ext.getDefaultGroupId
import me.ash.reader.ui.ext.showToastSuspend
import me.ash.reader.ui.ext.spacerDollar

// 同一账户切出再切回仍是新的选择，跨异步操作不能仅比较最终 ID。
internal data class AccountSelection(val accountId: Int?, val generation: Long)

class AccountService
@Inject
constructor(
    @ApplicationContext private val context: Context,
    private val accountDao: AccountDao,
    private val groupDao: GroupDao,
    private val feedDao: FeedDao,
    private val articleDao: ArticleDao,
    @ApplicationScope private val coroutineScope: CoroutineScope,
    private val settingsProvider: SettingsProvider,
    private val syncMutations: LibrarySyncMutationCapture,
    private val syncRuntimeCoordinator: SyncRuntimeCoordinator,
) {

    private val accountIdKey = intPreferencesKey(DataStoreKey.currentAccountId)
    private val rssReadingModeMigrationKey = booleanPreferencesKey("migration_rss_reading_mode_v1")
    private val origReadBrandMigrationKey = booleanPreferencesKey("migration_origread_brand_v1")

    private val accountTypeKey = intPreferencesKey(DataStoreKey.currentAccountType)
    private val accountSwitchMutex = Mutex()
    private val selection = MutableStateFlow(AccountSelection(null, 0L))
    internal val committedSelection = selection.asStateFlow()

    val currentAccountIdFlow =
        combine(settingsProvider.preferencesFlow, selection) { prefs, override ->
            override.accountId ?: prefs[accountIdKey]
        }
            .stateIn(scope = coroutineScope, started = SharingStarted.Eagerly, initialValue = null)

    val currentAccountFlow =
        currentAccountIdFlow
            .combine(getAccounts()) { id, accounts ->
                id?.let { accounts.firstOrNull { it.id == id } }
            }
            .stateIn(scope = coroutineScope, SharingStarted.Eagerly, initialValue = null)

    fun getAccounts(): Flow<List<Account>> = accountDao.queryAllAsFlow()

    fun getAccountFlowById(accountId: Int): Flow<Account?> = accountDao.queryAccount(accountId)

    suspend fun getAccountById(accountId: Int): Account? = accountDao.queryById(accountId)

    fun getCurrentAccount(): Account {
        val id = getCurrentAccountId()
        return currentAccountFlow.value?.takeIf { it.id == id }
            ?: runBlocking { requireNotNull(accountDao.queryById(id)) { "当前账户不存在" } }
    }

    fun getCurrentAccountId(): Int =
        selection.value.accountId ?: currentAccountIdFlow.value ?: runBlocking {
            currentAccountIdFlow.first { it != null } as Int
        }

    private suspend fun persistCurrentAccount(accountId: Int, accountTypeId: Int) {
        accountSwitchMutex.withLock {
            val previous = selection.value
            val changed = (previous.accountId ?: currentAccountIdFlow.value) != accountId
            context.dataStore.edit { preferences ->
                preferences[accountIdKey] = accountId
                preferences[accountTypeKey] = accountTypeId
            }
            // 同步发布账号与代次，A→B→A 即使被 StateFlow 合流也能使旧探测失效。
            val generation = if (changed) previous.generation + 1L else previous.generation
            selection.value = AccountSelection(accountId, generation)
            context.dataStore.data.first {
                it[accountIdKey] == accountId && it[accountTypeKey] == accountTypeId
            }
        }
    }

    suspend fun isNoAccount(): Boolean = accountDao.queryAll().isEmpty()

    suspend fun addAccount(account: Account): Account {
        syncRuntimeCoordinator.purgeOrphanBindings()
        val id = accountDao.insert(account).toInt()
        return account.copy(id = id).also {
            when (it.type) {
                AccountType.Local -> {
                    groupDao.insert(
                        Group(
                            id = it.id!!.getDefaultGroupId(),
                            name = context.getString(R.string.defaults),
                            accountId = it.id!!,
                        )
                    )
                }
            }
            persistCurrentAccount(it.id!!, it.type.id)
        }
    }

    private fun getDefaultAccount(): Account =
        Account(type = AccountType.Local, name = context.getString(R.string.origread))

    private suspend fun addDefaultAccount(): Account = addAccount(getDefaultAccount())

    suspend fun initWithDefaultAccount() {
        val account = addDefaultAccount()
        val group = getDefaultGroup()
        val initialFeed = getInitialFeed(account, group)
        feedDao.insert(initialFeed)
    }

    private fun getInitialFeed(account: Account, group: Group): Feed =
        Feed(
            id = account.id!!.spacerDollar(UUID.randomUUID().toString()),
            name = "OrigRead Releases",
            icon = "https://github.com/ZGMFX01A.png",
            url = "https://github.com/ZGMFX01A/OrigRead/releases.atom",
            groupId = group.id,
            accountId = account.id,
        )

    /**
     * 过渡期运行时兜底：处理极少数未经过标准 DB v10→v11 路径的开发版/异常数据。
     * 正常正式版升级的账户名和 Release 源已由 MIGRATION_10_11 迁移。
     * 连续保留若干公开版本后可删除本方法及 migration_origread_brand_v1 标记。
     */
    suspend fun migrateOrigReadIdentifiers() {
        if (settingsProvider.dataStore.first()[origReadBrandMigrationKey] == true) return

        val accounts = accountDao.queryAll()
        accounts
            .filter { it.type == AccountType.Local && it.name == "Read You" }
            .forEach { accountDao.update(it.copy(name = context.getString(R.string.origread))) }

        accounts.forEach { account ->
            val accountId = account.id ?: return@forEach
            val feedsToMigrate =
                feedDao.queryByLink(
                    accountId = accountId,
                    url = "https://github.com/ReadYouApp/ReadYou/releases.atom",
                )
            if (feedsToMigrate.isNotEmpty()) {
                syncMutations.captureLibraryMutation(accountId, me.ash.reader.infrastructure.sync.core.SyncLibrarySelection(feedIds = feedsToMigrate.map { it.id }.toSet())) {
                    feedsToMigrate.forEach { feed ->
                        feedDao.update(
                            feed.copy(
                                name = "OrigRead Releases",
                                icon = "https://github.com/ZGMFX01A.png",
                                url = "https://github.com/ZGMFX01A/OrigRead/releases.atom",
                            )
                        )
                    }
                }
            }
        }

        context.dataStore.edit { preferences ->
            preferences[origReadBrandMigrationKey] = true
        }
    }

    /**
     * 旧版添加来源界面曾可能让 RSS 来源保存成“全文解析 / 浏览器打开”。
     * 当前产品语义下 RSS / Atom 始终直接使用 Feed 内容，因此升级后仅执行一次归一化。
     */
    suspend fun migrateLegacyRssReadingMode() {
        if (settingsProvider.dataStore.first()[rssReadingModeMigrationKey] == true) return

        val existingFeeds = mutableListOf<Feed>()
        accountDao.queryAll().forEach { account ->
            account.id?.let { accountId -> existingFeeds += feedDao.queryAll(accountId) }
        }
        val feedsToNormalize =
            existingFeeds
                .filter { feed ->
                    feed.sourceType == SourceType.RSS && (feed.isFullContent || feed.isBrowser)
                }
                .map(Feed::normalizeRssReadingMode)

        feedsToNormalize.groupBy(Feed::accountId).forEach { (accountId, feeds) ->
            syncMutations.captureLibraryMutation(accountId, me.ash.reader.infrastructure.sync.core.SyncLibrarySelection(feedIds = feeds.map { it.id }.toSet())) {
                feedDao.updateAll(feeds)
            }
        }
        context.dataStore.edit { preferences ->
            preferences[rssReadingModeMigrationKey] = true
        }
    }

    fun getDefaultGroup(accountId: Int = getCurrentAccountId()): Group =
        accountId.let {
            Group(
                id = it.getDefaultGroupId(),
                name = context.getString(R.string.defaults),
                accountId = it,
            )
        }

    suspend fun update(accountId: Int, block: Account.() -> Account) {
        accountDao.queryById(accountId)?.let { update(it.run(block)) }
    }

    suspend fun update(account: Account) {
        accountDao.update(account)
        ConfigurationChangeNotifier.notifyChanged("account_settings")
    }

    /** 同步完成只推进时间与游标列，不把抓取开始时的账户配置整行写回。 */
    suspend fun updateSyncMetadata(accountId: Int, updatedAt: Date, lastArticleId: String?) =
        accountDao.updateSyncMetadata(accountId, updatedAt, lastArticleId)

    /** 同步完成使用列更新，不把抓取开始时的账户配置整行写回。 */
    suspend fun updateSyncTime(accountId: Int, updatedAt: Date) =
        accountDao.updateSyncTime(accountId, updatedAt)

    /** 删除目标账户并切换到剩余账户；最后账户或不存在的目标返回 false，不能作为删除成功。 */
    suspend fun delete(accountId: Int): Boolean {
        if (accountDao.queryAll().size == 1) {
            context.showToastSuspend(context.getString(R.string.must_have_an_account))
            return false
        }
        val account = accountDao.queryById(accountId) ?: return false
        syncRuntimeCoordinator.detachLocalAccount(accountId) {
            accountDao.deleteWithRelatedData(account, articleDao, feedDao, groupDao)
        }
        val currentId = selection.value.accountId ?: currentAccountIdFlow.value
            ?: context.dataStore.data.first()[accountIdKey]
        if (currentId == null || currentId == accountId) {
            accountDao.queryAll().firstOrNull()?.let {
                persistCurrentAccount(it.id!!, it.type.id)
            }
        }
        return true
    }

    suspend fun switch(account: Account) {
        persistCurrentAccount(account.id!!, account.type.id)
    }
}
