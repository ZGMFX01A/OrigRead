package me.ash.reader.infrastructure.sync.core

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Update
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow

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

/** 以哈希定位清单，仅更新字节状态；不覆盖并发维护的引用计数和持久性策略。 */
data class SyncBlobAvailabilityUpdate(
    val hash: String,
    val availabilityState: String,
    val lastAccessedAt: Long,
    val failureReason: String? = null,
    val persistedAt: Long? = null,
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

/** 参数化续读旧游标，已处理记录的状态变化不会影响下一页起点。 */
internal fun SyncBlobRetryCandidate.nextPage(space: String, limit: Int) = SimpleSQLiteQuery(
    RETRYABLE_BLOBS + """? AND (COALESCE(m.lastAccessedAt, 0)>?
        OR (COALESCE(m.lastAccessedAt, 0)=? AND m.hash>?))""" + RETRY_ORDER + "?",
    arrayOf(space, lastAccessedAt, lastAccessedAt, manifest.hash, limit),
)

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

    @Update(entity = SyncBlobManifestEntity::class)
    suspend fun updateAvailability(change: SyncBlobAvailabilityUpdate): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertReferenceIgnore(value: SyncBlobReferenceEntity): Long

    /** 七列联合主键唯一标识引用；创建时间不参与匹配。 */
    @Delete
    suspend fun deleteReference(reference: SyncBlobReferenceEntity): Int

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
