package me.ash.reader.infrastructure.sync.core

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update

/** 调度分页只需 Dot 和主键；大载荷留给真正到达可投影位置的操作。 */
data class SyncInboxPosition(
    val operationId: String,
    val replicationLaneId: String,
    val actorIncarnationId: String,
    val sequence: Long,
) {
    fun scope(space: String, now: Long) = SyncCoverageProgress.Scope(
        space = space, lane = replicationLaneId, actor = actorIncarnationId, now = now,
    )
}

/** 同一批临时操作的全部候选与寄存器，撤销计划只保留来源及字段身份。 */
data class SyncProvisionalField(
    val sourceOperationId: String,
    val entityType: String,
    val entitySyncId: String,
    val fieldId: String,
    val entityGeneration: Long,
) {
    fun scope(space: String) = SyncFieldStateRows.Candidates(
        SyncFieldStateRows.Field(space, entityType, entitySyncId, fieldId), entityGeneration,
    )
}

/** 仅保留仍由已撤销操作支配的字段，已完成的回滚无需再开写事务。 */
data class SyncUnfinishedRollback(
    @androidx.room.Embedded val position: SyncInboxPosition,
    val entityType: String,
    val entitySyncId: String,
    val fieldId: String,
    val entityGeneration: Long,
)

@Entity(
    tableName = "sync_inbox_operation",
    indices = [
        Index(value = ["actorIncarnationId", "replicationLaneId", "sequence"], unique = true),
        Index(value = ["syncSpaceId", "state", "receivedAt"]),
        Index(value = ["syncSpaceId", "state", "authorizationState"]),
    ],
)
data class SyncInboxOperationEntity(
    @androidx.room.PrimaryKey val operationId: String,
    val syncSpaceId: String,
    val actorIncarnationId: String,
    val replicationLaneId: String,
    val sequence: Long,
    val state: String,
    val operationJson: String,
    val rejectionReason: String? = null,
    val rejectionDigest: String? = null,
    val receivedAt: Long,
    val appliedAt: Long? = null,
    val lastError: String? = null,
    val authorizationState: String = "PROVISIONAL_AUTHORIZED",
    val stabilizedByAuthObjectId: String? = null,
)

@Entity(
    tableName = "sync_coverage",
    primaryKeys = ["syncSpaceId", "replicationLaneId", "actorIncarnationId"],
    indices = [Index(value = ["syncSpaceId", "replicationLaneId"])],
)
data class SyncCoverageEntity(
    val syncSpaceId: String,
    val replicationLaneId: String,
    val actorIncarnationId: String,
    val receivedPrefix: Long = 0,
    val appliedPrefix: Long = 0,
    val retainedPrefix: Long = 0,
    val snapshotPrefix: Long = 0,
    val stableGcPrefix: Long = 0,
    @androidx.room.ColumnInfo(defaultValue = "0") val processedPrefix: Long = 0,
    val updatedAt: Long,
)

@Entity(tableName = "sync_apply_journal")
data class SyncApplyJournalEntity(
    @androidx.room.PrimaryKey val operationId: String,
    val syncSpaceId: String,
    val state: String,
    val startedAt: Long,
    val completedAt: Long? = null,
    val errorMessage: String? = null,
)

@Entity(
    tableName = "sync_field_version",
    primaryKeys = ["syncSpaceId", "entityType", "entitySyncId", "fieldId"],
)
data class SyncFieldVersionEntity(
    val syncSpaceId: String,
    val entityType: String,
    val entitySyncId: String,
    val fieldId: String,
    val entityGeneration: Long,
    val versionToken: String,
    val sourceOperationId: String? = null,
    val valueJson: String,
    val updatedAt: Long,
    val causalContextJson: String? = null,
    val logicalClock: Long? = null,
)

/** Merge evidence survives log compaction; a register winner alone is not sufficient. */
@Entity(
    tableName = "sync_field_candidate",
    primaryKeys = ["syncSpaceId", "entityType", "entitySyncId", "entityGeneration", "fieldId", "versionToken"],
)
data class SyncFieldCandidateEntity(@androidx.room.Embedded val version: SyncFieldVersionEntity)

@Entity(
    tableName = "sync_field_rollback_baseline",
    primaryKeys = ["syncSpaceId", "entityType", "entitySyncId", "entityGeneration", "fieldId"],
)
data class SyncFieldRollbackBaselineEntity(
    val syncSpaceId: String,
    val entityType: String,
    val entitySyncId: String,
    val entityGeneration: Long,
    val fieldId: String,
    val valueJson: String,
)

/** Durable deletion witness. A missing local row must not make a later stale upsert resurrect it. */
@Entity(
    tableName = "sync_tombstone",
    primaryKeys = ["syncSpaceId", "entityType", "entitySyncId"],
    indices = [Index(value = ["syncSpaceId", "entityType"])],
)
data class SyncTombstoneEntity(
    val syncSpaceId: String,
    val entityType: String,
    val entitySyncId: String,
    val entityGeneration: Long,
    val versionToken: String,
    val sourceOperationId: String? = null,
    val updatedAt: Long,
)

/** 首版缺失代次或来源时生成的本地记号只表示本行已删除，不能拿来派生其他行的删除。 */
internal val SyncTombstoneEntity.hasDeleteWitness: Boolean get() = !versionToken.startsWith("TOMBSTONE|")

/** 同代先保留真实来源；相同来源等级按既有版本令牌排序，与桌面端持久化选择一致。 */
internal val tombstonePriority = compareBy(SyncTombstoneEntity::entityGeneration,
    SyncTombstoneEntity::hasDeleteWitness, SyncTombstoneEntity::versionToken)

@Dao
interface SyncInboxDao : LocalMutationQueries {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertApplyJournal(journal: SyncApplyJournalEntity)

    @Query("SELECT * FROM sync_apply_journal WHERE operationId = :operationId LIMIT 1")
    suspend fun findApplyJournal(operationId: String): SyncApplyJournalEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(operation: SyncInboxOperationEntity): Long

    @Query("SELECT * FROM sync_inbox_operation WHERE operationId = :operationId LIMIT 1")
    suspend fun find(operationId: String): SyncInboxOperationEntity?

    /** 授权状态读取不返回签名载荷，大字段尾部重放只需当前授权元数据。 */
    @Query("SELECT authorizationState FROM sync_inbox_operation WHERE operationId=:operationId")
    suspend fun findAuthorizationState(operationId: String): String?

    /** 只返回仍可接收附件的操作 ID，不把已拒绝或已被回收的操作正文载入内存。 */
    @Query("SELECT operationId FROM sync_inbox_operation WHERE operationId IN (:ids) AND state IN ('PENDING','APPLIED')")
    suspend fun admittedIds(ids: List<String>): List<String>

    /** 恢复队列只需真实应用状态，不读取 Inbox 中可能巨大的 operationJson。 */
    @Query("SELECT state FROM sync_inbox_operation WHERE operationId=:operationId")
    suspend fun findState(operationId: String): String?

    @Query(
        """
        SELECT i.operationId,i.replicationLaneId,i.actorIncarnationId,i.sequence,
               v.entityType,v.entitySyncId,v.fieldId,v.entityGeneration
        FROM sync_inbox_operation i JOIN sync_field_version v
          ON v.sourceOperationId=i.operationId AND v.syncSpaceId=i.syncSpaceId
        WHERE i.syncSpaceId=:syncSpaceId AND i.state='REJECTED' AND i.authorizationState='REVOKED'
        ORDER BY i.replicationLaneId,i.actorIncarnationId,i.sequence
        """,
    )
    suspend fun unfinishedRollbacks(syncSpaceId: String): List<SyncUnfinishedRollback>

    @Query(
        """
        SELECT * FROM sync_inbox_operation
        WHERE syncSpaceId = :syncSpaceId AND state = 'PENDING'
        ORDER BY replicationLaneId, actorIncarnationId, sequence
        LIMIT :limit
        """,
    )
    suspend fun listPending(syncSpaceId: String, limit: Int): List<SyncInboxOperationEntity>

    /** 动态暂停域和续读位置由 SyncProjectionRequest 绑定，页面只投影身份列。 */
    @androidx.room.RawQuery
    suspend fun listPendingPage(query: androidx.sqlite.db.SupportSQLiteQuery): List<SyncInboxPosition>

    /** 仅续取本轮启用域内尚未投影的原件，已确认和已拒绝的日志不进入预取。 */
    @androidx.room.RawQuery
    suspend fun listPendingPayloads(query: androidx.sqlite.db.SupportSQLiteQuery): List<SyncInboxOperationEntity>

    @Query("SELECT * FROM sync_inbox_operation WHERE syncSpaceId=:syncSpaceId AND state='PENDING' AND replicationLaneId NOT IN (:pausedLanes) ORDER BY replicationLaneId, actorIncarnationId, sequence LIMIT :limit")
    suspend fun listPendingAllowed(syncSpaceId: String, pausedLanes: List<String>, limit: Int): List<SyncInboxOperationEntity>

    @Query(
        """
        UPDATE sync_inbox_operation
        SET state = 'APPLIED', appliedAt = :at, lastError = NULL
        WHERE operationId = :operationId AND state = 'PENDING'
        """,
    )
    suspend fun markApplied(operationId: String, at: Long): Int

    @Query(
        """
        UPDATE sync_inbox_operation
        SET state = 'REJECTED', rejectionReason = :reason, rejectionDigest = :digest,
            appliedAt = :at, lastError = NULL
        WHERE operationId = :operationId AND state = 'PENDING'
        """,
    )
    suspend fun markRejected(operationId: String, reason: String, digest: String?, at: Long): Int

    @Query("UPDATE sync_inbox_operation SET lastError = :message WHERE operationId = :operationId AND state = 'PENDING'")
    suspend fun markFailure(operationId: String, message: String): Int

    /** 快照和撤销只核对指定序号区间内首条拒绝，查询参数由 SyncCoverageProgress 绑定。 */
    @androidx.room.RawQuery
    suspend fun firstRejectedSequence(query: androidx.sqlite.db.SupportSQLiteQuery): Long?

    @Query("SELECT * FROM sync_coverage WHERE syncSpaceId = :syncSpaceId")
    suspend fun listCoverage(syncSpaceId: String): List<SyncCoverageEntity>

    @Query(
        """
        SELECT * FROM sync_coverage
        WHERE syncSpaceId = :syncSpaceId AND replicationLaneId = :lane AND actorIncarnationId = :actor
        LIMIT 1
        """
    )
    suspend fun findCoverage(syncSpaceId: String, lane: String, actor: String): SyncCoverageEntity?

    @Query(
        """
        SELECT * FROM sync_inbox_operation
        WHERE syncSpaceId = :syncSpaceId AND replicationLaneId = :lane AND actorIncarnationId = :actor
        ORDER BY sequence ASC
        """,
    )
    suspend fun listActorOperations(syncSpaceId: String, lane: String, actor: String): List<SyncInboxOperationEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCoverage(coverage: SyncCoverageEntity)

    @Query(
        """
        SELECT * FROM sync_field_version
        WHERE syncSpaceId = :syncSpaceId AND entityType = :entityType
          AND entitySyncId = :entitySyncId AND fieldId = :fieldId
        LIMIT 1
        """,
    )
    suspend fun findFieldVersion(syncSpaceId: String, entityType: String, entitySyncId: String, fieldId: String): SyncFieldVersionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFieldVersionRow(value: SyncFieldVersionEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFieldCandidate(value: SyncFieldCandidateEntity)

    /** 快照批次保留每个候选，不按当前胜者去重。 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFieldCandidates(values: List<SyncFieldCandidateEntity>)

    /** 同一字段跨代共用胜者主键，必须按原始裁决顺序写入。 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFieldVersionRows(values: List<SyncFieldVersionEntity>)

    @Transaction
    suspend fun upsertFieldVersion(value: SyncFieldVersionEntity) {
        upsertFieldCandidate(SyncFieldCandidateEntity(value))
        upsertFieldVersionRow(value)
    }

    @Query("""
        SELECT c.* FROM sync_field_candidate c
        LEFT JOIN sync_inbox_operation i ON i.operationId=c.sourceOperationId
        WHERE c.syncSpaceId=:syncSpaceId AND (i.operationId IS NULL OR i.state='APPLIED')
        ORDER BY c.entityType,c.entitySyncId,c.entityGeneration,c.fieldId,c.versionToken
    """)
    suspend fun listFieldCandidates(syncSpaceId: String): List<SyncFieldVersionEntity>

    @Query(
        """
        SELECT * FROM sync_field_version
        WHERE syncSpaceId = :syncSpaceId
        ORDER BY entityType, entitySyncId, fieldId
        """,
    )
    suspend fun listFieldVersions(syncSpaceId: String): List<SyncFieldVersionEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRollbackBaselineIgnore(value: SyncFieldRollbackBaselineEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRollbackBaseline(value: SyncFieldRollbackBaselineEntity): Long

    /** 撤销时原位修复基线，不改写独立版本或改变同一物理行首次捕获的先后。 */
    @androidx.room.Update
    suspend fun updateRollbackBaseline(value: SyncFieldRollbackBaselineEntity): Int

    @Query(
        """
        SELECT * FROM sync_field_rollback_baseline
        WHERE syncSpaceId = :syncSpaceId AND entityType = :entityType
          AND entitySyncId = :entitySyncId AND entityGeneration = :entityGeneration
          AND fieldId = :fieldId
        LIMIT 1
        """,
    )
    suspend fun findRollbackBaseline(
        syncSpaceId: String,
        entityType: String,
        entitySyncId: String,
        entityGeneration: Long,
        fieldId: String,
    ): SyncFieldRollbackBaselineEntity?

    @Query(
        """
        SELECT * FROM sync_field_rollback_baseline
        WHERE syncSpaceId = :syncSpaceId
        ORDER BY entityType, entitySyncId, entityGeneration, fieldId
        """,
    )
    suspend fun listRollbackBaselines(syncSpaceId: String): List<SyncFieldRollbackBaselineEntity>

    @Query(
        """
        SELECT * FROM sync_tombstone
        WHERE syncSpaceId = :syncSpaceId AND entityType = :entityType AND entitySyncId = :entitySyncId
        LIMIT 1
        """,
    )
    suspend fun findTombstone(
        syncSpaceId: String,
        entityType: String,
        entitySyncId: String,
    ): SyncTombstoneEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertTombstoneIgnore(tombstone: SyncTombstoneEntity): Long

    @Update
    suspend fun replaceTombstone(tombstone: SyncTombstoneEntity)

    /** 首次写入只做一次插入。冲突时在同一写事务比较完整证据，而非仅按合成令牌的字典序覆盖。 */
    @Transaction
    suspend fun upsertTombstone(tombstone: SyncTombstoneEntity) {
        if (tombstone.entityType == "article") {
            forgetClearedArticle(tombstone.syncSpaceId, tombstone.entitySyncId, tombstone.entityGeneration)
        }
        if (insertTombstoneIgnore(tombstone) != -1L) return
        val previous = with(tombstone) { checkNotNull(findTombstone(syncSpaceId, entityType, entitySyncId)) }
        if (tombstonePriority.compare(tombstone, previous) > 0) replaceTombstone(tombstone)
    }

    @Query(
        """
        SELECT * FROM sync_tombstone
        WHERE syncSpaceId = :syncSpaceId
        ORDER BY entityType, entitySyncId
        """,
    )
    suspend fun listTombstones(syncSpaceId: String): List<SyncTombstoneEntity>

    @Query(
        """
        UPDATE sync_inbox_operation
        SET state = 'REJECTED', rejectionReason = :reason, rejectionDigest = :digest,
            appliedAt = :at, lastError = NULL, authorizationState = 'REVOKED',
            stabilizedByAuthObjectId = NULL
        WHERE operationId = :operationId AND state = 'APPLIED'
        """,
    )
    suspend fun markRevoked(operationId: String, reason: String, digest: String, at: Long): Int

    /** 败选候选也可能通过因果观察淘汰另一胜者。两张表各扫描一次轻字段，兼容旧库只存胜者的情况。 */
    @Query(
        """
        SELECT i.operationId AS sourceOperationId, v.entityType, v.entitySyncId, v.fieldId, v.entityGeneration
        FROM sync_field_version v CROSS JOIN sync_inbox_operation i
          ON i.operationId=v.sourceOperationId AND i.syncSpaceId=v.syncSpaceId
        WHERE v.syncSpaceId=:syncSpaceId AND i.state='APPLIED' AND i.authorizationState='PROVISIONAL_AUTHORIZED'
        UNION
        SELECT i.operationId AS sourceOperationId, c.entityType, c.entitySyncId, c.fieldId, c.entityGeneration
        FROM sync_field_candidate c CROSS JOIN sync_inbox_operation i
          ON i.operationId=c.sourceOperationId AND i.syncSpaceId=c.syncSpaceId
        WHERE c.syncSpaceId=:syncSpaceId AND i.state='APPLIED' AND i.authorizationState='PROVISIONAL_AUTHORIZED'
        """,
    )
    suspend fun provisionalFields(syncSpaceId: String): List<SyncProvisionalField>

    @Query(
        """
        DELETE FROM sync_field_version
        WHERE syncSpaceId = :syncSpaceId AND entityType = :entityType AND entitySyncId = :entitySyncId AND fieldId = :fieldId
        """,
    )
    suspend fun deleteFieldVersion(syncSpaceId: String, entityType: String, entitySyncId: String, fieldId: String): Int

    @Query(
        """
        SELECT * FROM sync_inbox_operation
        WHERE syncSpaceId = :syncSpaceId AND state = 'APPLIED'
        ORDER BY receivedAt ASC
        """,
    )
    suspend fun listAppliedInbox(syncSpaceId: String): List<SyncInboxOperationEntity>

    @Query(
        """
        SELECT i.operationId,i.actorIncarnationId,i.replicationLaneId,i.sequence,
            o.operationType,o.authorDeviceId,o.authEpoch
        FROM sync_inbox_operation i
        LEFT JOIN sync_operation_log o ON i.operationId = o.operationId AND i.syncSpaceId = o.syncSpaceId
        WHERE i.syncSpaceId = :syncSpaceId AND i.state = 'APPLIED'
          AND i.authorizationState = 'PROVISIONAL_AUTHORIZED'
        ORDER BY i.receivedAt ASC
        """,
    )
    suspend fun listAppliedProvisionalInbox(syncSpaceId: String): List<SyncProvisionalEffect>

    @Query(
        """
        SELECT EXISTS(
            SELECT 1 FROM sync_inbox_operation
            WHERE syncSpaceId=:syncSpaceId
              AND replicationLaneId=:lane
              AND actorIncarnationId=:actor
              AND sequence<=:prefix
              AND state='APPLIED'
              AND authorizationState='PROVISIONAL_AUTHORIZED'
        )
        """
    )
    suspend fun hasAppliedProvisionalAtOrBefore(
        syncSpaceId: String,
        lane: String,
        actor: String,
        prefix: Long,
    ): Boolean

    @Query(
        """
        UPDATE sync_inbox_operation
        SET authorizationState = 'STABLE_AUTHORIZED', stabilizedByAuthObjectId = :checkpointId
        WHERE operationId = :operationId AND state IN ('PENDING', 'APPLIED')
          AND authorizationState = 'PROVISIONAL_AUTHORIZED'
        """,
    )
    suspend fun markAuthorizationStable(operationId: String, checkpointId: String): Int
}
