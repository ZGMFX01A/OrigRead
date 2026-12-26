package me.ash.reader.infrastructure.sync.core

import me.ash.reader.infrastructure.db.AndroidDatabase

/** 接收/应用/处理进度共用轻量序号游标，不再为每条操作读取完整 actor 日志。 */
object SyncCoverageProgress {
    data class Scope(val space: String, val lane: String, val actor: String, val now: Long)
    private data class Scan(val database: AndroidDatabase, val scope: Scope, val start: Long)

    /** 状态回退由拒绝触发器维护，基线可证明接收及业务进度，不能证明本机保存了逐条操作。 */
    internal suspend fun advanceLocked(database: AndroidDatabase, scope: Scope) {
        check(database.inTransaction()) { "Coverage updates must join the Inbox transaction" }
        val current = database.syncInboxDao().findCoverage(scope.space, scope.lane, scope.actor)
            ?: SyncCoverageEntity(scope.space, scope.lane, scope.actor, updatedAt = scope.now)
        val baseline = maxOf(current.snapshotPrefix, current.stableGcPrefix)
        val updated = current.copy(
            receivedPrefix = scan(Scan(database, scope, maxOf(baseline, current.receivedPrefix))) { true },
            appliedPrefix = scan(Scan(database, scope, maxOf(baseline, current.appliedPrefix))) { it == "APPLIED" },
            retainedPrefix = scan(Scan(database, scope, current.retainedPrefix)) { it != "REJECTED" },
            processedPrefix = scan(Scan(database, scope, maxOf(baseline, current.processedPrefix))) { it == "APPLIED" || it == "REJECTED" },
            updatedAt = scope.now,
        )
        database.syncInboxDao().upsertCoverage(updated)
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
