package me.ash.reader.infrastructure.sync.core

import android.database.sqlite.SQLiteDatabase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** P3 字段/关系轻索引与原记录一起提交，读取器不再解析完整 record_json。 */
internal class SyncSnapshotDerivedIndex(private val database: SQLiteDatabase) {
    private val fieldReader = SyncSnapshotDerivedFieldReader(database)
    data class Copy(val source: String, val target: String, val lane: String)

    /** 当前事务同时持有原记录、来源链接、派生事实及批次断点。 */
    fun write(prepared: SyncSnapshotDerivedFacts.Prepared) {
        prepared.field?.let { database.execSQL("INSERT INTO sync_snapshot_field_index VALUES(?,?,?,?,?,?,?,?)", it.toTypedArray()) }
        prepared.entity?.let { database.execSQL("INSERT INTO sync_snapshot_entity_index VALUES(?,?,?,?)", it.toTypedArray()) }
        for (edge in prepared.edges) database.execSQL("INSERT INTO sync_snapshot_entity_edge VALUES(?,?,?,?,?,?,?)", edge.toTypedArray())
    }

    /** SQL 复制已验证承诺和关系，不按候选反复解码字段值。 */
    fun copy(input: Copy, keys: List<String>) {
        val slots = keys.joinToString(",") { "?" }
        val args = arrayOf(input.target, input.source, input.lane, *keys.toTypedArray())
        for (table in SNAPSHOT_DERIVED_TABLES) {
            SyncSnapshotCancellation.checkpoint()
            // 与原记录同样仅补尚未复制的键；REPLACE 会穿透触发器，重置整包已占用字节。
            database.execSQL("INSERT OR IGNORE INTO $table SELECT ?,${copyColumns(table)} " +
                "FROM $table WHERE snapshot_bundle_id=? AND replication_lane_id=? AND record_key IN ($slots)", args)
        }
    }

    /** 第一遍仅输入因果 metadata、值摘要和布尔偏好，胜者由原业务键精确定位。 */
    fun fields(filter: SyncPagedSnapshotStore.RecordFilter): Sequence<SyncSnapshotFieldMetadata> = fieldReader.read(filter)

    /** 全图校验只读身份、代次、共享上下文与父引用，正文不进入此路径。 */
    fun entities(filter: SyncPagedSnapshotStore.RecordFilter): Sequence<SyncSnapshotEntityMetadata> = sequence {
        val keys = SyncPagedSnapshotRecordKeys.read(SyncPagedSnapshotRecordKeys.Read(database, filter.copy(kind = "ENTITY")))
        for (batch in keys.chunked(SyncPagedSnapshotRecordKeys.INDEX_ROWS)) yieldAll(readEntities(filter.bundleId, batch))
    }

    /** 按原顺序一次取回轻量上下文与父边。左连接保留无父项的实体，并显式识别缺失的派生行。 */
    private fun readEntities(bundle: String, keys: List<SyncPagedSnapshotRecordKeys.Key>): List<SyncSnapshotEntityMetadata> {
        val values = keys.indices.joinToString(",") { "($it,?,?)" }
        val args = buildList {
            for (key in keys) { add(key.lane); add(key.key) }
            add(bundle)
        }
        val sql = """WITH requested(pos,lane,k) AS (VALUES $values)
            SELECT r.pos,i.context_json,e.parent_type,e.parent_id,e.parent_generation
            FROM requested r LEFT JOIN sync_snapshot_entity_index i
              ON i.snapshot_bundle_id=? AND i.replication_lane_id=r.lane AND i.record_key=r.k
            LEFT JOIN sync_snapshot_entity_edge e ON e.snapshot_bundle_id=i.snapshot_bundle_id
              AND e.replication_lane_id=i.replication_lane_id AND e.record_key=i.record_key
            ORDER BY r.pos,e.ordinal"""
        val contexts = arrayOfNulls<JsonObject>(keys.size)
        val parents = Array(keys.size) { mutableListOf<SyncPagedEntityDependencies.Parent>() }
        database.rawQuery(sql, args.toTypedArray()).use { cursor ->
            while (cursor.moveToNext()) {
                SyncSnapshotCancellation.checkpoint()
                val pos = cursor.getInt(0)
                check(!cursor.isNull(1)) { "SNAPSHOT_CORRUPTED: entity relationship index is missing" }
                if (contexts[pos] == null) contexts[pos] = Json.parseToJsonElement(cursor.getString(1)).jsonObject
                if (cursor.isNull(2)) continue
                parents[pos].add(SyncPagedEntityDependencies.Parent(cursor.getString(2), cursor.getString(3),
                    if (cursor.isNull(4)) null else cursor.getLong(4)))
            }
        }
        return keys.mapIndexed { pos, key -> SyncSnapshotEntityMetadata(bundle, key.lane, key.key,
            key.type, key.id, key.generation, checkNotNull(contexts[pos]), parents[pos]) }
    }

    /** 索引版本升级必须完整重新派生，缺少事实不能退化为空候选或无父关系。 */
    fun requireComplete(bundle: String) {
        val sql = """SELECT 1 FROM sync_paged_snapshot_record r WHERE r.snapshot_bundle_id=? AND
            ((r.kind='FIELD_VERSION' AND NOT EXISTS(SELECT 1 FROM sync_snapshot_field_index f WHERE f.snapshot_bundle_id=r.snapshot_bundle_id
              AND f.replication_lane_id=r.replication_lane_id AND f.record_key=r.record_key)) OR
             (r.kind='ENTITY' AND NOT EXISTS(SELECT 1 FROM sync_snapshot_entity_index e WHERE e.snapshot_bundle_id=r.snapshot_bundle_id
              AND e.replication_lane_id=r.replication_lane_id AND e.record_key=r.record_key))) LIMIT 1"""
        database.rawQuery(sql, arrayOf(bundle)).use { check(!it.moveToFirst()) { "SNAPSHOT_CORRUPTED: derived field/relationship index is incomplete" } }
    }

    /** 复制列来自正式 schema，外部输入不能决定 SQL 列名。 */
    private fun copyColumns(table: String): String = when (table) {
        "sync_snapshot_field_index" -> "replication_lane_id,record_key,version_token,logical_clock,causal_context_json,value_digest,preference_value_json"
        "sync_snapshot_entity_index" -> "replication_lane_id,record_key,context_json"
        "sync_snapshot_entity_edge" -> "replication_lane_id,record_key,ordinal,parent_type,parent_id,parent_generation"
        else -> error("Unknown Snapshot derived table: $table")
    }
}
