package me.ash.reader.infrastructure.sync.core

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.RawQuery
import androidx.sqlite.db.SupportSQLiteQuery

@Dao
interface SyncOperationDao {
    /** 快照即使承诺了更长前缀，也不能用已拒绝的 Dot 满足另一个待办的显式依赖。 */
    @Query("""
        SELECT replicationLaneId AS lane, actorIncarnationId AS actor, MIN(sequence) AS sequence
        FROM sync_inbox_operation WHERE syncSpaceId = :space AND state = 'REJECTED'
        GROUP BY replicationLaneId, actorIncarnationId
    """)
    suspend fun firstRejectedForSnapshot(space: String): List<SyncReaderCutPrefix>

    /** 只枚举轻量 actor/lane 键，具体待推送范围由对端 frontier 下推到 SQL。 */
    @Query("SELECT DISTINCT replicationLaneId,actorIncarnationId FROM sync_operation_log WHERE syncSpaceId=:space AND buildStatus='SIGNED' ORDER BY replicationLaneId,actorIncarnationId")
    suspend fun pushActors(space: String): List<SyncPushActor>

    /** 推送及 LAN 响应按不同的授权范围读取相同的签名日志。 */
    @RawQuery
    suspend fun signedRange(query: SupportSQLiteQuery): List<SyncOperationEntity>

    /** 尾部协商仅额外取必须审查的配置内容，不加载文章和聊天正文。 */
    @RawQuery
    suspend fun relaySequences(query: SupportSQLiteQuery): List<SyncRelayPosition>

    @Query("""
        SELECT operation.* FROM sync_operation_log operation
        LEFT JOIN sync_inbox_operation inbox ON inbox.operationId = operation.operationId
        WHERE operation.syncSpaceId = :space AND operation.entityType = :type
          AND operation.entitySyncId = :entity AND operation.entityGeneration = :generation
          AND (inbox.operationId IS NULL OR inbox.state = 'APPLIED')
          AND operation.buildStatus != 'REJECTED'
    """)
    suspend fun listAppliedEntityOperations(space: String, type: String, entity: String, generation: Long): List<SyncOperationEntity>

    @Query("""
        SELECT * FROM sync_outbox WHERE syncSpaceId = :space AND entityType = :type
          AND entitySyncId = :entity AND entityGeneration = :generation
          AND status = 'PENDING_BUILD' AND genesisIncludedAt IS NULL
    """)
    suspend fun listPendingEntityOutbox(space: String, type: String, entity: String, generation: Long): List<SyncOutboxEntity>

    @Query("SELECT * FROM sync_outbox WHERE syncSpaceId = :space AND actorIncarnationId = :actor AND replicationLaneId = :lane AND sequence = :sequence LIMIT 1")
    suspend fun findLocalOutboxByDot(space: String, actor: String, lane: String, sequence: Long): SyncOutboxEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM sync_actor_author WHERE syncSpaceId = :space AND actorIncarnationId = :actor AND authorDeviceId = :author)")
    suspend fun hasActorAuthor(space: String, actor: String, author: String): Boolean
    @Query("SELECT EXISTS(SELECT 1 FROM sync_actor_author WHERE syncSpaceId = :space AND actorIncarnationId = :actor AND authorDeviceId != :author)")
    suspend fun hasOtherActorAuthor(space: String, actor: String, author: String): Boolean
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertActorAuthorIgnore(author: SyncActorAuthorEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertOperationRowIgnore(operation: SyncOperationEntity): Long

    @Transaction
    suspend fun insertIgnore(operation: SyncOperationEntity): Long {
        insertActorAuthorIgnore(SyncActorAuthorEntity(operation.syncSpaceId, operation.actorIncarnationId, operation.authorDeviceId))
        check(!hasOtherActorAuthor(operation.syncSpaceId, operation.actorIncarnationId, operation.authorDeviceId)) {
            "AUTH_FAILED: actor belongs to another author"
        }
        return insertOperationRowIgnore(operation)
    }

    @Query("SELECT * FROM sync_operation_log WHERE operationId = :operationId LIMIT 1")
    suspend fun findById(operationId: String): SyncOperationEntity?

    @Query("SELECT * FROM sync_operation_log WHERE syncSpaceId = :syncSpaceId AND payloadJson LIKE :hashPattern LIMIT 1")
    suspend fun findFirstByBlobHash(syncSpaceId: String, hashPattern: String): SyncOperationEntity?

    @Query(
        """
        SELECT * FROM sync_operation_log
        WHERE actorIncarnationId = :actorIncarnationId
          AND replicationLaneId = :replicationLaneId
          AND sequence = :sequence
        LIMIT 1
        """
    )
    suspend fun findByDot(
        actorIncarnationId: String,
        replicationLaneId: String,
        sequence: Long,
    ): SyncOperationEntity?

    /** 旧版空 UPSERT 仅允许同一条作者链、实体和代次中未被拒绝的真实后续操作修复。 */
    @Query(
        """
        SELECT EXISTS(
            SELECT 1 FROM sync_operation_log original
            JOIN sync_operation_log later ON later.syncSpaceId=original.syncSpaceId
              AND later.actorIncarnationId=original.actorIncarnationId AND later.authorDeviceId=original.authorDeviceId
              AND later.replicationLaneId=original.replicationLaneId AND later.sequence>original.sequence
              AND later.entityType=original.entityType AND later.entitySyncId=original.entitySyncId
              AND later.entityGeneration=original.entityGeneration
            LEFT JOIN sync_inbox_operation receipt ON receipt.operationId=later.operationId
            WHERE original.operationId=:operationId AND later.buildStatus='SIGNED'
              AND later.operationType='UPSERT' AND later.payloadJson!='{"fields":{}}'
              AND (receipt.operationId IS NULL OR receipt.state!='REJECTED')
        )
        """
    )
    suspend fun hasLaterNonEmptyUpsert(operationId: String): Boolean

    @Query(
        """
        SELECT * FROM sync_operation_log
        WHERE syncSpaceId = :syncSpaceId AND buildStatus = :buildStatus
          AND NOT EXISTS (
              SELECT 1 FROM sync_genesis_operation_coverage coverage
              WHERE coverage.operationId = sync_operation_log.operationId
          )
        ORDER BY actorIncarnationId, replicationLaneId, sequence
        LIMIT :limit
        """
    )
    suspend fun listByStatus(
        syncSpaceId: String,
        buildStatus: String,
        limit: Int,
    ): List<SyncOperationEntity>

    @Query(
        """
        SELECT * FROM sync_operation_log
        WHERE syncSpaceId = :syncSpaceId
          AND buildStatus = 'SIGNED'
          AND NOT EXISTS (
              SELECT 1 FROM sync_genesis_operation_coverage coverage
              WHERE coverage.operationId = sync_operation_log.operationId
          )
        ORDER BY replicationLaneId, actorIncarnationId, sequence
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun listSigned(syncSpaceId: String, limit: Int, offset: Int = 0): List<SyncOperationEntity>

    @Query(
        """
        SELECT * FROM sync_operation_log
        WHERE syncSpaceId = :syncSpaceId
        ORDER BY replicationLaneId, actorIncarnationId, sequence
        """
    )
    suspend fun listAllForRecovery(syncSpaceId: String): List<SyncOperationEntity>

    /** 本地操作没有 Inbox 行；保留它们，并让 Genesis 和安装用一次查询取得相同的远端处置状态。 */
    @Query(
        """
        SELECT o.*, i.state AS inboxState
        FROM sync_operation_log o
        LEFT JOIN sync_inbox_operation i ON i.operationId = o.operationId
        WHERE o.syncSpaceId = :syncSpaceId
        ORDER BY o.replicationLaneId, o.actorIncarnationId, o.sequence
        """
    )
    suspend fun listRecoveryWithState(syncSpaceId: String): List<SyncRecoveryOperation>

    @Query(
        """
        DELETE FROM sync_operation_log
        WHERE syncSpaceId=:syncSpaceId
          AND replicationLaneId=:lane
          AND actorIncarnationId=:actor
          AND sequence<=:prefix
        """
    )
    suspend fun deleteThroughPrefix(
        syncSpaceId: String,
        lane: String,
        actor: String,
        prefix: Long,
    ): Int

    @Query(
        """
        UPDATE sync_operation_log
        SET authorSignature = :authorSignature,
            buildStatus = 'SIGNED',
            updatedAt = :updatedAt
        WHERE operationId = :operationId
          AND signingDigest = :expectedSigningDigest
          AND buildStatus = 'AWAITING_SIGNATURE'
          AND authorSignature IS NULL
        """
    )
    suspend fun markSigned(
        operationId: String,
        expectedSigningDigest: String,
        authorSignature: String,
        updatedAt: Long,
    ): Int
}

data class SyncPushActor(val replicationLaneId: String, val actorIncarnationId: String)

/** 日志内容及同一读取时点的接收状态；无 Inbox 的本机操作与已应用的远端操作都需要回放。 */
data class SyncRecoveryOperation(@Embedded val operation: SyncOperationEntity, val inboxState: String?)
