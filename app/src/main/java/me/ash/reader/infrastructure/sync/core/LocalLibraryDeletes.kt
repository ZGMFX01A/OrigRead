package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** 本机过期清理与真正删除订阅分开。后者还需覆盖别名和只留存在同步历史里的子文章。 */
class LocalLibraryDeletes @Inject constructor(
    private val database: AndroidDatabase,
    private val identities: LocalMutationIdentities,
    private val fields: SyncFieldStateRows,
) {
    @Inject lateinit var retained: SyncRetainedFieldMerge

    /** 本机旧归档会随订阅外键级联消失，必须先保存可验证的旧关系。 */
    internal suspend fun preserveArchives(context: SyncWritableActorContext, feeds: Set<String>) {
        feeds.chunked(LOCAL_MUTATION_KEYS).forEach {
            database.syncInboxDao().retainOldArchives(context.localAccountId, context.syncSpaceId, it)
        }
    }

    internal data class Removed(
        val groups: List<SyncIdentityMappingEntity>,
        val feeds: List<SyncIdentityMappingEntity>,
        val articles: List<SyncIdentityMappingEntity>,
    )

    /** 补齐其他物理别名下的现存业务行，按子到父顺序签发删除。 */
    internal suspend fun collect(context: SyncWritableActorContext, removed: Removed): List<LocalMutation> {
        if (removed.articles.isEmpty() && removed.feeds.isEmpty() && removed.groups.isEmpty()) return emptyList()
        val space = context.syncSpaceId
        val groups = expand(space, "group", removed.groups)
        val feeds = removed.feeds + childFeeds(context, groups.siblings)
        val parents = expand(space, "feed", feeds)
        preserveArchives(context, parents.siblings.mapTo(hashSetOf()) { it.localId })
        val articles = removed.articles + childArticles(context, parents.siblings)
        val prior = previousChildren(context, parents, articles.mapTo(hashSetOf()) { it.syncId })
        val siblings = Removed(groups.siblings, parents.siblings, expand(space, "article", articles).siblings)
        removeSiblings(context.localAccountId, siblings)
        val owners = articles.map { it.localKey() } + prior + feeds.map { it.localKey() } + removed.groups.map { it.localKey() }
        return owners.map { key ->
            val lane = if (key.type == "article") SyncReplicationLane.ARTICLE_STATE else SyncReplicationLane.LIBRARY
            LocalMutation(key, lane, SyncMutationType.GLOBAL_DELETE)
        }
    }

    /** 其他别名若仍有本机行，必须在本事务中一起移除，不让它们在下一轮刷新重新发布。 */
    private suspend fun removeSiblings(account: Int, siblings: Removed) {
        val inbox = database.syncInboxDao()
        siblings.articles.map { it.localId }.chunked(LOCAL_MUTATION_KEYS).forEach { inbox.deleteAliasArticles(account, it) }
        siblings.feeds.map { it.localId }.chunked(LOCAL_MUTATION_KEYS).forEach { inbox.deleteAliasFeeds(account, it) }
        siblings.groups.map { it.localId }.chunked(LOCAL_MUTATION_KEYS).forEach { inbox.deleteAliasGroups(account, it) }
    }

    private data class Component(
        val members: Set<Pair<String, Long>>,
        val direct: Set<String>,
        val siblings: List<SyncIdentityMappingEntity>,
    )

    /** 其他代次的本机行不在删除范围；直接身份用于匹配旧格式不含父代次的文章。 */
    private suspend fun expand(space: String, type: String, owners: List<SyncIdentityMappingEntity>): Component {
        val inbox = database.syncInboxDao()
        val aliases = inbox.localAliases(space, owners.map { it.localKey() })
        val members = owners.flatMap { owner -> aliases.members(owner).map { it to owner.generation } }.toSet()
        val direct = owners.mapTo(hashSetOf()) { it.syncId }
        val other = members.map { it.first }.filterNot { it in direct }
        val siblings = other.chunked(LOCAL_MUTATION_KEYS).flatMap { inbox.mappedAliases(space, type, it) }
            .filter { (it.syncId to it.generation) in members }
        return Component(members, direct + siblings.map { it.syncId }, siblings)
    }

    /** 不能依赖分组外键级联直接丢掉尚未登记删除的订阅。 */
    private suspend fun childFeeds(
        context: SyncWritableActorContext, groups: List<SyncIdentityMappingEntity>,
    ): List<SyncIdentityMappingEntity> {
        if (groups.isEmpty()) return emptyList()
        val ids = groups.map { it.localId }.chunked(LOCAL_MUTATION_KEYS)
            .flatMap { database.syncInboxDao().childFeeds(context.localAccountId, it) }
        val children = ids.chunked(LOCAL_MUTATION_KEYS).flatMap { database.feedDao().queryByIds(it) }.associateBy { it.id }
        return identities.resolve(context.syncSpaceId, identities.feedInput(children)).rows.values.toList()
    }

    /** 别名来源仍有真实行时，登记其文章后再让同代组件统一移除本机行。 */
    private suspend fun childArticles(
        context: SyncWritableActorContext, feeds: List<SyncIdentityMappingEntity>,
    ): List<SyncIdentityMappingEntity> {
        if (feeds.isEmpty()) return emptyList()
        val links = feeds.map { it.localId }.chunked(LOCAL_MUTATION_KEYS)
            .flatMap { database.syncInboxDao().childArticleLinks(context.localAccountId, it) }.associateBy { it.id }
        return identities.resolve(context.syncSpaceId, identities.articleInput(links, feeds.associateBy { it.localId }))
            .rows.values.toList()
    }

    /** 父 ID 只提供候选范围，不能以某个败选成员曾属于该 Feed 为由删除整个别名组件。 */
    private suspend fun previousChildren(
        context: SyncWritableActorContext, parents: Component, explicit: Set<String>,
    ): List<ReaderEntityKey> {
        val space = context.syncSpaceId
        val inbox = database.syncInboxDao()
        val rows = parents.members.chunked(PARENT_BATCH).flatMap { batch ->
            val fields = batch.map { JsonPrimitive(it.first).toString() }
            val markers = batch.map { (id, generation) -> "$generation:$id" }
            inbox.missingArticleParents(context.localAccountId, fields, markers)
        }.filterNot { it.id in explicit }.associateBy { ReaderEntityKey(space, "article", it.id, it.generation) }
        val aliases = inbox.localAliases(space, rows.keys.toList())
        val components = rows.keys.groupBy(aliases::representative)
        return components.values.mapNotNull { matches ->
            val owner = matches.first()
            val row = rows.getValue(owner)
            val shared = aliases.members(owner).size > 1
            val parent = if (shared) sharedParent(owner, row) else recordedParent(owner, row)
            if (parent.generation == null && parent.id !in parents.direct) return@mapNotNull null
            owner.takeIf { (parent.id to (parent.generation ?: 0L)) in parents.members }
        }
    }

    /** 纯创世记录没有寄存器时使用清理时留存的父代次；已存在版本却没有可选候选必须中止。 */
    private suspend fun sharedParent(owner: ReaderEntityKey, row: LocalArticleParent): ReaderParent {
        retained.articleParent(owner)?.let { return it }
        check(row.parentToken == null) { "Article alias parent has no admissible candidate: ${owner.id}" }
        return recordedParent(owner, row)
    }

    /** 只有无寄存器的清理前像才以本机记录的代次为准，字段证据必须与父 ID 同源。 */
    private fun recordedParent(owner: ReaderEntityKey, row: LocalArticleParent): ReaderParent {
        val token = row.parentToken
        if (token == null) {
            return ReaderParent(row.parent.substringAfter(':'), row.parent.substringBefore(':').toLong())
        }
        val value = if (row.generationToken != null && SyncVersionToken.sameOrigin(token, row.generationToken)) {
            row.parentGeneration
        } else fields.findPaired(owner.candidates("feedGeneration"), token)?.valueJson
        val generation = value?.let { Json.parseToJsonElement(it) }.readerGeneration("feedGeneration")
        return ReaderParent(Json.parseToJsonElement(row.parent).jsonPrimitive.content, generation)
    }

    private companion object {
        /** 每个父项同时绑定一个协议值和一个私有清理键。 */
        const val PARENT_BATCH = LOCAL_MUTATION_KEYS / 2
    }
}
