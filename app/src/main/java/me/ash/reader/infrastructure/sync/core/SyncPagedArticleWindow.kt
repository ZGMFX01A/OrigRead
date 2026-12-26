package me.ash.reader.infrastructure.sync.core

import me.ash.reader.infrastructure.db.AndroidDatabase

/** 按 ENTITY 主键续读少量文章的字段，在离开查询前关闭游标。 */
internal class SyncPagedArticleWindow(
    private val store: SyncPagedSnapshotStore,
    private val database: AndroidDatabase,
    private val manifest: SyncPagedSnapshotManifest,
) {
    private data class Article(val id: String, val fields: MutableList<SyncPagedSnapshotRecords.Compact> = mutableListOf())
    private var current = emptyMap<String, Article>()
    private var aliases = emptySet<String>()

    /** 只有独立身份的完整字段可直接投影。别名组件或单篇超窗仍由逐实体的完整索引裁决。 */
    fun independent(key: String): List<SyncPagedSnapshotRecords.Compact>? {
        if (key !in current) {
            current = read(key)
            if (current.isEmpty()) return null
            aliases = database.articleAliasIds(manifest.syncSpaceId, current.values.map { it.id }.distinct())
        }
        val article = current.getValue(key)
        return article.fields.takeUnless { article.id in aliases }
    }

    /** 多读一条轻键判断末篇是否跨窗；截断时整篇留给下次 seek，不缓存半组候选。 */
    private fun read(start: String): Map<String, Article> {
        val lane = SyncReplicationLane.ARTICLE_STATE.wireName
        val rows = linkedMapOf<String, Article>()
        store.database.rawQuery(WINDOW_SQL, arrayOf(manifest.snapshotBundleId, lane, start)).use { cursor ->
            while (cursor.moveToNext()) {
                SyncSnapshotCancellation.checkpoint()
                val key = cursor.getString(0)
                if (cursor.position == SyncPagedSnapshotRecords.PREFETCH_ROWS) {
                    rows.remove(key)
                    break
                }
                val article = rows.getOrPut(key) { Article(cursor.getString(1)) }
                if (cursor.isNull(3)) continue
                val field = SyncPagedSnapshotRecordKeys.Key(rowId = cursor.getLong(3), lane = lane, key = cursor.getString(4),
                    type = "article", id = article.id, generation = cursor.getLong(2), field = cursor.getString(5))
                val json = if (cursor.isNull(6)) null else cursor.getBlob(6)
                article.fields.add(SyncPagedSnapshotRecords.Compact(field, json))
            }
        }
        return rows
    }

    private companion object {
        /** 以同一包、域、身份和代次连接字段索引，仅把小字段带入窗口；大字段保留 rowid 分块读取。 */
        const val WINDOW_SQL = """SELECT e.record_key,e.entity_sync_id,e.generation,f.rowid,f.record_key,f.field_id,
            CASE WHEN length(CAST(f.record_json AS BLOB))<=${SyncPagedSnapshotRecords.SMALL_RECORD_BYTES}
                THEN CAST(f.record_json AS BLOB) END
            FROM sync_paged_snapshot_record e
            LEFT JOIN sync_paged_snapshot_record f INDEXED BY index_sync_paged_record_order
                ON f.snapshot_bundle_id=e.snapshot_bundle_id AND f.replication_lane_id=e.replication_lane_id
                AND f.kind='FIELD_VERSION' AND f.entity_type=e.entity_type
                AND f.entity_sync_id=e.entity_sync_id AND f.generation=e.generation
            WHERE e.snapshot_bundle_id=? AND e.replication_lane_id=? AND e.kind='ENTITY'
                AND e.entity_type='article' AND e.record_key>=?
            ORDER BY e.record_key LIMIT ${SyncPagedSnapshotRecords.PREFETCH_ROWS + 1}"""
    }
}

/** 按主键前缀探测当前批次；同一 ID 的不同代必须全部走同一条写入路径。 */
internal fun AndroidDatabase.articleAliasIds(space: String, ids: List<String>): Set<String> {
    val placeholders = ids.joinToString(",") { "?" }
    val sql = """SELECT DISTINCT aliasSyncId FROM sync_entity_alias
        WHERE syncSpaceId=? AND entityType='article' AND aliasSyncId IN ($placeholders)"""
    return openHelper.writableDatabase.query(sql, (listOf(space) + ids).toTypedArray()).use { cursor ->
        buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
    }
}
