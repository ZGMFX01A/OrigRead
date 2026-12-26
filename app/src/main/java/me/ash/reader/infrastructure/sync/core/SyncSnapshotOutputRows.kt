package me.ash.reader.infrastructure.sync.core

import android.database.sqlite.SQLiteDatabase

/** 已固定的输出索引按原始 (kind, record_key) 顺序分页；页面断点不依赖 rowid 或物理写入顺序。 */
internal class SyncSnapshotOutputRows(
    private val database: SQLiteDatabase,
    private val pool: SyncSnapshotSourcePool,
) {
    private data class Key(val kind: String, val value: String)
    private data class Row(val id: Long, val key: Key, val inline: ByteArray?, val source: SyncSnapshotSourcePool.Link?)

    /** 消费者只能暂写私有页；整域来源仍是同一修订后才能返回并签发。游标不得跨越写页调用。 */
    fun write(bundle: String, lane: String, append: (Sequence<String>) -> Unit) {
        val revision = indexRevision(bundle)
        var after: Key? = null
        while (true) {
            SyncSnapshotCancellation.checkpoint()
            val batch = rows(bundle, lane, after)
            val sources = inlineSources(batch)
            for (row in batch) {
                SyncSnapshotCancellation.checkpoint()
                val source = row.source?.let { pool.verifiedSource(it, sources[it.row]) }
                val input = SyncSnapshotRecordFragments.Input(decode(row), source)
                append(SyncSnapshotRecordFragments.fragments(input))
            }
            if (batch.size < BATCH_ROWS) break
            after = batch.last().key
        }
        check(revision == indexRevision(bundle)) { "SNAPSHOT_CORRUPTED: Snapshot index changed during page output" }
    }

    /** 修订触发器也计入本轮 INSERT OR IGNORE 成功的新页。扣除页数后，覆盖、删除和来源变动仍严格递增。 */
    private fun indexRevision(bundle: String): Long {
        val sql = """SELECT COALESCE((SELECT revision FROM sync_snapshot_revision WHERE bundle_id=?),0)
            - (SELECT COUNT(*) FROM sync_paged_snapshot_page WHERE snapshot_bundle_id=?)"""
        return database.rawQuery(sql, arrayOf(bundle, bundle)).use {
            check(it.moveToFirst())
            it.getLong(0)
        }
    }

    /** 多字段共用一个签名 UPSERT，只按去重后的位置读一次；大来源仍走分块读取和原始承诺核验。 */
    private fun inlineSources(batch: List<Row>): Map<Long, ByteArray> {
        val rows = batch.mapNotNull { it.source?.row }.distinct()
        if (rows.isEmpty()) return emptyMap()
        val slots = rows.joinToString(",") { "?" }
        val sql = """SELECT rowid,CAST(envelope_json AS BLOB) FROM sync_snapshot_source
            WHERE rowid IN ($slots) AND length(CAST(envelope_json AS BLOB)) <= $INLINE_BYTES"""
        return database.rawQuery(sql, rows.map(Long::toString).toTypedArray()).use { cursor ->
            buildMap { while (cursor.moveToNext()) put(cursor.getLong(0), cursor.getBlob(1)) }
        }
    }

    /** 一条语句同时取得索引、有限大小的原始记录和来源位置，不能直接联出重复的完整签名正文。 */
    private fun rows(bundle: String, lane: String, after: Key?): List<Row> {
        val seek = if (after == null) "" else "AND (r.kind,r.record_key)>(?,?)"
        val args = if (after == null) arrayOf(bundle, lane) else arrayOf(bundle, lane, after.kind, after.value)
        val sql = """SELECT r.rowid,r.kind,r.record_key,
                   CASE WHEN length(CAST(r.record_json AS BLOB)) <= $INLINE_BYTES THEN CAST(r.record_json AS BLOB) END,
                   l.source_key,s.rowid,COALESCE(v.revision,0)
            FROM sync_paged_snapshot_record r
            LEFT JOIN sync_snapshot_source_link l ON r.kind='FIELD_VERSION' AND l.snapshot_bundle_id=r.snapshot_bundle_id
              AND l.replication_lane_id=r.replication_lane_id AND l.record_key=r.record_key
            LEFT JOIN sync_snapshot_source s ON s.source_key=l.source_key
            LEFT JOIN sync_snapshot_revision v ON v.bundle_id=l.snapshot_bundle_id
            WHERE r.snapshot_bundle_id=? AND r.replication_lane_id=? $seek
            ORDER BY r.kind,r.record_key LIMIT $BATCH_ROWS"""
        return database.rawQuery(sql, args).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(read(cursor, bundle))
            }
        }
    }

    /** LEFT JOIN 区分无来源字段和已绑定但来源内容缺失，后者不能当作无来源发布。 */
    private fun read(cursor: android.database.Cursor, bundle: String): Row {
        val key = Key(cursor.getString(1), cursor.getString(2))
        val inline = if (cursor.isNull(3)) null else cursor.getBlob(3)
        val source = if (cursor.isNull(4)) null else {
            check(!cursor.isNull(5)) { "SNAPSHOT_CORRUPTED: field source is missing" }
            SyncSnapshotSourcePool.Link(row = cursor.getLong(5), key = cursor.getString(4), revision = cursor.getLong(6), bundle = bundle)
        }
        return Row(id = cursor.getLong(0), key = key, inline = inline, source = source)
    }

    /** 未规范化的旧存储仍须按原有编解码器生成 wire；不容许无效 UTF-8 被替换后重签。 */
    private fun decode(row: Row): SyncSnapshotRecord {
        val raw = row.inline?.decodeToString(throwOnInvalidSequence = true)
            ?: SyncPagedSnapshotText.read(database, SyncPagedSnapshotText.Source.RECORD, row.id)
        val record = SyncSnapshotRecordCodec.decode(raw)
        check(record.kind == row.key.kind && record.key == row.key.value) {
            "SNAPSHOT_CORRUPTED: output record differs from its index"
        }
        return record
    }

    private companion object {
        /** 一批最多预取各 512 KiB 的记录和去重来源，长正文不随批次预取。 */
        const val BATCH_ROWS = 128
        /** 超过四 KiB 的单行在关闭 Cursor 后按原始 rowid 读取，不限制 wire 大小。 */
        const val INLINE_BYTES = 4 * 1024
    }
}
