package me.ash.reader.infrastructure.sync.core

import android.database.sqlite.SQLiteDatabase

/** 固定快照记录的索引读取与关联完整性检查，不持有跨 yield 的数据库游标。 */
internal object SyncPagedSnapshotRecords {

    data class Read(
        val database: SQLiteDatabase,
        val filter: SyncPagedSnapshotStore.RecordFilter,
        val readRecord: (Long) -> String,
    )

    data class Compact(val key: SyncPagedSnapshotRecordKeys.Key, private val json: ByteArray?) {
        /** 大记录从原始 UTF-8 分块解码，不经过 CursorWindow 整格。 */
        fun text(database: SQLiteDatabase): String = json?.toString(Charsets.UTF_8)
            ?: SyncPagedSnapshotText.read(database, SyncPagedSnapshotText.Source.RECORD, key.rowId)

        /** 内存预算按原始 UTF-8 计费。预取行直接复用字节数，避免再次编码。 */
        fun encodedSize(text: String): Int = json?.size ?: text.toByteArray(Charsets.UTF_8).size
    }

    /** ENTITY 没有外置签名来源，可直接解码预取记录；其他类别仍由原读取器拼回来源。 */
    fun read(input: Read): Sequence<SyncSnapshotRecord> = sequence {
        val keys = SyncPagedSnapshotRecordKeys.Read(input.database, input.filter)
        if (input.filter.kind == "ENTITY") {
            for (row in compact(keys)) {
                SyncSnapshotCancellation.checkpoint()
                yield(SyncSnapshotRecordCodec.decode(row.text(input.database)))
            }
            return@sequence
        }
        for (key in SyncPagedSnapshotRecordKeys.read(keys)) {
            SyncSnapshotCancellation.checkpoint()
            yield(SyncSnapshotRecordCodec.decode(input.readRecord(key.rowId)))
        }
    }

    /** 只供实体和不需要展开来源的字段裁决复用，按原业务键顺序返回。 */
    fun compact(input: SyncPagedSnapshotRecordKeys.Read): Sequence<Compact> =
        SyncPagedSnapshotRecordKeys.read(input).chunked(PREFETCH_ROWS).flatMap { prefetch(input.database, it) }

    /** 小记录单次读取，超长正文仍使用原始 UTF-8 分块流；不让 Cursor 跨越写事务。 */
    private fun prefetch(database: SQLiteDatabase, keys: List<SyncPagedSnapshotRecordKeys.Key>): List<Compact> {
        val placeholders = keys.joinToString(",") { "?" }
        val sql = """SELECT rowid,CASE WHEN length(CAST(record_json AS BLOB))<=$SMALL_RECORD_BYTES
            THEN CAST(record_json AS BLOB) END FROM sync_paged_snapshot_record WHERE rowid IN ($placeholders)"""
        val payloads = database.rawQuery(sql, keys.map { it.rowId.toString() }.toTypedArray()).use { cursor ->
            buildMap<Long, ByteArray?> {
                while (cursor.moveToNext()) put(cursor.getLong(0), if (cursor.isNull(1)) null else cursor.getBlob(1))
            }
        }
        return keys.map { Compact(it, payloads.getValue(it.rowId)) }
    }

    /** 字段和 Blob 引用必须对应同一快照中的真实实体代次与 Blob 清单。 */
    fun requireAssociations(database: SQLiteDatabase, bundleId: String) {
        val orphan = """SELECT 1 FROM sync_paged_snapshot_record r WHERE r.snapshot_bundle_id=?
            AND r.kind IN ('FIELD_VERSION','BLOB_REFERENCE') AND NOT EXISTS (SELECT 1 FROM sync_paged_snapshot_record e
              WHERE e.snapshot_bundle_id=r.snapshot_bundle_id AND e.replication_lane_id=r.replication_lane_id AND e.kind='ENTITY' AND e.entity_type=r.entity_type
                AND e.entity_sync_id=r.entity_sync_id AND e.generation=r.generation) LIMIT 1"""
        database.rawQuery(orphan, arrayOf(bundleId)).use {
            require(!it.moveToFirst()) { "SNAPSHOT_CORRUPTED: Snapshot metadata has no matching entity generation" }
        }
        val missingBlob = """SELECT 1 FROM sync_paged_snapshot_record r WHERE r.snapshot_bundle_id=? AND r.kind='BLOB_REFERENCE'
            AND NOT EXISTS (SELECT 1 FROM sync_paged_snapshot_record m WHERE m.snapshot_bundle_id=r.snapshot_bundle_id
              AND m.replication_lane_id=r.replication_lane_id AND m.kind='BLOB_MANIFEST' AND m.blob_hash=r.blob_hash) LIMIT 1"""
        database.rawQuery(missingBlob, arrayOf(bundleId)).use {
            require(!it.moveToFirst()) { "SNAPSHOT_CORRUPTED: Snapshot reference has no Blob manifest" }
        }
    }

    /** 一个预取窗口最多包含 512 KiB 正文。 */
    internal const val PREFETCH_ROWS = 128
    /** 仅决定预取或逐块读取，不限制合法字段长度。 */
    internal const val SMALL_RECORD_BYTES = 4096
}
