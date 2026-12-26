package me.ash.reader.infrastructure.sync.identity

import androidx.room.withTransaction
import javax.inject.Inject
import javax.inject.Singleton
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.domain.repository.ArticleIdentityLink
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.filter.ArticleFilterRepository
import me.ash.reader.infrastructure.json.JsonRuleRepository
import me.ash.reader.infrastructure.rsshub.RssHubSubscriptionRepository
import me.ash.reader.infrastructure.website.WebsiteParsePreferenceRepository
import me.ash.reader.infrastructure.website.WebsiteRuleRepository

/** Android Reader 主库的 Genesis Identity Backfill。首期仅允许 Local Account。 */
@Singleton
class LibraryGenesisIdentityBackfill @Inject constructor(
    private val database: AndroidDatabase,
    private val preferences: WebsiteParsePreferenceRepository,
    private val subscriptions: RssHubSubscriptionRepository,
) {
    @Inject lateinit var filters: ArticleFilterRepository
    @Inject lateinit var websites: WebsiteRuleRepository
    @Inject lateinit var json: JsonRuleRepository

    /** 用户规则文件先读完再开主库事务，订阅、文章和侧表的父键以同一批已落库的映射为准。 */
    suspend fun backfill(syncSpaceId: String, accountId: Int, now: Long = System.currentTimeMillis()): GenesisIdentityBackfillReport {
        val account = requireNotNull(database.accountDao().queryById(accountId)) { "Account $accountId does not exist" }
        require(account.type.id == AccountType.Local.id) { "R10 Genesis Library backfill only supports Local Account; account=$accountId type=${account.type.id}" }
        val groups = database.groupDao().queryAll(accountId)
        val feeds = database.feedDao().queryAll(accountId)
        val articles = database.articleDao().queryIdentityLinks(accountId)
        val config = configuration(feeds.mapTo(linkedSetOf()) { it.id })
        return database.withTransaction {
            SyncIdentityBackfillSupport.ensureSpace(database.syncSpaceDao(), syncSpaceId, now)
            val batch = SyncIdentityBackfillSupport(database.syncIdentityMappingDao(), syncSpaceId, now)
            val groupIds = batch.fill(SyncEntityType.GROUP) { groups.map { SyncIdentitySeed(it.id) } }.report
            val feedIds = batch.fill(SyncEntityType.FEED) { known ->
                feeds.map { feed ->
                    // 用户编辑 URL 后继续使用首次入库的身份，不级联改变历史文章。
                    val key = known[feed.id]?.canonicalKey ?: SyncCanonicalIdentity.feedCandidateKey(feed.sourceType, feed.url)
                    SyncIdentitySeed(feed.id, key)
                }
            }
            val articleIds = articleBatch(batch, articles, feedIds.rows)
            val reports = listOf(groupIds, feedIds.report, articleIds) + config.map { (type, ids) ->
                batch.fill(type) { ids.map { configSeed(type, it, feedIds.rows) } }.report
            }
            GenesisIdentityBackfillReport(syncSpaceId, reports)
        }
    }

    /** 只对新增行或旧库空键计算链接候选，不重复读取映射或散列已确认的文章。 */
    private suspend fun articleBatch(
        batch: SyncIdentityBackfillSupport,
        articles: List<ArticleIdentityLink>,
        feeds: Map<String, SyncIdentityMappingEntity>,
    ) = batch.fill(SyncEntityType.ARTICLE) { known ->
        articles.map { article ->
            val key = known[article.id]?.canonicalKey
                ?: SyncCanonicalIdentity.articleCandidateKey(feeds[article.feedId]?.canonicalKey, article.link)
            SyncIdentitySeed(article.id, key)
        }
    }.report

    /** 保留六种配置的原有枚举顺序及唯一源；读取文件时不持有数据库写锁。 */
    private suspend fun configuration(feeds: Set<String>): Map<SyncEntityType, Collection<String>> = linkedMapOf(
        SyncEntityType.FILTER_RULE to filters.getAll().map { it.id },
        SyncEntityType.WEBSITE_RULE to websites.listSyncRules().map { it.id },
        SyncEntityType.JSON_RULE to json.listSyncRules().map { it.id },
        SyncEntityType.RSSHUB_SETTINGS to listOf("rsshub-settings"),
        SyncEntityType.WEBSITE_PARSE_PREFERENCE to preferences.listUserSyncStates(feeds).keys,
        SyncEntityType.RSSHUB_SUBSCRIPTION_SOURCE to subscriptions.listSyncSources(feeds).keys,
    )

    /** 两类订阅附属配置的本地键本身就是父 Feed 的同步身份；普通规则不更换原 ID。 */
    private fun configSeed(type: SyncEntityType, id: String, feeds: Map<String, SyncIdentityMappingEntity>): SyncIdentitySeed {
        if (type == SyncEntityType.FILTER_RULE) return SyncIdentitySeed(id, preferredSyncId = SyncCanonicalIdentity.adoptUuidOrNull(id))
        val local = when (type) {
            SyncEntityType.WEBSITE_PARSE_PREFERENCE, SyncEntityType.RSSHUB_SUBSCRIPTION_SOURCE ->
                requireNotNull(feeds[id]?.syncId) { "${type.wireName} references an unmapped feed $id" }
            else -> id
        }
        return SyncIdentitySeed(local, preferredSyncId = SyncCanonicalIdentity.configRuleSyncId(type, local))
    }
}
