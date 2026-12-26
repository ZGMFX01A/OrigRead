package me.ash.reader.infrastructure.sync.core

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/** 固定视图中每条 lane 已经物化的最高连续序号，不包含仅接收尚未应用的操作。 */
data class SyncReaderCutPrefix(val lane: String, val actor: String, val sequence: Long)

@Dao
interface SyncRuntimeDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBinding(binding: SyncLocalSpaceBindingEntity)

    @Query("SELECT * FROM sync_local_space_binding WHERE localAccountId = :localAccountId LIMIT 1")
    suspend fun findBinding(localAccountId: Int): SyncLocalSpaceBindingEntity?

    @Query("SELECT * FROM sync_local_space_binding WHERE localAccountId = :localAccountId LIMIT 1")
    fun observeBinding(localAccountId: Int): Flow<SyncLocalSpaceBindingEntity?>

    @Query(
        """
        SELECT b.* FROM sync_local_space_binding b
        INNER JOIN account a ON a.id = b.localAccountId
        WHERE b.lifecycleState = 'ACTIVE'
        LIMIT 1
        """
    )
    suspend fun findActiveBinding(): SyncLocalSpaceBindingEntity?

    @Query(
        """
        SELECT b.* FROM sync_local_space_binding b
        INNER JOIN account a ON a.id = b.localAccountId
        WHERE b.syncSpaceId = :syncSpaceId
        LIMIT 1
        """
    )
    suspend fun findBindingBySpace(syncSpaceId: String): SyncLocalSpaceBindingEntity?

    @Query(
        """
        SELECT b.* FROM sync_local_space_binding b
        LEFT JOIN account a ON a.id = b.localAccountId
        WHERE a.id IS NULL
        ORDER BY b.localAccountId ASC
        """
    )
    suspend fun listOrphanBindings(): List<SyncLocalSpaceBindingEntity>

    @Query("DELETE FROM sync_local_space_binding WHERE localAccountId = :localAccountId")
    suspend fun deleteBinding(localAccountId: Int): Int

    @Query("SELECT * FROM sync_device_identity WHERE singletonId = 1 LIMIT 1")
    suspend fun findDeviceIdentity(): SyncDeviceIdentityEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun replaceDeviceIdentity(identity: SyncDeviceIdentityEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertActor(actor: SyncActorIncarnationEntity)

    @Update
    suspend fun updateActor(actor: SyncActorIncarnationEntity)

    @Query(
        """
        SELECT * FROM sync_actor_incarnation
        WHERE syncSpaceId = :syncSpaceId AND status = 'ACTIVE'
        ORDER BY createdAt DESC, actorIncarnationId DESC
        LIMIT 1
        """
    )
    suspend fun findActiveActor(syncSpaceId: String): SyncActorIncarnationEntity?

    @Query(
        """
        SELECT * FROM sync_actor_incarnation
        WHERE syncSpaceId = :syncSpaceId
        ORDER BY createdAt ASC, actorIncarnationId ASC
        """
    )
    suspend fun listActors(syncSpaceId: String): List<SyncActorIncarnationEntity>

    /** 一次读取本地写者（含退役者）与所有已应用前缀，避免按 actor × lane 逐个查询。 */
    @Query(
        """
        SELECT lane, actor, MAX(prefix) AS sequence FROM (
            SELECT replicationLaneId AS lane, actorIncarnationId AS actor, appliedPrefix AS prefix
            FROM sync_coverage WHERE syncSpaceId = :space AND appliedPrefix > 0
            UNION ALL
            SELECT w.replicationLaneId, w.actorIncarnationId, w.lastSequence
            FROM sync_lane_writer_state w
            JOIN sync_actor_incarnation a ON w.actorIncarnationId = a.actorIncarnationId AND w.syncSpaceId = a.syncSpaceId
            WHERE w.syncSpaceId = :space AND w.lastSequence > 0
        )
        GROUP BY lane, actor
        """
    )
    suspend fun readerCutPrefixes(space: String): List<SyncReaderCutPrefix>

    @Query("SELECT * FROM sync_actor_incarnation WHERE actorIncarnationId = :actorIncarnationId LIMIT 1")
    suspend fun findActor(actorIncarnationId: String): SyncActorIncarnationEntity?
}

/** Shared by Reader DB and LLM Chat DB so each DB can allocate the lane it owns transactionally. */
@Dao
interface SyncOutboxDao {
    @Query(
        """
        SELECT * FROM sync_lane_writer_state
        WHERE syncSpaceId = :syncSpaceId
          AND actorIncarnationId = :actorIncarnationId
          AND replicationLaneId = :replicationLaneId
        LIMIT 1
        """
    )
    suspend fun findWriterState(
        syncSpaceId: String,
        actorIncarnationId: String,
        replicationLaneId: String,
    ): SyncLaneWriterStateEntity?

    @Query(
        """
        SELECT * FROM sync_lane_writer_state
        WHERE syncSpaceId = :syncSpaceId AND actorIncarnationId = :actorIncarnationId
        ORDER BY replicationLaneId ASC
        """
    )
    suspend fun listWriterStates(
        syncSpaceId: String,
        actorIncarnationId: String,
    ): List<SyncLaneWriterStateEntity>

    /** 退役写者尚未构建的 Outbox 也已提交，不能仅靠 Applied 前缀追踪本机历史。 */
    @Query("SELECT * FROM sync_lane_writer_state WHERE syncSpaceId=:space")
    suspend fun committedWriters(space: String): List<SyncLaneWriterStateEntity>

    /** 同一业务批次只准备一次插入语句。 */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertOutboxRows(rows: List<SyncOutboxEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertWriterState(state: SyncLaneWriterStateEntity)

    @Query(
        """
        SELECT * FROM sync_applied_frontier
        WHERE syncSpaceId = :syncSpaceId
        ORDER BY replicationLaneId ASC, actorIncarnationId ASC
        """
    )
    suspend fun listAppliedFrontiers(syncSpaceId: String): List<SyncAppliedFrontierEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAppliedFrontier(frontier: SyncAppliedFrontierEntity)

    /** 同一批共用创建时间，按实际插入顺序构建，保留跨域父子依赖顺序。 */
    @Query(
        """
        SELECT * FROM sync_outbox
        WHERE syncSpaceId = :syncSpaceId
          AND status = 'PENDING_BUILD'
          AND genesisIncludedAt IS NULL
        ORDER BY createdAt ASC, rowid ASC
        LIMIT :limit
        """
    )
    suspend fun listPending(syncSpaceId: String, limit: Int): List<SyncOutboxEntity>

    @Query("SELECT COUNT(*) FROM sync_outbox WHERE syncSpaceId = :syncSpaceId")
    suspend fun countBySpace(syncSpaceId: String): Int

    @Query(
        """
        UPDATE sync_outbox SET status = 'BUILT', updatedAt = :updatedAt
        WHERE outboxId = :outboxId AND status = 'PENDING_BUILD'
        """
    )
    suspend fun markBuilt(outboxId: String, updatedAt: Long): Int

    @Query(
        """
        DELETE FROM sync_outbox
        WHERE syncSpaceId=:syncSpaceId
          AND replicationLaneId=:lane
          AND actorIncarnationId=:actor
          AND sequence<=:prefix
          AND status='BUILT'
        """
    )
    suspend fun deleteBuiltThroughPrefix(
        syncSpaceId: String,
        lane: String,
        actor: String,
        prefix: Long,
    ): Int
}

@androidx.room.Dao
interface SyncGenesisDao {
    @androidx.room.Insert(onConflict = androidx.room.OnConflictStrategy.REPLACE)
    suspend fun upsertSession(session: SyncGenesisSessionEntity)

    @androidx.room.Query("SELECT * FROM sync_genesis_session WHERE genesisSessionId = :sessionId LIMIT 1")
    suspend fun findSession(sessionId: String): SyncGenesisSessionEntity?

    /** 回收仅保护仍依赖原始字节的快照；独立保留的基线 ID 已不需要原页面。 */
    @Query("SELECT targetSnapshotBundleId FROM sync_recovery_capsule WHERE syncSpaceId=:space AND reason<>:observations")
    suspend fun protectedRoots(space: String, observations: String): List<String>

    /** 每个已发布的本机 Genesis 都覆盖初始六域，不能只记最近一次或把正在捕获的计入。 */
    @Query("SELECT genesisBaselineId FROM sync_genesis_session WHERE syncSpaceId=:space AND snapshotBundleId IS NOT NULL")
    suspend fun listPublishedBaselines(space: String): List<String>

    /** 只选已物化的旧包回执和基线列，不加载分片正文；实际授权域按对应根的回执判定。 */
    @Query("""
        SELECT s.replicationLaneId AS lane, s.genesisCoverageJson AS coverage,
               b.rootHash AS root, c.recoveryStateJson AS receipt
        FROM sync_recovery_capsule c
        JOIN sync_snapshot_bundle b ON b.syncSpaceId=c.syncSpaceId AND b.snapshotBundleId=c.targetSnapshotBundleId
        JOIN sync_snapshot_shard s ON s.syncSpaceId=b.syncSpaceId AND s.snapshotBundleId=b.snapshotBundleId
        WHERE c.syncSpaceId=:space AND c.reason IN ('SNAPSHOT_BASELINE_READY','SNAPSHOT_INSTALL_READY')
    """)
    suspend fun listInstalledLegacyObservations(space: String): List<SyncLegacyObservationRow>

    @androidx.room.Insert(onConflict = androidx.room.OnConflictStrategy.REPLACE)
    suspend fun upsertBundle(bundle: SyncSnapshotBundleEntity)

    @androidx.room.Query("SELECT * FROM sync_snapshot_bundle WHERE snapshotBundleId = :bundleId LIMIT 1")
    suspend fun findBundle(bundleId: String): SyncSnapshotBundleEntity?

    /** 只读取已发布分页 bundle 的轻量身份，因果观察不加载页面或旧 shard 正文。 */
    @androidx.room.Query("SELECT b.snapshotBundleId FROM sync_snapshot_bundle b WHERE b.syncSpaceId=:syncSpaceId AND b.schemaVersion=:formatVersion " +
        "AND (EXISTS(SELECT 1 FROM sync_genesis_session g WHERE g.snapshotBundleId=b.snapshotBundleId AND g.syncSpaceId=b.syncSpaceId) OR EXISTS(SELECT 1 FROM sync_recovery_capsule c " +
        "WHERE c.targetSnapshotBundleId=b.snapshotBundleId AND c.syncSpaceId=b.syncSpaceId AND c.reason IN ('SNAPSHOT_BASELINE_READY','SNAPSHOT_INSTALL_READY')))")
    suspend fun listPagedBundleIds(syncSpaceId: String, formatVersion: Int): List<String>

    /** LAN 分页来源只选择 formatVersion 对应的已发布 bundle，不回退到整包格式。 */
    @androidx.room.Query("SELECT * FROM sync_snapshot_bundle WHERE syncSpaceId=:space AND createdByDeviceId=:device " +
        "AND schemaVersion=$PAGED_SNAPSHOT_FORMAT AND (:snapshotClass IS NULL OR snapshotClass=:snapshotClass) ORDER BY createdAt DESC,snapshotBundleId DESC LIMIT 1")
    suspend fun findLatestOwnedPagedBundle(space: String, device: String, snapshotClass: String?): SyncSnapshotBundleEntity?

    /** 私有 capture 必须拥有真实 Reader 发布 journal 才能成为网络快照来源。 */
    @androidx.room.Query("SELECT * FROM sync_genesis_session WHERE syncSpaceId=:space AND snapshotBundleId=:bundle LIMIT 1")
    suspend fun findPublishedSessionForBundle(space: String, bundle: String): SyncGenesisSessionEntity?

    @androidx.room.Query(
        """
        SELECT * FROM sync_snapshot_bundle
        WHERE syncSpaceId = :syncSpaceId AND createdByDeviceId = :deviceId
        ORDER BY createdAt DESC, snapshotBundleId DESC
        LIMIT 1
        """
    )
    suspend fun findLatestOwnedBundle(syncSpaceId: String, deviceId: String): SyncSnapshotBundleEntity?

    @androidx.room.Query(
        """
        SELECT * FROM sync_snapshot_bundle
        WHERE syncSpaceId = :syncSpaceId AND createdByDeviceId = :deviceId
          AND snapshotClass = :snapshotClass
        ORDER BY createdAt DESC, snapshotBundleId DESC
        LIMIT 1
        """
    )
    suspend fun findLatestOwnedBundleByClass(
        syncSpaceId: String,
        deviceId: String,
        snapshotClass: String,
    ): SyncSnapshotBundleEntity?

    @androidx.room.Insert(onConflict = androidx.room.OnConflictStrategy.REPLACE)
    suspend fun upsertShard(shard: SyncSnapshotShardEntity)

    /** 范围收窄产生新包，SQLite 直接复制选中分片，不在 JVM 再构造完整正文和字段历史。 */
    @androidx.room.Query("""
        INSERT OR REPLACE INTO sync_snapshot_shard(snapshotBundleId,syncSpaceId,replicationLaneId,
            frontierByActorJson,receivedCoverageSummaryJson,entityStateJson,fieldVersionStateJson,
            causalMergeMetadataJson,genesisCoverageJson,deletionSummaryJson,generationSummaryJson,
            blobManifestIndexJson,blobReferenceIndexJson,shardHash)
        SELECT :target,syncSpaceId,replicationLaneId,frontierByActorJson,receivedCoverageSummaryJson,
            entityStateJson,fieldVersionStateJson,causalMergeMetadataJson,genesisCoverageJson,
            deletionSummaryJson,generationSummaryJson,blobManifestIndexJson,blobReferenceIndexJson,shardHash
        FROM sync_snapshot_shard WHERE snapshotBundleId=:source AND replicationLaneId IN (:lanes)
    """)
    suspend fun copyScopedShards(source: String, target: String, lanes: Set<String>)

    @androidx.room.Query(
        """
        SELECT * FROM sync_snapshot_shard
        WHERE snapshotBundleId = :bundleId
        ORDER BY replicationLaneId ASC
        """
    )
    suspend fun listShards(bundleId: String): List<SyncSnapshotShardEntity>

    @androidx.room.Query(
        """
        SELECT replicationLaneId, frontierByActorJson, shardHash
        FROM sync_snapshot_shard
        WHERE snapshotBundleId = :bundleId
        ORDER BY replicationLaneId ASC
        """
    )
    suspend fun listShardDescriptors(bundleId: String): List<SyncSnapshotShardDescriptorRow>

    @androidx.room.Query(
        """
        SELECT * FROM sync_snapshot_shard
        WHERE snapshotBundleId = :bundleId AND replicationLaneId = :lane
        LIMIT 1
        """
    )
    suspend fun findShard(bundleId: String, lane: String): SyncSnapshotShardEntity?

    /** 流式上传先发附件；此时不读取分片里的实体正文和字段历史。 */
    @androidx.room.Query("""
        SELECT replicationLaneId, blobManifestIndexJson, blobReferenceIndexJson FROM sync_snapshot_shard
        WHERE snapshotBundleId=:bundleId AND replicationLaneId=:lane
    """)
    suspend fun findBlobIndex(bundleId: String, lane: String): SyncSnapshotBlobIndex?

    @androidx.room.Query(
        """
        SELECT * FROM sync_snapshot_shard
        WHERE snapshotBundleId = :bundleId AND replicationLaneId = :lane
        LIMIT 1
        """
    )
    fun findShardForStreaming(bundleId: String, lane: String): SyncSnapshotShardEntity?

    @androidx.room.Insert(onConflict = androidx.room.OnConflictStrategy.REPLACE)
    suspend fun upsertStreamStage(stage: SyncSnapshotStreamStageEntity)

    @androidx.room.Query(
        """
        SELECT * FROM sync_snapshot_stream_stage
        WHERE syncSpaceId = :syncSpaceId AND snapshotBundleId = :snapshotBundleId
        LIMIT 1
        """
    )
    suspend fun findStreamStage(
        syncSpaceId: String,
        snapshotBundleId: String,
    ): SyncSnapshotStreamStageEntity?

    @androidx.room.Insert(onConflict = androidx.room.OnConflictStrategy.REPLACE)
    suspend fun upsertStreamShard(shard: SyncSnapshotStreamShardEntity)

    @androidx.room.Query(
        """
        SELECT * FROM sync_snapshot_stream_shard
        WHERE syncSpaceId = :syncSpaceId
          AND snapshotBundleId = :snapshotBundleId
          AND replicationLaneId = :lane
        LIMIT 1
        """
    )
    fun findStreamShardForStreaming(
        syncSpaceId: String,
        snapshotBundleId: String,
        lane: String,
    ): SyncSnapshotStreamShardEntity?

    @androidx.room.Query(
        """
        SELECT COUNT(*) FROM sync_snapshot_stream_shard
        WHERE syncSpaceId = :syncSpaceId AND snapshotBundleId = :snapshotBundleId
        """
    )
    suspend fun countStreamShards(syncSpaceId: String, snapshotBundleId: String): Int

    @androidx.room.Query(
        """
        DELETE FROM sync_snapshot_stream_shard
        WHERE syncSpaceId = :syncSpaceId AND snapshotBundleId = :snapshotBundleId
        """
    )
    suspend fun deleteStreamShards(syncSpaceId: String, snapshotBundleId: String): Int

    @androidx.room.Query(
        """
        DELETE FROM sync_snapshot_stream_stage
        WHERE syncSpaceId = :syncSpaceId AND snapshotBundleId = :snapshotBundleId
        """
    )
    suspend fun deleteStreamStage(syncSpaceId: String, snapshotBundleId: String): Int

    @androidx.room.Query(
        """
        DELETE FROM sync_snapshot_stream_shard
        WHERE EXISTS (
            SELECT 1 FROM sync_snapshot_stream_stage s
            WHERE s.syncSpaceId = sync_snapshot_stream_shard.syncSpaceId
              AND s.snapshotBundleId = sync_snapshot_stream_shard.snapshotBundleId
              AND s.updatedAt < :cutoff
        )
        """
    )
    suspend fun deleteExpiredStreamShards(cutoff: Long): Int

    @androidx.room.Query(
        """
        DELETE FROM sync_snapshot_stream_stage
        WHERE updatedAt < :cutoff
        """
    )
    suspend fun deleteExpiredStreamStages(cutoff: Long): Int

    @androidx.room.Insert(onConflict = androidx.room.OnConflictStrategy.REPLACE)
    suspend fun upsertRecoveryCapsule(capsule: SyncRecoveryCapsuleEntity)

    @androidx.room.Query("SELECT * FROM sync_recovery_capsule WHERE capsuleId=:capsuleId AND syncSpaceId=:syncSpaceId")
    suspend fun findRecoveryCapsule(syncSpaceId: String, capsuleId: String): SyncRecoveryCapsuleEntity?

    @androidx.room.Query(
        """
        SELECT * FROM sync_recovery_capsule
        WHERE syncSpaceId = :syncSpaceId
        ORDER BY createdAt DESC
        """
    )
    suspend fun listRecoveryCapsules(syncSpaceId: String): List<SyncRecoveryCapsuleEntity>
}
