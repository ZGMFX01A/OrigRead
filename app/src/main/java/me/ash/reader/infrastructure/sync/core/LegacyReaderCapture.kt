package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import me.ash.reader.infrastructure.db.AndroidDatabase
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** 切点内的直接身份和正文引用各批读一次。无本地行的别名也可独立拥有同代正文引用。 */
internal class LegacyReaderRows(val entries: List<SyncIdentityMappingEntity>, references: List<SyncBlobReferenceEntity>) {
    val synced = entries.associateBy { it.entityType to it.syncId }
    private val bodies = references.filter {
        it.ownerEntityType == "article" && it.referenceKind == SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND
    }.groupBy({ it.ownerEntitySyncId to it.ownerEntityGeneration }, { it.hash })

    fun hashes(id: String, generation: Long) = bodies[id to generation].orEmpty()
}

/** 同一个 cut 的映射按本地身份和同步身份各建一次索引，不能在查父关系时回退到另一账户。 */
internal class LegacyMappings(
    val rows: LegacyReaderRows,
    aliases: List<LegacyAliasMember>,
    val predecessors: Map<SyncFieldStateRows.Candidates, GenesisFieldVersionSnapshot>,
) {
    private val local = rows.entries.associateBy { it.entityType to it.localId }
    private val variants = aliases.groupBy { it.key.type to it.physicalId }
    val members = aliases.associateBy { it.key.type to it.key.id }
    val snapshots = rows.entries.map { GenesisMappingSnapshot(
        entityType = it.entityType, syncId = it.syncId, canonicalKey = it.canonicalKey, generation = it.generation,
    ) }.sortedWith(compareBy(GenesisMappingSnapshot::entityType, GenesisMappingSnapshot::syncId))

    /** V1 专用实体按 type:id 记录代次，不能把一个无行身份的两代字段折叠到同一实体。 */
    init {
        check(members.size == aliases.size) { "REBASE_UNSAFE: conflicting alias generations in legacy Snapshot" }
    }

    fun generation(type: String, id: String) = members[type to id]?.key?.generation ?: rows.synced.getValue(type to id).generation
    fun localId(type: String, id: String) = rows.synced.getValue(type to id).localId

    /** Backfill 后仍缺身份是数据错误，不能省略该实体再发布。 */
    fun requireLocal(type: String, id: String) =
        checkNotNull(local[type to id]) { "Missing Genesis mapping: $type/$id" }

    /** 同一物理行只展开一次；没有共享证据的普通行保持原有编码。 */
    fun <T> variants(mapping: SyncIdentityMappingEntity, row: T, project: (LegacyAliasMember, T) -> T): List<T> =
        variants[mapping.entityType to mapping.syncId]?.map { project(it, row) } ?: listOf(row)
}

/** Reader 物化状态的读取边界。正文缓存准备与已登记附件区分开，旧库不得把未下载正文改成空值。 */
class LegacyReaderCapture @Inject constructor(
    private val database: AndroidDatabase,
    private val aliases: LegacyAliasCapture,
) {
    /** 核对切点前的新增身份；只读取全量包实际需要的通道，AI 映射由扩展维护。 */
    internal suspend fun mappings(space: String, facts: LegacyShardMetadata.State, fields: LegacySnapshotFields): LegacyMappings {
        val dao = database.syncIdentityMappingDao()
        val entries = LEGACY_READER_LANES.flatMap(::snapshotEntityTypesForLane)
            .flatMap { dao.findByType(space, it) }
        val references = database.syncBlobDao().listReferencesForLane(space, SyncReplicationLane.ARTICLE_STATE.wireName)
        return aliases.capture(LegacyReaderRows(entries, references), facts, fields)
    }

    /** 保留包内同步 ID 排序；分组写入标识为实际父代次。 */
    internal suspend fun library(account: Int, mappings: LegacyMappings): GenesisLibraryState {
        val groups = database.groupDao().queryAll(account).flatMap { group ->
            val mapping = mappings.requireLocal("group", group.id)
            mappings.variants(mapping, GenesisGroupSnapshot(mapping.syncId, group.name), LegacyAliasMember::group)
        }
        val feeds = database.feedDao().queryAll(account).flatMap { feed ->
            val mapping = mappings.requireLocal("feed", feed.id)
            val parent = mappings.requireLocal("group", feed.groupId)
            SyncConfigExport.requireExportable("feed", buildJsonObject { put("url", feed.url); put("icon", feed.icon) })
            val row = GenesisFeedSnapshot(
                syncId = mapping.syncId, groupSyncId = parent.syncId, groupGeneration = parent.generation,
                name = feed.name, icon = feed.icon, url = feed.url, sourceType = feed.sourceType.name.lowercase(),
                isNotification = feed.isNotification, isFullContent = feed.isFullContent, isBrowser = feed.isBrowser,
            )
            mappings.variants(mapping, row, LegacyAliasMember::feed)
        }
        return GenesisLibraryState(
            groups = groups.sortedBy(GenesisGroupSnapshot::syncId),
            feeds = feeds.sortedBy(GenesisFeedSnapshot::syncId),
        )
    }

    /** 展开共享文章之前，先按直接身份自己的引用和寄存器确定其正文。 */
    internal suspend fun articles(input: SyncGenesisExecution.Capture, mappings: LegacyMappings, fields: LegacySnapshotFields): GenesisArticleState {
        val articles = database.articleDao().queryAllByAccountId(input.accountId).flatMap { article ->
            val mapping = mappings.requireLocal("article", article.id)
            val parent = mappings.requireLocal("feed", article.feedId)
            val row = GenesisArticleSnapshot(
                syncId = mapping.syncId, feedSyncId = parent.syncId, feedGeneration = parent.generation,
                title = article.title, author = article.author, link = article.link, date = article.date.time,
                description = article.shortDescription, contentHtml = article.rawDescription, imageUrl = article.img,
                isUnread = article.isUnread, isStarred = article.isStarred, isReadLater = article.isReadLater,
                fullContentHash = fields.body(mapping, mappings.rows.hashes(mapping.syncId, mapping.generation)),
            )
            mappings.variants(mapping, row, LegacyAliasMember::article)
        }
        return GenesisArticleState(articles = articles.sortedBy(GenesisArticleSnapshot::syncId))
    }

    private companion object {
        /** 只有这三组本地行映射进入 V1 的 CORE_META。 */
        val LEGACY_READER_LANES = listOf(SyncReplicationLane.LIBRARY, SyncReplicationLane.ARTICLE_STATE, SyncReplicationLane.CONFIG)
    }
}
