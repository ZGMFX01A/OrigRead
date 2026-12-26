package me.ash.reader.infrastructure.sync.core

import android.database.sqlite.SQLiteDatabase
import me.ash.reader.infrastructure.sync.core.SyncSnapshotRecordPersistence.Prepared

/** 单个接收域的写批次。事务与恢复断点由 SyncSnapshotBatchProgress 统一持有。 */
internal class SyncSnapshotReceivedBatch(
    private val database: SQLiteDatabase,
    private val sources: SyncSnapshotSourcePool,
) {
    /** 同一批内先按网络顺序检查完整业务键并关联原始签名，再按表合并 SQL。 */
    fun write(rows: List<Prepared>) {
        val stored = existingHashes(rows)
        val seen = mutableMapOf<Pair<String, String>, String>()
        var unsignedStart = 0
        for ((index, row) in rows.withIndex()) {
            SyncSnapshotCancellation.checkpoint()
            val prior = stored[index] ?: seen.put(row.kind to row.key, row.hash)
            check(prior == null || prior == row.hash) { "SNAPSHOT_CORRUPTED: conflicting Snapshot record key" }
            check(prior == null) { "SNAPSHOT_CORRUPTED: duplicate Snapshot business record" }
            if (row.source.key == null) continue

            // 链接主键不含 kind，不能跨带来源记录重排同键的删除与写入。
            unlink(rows.subList(unsignedStart, index))
            sources.persist(row.source)
            unsignedStart = index + 1
        }
        unlink(rows.subList(unsignedStart, rows.size))
        insert("sync_paged_snapshot_record", rows.map { it.columns })
        insert("sync_snapshot_field_index", rows.mapNotNull { it.facts.field })
        insert("sync_snapshot_entity_index", rows.mapNotNull { it.facts.entity })
        insert("sync_snapshot_entity_edge", rows.flatMap { it.facts.edges })
    }

    /** 小批输入驱动主键点查；只返回本批序号和原摘要，超长键不经过 CursorWindow。 */
    private fun existingHashes(rows: List<Prepared>): Array<String?> {
        val values = rows.indices.joinToString(",") { "($it,?,?)" }
        val sql = """WITH incoming(ordinal,kind,record_key) AS (VALUES $values)
            SELECT i.ordinal,r.content_hash FROM incoming i CROSS JOIN sync_paged_snapshot_record r
            WHERE r.snapshot_bundle_id=? AND r.replication_lane_id=? AND r.kind=i.kind AND r.record_key=i.record_key"""
        val args = buildList {
            for (row in rows) {
                add(row.kind)
                add(row.key)
            }
            add(rows.first().bundle)
            add(rows.first().lane)
        }
        val stored = arrayOfNulls<String>(rows.size)
        database.rawQuery(sql, args.toTypedArray()).use { cursor ->
            while (cursor.moveToNext()) stored[cursor.getInt(0)] = cursor.getString(1)
        }
        return stored
    }

    /** 无来源的连续区间只发一条删除，重建和中断续收都不保留过期链接。 */
    private fun unlink(rows: List<Prepared>) {
        if (rows.isEmpty()) return
        val keys = rows.joinToString(",") { "?" }
        val args = arrayOf(rows.first().bundle, rows.first().lane, *rows.map { it.key }.toTypedArray())
        database.delete("sync_snapshot_source_link",
            "snapshot_bundle_id=? AND replication_lane_id=? AND record_key IN ($keys)", args)
    }

    /** 仅按本地表列宽拆语句，保留每行的修订和配额触发器；任一失败回滚整个批次。 */
    private fun insert(table: String, rows: List<List<Any?>>) {
        if (rows.isEmpty()) return
        val columns = rows.first()
        val tuple = columns.joinToString(",", "(", ")") { "?" }
        for (part in rows.chunked(SQLITE_BIND_LIMIT / columns.size)) {
            SyncSnapshotCancellation.checkpoint()
            val values = part.joinToString(",") { tuple }
            database.execSQL("INSERT INTO $table VALUES $values", part.flatten().toTypedArray())
        }
    }

    private companion object {
        /** 兼容最低支持版本 SQLite 的单条语句绑定参数数目，不改变索引批次边界。 */
        const val SQLITE_BIND_LIMIT = 999
    }
}
