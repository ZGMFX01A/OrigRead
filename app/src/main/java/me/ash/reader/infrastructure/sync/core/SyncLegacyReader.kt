package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.decodeFromString
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncEntityType

/** Reader 主事务内的依赖顺序：元数据、授权、父子业务行、字段证据、别名、删除、配置。 */
class SyncLegacyReader @Inject constructor(
    private val database: AndroidDatabase,
    private val config: SyncLegacyConfig,
    private val blobState: SyncBlobStateService,
) {
    @Inject lateinit var trust: SyncLegacySnapshotTrust
    @Inject lateinit var applier: AndroidSyncBusinessApplier

    private val json = legacySnapshotJson
    // 旧单包的删除回调只绑定独立的解析器，不能改写会话共享实例的清理策略。
    private val aliasResolver = AndroidSyncAliasResolver(database).withFeedDeleteCleanup { config.removeFeed(it, alias = true) }

    /** 单片同时恢复正文索引与寄存器，处理完文章后即可释放整片正文。配置需等删除投影完成。 */
    internal suspend fun materialize(scope: LegacyInstallScope, plan: LegacyProjectionPlan, rebase: SyncLegacyRebase): Int {
        val article = SyncReplicationLane.ARTICLE_STATE.wireName
        val library = SyncReplicationLane.LIBRARY.wireName
        if (article in scope.lanes && library !in scope.lanes) {
            throw SnapshotDependencyMissingError("ARTICLE_STATE Snapshot requires LIBRARY in the same selected Snapshot scope")
        }
        val core = load(scope, SyncReplicationLane.CORE_META.wireName)
        runCatching { json.parseToJsonElement(core.shard.entityStateJson) }.getOrElse {
            throw SnapshotCorruptedError("Corrupted CORE_META entityStateJson: ${it.message}")
        }
        val auth = load(scope, SyncReplicationLane.AUTH.wireName)
        trust.validateAuthShard(scope.space, auth.shard.entityStateJson)
        val aliases = LegacyReaderAliases.install(database, aliasResolver, scope to core.shard.causalMergeMetadataJson)
        val identities = LegacyInstallIdentities(database, scope, aliases)
        val entities = LegacyReaderEntities(database, scope, identities)
        val registers = LegacySnapshotRegisters(database.syncInboxDao(), scope, plan.evidence)
        registers.restore(core)
        registers.restore(auth)
        var count = 0
        if (library in scope.lanes) {
            val lane = load(scope, library)
            val values = LegacyReaderValues(aliases, lane, registers.restore(lane))
            count += entities.library(values)
        }
        if (article in scope.lanes) {
            val lane = load(scope, article)
            val values = LegacyReaderValues(aliases, lane, registers.restore(lane))
            count += entities.articles(lane, values, applier)
        }
        val settings = SyncReplicationLane.CONFIG.wireName.takeIf { it in scope.lanes }?.let { load(scope, it) }
        val configFields = settings?.let { registers.restore(it) }.orEmpty()
        val chat = SyncReplicationLane.AI_HISTORY.wireName
        if (chat in scope.lanes) registers.restore(load(scope, chat))
        restoreTombstones(scope, plan)
        aliases.reconcile(scope, aliasResolver)
        // Reader 的来源回执与业务同事务提交；聊天库的回执必须等真实投影完成。
        if (settings != null) config.restore(scope, LegacyConfigInput(settings, aliases, configFields))
        val readerLanes = scope.lanes - chat
        plan.evidence.complete(database.syncInboxDao(), readerLanes)
        rebase.baseline(scope, readerLanes)
        return count
    }

    /** 只恢复元数据与引用，缺少物理字节的正文不标为 READY。 */
    private suspend fun load(scope: LegacyInstallScope, lane: String): LegacySnapshotLane {
        val shard = scope.input.load(lane)
        val manifests = runCatching {
            json.decodeFromString<List<SyncBlobManifestWire>>(shard.blobManifestIndexJson.ifBlank { "[]" })
        }.getOrElse { throw SnapshotCorruptedError("Corrupted Blob manifest index in lane $lane: ${it.message}") }
        val references = runCatching {
            json.decodeFromString<List<SyncBlobReferenceWire>>(shard.blobReferenceIndexJson.ifBlank { "[]" })
        }.getOrElse { throw SnapshotCorruptedError("Corrupted Blob reference index in lane $lane: ${it.message}") }
        validateReferences(lane, manifests.map { it.hash }.toSet(), references)
        blobState.clearMaterializedLaneReferences(scope.space, lane)
        for (manifest in manifests.sortedBy { it.hash }) {
            blobState.registerManifest(manifest, SyncBlobAvailabilityState.BLOB_MISSING, scope.now)
        }
        for (reference in references) {
            blobState.addReference(
                syncSpaceId = scope.space, lane = lane, ownerEntityType = reference.ownerEntityType,
                ownerEntitySyncId = reference.ownerEntitySyncId, ownerEntityGeneration = reference.ownerEntityGeneration,
                referenceKind = reference.referenceKind, hash = reference.hash, now = scope.now,
            )
        }
        return LegacySnapshotLane(shard)
    }

    /** 快照没有日志所有权，所有引用都必须能在同一分片找到清单。 */
    private fun validateReferences(lane: String, hashes: Set<String>, references: List<SyncBlobReferenceWire>) {
        for (reference in references) {
            if (reference.ownerEntityType == "__operation__") {
                throw SnapshotCorruptedError("Snapshot Blob index must not contain Operation-owned references")
            }
            if (reference.replicationLaneId != lane) {
                throw SnapshotCorruptedError("Blob reference lane ${reference.replicationLaneId} does not match shard $lane")
            }
            if (reference.hash !in hashes) throw SnapshotCorruptedError("Blob reference ${reference.hash} has no manifest in the same shard")
        }
    }

    /** 子实体先删；扩展自己的物理删除留到主库提交之后，Reader 仍记录全部删除见证。 */
    private suspend fun restoreTombstones(scope: LegacyInstallScope, plan: LegacyProjectionPlan) {
        val identities = LegacyInstallIdentities(database, scope)
        for (lane in scope.lanes.sortedBy(::tombstoneLanePriority)) {
            for (row in plan.deletions.getValue(lane)) {
                database.syncInboxDao().upsertTombstone(row)
                if (!plan.owned(row.entityType)) projectDeletion(scope, identities, row)
                aliasResolver.reconcileDeleteWins(
                    syncSpaceId = scope.space, entityType = row.entityType, syncId = row.entitySyncId,
                    generation = row.entityGeneration, now = scope.now,
                )
            }
        }
    }

    /** 文章必须在 Feed 及其分组之前处理。 */
    private fun tombstoneLanePriority(lane: String): Int =
        when (lane) {
            SyncReplicationLane.ARTICLE_STATE.wireName -> 0
            SyncReplicationLane.LIBRARY.wireName -> 1
            else -> 2
        }

    /** 暂停域或未声明的子行不能被父表的外键级联隐式删除。 */
    private suspend fun requireChildrenDeleted(account: Int, type: String, localId: String) {
        val children = when (type) {
            SyncEntityType.FEED.wireName -> database.articleDao().countByFeedId(account, localId) > 0
            SyncEntityType.GROUP.wireName -> database.feedDao().queryByGroupId(account, localId).isNotEmpty()
            else -> false
        }
        if (children) throw SyncRebaseUnsafeException("REBASE_UNSAFE: Snapshot deletion still has live child entities: $type")
    }

    /** 旧代墓碑不删除复活实体，较新墓碑同步推进本机映射代次。 */
    private suspend fun projectDeletion(scope: LegacyInstallScope, identities: LegacyInstallIdentities, row: SyncTombstoneEntity) {
        val mapping = identities.find(row.entityType, row.entitySyncId) ?: return
        if (row.entityGeneration < mapping.generation) return
        requireChildrenDeleted(scope.account, row.entityType, mapping.localId)
        when (row.entityType) {
            SyncEntityType.ARTICLE.wireName -> {
                blobState.removeOwnerReferences(
                    syncSpaceId = scope.space, lane = SyncReplicationLane.ARTICLE_STATE.wireName,
                    ownerEntityType = row.entityType, ownerEntitySyncId = row.entitySyncId, ownerEntityGeneration = row.entityGeneration,
                )
                database.openHelper.writableDatabase.execSQL(
                    "DELETE FROM article WHERE id=? AND accountId=?", arrayOf(mapping.localId, scope.account),
                )
            }
            SyncEntityType.FEED.wireName -> {
                database.feedDao().queryById(mapping.localId)?.takeIf { it.accountId == scope.account }?.let { feed ->
                    database.feedDao().delete(feed)
                    config.removeFeed(feed.id, alias = false)
                }
            }
            SyncEntityType.GROUP.wireName -> {
                database.groupDao().queryById(mapping.localId)?.takeIf { it.accountId == scope.account }?.let {
                    database.groupDao().delete(it)
                }
            }
            SyncEntityType.WEBSITE_PARSE_PREFERENCE.wireName, SyncEntityType.RSSHUB_SUBSCRIPTION_SOURCE.wireName ->
                identities.find(SyncEntityType.FEED.wireName, mapping.localId)?.let { config.removeSetting(row.entityType, it.localId) }
        }
        identities.advance(mapping, row.entityGeneration)
    }
}
