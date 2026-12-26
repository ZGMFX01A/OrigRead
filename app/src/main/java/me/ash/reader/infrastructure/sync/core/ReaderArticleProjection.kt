package me.ash.reader.infrastructure.sync.core

import java.util.Date
import java.util.UUID
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import me.ash.reader.domain.model.article.Article
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncCanonicalIdentity
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** 文章一次操作只加载一次原行、提交一次最终值；增量和撤销共用同一字段变换。 */
internal class ReaderArticleProjection(
    private val database: AndroidDatabase,
    private val rows: SyncBoundedArticleRows,
    private val registers: ReaderFieldRegisters,
    private val identities: ReaderIdentityRows,
) {
    /** 新建前先裁决父关系，避免用败选的 Feed 或链接生成永久身份。 */
    suspend fun apply(operation: SyncOperationEntity, target: ReaderIdentityRows.Target, changes: Map<String, JsonElement>) {
        val existing = article(target)
        if (existing == null && operation.operationType != SyncMutationType.UPSERT.name) {
            throw SyncApplyDeferredException("Missing article row for update")
        }
        requireSupported(changes)
        val parent = existing?.takeIf { "feedSyncId" in changes }?.let {
            database.syncIdentityMappingDao().findByLocalId(operation.syncSpaceId, "feed", it.feedId)
        }
        val patch = registers.merge(operation, changes) { field -> existing?.let { baseline(it, field, parent) } }
        project(target, existing, patch)
    }

    /** 撤销不得凭单字段重建文章。父代次只作关系证据，不能独立移动文章。 */
    suspend fun restore(target: ReaderIdentityRows.Target, patch: ReaderPatch) {
        if ("feedGeneration" in patch.values) return
        requireSupported(patch.values)
        val existing = article(target) ?: throw SyncRebaseUnsafeException("REBASE_UNSAFE: missing Article row")
        project(target, existing, patch)
    }

    /** 正文引用也只能命中当前空间所属账号。 */
    suspend fun article(target: ReaderIdentityRows.Target): Article? {
        val article = target.mapping?.let { rows.queryById(it.localId)?.article } ?: return null
        check(article.accountId == target.account) { "Article belongs to another account" }
        return article
    }

    /** 当前行没有父字段时保留原关系；过期父引用不能导致新文章挂到本机其他订阅。 */
    private suspend fun project(target: ReaderIdentityRows.Target, existing: Article?, patch: ReaderPatch) {
        val feed = if ("feedSyncId" in patch.values) {
            identities.feed(patch.entity.space, registers.parent(patch, "feed"), target.account)
        } else null
        if (existing != null) {
            val updated = update(existing, patch, feed?.feed?.id ?: existing.feedId)
            if (updated != existing) database.articleDao().update(updated)
            return
        }
        if ("feedSyncId" !in patch.values) throw SyncApplyDeferredException("New Article UPSERT requires feedSyncId")
        if (feed == null) return
        val id = target.mapping?.localId ?: UUID.randomUUID().toString()
        val initial = Article(id = id, date = Date(), title = "Article", rawDescription = "", shortDescription = "",
            link = "", feedId = feed.feed.id, accountId = target.account)
        val created = update(initial, patch, feed.feed.id)
        database.articleDao().insertList(listOf(created))
        if (target.mapping == null) {
            val key = SyncCanonicalIdentity.articleCandidateKey(feed.mapping.canonicalKey, created.link)
            identities.insert(patch.entity, id, key)
        }
    }

    /** 保留本地 fullContent、updateAt 等非协议字段；nullable 字段只有显式 null 才清空。 */
    private fun update(previous: Article, patch: ReaderPatch, feed: String): Article = previous.copy(
        feedId = feed,
        title = patch.text("title") ?: previous.title,
        link = patch.text("url") ?: previous.link,
        author = patch.nullable("author", previous.author),
        date = patch.values["publishedAt"]?.jsonPrimitive?.long?.let(::Date) ?: previous.date,
        shortDescription = patch.text("description") ?: previous.shortDescription,
        rawDescription = patch.text("contentHtml") ?: previous.rawDescription,
        img = patch.nullable("imageUrl", previous.img),
        isStarred = patch.flag("isStarred") ?: previous.isStarred,
        isUnread = patch.flag("isUnread") ?: previous.isUnread,
        isReadLater = patch.flag("isReadLater") ?: previous.isReadLater,
    )

    /** 正文、作者和标题的旧值只在实际发生变更且需要基线时才序列化。 */
    private fun baseline(article: Article, field: String, parent: SyncIdentityMappingEntity?): JsonElement = when (field) {
        "title" -> JsonPrimitive(article.title)
        "url" -> JsonPrimitive(article.link)
        "author" -> JsonPrimitive(article.author)
        "publishedAt" -> JsonPrimitive(article.date.time)
        "description" -> JsonPrimitive(article.shortDescription)
        "contentHtml" -> JsonPrimitive(article.rawDescription)
        "imageUrl" -> JsonPrimitive(article.img)
        else -> stateBaseline(article, field, parent)
    }

    /** 关系旧值必须来自旧父映射，不能取新操作的代次冒充。 */
    private fun stateBaseline(article: Article, field: String, parent: SyncIdentityMappingEntity?): JsonElement = when (field) {
        "isUnread" -> JsonPrimitive(article.isUnread)
        "isStarred" -> JsonPrimitive(article.isStarred)
        "isReadLater" -> JsonPrimitive(article.isReadLater)
        "feedSyncId" -> JsonPrimitive(parent?.syncId ?: throw SyncApplyDeferredException("Missing Article feed mapping"))
        "feedGeneration" -> JsonPrimitive(parent?.generation ?: throw SyncApplyDeferredException("Missing Article feed mapping"))
        else -> error("Unsupported Article field $field")
    }

    /** 未支持的变更必须保留待办，不得只更新版本寄存器。 */
    private fun requireSupported(changes: Map<String, JsonElement>) {
        val unknown = changes.keys.firstOrNull { it !in ARTICLE_FIELDS }
        if (unknown != null) throw SyncApplyDeferredException("Article field projection unavailable: $unknown")
        if ("feedGeneration" in changes && "feedSyncId" !in changes) {
            throw SyncApplyDeferredException("Article feedGeneration requires feedSyncId")
        }
    }

    private companion object {
        /** 正文 Blob 通过单独的持有者投影处理，不在元数据白名单内。 */
        val ARTICLE_FIELDS = setOf("feedSyncId", "feedGeneration", "title", "url", "author", "publishedAt",
            "description", "contentHtml", "imageUrl", "isUnread", "isStarred", "isReadLater")
    }
}
