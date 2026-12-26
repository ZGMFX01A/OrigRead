package me.ash.reader.domain.service

import me.ash.reader.infrastructure.sync.core.LocalFeedConfigStore
import me.ash.reader.infrastructure.sync.core.LocalConfigStore
import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import com.rometools.rome.feed.synd.SyndFeed
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Date
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import me.ash.reader.domain.data.SyncLogger
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.model.feed.SourceType
import me.ash.reader.domain.model.group.Group
import me.ash.reader.domain.repository.ArticleDao
import me.ash.reader.domain.repository.FeedDao
import me.ash.reader.domain.repository.GroupDao
import me.ash.reader.domain.repository.LocalSubscriptionDao
import me.ash.reader.infrastructure.android.NotificationHelper
import me.ash.reader.infrastructure.di.DefaultDispatcher
import me.ash.reader.infrastructure.di.IODispatcher
import me.ash.reader.infrastructure.filter.ArticleFilterEngine
import me.ash.reader.infrastructure.filter.ArticleFilterRepository
import me.ash.reader.infrastructure.rss.RssHelper
import me.ash.reader.infrastructure.rss.RssHttpCache
import me.ash.reader.infrastructure.rss.RssHttpCacheDao
import me.ash.reader.infrastructure.rsshub.RssHubSubscriptionRepository
import me.ash.reader.infrastructure.sync.core.LibrarySyncMutationCapture
import me.ash.reader.infrastructure.sync.core.SyncLibrarySelection
import me.ash.reader.infrastructure.website.WebsiteHelper
import me.ash.reader.infrastructure.website.WebsiteParsePreferenceRepository

/** 分批查询变更文章，为 SQLite 绑定参数预留空间。 */
private const val READ_CHANGE_BATCH_SIZE = 500

data class WebsiteReparseResult(
    val fetchedCount: Int,
    val updatedCount: Int,
)

@Singleton
class LocalRssService
@Inject
constructor(
    @ApplicationContext private val context: Context,
    internal val articleDao: ArticleDao,
    internal val feedDao: FeedDao,
    internal val rssHelper: RssHelper,
    internal val localSourceService: LocalSourceService,
    internal val websiteHelper: WebsiteHelper,
    internal val articleFilterEngine: ArticleFilterEngine,
    internal val notificationHelper: NotificationHelper,
    internal val groupDao: GroupDao,
    @IODispatcher internal val ioDispatcher: CoroutineDispatcher,
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
    private val workManager: WorkManager,
    internal val accountService: AccountService,
    internal val syncLogger: SyncLogger,
    internal val rssHubSubscriptionRepository: RssHubSubscriptionRepository,
    internal val localSubscriptionDao: LocalSubscriptionDao,
    private val articleFilterRepository: ArticleFilterRepository,
    internal val websiteParsePreferenceRepository: WebsiteParsePreferenceRepository,
    private val rssHttpCacheDao: RssHttpCacheDao,
    internal val syncMutations: LibrarySyncMutationCapture,
) :
    AbstractRssRepository(
        articleDao,
        groupDao,
        feedDao,
        workManager,
        rssHelper,
        notificationHelper,
        ioDispatcher,
        defaultDispatcher,
        accountService,
    ) {

    override suspend fun <T> withLibraryMutation(accountId: Int, scope: SyncLibrarySelection, block: suspend () -> T): T =
        syncMutations.captureLibraryMutation(accountId, scope, block)

    override suspend fun markAsRead(
        groupId: String?,
        feedId: String?,
        articleId: String?,
        before: Date?,
        isUnread: Boolean,
    ) {
        val selection = ReadSelection(accountService.getCurrentAccountId(), groupId, feedId, articleId, before, isUnread)
        syncMutations.captureArticleField(
            accountId = selection.accountId,
            field = LibrarySyncMutationCapture.ArticleField(
                name = "isUnread", value = isUnread,
                changedArticleIds = { articleDao.changedReadIds(selection) },
            ),
            mutate = { articleDao.markReadSelection(selection) },
        )
    }

    override suspend fun batchMarkAsRead(
        articleIds: Set<String>,
        isUnread: Boolean,
        accountId: Int,
    ) {
        val chunks = articleIds.chunked(READ_CHANGE_BATCH_SIZE)
        syncMutations.captureArticleField(
            accountId = accountId,
            field = LibrarySyncMutationCapture.ArticleField(
                name = "isUnread", value = isUnread,
                changedArticleIds = {
                    chunks.flatMap { chunk ->
                        articleDao.queryIdsForReadChangeByIds(accountId, chunk, isUnread)
                    }
                },
            ),
            mutate = {
                chunks.forEach { chunk ->
                    articleDao.markAsReadByIdSet(accountId, chunk.toSet(), isUnread)
                }
            },
        )
    }

    override suspend fun markAsStarred(account: me.ash.reader.domain.model.account.Account, articleId: String, isStarred: Boolean) {
        val accountId = requireNotNull(account.id)
        syncMutations.captureArticleField(
            accountId = accountId,
            field = LibrarySyncMutationCapture.ArticleField(
                name = "isStarred", value = isStarred,
                changedArticleIds = {
                    articleDao.queryIdsForStarredChangeByIds(accountId, listOf(articleId), isStarred)
                },
            ),
            mutate = { articleDao.markAsStarredByArticleId(accountId, articleId, isStarred) },
        )
    }

    /** 公共仓库旧入口立即捕获账户，后续保存只使用固定请求中的账户。 */
    override suspend fun subscribe(
        feedLink: String,
        searchedFeed: SyndFeed,
        groupId: String,
        isNotification: Boolean,
        isFullContent: Boolean,
        isBrowser: Boolean,
    ) {
        subscribe(SubscriptionRequest(
            accountId = accountService.getCurrentAccountId(), groupId = groupId,
            feedLink = feedLink, searchedFeed = searchedFeed,
            notification = isNotification, fullContent = isFullContent, browser = isBrowser,
        ))
    }

    /** 固定账户的本地来源提交入口，配置与文章保存交给按职责拆分的实现。 */
    override suspend fun subscribe(request: SubscriptionRequest): SubscriptionResult =
        saveSourceSubscription(request)

    override suspend fun deleteFeed(feed: Feed, onlyDeleteNoStarred: Boolean?) {
        super.deleteFeed(feed, onlyDeleteNoStarred)
        if (feedDao.queryById(feed.id) == null) {
            cleanupDeletedFeedSidecars(
                accountId = feed.accountId,
                feedIds = setOf(feed.id),
            )
        }
    }

    override suspend fun deleteGroup(group: Group, onlyDeleteNoStarred: Boolean?) {
        val feeds = feedDao.queryByGroupId(group.accountId, group.id)
        super.deleteGroup(group, onlyDeleteNoStarred)
        if (groupDao.queryById(group.id) != null || feeds.isEmpty()) return

        cleanupDeletedFeedSidecars(
            accountId = group.accountId,
            feedIds = feeds.mapTo(linkedSetOf(), Feed::id),
        )
    }

    private suspend fun cleanupDeletedFeedSidecars(
        accountId: Int,
        feedIds: Set<String>,
    ) {
        if (feedIds.isEmpty()) return

        syncMutations.captureFilterRulesMutation(
            accountId = accountId,
            store = LocalConfigStore(articleFilterRepository::getAll) { articleFilterRepository.replaceRules(it) },
        ) {
            articleFilterRepository.deleteByFeeds(feedIds)
        }

        syncMutations.captureWebsiteParsePreferencesMutation(
            accountId = accountId,
            store = LocalFeedConfigStore(
                feedIds = feedIds,
                read = { websiteParsePreferenceRepository.listUserSyncStates(feedIds) },
                replace = { states ->
                    states.forEach { (feedId, state) ->
                        websiteParsePreferenceRepository.applyUserSyncState(feedId, state)
                    }
                },
            ),
        ) {
            websiteParsePreferenceRepository.clearUserChoices(feedIds)
        }
        // Feed lifetime has ended locally. Tombstone the syncable user fields first, then
        // remove the device-local automatic detector cache that must never be synchronized.
        websiteParsePreferenceRepository.deleteFeeds(feedIds)

        syncMutations.captureRssHubSubscriptionSourcesMutation(
            accountId = accountId,
            store = LocalFeedConfigStore(
                feedIds = feedIds,
                read = { rssHubSubscriptionRepository.listSyncSources(feedIds) },
                replace = { states ->
                    states.forEach { (feedId, sourceUrl) ->
                        rssHubSubscriptionRepository.replaceSyncSource(feedId, sourceUrl)
                    }
                },
            ),
        ) {
            rssHubSubscriptionRepository.removeFeeds(feedIds)
        }
    }

    /** 所有来源独立提交后汇总真实结果，部分失败不推进账户完成时间。 */
    override suspend fun sync(accountId: Int, feedId: String?, groupId: String?): ListenableWorker.Result =
        syncLocalSources(accountId, feedId, groupId)

    /** 重新解析来源中已经存在的文章，不新增文章，也不改变阅读状态。 */
    suspend fun reparseWebsiteArticles(feedId: String): WebsiteReparseResult {
        val feed = feedDao.queryById(feedId) ?: error("订阅源不存在：$feedId")
        require(feed.sourceType == SourceType.WEBSITE) { "只有网站来源支持重新解析文章" }

        val fetchedArticles = localSourceService.fetchForSync(feed, Date()).feedWithArticle.articles
        val existingLinks = articleDao
            .queryAllByFeedId(feed.accountId, feed.id)
            .mapTo(hashSetOf(), me.ash.reader.domain.model.article.Article::link)
        val matchedArticles = fetchedArticles.filter { it.link in existingLinks }
        // 重新解析修改正文和元数据，也必须同步文章而非仅捕获订阅配置。
        val scope = SyncLibrarySelection(articleLinksByFeed = mapOf(feed.id to matchedArticles.map { it.link }))
        withLibraryMutation(feed.accountId, scope) {
            updateWebsiteArticlesAndInsertNew(feed = feed, fetchedArticles = matchedArticles)
        }
        return WebsiteReparseResult(
            fetchedCount = fetchedArticles.size,
            updatedCount = matchedArticles.size,
        )
    }

}
