package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.domain.model.article.Article
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.infrastructure.sync.identity.SyncEntityType

/** 同一 Room 事务内对比原始业务行，只为变化的字段生成协议载荷。 */
class LocalLibraryMutations @Inject constructor(
    private val selection: LocalLibrarySelection,
    private val identities: LocalMutationIdentities,
    private val deletes: LocalLibraryDeletes,
) {
    internal data class Result<T>(val value: T, val changes: List<LocalMutation>)
    private data class Delta(val space: String, val before: SyncLibraryRows, val after: SyncLibraryRows)
    private data class Owners(
        val groups: LocalMutationIdentities.Result,
        val feeds: LocalMutationIdentities.Result,
        val articles: LocalMutationIdentities.Result,
    )

    /** 写入只执行一次；同一个账户、同一个事务内捕获移动前后两侧实体。 */
    internal suspend fun <T> edit(
        context: SyncWritableActorContext,
        scope: SyncLibrarySelection?,
        mutate: suspend () -> T,
    ): Result<T> {
        val before = selection.read(context.localAccountId, scope)
        if (scope == null || scope.cascade || scope.subscriptionsOnly) {
            deletes.preserveArchives(context, before.feeds.keys)
        }
        val value = mutate()
        val after = selection.read(context.localAccountId, scope, before)
        val delta = Delta(context.syncSpaceId, before, after)
        val owners = owners(delta)
        return Result(value, updates(delta, owners) + deletes.collect(context, removed(delta, owners)))
    }

    /** 父身份先于子实体提代；删除身份取自写入前已存在的父关系。 */
    private suspend fun owners(delta: Delta): Owners {
        val (space, before, after) = delta
        val groups = identities.resolve(space, LocalMutationIdentities.Input(SyncEntityType.GROUP,
            before.groups.keys + after.groups.keys, after.groups.keys - before.groups.keys))
        val feeds = identities.resolve(space, identities.feedInput(before.feeds + after.feeds,
            after.feeds.keys - before.feeds.keys))
        val articles = identities.resolve(space, identities.articleInput(before.links + after.links,
            feeds.rows, after.links.keys - before.links.keys))
        return Owners(groups, feeds, articles)
    }

    /** 先父后子；当本地没有映射时即使业务行没变也要完整发布。 */
    private fun updates(delta: Delta, owners: Owners): List<LocalMutation> = buildList {
        val (_, before, after) = delta
        for ((id, group) in after.groups) {
            if (id !in owners.groups.created && before.groups[id] == group) continue
            add(LocalMutation(owners.groups.rows.getValue(id).localKey(), SyncReplicationLane.LIBRARY, SyncMutationType.UPSERT,
                buildJsonObject { put("name", group.name) }))
        }
        for ((id, feed) in after.feeds) {
            val previous = before.feeds[id]?.takeUnless { id in owners.feeds.created }
            if (feed == previous) continue
            val changes = diff(feed.fields(owners), previous?.fields(owners))
            if (changes.isNotEmpty()) add(LocalMutation(owners.feeds.rows.getValue(id).localKey(),
                SyncReplicationLane.LIBRARY, SyncMutationType.UPSERT, changes))
        }
        for ((id, article) in after.articles) {
            val previous = before.articles[id]?.takeUnless { id in owners.articles.created }
            if (article == previous) continue
            val changes = diff(article.fields(owners), previous?.fields(owners))
            if (changes.isNotEmpty()) add(LocalMutation(owners.articles.rows.getValue(id).localKey(),
                SyncReplicationLane.ARTICLE_STATE, SyncMutationType.UPSERT, changes))
        }
    }

    /** 关系身份和代次同源提交；普通字段缺键表示不覆盖，显式 null 表示清空。 */
    private fun diff(current: JsonObject, previous: JsonObject?): JsonObject {
        if (previous == null) return current
        val changed = current.filter { (field, value) -> previous[field] != value }.toMutableMap()
        for (parent in listOf("group", "feed")) {
            val id = "${parent}SyncId"
            val generation = "${parent}Generation"
            if (id !in changed && generation !in changed) continue
            changed[id] = current.getValue(id)
            changed[generation] = current.getValue(generation)
        }
        return JsonObject(changed)
    }

    /** 全局删除按文章、来源、分组提交；本地过期清理本身不走此路径。 */
    private fun removed(delta: Delta, owners: Owners): LocalLibraryDeletes.Removed {
        val (_, before, after) = delta
        return LocalLibraryDeletes.Removed(
            groups = (before.groups.keys - after.groups.keys).map(owners.groups.rows::getValue),
            feeds = (before.feeds.keys - after.feeds.keys).map(owners.feeds.rows::getValue),
            articles = (before.links.keys - after.links.keys).map(owners.articles.rows::getValue),
        )
    }

    /** 来源只发布共享选项，不携带本机账户和缓存信息。 */
    private fun Feed.fields(owners: Owners) = buildJsonObject {
        val group = owners.groups.rows.getValue(groupId)
        put("name", name)
        put("url", url)
        put("sourceType", sourceType.name.lowercase())
        put("icon", JsonPrimitive(icon))
        put("isNotification", isNotification)
        put("isFullContent", isFullContent)
        put("isBrowser", isBrowser)
        put("groupSyncId", group.syncId)
        put("groupGeneration", group.generation)
    }

    /** 列表 HTML 属于文章字段；单独抓取的全文只在正文入口发布引用。 */
    private fun Article.fields(owners: Owners) = buildJsonObject {
        val feed = owners.feeds.rows.getValue(feedId)
        put("title", title)
        put("url", link)
        put("author", JsonPrimitive(author))
        put("publishedAt", date.time)
        put("description", shortDescription)
        put("contentHtml", rawDescription)
        put("imageUrl", JsonPrimitive(img))
        put("isUnread", isUnread)
        put("isStarred", isStarred)
        put("isReadLater", isReadLater)
        put("feedSyncId", feed.syncId)
        put("feedGeneration", feed.generation)
    }
}
