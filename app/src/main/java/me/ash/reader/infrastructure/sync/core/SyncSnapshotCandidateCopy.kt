package me.ash.reader.infrastructure.sync.core

/** SQL 原列及来源链接按有界短事务复制，冲突证据在事务外准备。 */
internal class SyncSnapshotCandidateCopy(private val store: SyncPagedSnapshotStore) {
    data class Input(val source: String, val peer: String, val target: String, val lane: String)
    private data class Plan(val rowId: Long, val key: String, val conflict: Boolean, val bytes: Long)
    private data class Prepared(val plan: Plan, val merged: SyncSnapshotRecordPersistence.Prepared?)
    private val sources = SyncSnapshotSourcePool(store.database)
    private val progress = SyncSnapshotBatchProgress(store.database)

    /** 按来源和通道而非单篇文章划分事务，跨实体累积到行数或字节预算。 */
    fun copy(input: Input) {
        val phase = "candidates:v2:${input.source}:${input.lane}"
        var after = progress.cursor(input.target, phase).orEmpty()
        while (true) {
            SyncSnapshotCancellation.checkpoint()
            val plans = plans(input, after)
            if (plans.isEmpty()) return
            val batch = mutableListOf<Prepared>()
            var bytes = 0L
            for (plan in plans) {
                if (batch.isNotEmpty() && bytes + plan.bytes > BATCH_BYTES) {
                    commit(input, phase, batch)
                    batch.clear()
                    bytes = 0L
                }
                batch.add(Prepared(plan, if (plan.conflict) merge(input, plan) else null))
                bytes += plan.bytes
            }
            commit(input, phase, batch)
            after = plans.last().key
            if (plans.size < BATCH_ROWS) return
        }
    }

    /** 外键完整性已在接收时验证；与实体选择共用最大代次、同代删除优先规则。 */
    private fun plans(input: Input, after: String): List<Plan> {
        val query = """SELECT r.rowid,r.record_key, t.content_hash IS NOT NULL AND t.content_hash<>r.content_hash,
            length(CAST(r.record_json AS BLOB)) + CASE WHEN t.content_hash<>r.content_hash THEN
              length(CAST(t.record_json AS BLOB)) + ${sourceBytes("r")} + ${sourceBytes("t")} ELSE 0 END
            FROM sync_paged_snapshot_record r
            LEFT JOIN sync_paged_snapshot_record t ON t.snapshot_bundle_id=? AND t.replication_lane_id=r.replication_lane_id
                AND t.kind=r.kind AND t.record_key=r.record_key
            WHERE r.snapshot_bundle_id=? AND r.replication_lane_id=? AND r.kind='FIELD_VERSION' AND r.record_key>?
              AND (r.replication_lane_id<>'CORE_META' OR r.entity_type='alias_edge')
              AND NOT EXISTS (SELECT 1 FROM sync_paged_snapshot_record e
                WHERE e.snapshot_bundle_id IN (?,?) AND e.replication_lane_id=r.replication_lane_id
                  AND e.entity_type=r.entity_type AND e.entity_sync_id=r.entity_sync_id
                  AND e.kind IN ('ENTITY','TOMBSTONE') AND e.generation>=r.generation
                  AND (e.generation>r.generation OR e.kind='TOMBSTONE'))
            ORDER BY r.record_key LIMIT $BATCH_ROWS"""
        val args = arrayOf(input.target, input.source, input.lane, after, input.source, input.peer)
        return store.database.rawQuery(query, args).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(Plan(cursor.getLong(0), cursor.getString(1), cursor.getInt(2) != 0, cursor.getLong(3)))
                }
            }
        }
    }

    /** 仅冲突会解码原始操作，按实际两侧信封大小计入内存预算。 */
    private fun sourceBytes(alias: String) = """COALESCE((SELECT length(CAST(s.envelope_json AS BLOB))
        FROM sync_snapshot_source_link l JOIN sync_snapshot_source s ON s.source_key=l.source_key
        WHERE l.snapshot_bundle_id=$alias.snapshot_bundle_id AND l.replication_lane_id=$alias.replication_lane_id
          AND l.record_key=$alias.record_key),0)"""

    /** 同一版本的回滚证据可能在其中一端更完整，必须沿用原冲突检查。 */
    private fun merge(input: Input, plan: Plan): SyncSnapshotRecordPersistence.Prepared {
        SyncSnapshotCancellation.checkpoint()
        val raw = SyncPagedSnapshotText.read(store.database, SyncPagedSnapshotText.Source.RECORD, plan.rowId)
        val record = SyncSnapshotRecordCodec.decode(sources.unpack(plan.rowId, raw))
        return store.prepareMergedField(input.target, input.lane, record)
    }

    /** 普通字段按集合写入，冲突逐条合并；逻辑游标与三个索引同事务推进。 */
    private fun commit(input: Input, phase: String, batch: List<Prepared>) {
        val marker = SyncSnapshotBatchProgress.Batch(input.target, phase, batch.last().plan.key,
            rows = batch.size.toLong(), bytes = batch.sumOf { it.plan.bytes })
        progress.commit(marker) {
            val plain = batch.filter { it.merged == null }.map { it.plan.key }
            if (plain.isNotEmpty()) copyPlain(input, plain)
            for (entry in batch) {
                val merged = entry.merged ?: continue
                SyncSnapshotCancellation.checkpoint()
                store.database.delete("sync_paged_snapshot_record",
                    "snapshot_bundle_id=? AND replication_lane_id=? AND kind='FIELD_VERSION' AND record_key=?",
                    arrayOf(input.target, input.lane, entry.plan.key))
                store.writePrepared(merged)
            }
        }
    }

    /** 只复制 FIELD_VERSION 对应的派生列；实体和关系由重建后的实体单独生成。 */
    private fun copyPlain(input: Input, keys: List<String>) {
        val args = arrayOf(input.target, input.source, input.lane, *keys.toTypedArray())
        val filter = "snapshot_bundle_id=? AND replication_lane_id=? AND record_key IN (${keys.joinToString(",") { "?" }})"
        store.database.execSQL("""INSERT OR IGNORE INTO sync_paged_snapshot_record
            SELECT ?,replication_lane_id,kind,record_key,content_hash,entity_type,entity_sync_id,generation,field_id,blob_hash,record_json
            FROM sync_paged_snapshot_record WHERE kind='FIELD_VERSION' AND $filter""", args)
        store.database.execSQL("""INSERT OR IGNORE INTO sync_snapshot_source_link
            SELECT ?,replication_lane_id,record_key,source_key FROM sync_snapshot_source_link WHERE $filter""", args)
        // 同键不同内容已走 merge；相同字段的再次出现不重写索引，也不重置包的空间计数。
        store.database.execSQL("""INSERT OR IGNORE INTO sync_snapshot_field_index
            SELECT ?,replication_lane_id,record_key,version_token,logical_clock,causal_context_json,value_digest,preference_value_json
            FROM sync_snapshot_field_index WHERE $filter""", args)
    }

    companion object {
        /** 只限制在途轻量候选身份数量，不一次装入全部字段。 */
        private const val BATCH_ROWS = 256
        /** 原 SQL 复制的字节预算，单条合法大记录独占批次。 */
        private const val BATCH_BYTES = 2L * 1024 * 1024
    }
}
