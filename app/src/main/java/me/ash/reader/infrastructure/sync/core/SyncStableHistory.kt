package me.ash.reader.infrastructure.sync.core

import androidx.sqlite.db.SupportSQLiteDatabase
import javax.inject.Inject
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 已验证的同一切点用于解绑、删除日志和回收两库出站草稿，避免分开拼接四个同序条件。 */
internal class SyncStablePrefix(val space: String, val cut: SyncReaderCutPrefix) {
    val args get() = arrayOf<Any>(space, cut.lane, cut.actor, cut.sequence)

    /** 两库各自在自己的写事务内清理；尚未完成构建的草稿永不随稳定前缀删除。 */
    fun deleteBuiltOutbox(sql: SupportSQLiteDatabase): Int =
        sql.delete("sync_outbox", "$PREDICATE AND status='BUILT'", args)

    companion object {
        /** 查询来源身份和最终删除共享完全相同的主键范围。 */
        const val PREDICATE = "syncSpaceId=? AND replicationLaneId=? AND actorIncarnationId=? AND sequence<=?"
    }
}

/** Reader 日志、引用和前缀共用一个事务，压缩绝不把操作正文读到内存。 */
class SyncStableHistory @Inject constructor(
    private val database: AndroidDatabase,
    private val checkpoints: SyncStableCheckpoints,
) {
    /** 两种快照格式只提供已验证的 frontier；删除资格和删除动作在同一写视图完成。 */
    suspend fun compact(claim: SyncStableCheckpoints.Claim, now: Long): Int {
        check(database.inTransaction()) { "Stable history compaction requires a Reader transaction" }
        checkpoints.verify(claim)
        var total = 0
        for ((lane, actors) in claim.coverage) {
            for ((actor, sequence) in actors) {
                if (sequence > 0L) total += compactPrefix(SyncStablePrefix(claim.space, SyncReaderCutPrefix(lane, actor, sequence)), now)
            }
        }
        return total
    }

    /** 远端日志还须有稳定应用证明；任何一条不满足都回滚此前所有 lane 的清理。 */
    private suspend fun compactPrefix(prefix: SyncStablePrefix, now: Long): Int {
        val sql = database.openHelper.writableDatabase
        sql.query("""SELECT o.operationId FROM sync_operation_log o
            LEFT JOIN sync_inbox_operation i ON i.operationId=o.operationId
            WHERE o.syncSpaceId=? AND o.replicationLaneId=? AND o.actorIncarnationId=? AND o.sequence<=?
            AND (o.buildStatus!='SIGNED' OR (i.operationId IS NOT NULL AND
                (i.state!='APPLIED' OR i.authorizationState!='STABLE_AUTHORIZED'))) LIMIT 1""", prefix.args).use {
            check(!it.moveToFirst()) { "REBASE_UNSAFE: GC cannot remove unsigned or unstable Operation ${it.getString(0)}" }
        }
        clearProvenance(prefix)
        val removed = sql.delete("sync_operation_log", SyncStablePrefix.PREDICATE, prefix.args)
        prefix.deleteBuiltOutbox(sql)
        advanceCoverage(prefix, now)
        return removed
    }

    /** 用同一批 ID 断开来源，保留候选、胜者、删除与别名事实；不能先删 canonical 日志。 */
    private fun clearProvenance(prefix: SyncStablePrefix) {
        val sql = database.openHelper.writableDatabase
        val scoped = arrayOf(prefix.space, *prefix.args)
        sql.execSQL("UPDATE sync_field_version SET sourceOperationId=NULL WHERE $SOURCE", scoped)
        sql.execSQL("UPDATE sync_field_candidate SET sourceOperationId=NULL WHERE $SOURCE", scoped)
        sql.execSQL("UPDATE sync_tombstone SET sourceOperationId=NULL WHERE $SOURCE", scoped)
        sql.execSQL("UPDATE sync_alias_edge SET sourceOperationId=NULL WHERE $SOURCE", scoped)
        releaseOperationBlobs(prefix)
        sql.execSQL("DELETE FROM sync_apply_journal WHERE operationId IN ($IDS)", prefix.args)
        sql.execSQL("DELETE FROM sync_inbox_operation WHERE operationId IN ($IDS)", prefix.args)
        sql.execSQL("DELETE FROM sync_genesis_operation_coverage WHERE operationId IN ($IDS)", prefix.args)
    }

    /** 按实际剩余引用重算受影响内容的保管计数，其他空间与实体对同一 hash 的引用仍有效。 */
    private fun releaseOperationBlobs(prefix: SyncStablePrefix) {
        val sql = database.openHelper.writableDatabase
        val args = arrayOf(prefix.space, prefix.cut.lane, *prefix.args)
        sql.execSQL("""UPDATE sync_blob_manifest SET referenceCount=(
            SELECT COUNT(*) FROM sync_blob_reference WHERE hash=sync_blob_manifest.hash AND NOT ($OPERATION_OWNER))
            WHERE hash IN (SELECT hash FROM sync_blob_reference WHERE $OPERATION_OWNER)""", arrayOf(*args, *args))
        sql.execSQL("DELETE FROM sync_blob_reference WHERE $OPERATION_OWNER", args)
    }

    /** 稳定基线覆盖的前缀均已处理，不能把高于本次 cut 的尾部进度重置为零。 */
    private suspend fun advanceCoverage(prefix: SyncStablePrefix, now: Long) {
        val (lane, actor, value) = prefix.cut
        val inbox = database.syncInboxDao()
        val row = inbox.findCoverage(prefix.space, lane, actor)
            ?: SyncCoverageEntity(prefix.space, lane, actor, updatedAt = now)
        inbox.upsertCoverage(row.copy(
            receivedPrefix = maxOf(row.receivedPrefix, value),
            appliedPrefix = maxOf(row.appliedPrefix, value),
            retainedPrefix = maxOf(row.retainedPrefix, value),
            snapshotPrefix = maxOf(row.snapshotPrefix, value),
            stableGcPrefix = maxOf(row.stableGcPrefix, value),
            processedPrefix = maxOf(row.processedPrefix, value),
            updatedAt = now,
        ))
    }

    companion object {
        /** 只删除当前空间、lane、actor 的已证明连续前缀，不按时间或页面数截断。 */
        private const val IDS = "SELECT operationId FROM sync_operation_log WHERE ${SyncStablePrefix.PREDICATE}"
        /** 相同操作的所有候选指针都须解绑，保留事实本身。 */
        private const val SOURCE = "syncSpaceId=? AND sourceOperationId IN ($IDS)"
        /** 日志附件 owner 固定为零代，与业务实体的保管责任独立。 */
        private const val OPERATION_OWNER = "syncSpaceId=? AND replicationLaneId=? AND ownerEntityType='__operation__' AND ownerEntityGeneration=0 AND ownerEntitySyncId IN ($IDS)"
    }
}
