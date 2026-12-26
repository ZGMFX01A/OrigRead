package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import me.ash.reader.domain.model.article.Article
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.model.group.Group
import me.ash.reader.domain.repository.ArticleIdentityLink
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 导入保留整账户模式；日常编辑只读指定实体及其父关系。 */
data class SyncLibrarySelection(
    val groupIds: Set<String> = emptySet(),
    val feedIds: Set<String> = emptySet(),
    val articleIds: Set<String> = emptySet(),
    val articleFeedIds: Set<String> = emptySet(),
    val subscriptionsOnly: Boolean = false,
    val cascade: Boolean = false,
    val articleLinksByFeed: Map<String, List<String>> = emptyMap(),
)

internal data class SyncLibraryRows(
    val groups: Map<String, Group>,
    val feeds: Map<String, Feed>,
    val articles: Map<String, Article>,
    val links: Map<String, ArticleIdentityLink> = articles.mapValues { (_, row) ->
        ArticleIdentityLink(row.id, row.feedId, row.link)
    },
)

/** 业务事务内保留旧选择的主键。移动后的 Feed 仍能捕获新父关系，不能误发全局删除。 */
class LocalLibrarySelection @Inject constructor(private val database: AndroidDatabase) {
    /** 整库导入和仅订阅导入保持原有范围，按键编辑不会扫描无关账户或来源。 */
    internal suspend fun read(account: Int, scope: SyncLibrarySelection?, before: SyncLibraryRows? = null): SyncLibraryRows {
        if (scope == null || scope.subscriptionsOnly) {
            return SyncLibraryRows(
                database.groupDao().queryAll(account).associateBy { it.id },
                database.feedDao().queryAll(account).associateBy { it.id },
                if (scope == null) database.articleDao().queryAllByAccountId(account).associateBy { it.id } else emptyMap(),
            )
        }
        val children = scope.groupIds.chunked(LOCAL_MUTATION_KEYS).flatMap { database.syncInboxDao().childFeeds(account, it) }
        val articles = articles(account, scope, before)
        val ids = scope.feedIds + scope.articleFeedIds + children + scope.articleLinksByFeed.keys +
            articles.values.map { it.feedId } + before?.feeds.orEmpty().keys
        val feeds = ids.chunked(LOCAL_MUTATION_KEYS).flatMap { database.feedDao().queryByIds(it) }
            .filter { it.accountId == account }.associateBy { it.id }
        val groupIds = scope.groupIds + feeds.values.map { it.groupId } + before?.groups.orEmpty().keys
        val groups = groupIds.chunked(LOCAL_MUTATION_KEYS).flatMap { database.groupDao().queryByIds(it) }
            .filter { it.accountId == account }.associateBy { it.id }
        if (!scope.cascade) return SyncLibraryRows(groups, feeds, articles)
        // 删除整组或来源只需身份和链接，不能将全部历史正文复制两次。
        val links = ids.chunked(LOCAL_MUTATION_KEYS).flatMap { database.syncInboxDao().childArticleLinks(account, it) }
            .associateBy { it.id }
        return SyncLibraryRows(groups, feeds, articles, links)
    }

    /** RSS 新增按 ID、JSON 和网站覆盖按链接，只有全来源刷新才需要完整来源范围。 */
    private suspend fun articles(account: Int, scope: SyncLibrarySelection, before: SyncLibraryRows?): Map<String, Article> {
        val inbox = database.syncInboxDao()
        val byFeed = scope.articleFeedIds.chunked(LOCAL_MUTATION_KEYS).flatMap { inbox.feedArticles(account, it) }
        val byLink = scope.articleLinksByFeed.flatMap { (feed, links) ->
            database.articleDao().queryArticlesByLinksChunked(links, feed, account)
        }
        val selected = (byFeed + byLink).associateBy { it.id }
        val direct = (scope.articleIds + before?.articles.orEmpty().keys) - selected.keys
        return selected + direct.chunked(LOCAL_MUTATION_KEYS).flatMap { inbox.selectedArticles(account, it) }.associateBy { it.id }
    }
}
