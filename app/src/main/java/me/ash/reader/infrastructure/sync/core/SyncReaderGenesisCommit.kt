package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import me.ash.reader.infrastructure.db.AndroidDatabase

/** Reader 是两种格式唯一的发布点。扩展库、入组操作先独立落盘，发布事务只更新主库。 */
class SyncReaderGenesisCommit @Inject constructor(private val database: AndroidDatabase) {
    /** 分片、覆盖回执和可发送标记必须同时落库，否则重启后继续从相同切点发布。 */
    suspend fun publish(source: SyncGenesisExecution.Capture, bundle: SyncSnapshotBundleEntity,
        shards: List<SyncSnapshotShardEntity> = emptyList()) = database.withTransaction {
        val dao = database.syncGenesisDao()
        dao.upsertBundle(bundle)
        for (shard in shards) dao.upsertShard(shard)
        markReaderIncluded(source.cut, bundle.createdAt)
        dao.upsertSession(source.session.copy(
            state = SyncGenesisStage.SNAPSHOT_BUILT.name,
            crossDbCutId = source.cut.crossDbCutId,
            cutFrontierJson = SyncGenesisCodec.encodeFrontiers(source.cut.laneFrontiers),
            snapshotBundleId = bundle.snapshotBundleId,
            updatedAt = bundle.createdAt,
        ))
    }

    /** inclusion 在数据库内按真实 cut 前缀更新，不能加载所有 Outbox 或给洞外操作补覆盖度。 */
    private fun markReaderIncluded(cut: SyncGenesisCut, includedAt: Long) {
        val sql = database.openHelper.writableDatabase
        for ((lane, actors) in cut.laneFrontiers) for ((actor, prefix) in actors) {
            sql.execSQL("""INSERT OR REPLACE INTO sync_genesis_operation_coverage(operationId,genesisSessionId,includedAt)
                SELECT o.operationId,?,? FROM sync_operation_log o JOIN sync_outbox b
                  ON b.syncSpaceId=o.syncSpaceId AND b.actorIncarnationId=o.actorIncarnationId
                  AND b.replicationLaneId=o.replicationLaneId AND b.sequence=o.sequence
                WHERE o.syncSpaceId=? AND o.replicationLaneId=? AND o.actorIncarnationId=? AND o.sequence<=?
                  AND o.buildStatus='SIGNED' AND b.status='BUILT' AND b.genesisIncludedAt IS NULL""",
                arrayOf(cut.genesisSessionId, includedAt, cut.syncSpaceId, lane, actor, prefix))
            sql.execSQL("""UPDATE sync_outbox SET status='BUILT',genesisIncludedAt=?,updatedAt=?
                WHERE syncSpaceId=? AND replicationLaneId=? AND actorIncarnationId=? AND sequence<=?
                  AND status='BUILT' AND genesisIncludedAt IS NULL AND EXISTS(
                    SELECT 1 FROM sync_operation_log o WHERE o.syncSpaceId=sync_outbox.syncSpaceId
                    AND o.replicationLaneId=sync_outbox.replicationLaneId AND o.actorIncarnationId=sync_outbox.actorIncarnationId
                    AND o.sequence=sync_outbox.sequence AND o.buildStatus='SIGNED')""",
                arrayOf(includedAt, includedAt, cut.syncSpaceId, lane, actor, prefix))
        }
    }
}
