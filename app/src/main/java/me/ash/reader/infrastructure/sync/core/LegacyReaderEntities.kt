package me.ash.reader.infrastructure.sync.core

import java.util.Date
import java.util.UUID
import kotlinx.serialization.json.JsonElement
import me.ash.reader.domain.model.article.Article
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.model.feed.SourceType
import me.ash.reader.domain.model.group.Group
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncCanonicalIdentity
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** 每次 Reader 事务独占父子映射；本地旧数据不可以代替快照中缺失的父实体。 */
internal class LegacyReaderEntities(
    private val database: AndroidDatabase,
    private val scope: LegacyInstallScope,
    private val identities: LegacyInstallIdentities,
) {
    private data class LocalFeed(val mapping: SyncIdentityMappingEntity, val source: SourceType, val icon: JsonElement?)

    private val groups = mutableMapOf<String, SyncIdentityMappingEntity>()
    private val feeds = mutableMapOf<String, SyncIdentityMappingEntity>()

    /** 分组先入库。按账户批读保证其他账户的同名行或同 URL 行不能被覆盖。 */
    suspend fun library(values: LegacyReaderValues): Int {
        val lane = values.lane
        val state = values.library()
        val stored = database.groupDao().queryAll(scope.account).mapTo(mutableSetOf()) { it.id }
        for (snapshot in state.groups) {
            val key = LegacyInstallIdentities.Key(SyncEntityType.GROUP, snapshot.syncId)
            val mapping = identities.bind(key, generation(lane, key)) { LegacyInstallIdentities.Local() }
            val group = Group(id = mapping.localId, name = snapshot.name, accountId = scope.account)
            if (stored.add(group.id)) database.groupDao().insertAll(listOf(group))
            else database.groupDao().updateAll(listOf(group))
            groups[snapshot.syncId] = mapping
        }
        val local = database.feedDao().queryAll(scope.account)
        // URL 只能匹配未绑定的本机行，而且同一行在本事务中只能被认领一次。
        val owned = identities.all(SyncEntityType.FEED).mapTo(mutableSetOf()) { it.localId }
        val byUrl = local.filterNot { it.id in owned }.associateByTo(mutableMapOf()) { it.url }
        val byId = local.associateByTo(mutableMapOf()) { it.id }
        for (snapshot in state.feeds) {
            val feed = feed(values, snapshot, byUrl[snapshot.url])
            if (byUrl[snapshot.url]?.id == feed.mapping.localId) byUrl.remove(snapshot.url)
            val old = byId[feed.mapping.localId]
            val row = feedRow(snapshot, feed, old)
            if (old == null) database.feedDao().insertAll(listOf(row))
            else database.feedDao().updateAll(listOf(row))
            byId[row.id] = row
            feeds[snapshot.syncId] = feed.mapping
        }
        return state.groups.size + state.feeds.size
    }

    /** 只有缺少已有映射时才采用本机 URL 候选；原映射的弱键不随业务字段更新。 */
    private suspend fun feed(values: LegacyReaderValues, row: GenesisFeedSnapshot, matched: Feed?): LocalFeed {
        if (row.groupSyncId.isBlank()) throw SnapshotCorruptedError("Snapshot Feed identity or groupSyncId is blank")
        val group = groupParent(row) ?: throw SnapshotDependencyMissingError(
            "Feed ${row.syncId} (${row.name}) missing dependent group mapping ${row.groupSyncId}",
        )
        group.requireSnapshotGeneration(row.groupGeneration, "Feed ${row.syncId}")
        val key = LegacyInstallIdentities.Key(SyncEntityType.FEED, row.syncId)
        val source = sourceType(row)
        val mapping = identities.bind(key, generation(values.lane, key)) {
            LegacyInstallIdentities.Local(
                id = matched?.id ?: "${scope.account}$${UUID.randomUUID()}",
                canonicalKey = SyncCanonicalIdentity.feedCandidateKey(source, row.url),
            )
        }
        return LocalFeed(mapping, source, values.icon(row.syncId))
    }

    /** 引用缺席的成员必须有同代别名且其兄弟行已在本次清单中物化。 */
    private fun groupParent(row: GenesisFeedSnapshot) = groups[row.groupSyncId] ?:
        identities.related("group", row.groupSyncId, row.groupGeneration).firstNotNullOfOrNull { groups[it] }

    /** 来源枚举与普通订阅投影使用相同的大小写及历史命名规则。 */
    private fun sourceType(row: GenesisFeedSnapshot) = readerSourceType(row.sourceType)
        ?: throw SnapshotCorruptedError("Feed ${row.syncId} has unsupported sourceType ${row.sourceType}")

    /** 保留本机抓取状态与未下发的图标，仅覆盖协议共享字段。 */
    private fun feedRow(row: GenesisFeedSnapshot, feed: LocalFeed, old: Feed?): Feed {
        val group = checkNotNull(groupParent(row)).localId
        val base = old ?: Feed(id = feed.mapping.localId, name = row.name, url = row.url, groupId = group, accountId = scope.account)
        return base.copy(
            name = row.name, url = row.url, icon = feed.icon.feedIcon(base.icon), groupId = group,
            isNotification = row.isNotification, isFullContent = row.isFullContent,
            isBrowser = row.isBrowser, sourceType = feed.source,
        )
    }

    /** Reader 身份只接受非空同步键与非负代次。 */
    private fun generation(lane: LegacySnapshotLane, key: LegacyInstallIdentities.Key): Long {
        if (key.id.isBlank()) throw SnapshotCorruptedError("Snapshot ${key.type.wireName} has a blank syncId")
        val generation = lane.generation(key.type.wireName, key.id)
        if (generation < 0) throw SnapshotCorruptedError("Snapshot ${key.type.wireName} ${key.id} has invalid generation")
        return generation
    }

    /** 既有文章只读轻量本机身份，不为每篇查询关联 Feed 和完整正文。附件仍在单包主事务内恢复。 */
    suspend fun articles(lane: LegacySnapshotLane, values: LegacyReaderValues, applier: AndroidSyncBusinessApplier): Int {
        val rows = values.articles()
        val existing = mutableSetOf<String>()
        if (identities.all(SyncEntityType.ARTICLE).isNotEmpty()) {
            database.articleDao().queryFilterMetadataByAccountId(scope.account).mapTo(existing) { it.id }
        }
        for (row in rows) {
            val feed = parent(row)
            val key = LegacyInstallIdentities.Key(SyncEntityType.ARTICLE, row.syncId)
            val mapping = identities.bind(key, generation(lane, key)) {
                LegacyInstallIdentities.Local(canonicalKey = SyncCanonicalIdentity.articleCandidateKey(feed.canonicalKey, row.link))
            }
            val article = articleRow(row, mapping.localId, feed.localId)
            if (existing.add(mapping.localId)) database.articleDao().insertList(listOf(article))
            else updateArticle(article)
            row.fullContentHash?.let { hash ->
                applier.materializeSnapshotArticleFullContent(AndroidSyncBusinessApplier.ArticleAttachment(
                    syncSpaceId = scope.space, entitySyncId = mapping.syncId, generation = mapping.generation,
                    localAccountId = scope.account, localArticleId = mapping.localId, hash = hash,
                ))
            }
        }
        return rows.size
    }

    /** 只从已成功落库的本次 Feed 集合取父身份。 */
    private fun parent(row: GenesisArticleSnapshot): SyncIdentityMappingEntity {
        if (row.feedSyncId.isBlank()) throw SnapshotCorruptedError("Snapshot Article identity or feedSyncId is blank")
        val parent = feeds[row.feedSyncId]
            ?: identities.related("feed", row.feedSyncId, row.feedGeneration).firstNotNullOfOrNull { feeds[it] }
            ?: throw SnapshotDependencyMissingError(
                "Article ${row.syncId} missing dependent feed mapping ${row.feedSyncId}",
            )
        parent.requireSnapshotGeneration(row.feedGeneration, "Article ${row.syncId}")
        return parent
    }

    /** 只复制共享字段，文章主键及外键均使用本机映射。 */
    private fun articleRow(row: GenesisArticleSnapshot, localId: String, feedId: String) = Article(
        id = localId, date = Date(row.date), title = row.title, author = row.author,
        rawDescription = row.contentHtml, shortDescription = row.description, img = row.imageUrl,
        link = row.link, feedId = feedId, accountId = scope.account, isUnread = row.isUnread,
        isStarred = row.isStarred, isReadLater = row.isReadLater,
    )

    /** 与分页安装相同，只更新共享列，保留本机 updateAt 和 fullContent，且不把旧正文拉回 CursorWindow。 */
    private fun updateArticle(article: Article) {
        database.openHelper.writableDatabase.execSQL(
            """UPDATE article SET date=?, title=?, author=?, rawDescription=?, shortDescription=?, img=?, link=?, feedId=?,
                isUnread=?, isStarred=?, isReadLater=? WHERE id=? AND accountId=?""",
            arrayOf(article.date.time, article.title, article.author, article.rawDescription, article.shortDescription,
                article.img, article.link, article.feedId, article.isUnread, article.isStarred, article.isReadLater,
                article.id, scope.account),
        )
    }
}
