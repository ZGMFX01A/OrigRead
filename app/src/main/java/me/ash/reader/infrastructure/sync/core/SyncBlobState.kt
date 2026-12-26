package me.ash.reader.infrastructure.sync.core

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.Flow
import me.ash.reader.infrastructure.db.AndroidDatabase

@Entity(tableName = "sync_blob_manifest")
data class SyncBlobManifestEntity(
    @androidx.room.PrimaryKey val hash: String,
    val totalBytes: Long,
    val mediaType: String? = null,
    val compression: String? = null,
    val encryptionInfoJson: String? = null,
    val availabilityPolicy: String,
    val durability: String,
    val availabilityState: String,
    val failureReason: String? = null,
    val referenceCount: Long = 0,
    val persistedAt: Long? = null,
    val lastAccessedAt: Long? = null,
)

@Entity(
    tableName = "sync_blob_reference",
    primaryKeys = [
        "syncSpaceId",
        "replicationLaneId",
        "ownerEntityType",
        "ownerEntitySyncId",
        "ownerEntityGeneration",
        "referenceKind",
        "hash",
    ],
)
data class SyncBlobReferenceEntity(
    val syncSpaceId: String,
    val replicationLaneId: String,
    val ownerEntityType: String,
    val ownerEntitySyncId: String,
    val ownerEntityGeneration: Long,
    val referenceKind: String,
    val hash: String,
    val createdAt: Long,
)

data class SyncBlobOwnerAvailabilityRow(
    val ownerEntityType: String,
    val ownerEntitySyncId: String,
    val ownerEntityGeneration: Long,
    val referenceKind: String,
    val availabilityState: String,
    val failureReason: String?,
)

@Serializable
data class SyncBlobReferenceWire(
    val replicationLaneId: String,
    val ownerEntityType: String,
    val ownerEntitySyncId: String,
    val ownerEntityGeneration: Long,
    val referenceKind: String,
    val hash: String,
)

@Entity(
    tableName = "sync_blob_persisted_ack",
    primaryKeys = ["syncSpaceId", "hash", "replicaId"],
)
data class SyncBlobPersistedAckEntity(
    val syncSpaceId: String,
    val hash: String,
    val replicaId: String,
    val totalBytes: Long,
    val persistedAt: Long,
    val storageGeneration: String? = null,
    val custodyState: String? = null,
)

/** 归档已删除 article 行，必须依据账户绑定和遗留身份映射原子标记当前代次；未绑定账户不产生记录。 */
private const val MARK_ARTICLE_BODY_EVICTED = """
    INSERT OR REPLACE INTO sync_local_eviction
        (syncSpaceId,entityType,entitySyncId,entityGeneration,resourceKind,evictedAt)
    SELECT m.syncSpaceId,m.entityType,m.syncId,m.generation,'$SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND',:now
    FROM sync_local_space_binding b JOIN sync_identity_mapping m ON m.syncSpaceId=b.syncSpaceId
    WHERE b.localAccountId=:accountId AND m.entityType='article'
"""

/** 仅记录未完成的本机投影；使用独立于配置、授权策略与备份导出项的键前缀。 */
private const val BODY_PENDING = "sync.article-body-pending:"

/** 未指定会话预算的调用者延续原补齐批次大小。 */
private const val DEFAULT_RETRYABLE_PAGE = 100

/** 缺件与本空间未完成的物化共用同一索引；游标使用不可变的上一页读取值。 */
private const val RETRYABLE_BLOBS = """
    SELECT DISTINCT m.* FROM sync_blob_manifest m
    INNER JOIN sync_blob_reference r ON r.hash=m.hash
    WHERE (m.availabilityState IN ('BLOB_MISSING','BLOB_FAILED') OR EXISTS(
        SELECT 1 FROM local_config_state WHERE `key`='$BODY_PENDING' || r.hash || ':' || r.syncSpaceId
    )) AND r.syncSpaceId=
"""

/** 优先补齐最久未访问的内容，时间相同则按唯一哈希稳定翻页。 */
private const val RETRY_ORDER = " ORDER BY COALESCE(m.lastAccessedAt, 0), m.hash LIMIT "

@Dao
interface SyncBlobDao {
    /** 全局字节恢复前，保留仍有正文引用的其他绑定空间的独立缓存义务。 */
    @Query("""
        INSERT OR IGNORE INTO local_config_state(`key`,value)
        SELECT DISTINCT '$BODY_PENDING' || r.hash || ':' || r.syncSpaceId, r.syncSpaceId
        FROM sync_blob_reference r JOIN sync_local_space_binding b ON b.syncSpaceId=r.syncSpaceId
        WHERE r.hash=:hash AND r.replicationLaneId='ARTICLE_STATE' AND r.ownerEntityType='article'
          AND r.referenceKind='$SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND'
          AND (:completedSpace IS NULL OR r.syncSpaceId<>:completedSpace)
    """)
    suspend fun preserveArticleProjections(hash: String, completedSpace: String?)

    /** 单篇安装失败只登记自己的空间，不改变其他账户的授权或已发布内容。 */
    @Query("""
        INSERT OR IGNORE INTO local_config_state(`key`,value)
        SELECT '$BODY_PENDING' || :hash || ':' || :space, :space
        WHERE EXISTS (SELECT 1 FROM sync_local_space_binding WHERE syncSpaceId=:space)
          AND EXISTS (SELECT 1 FROM sync_blob_reference WHERE hash=:hash AND syncSpaceId=:space
            AND replicationLaneId='ARTICLE_STATE' AND ownerEntityType='article'
            AND referenceKind='$SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND')
    """)
    suspend fun requireArticleProjection(space: String, hash: String)

    /** 只对当前账户的未完成投影复核缓存；暂停与准备阶段可保留本地重新抓取的独立正文。 */
    @Query("""
        SELECT EXISTS(
            SELECT 1 FROM (SELECT localAccountId AS accountId, syncSpaceId, lifecycleState FROM sync_local_space_binding) b
            JOIN local_config_state p ON p.value=b.syncSpaceId
            WHERE b.accountId=:accountId AND b.lifecycleState NOT IN ('PAUSED','PREPARING')
              AND p.`key` GLOB '$BODY_PENDING*'
              AND (:hash IS NULL OR p.`key`='$BODY_PENDING' || :hash || ':' || b.syncSpaceId)
        )
    """)
    suspend fun pendingArticleBody(accountId: Int, hash: String?): Boolean

    /** 不为已完成的重复投影反复提交写事务。 */
    @Query("SELECT EXISTS(SELECT 1 FROM local_config_state WHERE `key`='$BODY_PENDING' || :hash || ':' || :space)")
    suspend fun hasArticleProjection(space: String, hash: String): Boolean

    /** 同一空间的所有当前拥有者都已处理时，才能删除该空间对应的待办。 */
    @Query("DELETE FROM local_config_state WHERE `key`='$BODY_PENDING' || :hash || ':' || :space")
    suspend fun completeArticleProjection(space: String, hash: String)

    /** 最后一个正文引用消失后，该空间的待办才失效。 */
    @Query("""
        DELETE FROM local_config_state WHERE `key`='$BODY_PENDING' || :hash || ':' || :space
        AND NOT EXISTS (SELECT 1 FROM sync_blob_reference WHERE syncSpaceId=:space AND hash=:hash
          AND replicationLaneId='ARTICLE_STATE' AND ownerEntityType='article'
          AND referenceKind='$SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND')
    """)
    suspend fun forgetUnreferencedArticleProjection(space: String, hash: String)

    /** 与账户解绑在同一事务清理，只匹配当前空间的本机临时记录。 */
    @Query("DELETE FROM local_config_state WHERE `key` GLOB '$BODY_PENDING*' AND value=:space")
    suspend fun forgetArticleProjections(space: String)

    /** 与旧单包写事务串行，不能在查到映射和登记驱逐之间换代。 */
    @Query(MARK_ARTICLE_BODY_EVICTED + " AND m.localId=:articleId")
    suspend fun evictArticleBody(accountId: Int, articleId: String, now: Long)

    /** 批量清除只覆盖当前账户的映射，不逐篇加载全量身份，也不向其他设备同步。 */
    @Query(MARK_ARTICLE_BODY_EVICTED)
    suspend fun evictArticleBodies(accountId: Int, now: Long)

    /** 物理文件删除失败后，旧内容仍受当前代次的持久驱逐标记约束。 */
    @Query("""
        SELECT EXISTS(
            SELECT 1 FROM sync_local_space_binding b
            JOIN sync_identity_mapping m ON m.syncSpaceId=b.syncSpaceId
            JOIN sync_local_eviction e ON e.syncSpaceId=m.syncSpaceId AND e.entityType=m.entityType
                AND e.entitySyncId=m.syncId AND e.entityGeneration=m.generation
            WHERE b.localAccountId=:accountId AND m.entityType='article' AND m.localId=:articleId
                AND e.resourceKind='$SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND'
        )
    """)
    suspend fun isArticleBodyEvicted(accountId: Int, articleId: String): Boolean

    @Query("SELECT * FROM sync_blob_manifest WHERE hash = :hash LIMIT 1")
    suspend fun findManifest(hash: String): SyncBlobManifestEntity?

    @Query(
        """
        SELECT * FROM sync_blob_manifest
        WHERE referenceCount=0
        ORDER BY lastAccessedAt ASC, hash ASC
        LIMIT :limit
        """
    )
    suspend fun listUnreferencedManifests(limit: Int): List<SyncBlobManifestEntity>

    /** 首次读取沿用原有上限；失效拥有者不消耗业务预算。 */
    @Query(RETRYABLE_BLOBS + ":syncSpaceId" + RETRY_ORDER + ":limit")
    suspend fun listRetryableReferencedManifests(
        syncSpaceId: String,
        limit: Int,
    ): List<SyncBlobManifestEntity>

    /** 使用绑定的时间与哈希续读，即使前页刚完成并从待办集合消失也不会漏项。 */
    @RawQuery
    suspend fun retryablePage(query: SupportSQLiteQuery): List<SyncBlobManifestEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertManifest(value: SyncBlobManifestEntity)

    @Query(
        """
        UPDATE sync_blob_manifest
        SET availabilityState=:state, failureReason=:failureReason,
            persistedAt=:persistedAt, lastAccessedAt=:at
        WHERE hash=:hash
        """,
    )
    suspend fun updateAvailability(
        hash: String,
        state: String,
        failureReason: String?,
        persistedAt: Long?,
        at: Long,
    ): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertReferenceIgnore(value: SyncBlobReferenceEntity): Long

    @Query(
        """
        DELETE FROM sync_blob_reference
        WHERE syncSpaceId=:syncSpaceId AND replicationLaneId=:lane
          AND ownerEntityType=:ownerEntityType AND ownerEntitySyncId=:ownerEntitySyncId
          AND ownerEntityGeneration=:generation AND referenceKind=:referenceKind AND hash=:hash
        """,
    )
    suspend fun deleteReference(
        syncSpaceId: String,
        lane: String,
        ownerEntityType: String,
        ownerEntitySyncId: String,
        generation: Long,
        referenceKind: String,
        hash: String,
    ): Int

    @Query("SELECT COUNT(*) FROM sync_blob_reference WHERE hash=:hash")
    suspend fun countReferences(hash: String): Long

    @Query("UPDATE sync_blob_manifest SET referenceCount=:count WHERE hash=:hash")
    suspend fun updateReferenceCount(hash: String, count: Long): Int

    @Query(
        """
        SELECT * FROM sync_blob_reference
        WHERE syncSpaceId=:syncSpaceId AND replicationLaneId=:lane
        ORDER BY ownerEntityType, ownerEntitySyncId, ownerEntityGeneration, referenceKind, hash
        """,
    )
    suspend fun listReferencesForLane(syncSpaceId: String, lane: String): List<SyncBlobReferenceEntity>

    /** 按域一次读取去重后的业务附件。与引用表在同一切点对齐，操作载荷不进入实体索引。 */
    @Query("""
        SELECT * FROM sync_blob_manifest WHERE hash IN (
            SELECT hash FROM sync_blob_reference WHERE syncSpaceId=:space AND replicationLaneId=:lane
            AND ownerEntityType != '__operation__'
        ) ORDER BY hash
    """)
    suspend fun snapshotManifests(space: String, lane: String): List<SyncBlobManifestEntity>

    /** 分页 baseline 清理每次只读取一个 owner 引用，避免复制整 lane 引用集合。 */
    @Query("SELECT * FROM sync_blob_reference WHERE syncSpaceId=:syncSpaceId AND replicationLaneId=:lane AND ownerEntityType<>'__operation__' LIMIT 1")
    suspend fun findMaterializedLaneReference(syncSpaceId: String, lane: String): SyncBlobReferenceEntity?

    @Query(
        """
        SELECT r.ownerEntityType AS ownerEntityType,
               r.ownerEntitySyncId AS ownerEntitySyncId,
               r.ownerEntityGeneration AS ownerEntityGeneration,
               r.referenceKind AS referenceKind,
               m.availabilityState AS availabilityState,
               m.failureReason AS failureReason
        FROM sync_blob_reference r
        INNER JOIN sync_blob_manifest m ON m.hash=r.hash
        WHERE r.syncSpaceId=:syncSpaceId
          AND r.replicationLaneId=:lane
        ORDER BY r.ownerEntityType, r.ownerEntitySyncId, r.ownerEntityGeneration, r.referenceKind
        """,
    )
    fun observeOwnerAvailability(
        syncSpaceId: String,
        lane: String,
    ): Flow<List<SyncBlobOwnerAvailabilityRow>>

    @Query(
        """
        SELECT * FROM sync_blob_reference
        WHERE syncSpaceId=:syncSpaceId AND hash=:hash
        ORDER BY replicationLaneId, ownerEntityType, ownerEntitySyncId, referenceKind
        """,
    )
    suspend fun listReferencesForBlob(syncSpaceId: String, hash: String): List<SyncBlobReferenceEntity>

    @Query(
        """
        SELECT * FROM sync_blob_reference
        WHERE syncSpaceId=:syncSpaceId
          AND replicationLaneId=:lane
          AND ownerEntityType=:ownerEntityType
          AND ownerEntitySyncId=:ownerEntitySyncId
          AND ownerEntityGeneration=:ownerEntityGeneration
        ORDER BY referenceKind, hash
        """
    )
    suspend fun listReferencesForOwner(
        syncSpaceId: String,
        lane: String,
        ownerEntityType: String,
        ownerEntitySyncId: String,
        ownerEntityGeneration: Long,
    ): List<SyncBlobReferenceEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPersistedAck(value: SyncBlobPersistedAckEntity)

    @Query(
        """
        SELECT * FROM sync_blob_persisted_ack
        WHERE syncSpaceId=:syncSpaceId AND hash=:hash
        ORDER BY replicaId
        """,
    )
    suspend fun listPersistedAcks(syncSpaceId: String, hash: String): List<SyncBlobPersistedAckEntity>
}

data class SyncBlobSnapshotIndexes(
    val manifestIndexJson: String,
    val referenceIndexJson: String,
)

data class SyncBlobRetryCandidate(
    val manifest: SyncBlobManifestWire,
    val references: List<SyncBlobReferenceEntity>,
    val lastAccessedAt: Long = 0L,
)

@Singleton
class SyncBlobStateService @Inject constructor(
    database: AndroidDatabase,
) {
    private val liveDatabase = database
    // 冻结转换只读取当前 cut 的副本，普通业务调用继续访问自身数据库。
    private val database get() = me.ash.reader.infrastructure.sync.core.SyncFrozenSourceContext.database(liveDatabase)

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    suspend fun registerManifest(
        manifest: SyncBlobManifestWire,
        initialState: SyncBlobAvailabilityState = SyncBlobAvailabilityState.METADATA_READY,
        now: Long = System.currentTimeMillis(),
    ): SyncBlobManifestEntity {
        validateManifest(manifest)
        val dao = database.syncBlobDao()
        val existing = dao.findManifest(manifest.hash)
        if (existing != null && existing.totalBytes != manifest.totalBytes) {
            throw IllegalStateException("Blob total size cannot change for the same content hash")
        }
        val durability = strongestDurability(existing?.durability, manifest.durability.name)
        val next = SyncBlobManifestEntity(
            hash = manifest.hash,
            totalBytes = manifest.totalBytes,
            mediaType = manifest.mediaType ?: existing?.mediaType,
            compression = manifest.compression ?: existing?.compression,
            encryptionInfoJson = manifest.encryptionInfoJson ?: existing?.encryptionInfoJson,
            availabilityPolicy = manifest.availabilityPolicy.ifBlank { existing?.availabilityPolicy ?: "LAZY" },
            durability = durability,
            availabilityState = existing?.availabilityState ?: initialState.name,
            failureReason = existing?.failureReason,
            referenceCount = existing?.referenceCount ?: 0,
            persistedAt = existing?.persistedAt,
            lastAccessedAt = now,
        )
        dao.upsertManifest(next)
        return next
    }

    suspend fun markMissing(hash: String, now: Long = System.currentTimeMillis()) =
        setAvailability(hash, SyncBlobAvailabilityState.BLOB_MISSING, null, null, now)

    /** 快照已切换到新正文时，旧阅读缓存立即失效。空间待办与物理缺件在同一个短事务中生效。 */
    internal suspend fun markArticleMissing(space: String, hash: String) = database.withTransaction {
        val dao = database.syncBlobDao()
        dao.requireArticleProjection(space, hash)
        check(dao.hasArticleProjection(space, hash)) { "Snapshot article has no bound Blob reference: $hash" }
        markMissing(hash)
    }

    suspend fun markFetching(hash: String, now: Long = System.currentTimeMillis()) =
        setAvailability(hash, SyncBlobAvailabilityState.BLOB_FETCHING, null, null, now)

    suspend fun markFailed(hash: String, reason: String, now: Long = System.currentTimeMillis()) =
        setAvailability(hash, SyncBlobAvailabilityState.BLOB_FAILED, reason.take(500), null, now)

    /** 分页单篇写失败后用独立待办重入；登记本身失败时仍保留原始缓存错误。 */
    internal suspend fun recordArticleFailure(space: String, hash: String, failure: Throwable) {
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                database.syncBlobDao().requireArticleProjection(space, hash)
            }
        } catch (recordError: Throwable) {
            // 次生故障不得掩盖触发补齐的原始原因。
            if (recordError !== failure) failure.addSuppressed(recordError)
        }
    }

    /** 物理字节与完成当前空间所有正文投影是两个独立的事实。 */
    private data class Verified(val hash: String, val length: Long, val projectedSpace: String? = null)

    /** 上传或非文章消费只确认字节可用，不能借同一 hash 清除其他空间的失败。 */
    suspend fun markReadyVerified(hash: String, totalBytes: Long, now: Long = System.currentTimeMillis()) =
        confirm(Verified(hash, totalBytes), now)

    /** 只有当前空间全部有效文章已写完时，才撤销本机的待补齐记录。 */
    suspend fun markArticlesProjected(space: String, manifest: SyncBlobManifestWire, now: Long) =
        confirm(Verified(manifest.hash, manifest.totalBytes, space), now)

    /** 先保存旧版缺件/失败状态隐含的其他空间义务，再发布全局字节状态；中断最多保留未清待办。 */
    private suspend fun confirm(input: Verified, now: Long) {
        val dao = database.syncBlobDao()
        val manifest = requireNotNull(dao.findManifest(input.hash)) { "Unknown Blob manifest ${input.hash}" }
        require(manifest.totalBytes == input.length) { "Blob size does not match manifest" }
        val space = input.projectedSpace
        val needsRecovery = manifest.availabilityState in RECOVERY_STATES
        if (needsRecovery && manifest.referenceCount > 0 && (space == null || manifest.referenceCount > 1)) {
            dao.preserveArticleProjections(input.hash, space)
        }
        if (space == null || manifest.availabilityState != SyncBlobAvailabilityState.READY.name) {
            setAvailability(input.hash, SyncBlobAvailabilityState.READY, null, now, now)
        }
        if (space != null && dao.hasArticleProjection(space, input.hash)) dao.completeArticleProjection(space, input.hash)
    }

    suspend fun addReference(
        syncSpaceId: String,
        lane: String,
        ownerEntityType: String,
        ownerEntitySyncId: String,
        ownerEntityGeneration: Long,
        referenceKind: String,
        hash: String,
        now: Long = System.currentTimeMillis(),
    ) {
        requireNotNull(database.syncBlobDao().findManifest(hash)) { "Blob reference requires a registered manifest" }
        database.syncBlobDao().insertReferenceIgnore(
            SyncBlobReferenceEntity(
                syncSpaceId,
                lane,
                ownerEntityType,
                ownerEntitySyncId,
                ownerEntityGeneration,
                referenceKind,
                hash,
                now,
            )
        )
        refreshReferenceCount(hash)
    }

    suspend fun replaceOwnerReference(
        syncSpaceId: String,
        lane: String,
        ownerEntityType: String,
        ownerEntitySyncId: String,
        ownerEntityGeneration: Long,
        referenceKind: String,
        hash: String,
        now: Long = System.currentTimeMillis(),
    ) {
        database.syncBlobDao()
            .listReferencesForOwner(syncSpaceId, lane, ownerEntityType, ownerEntitySyncId, ownerEntityGeneration)
            .filter { it.referenceKind == referenceKind && it.hash != hash }
            .forEach { old -> removeReference(old) }
        addReference(
            syncSpaceId,
            lane,
            ownerEntityType,
            ownerEntitySyncId,
            ownerEntityGeneration,
            referenceKind,
            hash,
            now,
        )
    }

    /** 精确删除原引用；同一哈希还有其他拥有者时仍保留待办。 */
    suspend fun removeReference(reference: SyncBlobReferenceEntity) {
        val dao = database.syncBlobDao()
        dao.deleteReference(reference.syncSpaceId, reference.replicationLaneId, reference.ownerEntityType,
            reference.ownerEntitySyncId, reference.ownerEntityGeneration, reference.referenceKind, reference.hash)
        refreshReferenceCount(reference.hash)
        if (reference.referenceKind == SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND) {
            dao.forgetUnreferencedArticleProjection(reference.syncSpaceId, reference.hash)
        }
    }

    suspend fun recordPersistedAck(ack: SyncBlobPersistedAckWire) {
        require(ack.protocolVersion == SYNC_PROTOCOL_VERSION)
        require(ack.syncSpaceId.isNotBlank() && ack.replicaId.isNotBlank())
        val manifest = requireNotNull(database.syncBlobDao().findManifest(ack.hash)) { "Persisted ACK references an unknown Blob" }
        require(manifest.totalBytes == ack.totalBytes) { "Persisted ACK size does not match Blob manifest" }
        database.syncBlobDao().upsertPersistedAck(
            SyncBlobPersistedAckEntity(
                ack.syncSpaceId,
                ack.hash,
                ack.replicaId,
                ack.totalBytes,
                ack.persistedAt,
                ack.storageGeneration,
                ack.custodyState,
            )
        )
    }

    suspend fun canAutoGc(syncSpaceId: String, hash: String, localReplicaId: String): Boolean {
        val manifest = database.syncBlobDao().findManifest(hash) ?: return true
        if (database.syncBlobDao().countReferences(hash) > 0) return false
        return when (SyncBlobDurability.valueOf(manifest.durability)) {
            SyncBlobDurability.CACHE,
            SyncBlobDurability.REHYDRATABLE,
            -> true
            // 历史 ACK/HOLDING 没有新的责任接管承诺，不释放不可再生内容的最后保管责任。
            SyncBlobDurability.SYNC_DURABLE -> false
        }
    }

    suspend fun transferAllowed(
        syncSpaceId: String,
        hash: String,
        policyByLane: Map<String, String>,
    ): Boolean {
        val references = database.syncBlobDao().listReferencesForBlob(syncSpaceId, hash)
        if (references.isEmpty()) return true
        return references.any { reference ->
            policyByLane[reference.replicationLaneId] !in setOf("PAUSED", "UNSUPPORTED", "LOCAL_PURGE")
        }
    }

    /** 前页失效的拥有者可能仍保留物理缺件状态，不能重复从队首开始。 */
    suspend fun listRetryableReferencedBlobs(
        syncSpaceId: String,
        limit: Int = DEFAULT_RETRYABLE_PAGE,
        after: SyncBlobRetryCandidate? = null,
    ): List<SyncBlobRetryCandidate> {
        require(limit > 0)
        val dao = database.syncBlobDao()
        val page = if (after == null) dao.listRetryableReferencedManifests(syncSpaceId, limit)
        else dao.retryablePage(SimpleSQLiteQuery(
            RETRYABLE_BLOBS + """? AND (COALESCE(m.lastAccessedAt, 0)>?
                OR (COALESCE(m.lastAccessedAt, 0)=? AND m.hash>?))""" + RETRY_ORDER + "?",
            arrayOf(syncSpaceId, after.lastAccessedAt, after.lastAccessedAt, after.manifest.hash, limit),
        ))
        return page.map { entity ->
            SyncBlobRetryCandidate(
                manifest =
                    SyncBlobManifestWire(
                        hash = entity.hash,
                        totalBytes = entity.totalBytes,
                        mediaType = entity.mediaType,
                        compression = entity.compression,
                        encryptionInfoJson = entity.encryptionInfoJson,
                        availabilityPolicy = entity.availabilityPolicy,
                        durability = SyncBlobDurability.valueOf(entity.durability),
                    ),
                references = dao.listReferencesForBlob(syncSpaceId, entity.hash),
                lastAccessedAt = entity.lastAccessedAt ?: 0L,
            )
        }
    }

    suspend fun removeOwnerReferences(
        syncSpaceId: String,
        lane: String,
        ownerEntityType: String,
        ownerEntitySyncId: String,
        ownerEntityGeneration: Long,
    ) {
        database.syncBlobDao()
            .listReferencesForOwner(syncSpaceId, lane, ownerEntityType, ownerEntitySyncId, ownerEntityGeneration)
            .forEach { reference -> removeReference(reference) }
    }

    /** 清除整域时按原始引用身份回收，避免误删其他代次。 */
    suspend fun clearLaneReferences(
        syncSpaceId: String,
        lane: String,
    ) {
        database.syncBlobDao().listReferencesForLane(syncSpaceId, lane).forEach { reference -> removeReference(reference) }
    }

    /** 快照覆盖只移除已物化的引用，日志保留的依赖不在本阶段清除。 */
    suspend fun clearMaterializedLaneReferences(
        syncSpaceId: String,
        lane: String,
    ) {
        while (true) {
            val reference = database.syncBlobDao().findMaterializedLaneReference(syncSpaceId, lane) ?: return
            removeReference(reference)
        }
    }

    /** 保留原有索引排序；每个域只查两次，缺少清单的引用仍明确阻止发布。 */
    suspend fun snapshotIndexes(syncSpaceId: String, lane: String): SyncBlobSnapshotIndexes {
        val refs =
            database.syncBlobDao().listReferencesForLane(syncSpaceId, lane)
                .filter { it.ownerEntityType != "__operation__" }
        val saved = database.syncBlobDao().snapshotManifests(syncSpaceId, lane)
        val referenced = refs.mapTo(mutableSetOf()) { it.hash }
        check(saved.size == referenced.size) {
            "Snapshot Blob reference has no manifest: ${referenced.minus(saved.map { it.hash }).first()}"
        }
        val manifests = saved.map { manifest ->
            SyncBlobManifestWire(
                hash = manifest.hash,
                totalBytes = manifest.totalBytes,
                mediaType = manifest.mediaType,
                compression = manifest.compression,
                encryptionInfoJson = manifest.encryptionInfoJson,
                availabilityPolicy = manifest.availabilityPolicy,
                durability = SyncBlobDurability.valueOf(manifest.durability),
            )
        }
        val wireRefs = refs.map {
            SyncBlobReferenceWire(
                replicationLaneId = it.replicationLaneId,
                ownerEntityType = it.ownerEntityType,
                ownerEntitySyncId = it.ownerEntitySyncId,
                ownerEntityGeneration = it.ownerEntityGeneration,
                referenceKind = it.referenceKind,
                hash = it.hash,
            )
        }
        return SyncBlobSnapshotIndexes(
            manifestIndexJson = SyncOperationCanonicalizer.canonicalJson(json.encodeToString(manifests)),
            referenceIndexJson = SyncOperationCanonicalizer.canonicalJson(json.encodeToString(wireRefs)),
        )
    }

    private suspend fun setAvailability(
        hash: String,
        state: SyncBlobAvailabilityState,
        failureReason: String?,
        persistedAt: Long?,
        now: Long,
    ) {
        requireNotNull(database.syncBlobDao().findManifest(hash)) { "Unknown Blob manifest $hash" }
        check(database.syncBlobDao().updateAvailability(hash, state.name, failureReason, persistedAt, now) == 1) {
            "Blob availability update was lost"
        }
    }

    private suspend fun refreshReferenceCount(hash: String) {
        val count = database.syncBlobDao().countReferences(hash)
        database.syncBlobDao().updateReferenceCount(hash, count)
    }

    private fun validateManifest(manifest: SyncBlobManifestWire) {
        require(HASH_RE.matches(manifest.hash)) { "Blob hash must be lowercase SHA-256 hex" }
        require(manifest.totalBytes >= 0) { "Blob size must be non-negative" }
        require(manifest.availabilityPolicy.isNotBlank()) { "Blob availability policy must not be blank" }
    }

    private fun strongestDurability(existing: String?, incoming: String): String {
        if (existing == null) return incoming
        val rank = mapOf("CACHE" to 0, "REHYDRATABLE" to 1, "SYNC_DURABLE" to 2)
        return if ((rank[incoming] ?: -1) > (rank[existing] ?: -1)) incoming else existing
    }

    private companion object {
        /** 兼容未拆分投影义务的历史缺件，包括本次下载前已登记的 FETCHING。 */
        val RECOVERY_STATES = setOf(SyncBlobAvailabilityState.BLOB_MISSING.name,
            SyncBlobAvailabilityState.BLOB_FAILED.name, SyncBlobAvailabilityState.BLOB_FETCHING.name)
        val HASH_RE = Regex("^[a-f0-9]{64}$")
    }
}
