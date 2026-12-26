package me.ash.reader.infrastructure.sync.core

import java.util.UUID
import javax.inject.Inject
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.domain.model.article.Article
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.model.group.Group
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** 胶囊按本地产品键关联身份；缺少同步身份的产品行仍须进入本地保全区。 */
internal class LegacyRecoveryIdentities(rows: List<SyncIdentityMappingEntity>) {
    private val byType = rows.groupBy { it.entityType }.mapValues { entry -> entry.value.associateBy { it.localId } }
    val groups = byType[SyncEntityType.GROUP.wireName].orEmpty()
    val feeds = byType[SyncEntityType.FEED.wireName].orEmpty()
    val articles = byType[SyncEntityType.ARTICLE.wireName].orEmpty()

    /** 不携带设备本地 ID，按原胶囊协议对类型及同步键排序。 */
    fun mappings() = byType.values.flatMap { it.values }.map {
        GenesisMappingSnapshot(entityType = it.entityType, syncId = it.syncId, canonicalKey = it.canonicalKey, generation = it.generation)
    }.sortedWith(compareBy(GenesisMappingSnapshot::entityType, GenesisMappingSnapshot::syncId))

    /** 配置引用必须能还原到已知 Feed，不能在恢复时丢掉父键。 */
    fun requireFeed(id: String) = feeds[id]
        ?: throw SyncRebaseUnsafeException("REBASE_UNSAFE: configuration references unmapped feed $id")

    /** 六类产品配置以相同的身份和代次信封写入，实体字段由各自的产品仓库提供。 */
    fun config(type: SyncEntityType, localId: String, fields: JsonObject): JsonObject {
        val mapping = byType[type.wireName]?.get(localId)
            ?: throw SyncRebaseUnsafeException("REBASE_UNSAFE: ${type.wireName}/$localId has no Sync identity")
        return buildJsonObject {
            put("entityType", mapping.entityType)
            put("entitySyncId", mapping.syncId)
            put("generation", mapping.generation)
            put("fields", fields)
        }
    }
}

/** 一次读取当前账户，分别输出可用同步键恢复的记录和只能在本机恢复的记录。 */
private class RecoveryReaderRows(val groups: List<Group>, val feeds: List<Feed>, val articles: List<Article>) {
    /** 订阅只引用本机映射过的父代次，不从远端 URL 推断。 */
    fun library(index: LegacyRecoveryIdentities): GenesisLibraryState {
        val mappedGroups = groups.mapNotNull { group ->
            index.groups[group.id]?.let { GenesisGroupSnapshot(syncId = it.syncId, name = group.name) }
        }
        val mappedFeeds = feeds.mapNotNull { feed ->
            val mapping = index.feeds[feed.id] ?: return@mapNotNull null
            val group = index.groups[feed.groupId] ?: return@mapNotNull null
            GenesisFeedSnapshot(
                syncId = mapping.syncId, groupSyncId = group.syncId, groupGeneration = group.generation,
                name = feed.name, icon = feed.icon, url = feed.url, sourceType = feed.sourceType.name.lowercase(),
                isNotification = feed.isNotification, isFullContent = feed.isFullContent, isBrowser = feed.isBrowser,
            )
        }
        return GenesisLibraryState(groups = mappedGroups.sortedBy { it.syncId }, feeds = mappedFeeds.sortedBy { it.syncId })
    }

    /** 正文引用按实体和代次关联，旧代附件不能被复活的文章继承。 */
    fun articleState(index: LegacyRecoveryIdentities, hashes: Map<Pair<String, Long>, String>): GenesisArticleState {
        val rows = articles.mapNotNull { article ->
            val mapping = index.articles[article.id] ?: return@mapNotNull null
            val feed = index.feeds[article.feedId] ?: return@mapNotNull null
            GenesisArticleSnapshot(
                syncId = mapping.syncId, feedSyncId = feed.syncId, feedGeneration = feed.generation,
                title = article.title, author = article.author, link = article.link, date = article.date.time,
                description = article.shortDescription, contentHtml = article.rawDescription, imageUrl = article.img,
                isUnread = article.isUnread, isStarred = article.isStarred, isReadLater = article.isReadLater,
                fullContentHash = hashes[mapping.syncId to mapping.generation],
            )
        }
        return GenesisArticleState(articles = rows.sortedBy { it.syncId })
    }

    /** 未映射记录保留原查询顺序和本地外键，不作为新快照实体发送。 */
    fun unmapped(index: LegacyRecoveryIdentities): String = SyncOperationCanonicalizer.canonicalJson(buildJsonObject {
        put("schemaVersion", 1)
        put("groups", JsonArray(groups.filterNot { it.id in index.groups }.map { group ->
            buildJsonObject {
                put("localId", group.id)
                put("name", group.name)
                put("accountId", group.accountId)
            }
        }))
        put("feeds", JsonArray(feeds.filterNot { it.id in index.feeds }.map(::unmappedFeed)))
        put("articles", JsonArray(articles.filterNot { it.id in index.articles }.map(::unmappedArticle)))
    }.toString())

    /** 本机订阅保留本地分组键及产品来源。 */
    private fun unmappedFeed(feed: Feed) = buildJsonObject {
        put("localId", feed.id)
        put("name", feed.name)
        put("icon", feed.icon)
        put("url", feed.url)
        put("groupLocalId", feed.groupId)
        put("accountId", feed.accountId)
        put("isNotification", feed.isNotification)
        put("isFullContent", feed.isFullContent)
        put("isBrowser", feed.isBrowser)
        put("sourceType", feed.sourceType.name.lowercase())
    }

    /** 本机文章保留产品正文、阅读状态和最后更新时间。 */
    private fun unmappedArticle(article: Article) = buildJsonObject {
        put("localId", article.id)
        put("date", article.date.time)
        put("title", article.title)
        put("author", article.author)
        put("rawDescription", article.rawDescription)
        put("shortDescription", article.shortDescription)
        put("link", article.link)
        put("feedLocalId", article.feedId)
        put("accountId", article.accountId)
        put("isUnread", article.isUnread)
        put("isStarred", article.isStarred)
        put("isReadLater", article.isReadLater)
        put("updateAt", article.updateAt?.time)
    }
}

/** 从重放计划保全本机事实，胶囊读取与重放使用同一份操作 ID 和当前覆盖向量。 */
class SyncLegacyRecoveryCapsules @Inject constructor(
    private val database: AndroidDatabase,
    private val config: SyncLegacyConfig,
) {
    private val json = legacySnapshotJson

    internal data class LocalChanges(val coverage: SyncCoverageVector, val ids: List<String>, val pending: List<String>)

    /** 业务数据与回滚元数据均已采集成功后，才允许写入可供恢复的胶囊。 */
    internal suspend fun persist(scope: LegacyInstallScope, changes: LocalChanges, reason: String) {
        val (vector, operationIds, pendingOutboxIds) = changes
        val bundle = scope.bundle
        val now = scope.now
        val recoveryStateJson = buildLocalRecoveryState(bundle.syncSpaceId, vector)
        database.syncGenesisDao().upsertRecoveryCapsule(
            SyncRecoveryCapsuleEntity(
                capsuleId = "recovery:" + UUID.randomUUID(),
                syncSpaceId = bundle.syncSpaceId,
                targetSnapshotBundleId = bundle.snapshotBundleId,
                coverageJson = SyncOperationCanonicalizer.canonicalJson(json.encodeToString(vector)),
                operationIdsJson = SyncOperationCanonicalizer.canonicalJson(json.encodeToString(operationIds.sorted())),
                pendingOutboxIdsJson =
                    SyncOperationCanonicalizer.canonicalJson(json.encodeToString(pendingOutboxIds.sorted())),
                recoveryStateJson = recoveryStateJson,
                reason = reason,
                createdAt = now,
            )
        )
    }

    /** 每类映射和每张业务表各读取一次，避免逐文章查 Feed、文章或正文引用。 */
    private suspend fun buildLocalRecoveryState(space: String, coverage: SyncCoverageVector): String {
        val binding = database.syncRuntimeDao().findBindingBySpace(space)
            ?: throw SyncRebaseUnsafeException("REBASE_UNSAFE: cannot capture recovery state without a Space binding")
        val account = binding.localAccountId
        val types = listOf(SyncEntityType.GROUP, SyncEntityType.FEED, SyncEntityType.ARTICLE) + legacyConfigTypes.values
        val index = LegacyRecoveryIdentities(types.flatMap { database.syncIdentityMappingDao().findByType(space, it.wireName) })
        val reader = RecoveryReaderRows(
            database.groupDao().queryAll(account), database.feedDao().queryAll(account),
            database.articleDao().queryAllByAccountId(account),
        )
        val state = LocalRecoveryStateSnapshot(
            mappings = index.mappings(), libraryState = reader.library(index),
            articleState = reader.articleState(index, articleHashes(space)), unmappedLocalStateJson = reader.unmapped(index),
            configRulesJson = config.exportRules(), configStateJson = config.capture(index),
            fieldVersions = versions(space), rollbackBaselines = baselines(space), tombstones = tombstones(space),
            aliasEdges = aliases(space), coverage = coverage,
        )
        return SyncOperationCanonicalizer.canonicalJson(json.encodeToString(state))
    }

    /** DAO 已按 hash 排序，同一所有者沿用旧查询选中的首个正文引用。 */
    private suspend fun articleHashes(space: String): Map<Pair<String, Long>, String> {
        val references = database.syncBlobDao().listReferencesForLane(space, SyncReplicationLane.ARTICLE_STATE.wireName)
        return buildMap {
            for (row in references) {
                if (row.ownerEntityType == SyncEntityType.ARTICLE.wireName && row.referenceKind == SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND) {
                    putIfAbsent(row.ownerEntitySyncId to row.ownerEntityGeneration, row.hash)
                }
            }
        }
    }

    /** 字段胜者保留原令牌、代次与来源操作。 */
    private suspend fun versions(syncSpaceId: String) = database.syncInboxDao().listFieldVersions(syncSpaceId).map {
        RecoveryFieldVersionSnapshot(
            entityType = it.entityType, entitySyncId = it.entitySyncId, fieldId = it.fieldId,
            entityGeneration = it.entityGeneration, versionToken = it.versionToken,
            sourceOperationId = it.sourceOperationId, valueJson = it.valueJson,
        )
    }

    /** 撤销操作时需要原来可回退的基线值。 */
    private suspend fun baselines(syncSpaceId: String) = database.syncInboxDao().listRollbackBaselines(syncSpaceId).map {
        RecoveryRollbackBaselineSnapshot(
            entityType = it.entityType, entitySyncId = it.entitySyncId, fieldId = it.fieldId,
            entityGeneration = it.entityGeneration, valueJson = it.valueJson,
        )
    }

    /** 删除证明与本机已删除的业务行分别保全。 */
    private suspend fun tombstones(syncSpaceId: String) = database.syncInboxDao().listTombstones(syncSpaceId).map {
        RecoveryTombstoneSnapshot(
            entityType = it.entityType, entitySyncId = it.entitySyncId, entityGeneration = it.entityGeneration,
            versionToken = it.versionToken, sourceOperationId = it.sourceOperationId,
        )
    }

    /** 原始别名边的两端代次不能由当前映射反推。 */
    private suspend fun aliases(syncSpaceId: String) = database.syncAliasDao().listEdges(syncSpaceId).map {
        SyncAliasEdgePayloadV1(
            targetEntityType = it.entityType, leftSyncId = it.leftSyncId, leftGeneration = it.leftGeneration,
            rightSyncId = it.rightSyncId, rightGeneration = it.rightGeneration,
        )
    }
}
