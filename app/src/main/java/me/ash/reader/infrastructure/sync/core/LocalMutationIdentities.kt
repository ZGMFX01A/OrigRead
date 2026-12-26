package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.repository.ArticleIdentityLink
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncCanonicalIdentity
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** 每种实体一次读取已知身份与墓碑，未映射项才计算创建时的候选键。 */
class LocalMutationIdentities @Inject constructor(private val database: AndroidDatabase) {
    internal data class Input(
        val type: SyncEntityType,
        val localIds: Set<String>,
        val revived: Set<String> = emptySet(),
        val deterministic: Boolean = false,
        val candidate: (String) -> String? = { null },
    )
    internal data class Result(
        val rows: Map<String, SyncIdentityMappingEntity>,
        val created: Set<String>,
    )

    /** 只在业务复活时提代。确定性身份即使映射丢失，仍须检查同一逻辑 ID 的删除见证。 */
    internal suspend fun resolve(space: String, input: Input): Result {
        val known = mapped(space, input.type.wireName, input.localIds)
        val created = input.localIds - known.keys
        val additions = insert(space, input, created)
        val now = System.currentTimeMillis()
        val revived = input.revived.mapNotNull { id ->
            val row = known[id] ?: return@mapNotNull null
            val tombstone = row.deletedGeneration ?: return@mapNotNull null
            if (tombstone < row.identity.generation) return@mapNotNull null
            row.identity.copy(generation = Math.addExact(tombstone, 1L), updatedAt = now)
        }
        if (revived.isNotEmpty()) database.syncIdentityMappingDao().updateAll(revived)
        val rows = known.mapValues { it.value.identity } + (additions + revived).associateBy { it.localId }
        return Result(rows, created)
    }

    /** 旧配置可能只剩墓碑。新映射要按逻辑身份批量恢复代次，普通新增不查历史。 */
    private suspend fun insert(space: String, input: Input, localIds: Set<String>): List<SyncIdentityMappingEntity> {
        if (localIds.isEmpty()) return emptyList()
        val ids = localIds.associateWith { local ->
            if (input.deterministic) SyncCanonicalIdentity.configRuleSyncId(input.type, local)
            else SyncCanonicalIdentity.newSyncId()
        }
        val inbox = database.syncInboxDao()
        val deleted = if (input.deterministic) ids.values.chunked(LOCAL_MUTATION_KEYS)
            .flatMap { inbox.deletedOwners(space, input.type.wireName, it) }
            .associateBy { it.entitySyncId } else emptyMap()
        val now = System.currentTimeMillis()
        val additions = ids.map { (localId, syncId) ->
            val tombstone = deleted[syncId]?.entityGeneration
            val generation = when {
                tombstone == null -> 0L
                localId in input.revived -> Math.addExact(tombstone, 1L)
                else -> tombstone
            }
            SyncIdentityMappingEntity(syncSpaceId = space, entityType = input.type.wireName,
                localId = localId, syncId = syncId, generation = generation, canonicalKey = input.candidate(localId),
                createdAt = now, updatedAt = now)
        }
        inbox.insertLocalMappings(additions)
        return additions
    }

    /** 标记已读和写正文只读取未映射文章的轻量父关系，不加载历史正文。 */
    internal suspend fun articles(context: SyncWritableActorContext, ids: Set<String>): Map<String, SyncIdentityMappingEntity> {
        val known = mapped(context.syncSpaceId, "article", ids)
        val missing = ids - known.keys
        val existing = known.mapValues { it.value.identity }
        if (missing.isEmpty()) return existing
        val links = missing.chunked(LOCAL_MUTATION_KEYS).flatMap {
            database.syncInboxDao().articleLinks(context.localAccountId, it)
        }.associateBy { it.id }
        check(links.keys == missing) { "Cannot map missing article in account ${context.localAccountId}" }
        val feeds = links.values.map { it.feedId }.distinct().chunked(LOCAL_MUTATION_KEYS)
            .flatMap { database.feedDao().queryByIds(it) }.filter { it.accountId == context.localAccountId }.associateBy { it.id }
        val parents = resolve(context.syncSpaceId, feedInput(feeds))
        val created = insert(context.syncSpaceId, articleInput(links, parents.rows), missing)
        return existing + created.associateBy { it.localId }
    }

    /** 别名和已删除来源仍保留映射，配置清理不得依赖父业务行仍可查。 */
    internal suspend fun feeds(space: String, ids: Set<String>) =
        mapped(space, "feed", ids).mapValues { it.value.identity }

    private suspend fun mapped(space: String, type: String, ids: Set<String>) =
        ids.chunked(LOCAL_MUTATION_KEYS).flatMap { database.syncInboxDao().mappedRows(space, type, it) }
            .associateBy { it.identity.localId }

    /** URL 变化不重算已持久化的候选键。 */
    internal fun feedInput(feeds: Map<String, Feed>, revived: Set<String> = emptySet()) =
        Input(SyncEntityType.FEED, feeds.keys, revived) { id ->
            val feed = feeds.getValue(id)
            SyncCanonicalIdentity.feedCandidateKey(feed.sourceType, feed.url)
        }

    /** 删除使用 before 中的链接与父身份，不再从已删除的业务行查询。 */
    internal fun articleInput(
        links: Map<String, ArticleIdentityLink>,
        feeds: Map<String, SyncIdentityMappingEntity>,
        revived: Set<String> = emptySet(),
    ) = Input(SyncEntityType.ARTICLE, links.keys, revived) { id ->
        val link = links.getValue(id)
        SyncCanonicalIdentity.articleCandidateKey(feeds.getValue(link.feedId).canonicalKey, link.link)
    }
}
