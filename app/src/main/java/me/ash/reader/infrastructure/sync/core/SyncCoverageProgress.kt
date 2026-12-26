package me.ash.reader.infrastructure.sync.core

import androidx.sqlite.db.SimpleSQLiteQuery
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 接收/应用/处理进度共用轻量序号游标，不再为每条操作读取完整 actor 日志。 */
object SyncCoverageProgress {
    data class Scope(val space: String, val lane: String, val actor: String, val now: Long)
    private data class Scan(val database: AndroidDatabase, val scope: Scope, val start: Long)

    /** 快照只能补齐缺失的历史，不能越过回退触发器留下的拒绝点，也不证明本机持有原日志。 */
    internal suspend fun advanceLocked(database: AndroidDatabase, scope: Scope) {
        check(database.inTransaction()) { "Coverage updates must join the Inbox transaction" }
        val inbox = database.syncInboxDao()
        val current = inbox.findCoverage(scope.space, scope.lane, scope.actor)
            ?: SyncCoverageEntity(scope.space, scope.lane, scope.actor, updatedAt = scope.now)
        val baseline = maxOf(current.snapshotPrefix, current.stableGcPrefix)
        val applied = acceptedPrefix(inbox, current, Range(
            after = maxOf(current.stableGcPrefix, current.appliedPrefix),
            through = maxOf(baseline, current.appliedPrefix),
        ))
        val updated = current.copy(
            receivedPrefix = scan(Scan(database, scope, maxOf(baseline, current.receivedPrefix))) { true },
            appliedPrefix = scan(Scan(database, scope, applied)) { it == "APPLIED" },
            retainedPrefix = scan(Scan(database, scope, current.retainedPrefix)) { it != "REJECTED" },
            processedPrefix = scan(Scan(database, scope, maxOf(baseline, current.processedPrefix))) { it == "APPLIED" || it == "REJECTED" },
            updatedAt = scope.now,
        )
        inbox.upsertCoverage(updated)
    }

    /** 在原安装事务内复核快照和旧 journal 合并出的前缀；拒绝是终态，但不能算作应用或留存。 */
    internal suspend fun restore(inbox: SyncInboxDao, row: SyncCoverageEntity) {
        val limit = acceptedPrefix(inbox, row, Range(
            after = row.stableGcPrefix, through = maxOf(row.appliedPrefix, row.retainedPrefix),
        ))
        inbox.upsertCoverage(row.copy(
            appliedPrefix = minOf(row.appliedPrefix, limit),
            retainedPrefix = minOf(row.retainedPrefix, limit),
            processedPrefix = maxOf(row.processedPrefix, row.appliedPrefix, maxOf(row.snapshotPrefix, row.stableGcPrefix)),
        ))
    }

    private data class Range(val after: Long, val through: Long)

    /** 稳定 GC 前的操作已压缩；日常推进仅在需要跨过尚未确认的快照区间时检查拒绝。 */
    private suspend fun acceptedPrefix(inbox: SyncInboxDao, row: SyncCoverageEntity, range: Range): Long {
        if (range.through <= range.after) return range.through
        val query = SimpleSQLiteQuery(
            """SELECT sequence FROM sync_inbox_operation
               INDEXED BY index_sync_inbox_operation_actorIncarnationId_replicationLaneId_sequence
               WHERE syncSpaceId=? AND replicationLaneId=? AND actorIncarnationId=?
                 AND sequence>? AND sequence<=? AND state='REJECTED'
               ORDER BY sequence LIMIT 1""",
            arrayOf(row.syncSpaceId, row.replicationLaneId, row.actorIncarnationId, range.after, range.through),
        )
        val first = inbox.firstRejectedSequence(query) ?: return range.through
        return first - 1L
    }

    /** 旧库可能只有已处理的 Inbox 行而没有进度，挑选候选时只读探测，不在事务外写回旧快照。 */
    internal suspend fun processed(database: AndroidDatabase, scope: Scope): Long {
        val row = database.syncInboxDao().findCoverage(scope.space, scope.lane, scope.actor)
        val start = if (row == null) 0L else maxOf(row.snapshotPrefix, row.stableGcPrefix, row.processedPrefix)
        return scan(Scan(database, scope, start)) { it == "APPLIED" || it == "REJECTED" }
    }

    /** 限制单次 CursorWindow 的计数工作，避免逐条推进时每次都先扫描尚未处理的全部尾部。 */
    private const val PREFIX_WINDOW = 256

    /** 跨窗口只从已证实的连续位置继续；缺口和不允许的状态必须立即终止。 */
    private fun scan(input: Scan, accepts: (String) -> Boolean): Long {
        var start = input.start
        while (true) {
            val end = window(input.copy(start = start), accepts)
            if (end - start < PREFIX_WINDOW) return end
            start = end
        }
    }

    /** 每个窗口只持有自己的只读游标，返回实际连续且满足当前状态约束的最后一条序号。 */
    private fun window(input: Scan, accepts: (String) -> Boolean): Long {
        val scope = input.scope
        var prefix = input.start
        val sql = input.database.openHelper.writableDatabase
        sql.query(
            """SELECT sequence,state FROM sync_inbox_operation
               WHERE syncSpaceId=? AND replicationLaneId=? AND actorIncarnationId=? AND sequence>?
               ORDER BY sequence LIMIT ?""",
            arrayOf(scope.space, scope.lane, scope.actor, prefix, PREFIX_WINDOW),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getLong(0) != prefix + 1L || !accepts(cursor.getString(1))) break
                prefix++
            }
        }
        return prefix
    }
}
