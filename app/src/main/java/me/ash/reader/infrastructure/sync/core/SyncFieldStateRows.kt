package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 字段值与因果证据分开读取，任何巨型候选都不要求 Room 返回完整单元格。 */
class SyncFieldStateRows @Inject constructor(database: AndroidDatabase, private val rows: SyncSnapshotSqlRows) {
    private val liveDatabase = database
    // 冻结转换只读取当前 cut 的副本，普通业务调用继续访问自身数据库。
    private val database get() = me.ash.reader.infrastructure.sync.core.SyncFrozenSourceContext.database(liveDatabase)

    data class Field(val syncSpaceId: String, val entityType: String, val entitySyncId: String, val fieldId: String)
    data class Candidates(val field: Field, val generation: Long)

    /** 父身份与父代次来自同一版本来源，查询只涉及当前代次字段。 */
    fun findPaired(input: Candidates, winnerToken: String): SyncFieldVersionEntity? {
        for (record in candidates(input)) {
            val token = record.value.getValue("versionToken").jsonPrimitive.content
            if (sameOrigin(token, winnerToken)) return version(record.value)
        }
        return null
    }

    /** Genesis 的同基线/域/实体字段属于一个关系版本；Operation 必须使用同一个 dot。 */
    private fun sameOrigin(left: String, right: String): Boolean {
        if (left == right) return true
        if (!left.startsWith("GENESIS_V1|") || !right.startsWith("GENESIS_V1|")) return false
        val l = left.split('|'); val r = right.split('|')
        return l.size == GENESIS_TOKEN_PARTS && r.size == GENESIS_TOKEN_PARTS && l.take(ORIGIN_PARTS) == r.take(ORIGIN_PARTS)
    }

    /** 旧基线只能由同身份、同代次、同字段和同一 token 的真实候选纠正，不能用组件胜者替代。 */
    internal fun exactValue(input: Candidates, token: String): String? {
        val sql = database.openHelper.writableDatabase
        val id = sql.query("""SELECT c.rowid FROM sync_field_candidate c
            WHERE c.syncSpaceId=? AND c.entityType=? AND c.entitySyncId=? AND c.fieldId=?
              AND c.entityGeneration=? AND c.versionToken=?
              AND NOT EXISTS(SELECT 1 FROM sync_inbox_operation i WHERE i.operationId=c.sourceOperationId AND i.state='REJECTED')""",
            arguments(input.field) + input.generation + token).use { if (it.moveToFirst()) it.getLong(0) else null } ?: return null
        val row = rows.readRow(SyncSnapshotSqlRows.Row(sql, "sync_field_candidate", id), listOf("valueJson"))
        return text(row, "valueJson")
    }

    /** 只读取当前寄存器，正文按字节块恢复为真实 valueJson。 */
    fun find(field: Field): SyncFieldVersionEntity? {
        val sql = database.openHelper.writableDatabase
        val id = sql.query("SELECT rowid FROM sync_field_version WHERE syncSpaceId=? AND entityType=? AND entitySyncId=? AND fieldId=?",
            arguments(field)).use { if (it.moveToFirst()) it.getLong(0) else null } ?: return null
        return version(rows.readRow(SyncSnapshotSqlRows.Row(sql, "sync_field_version", id)))
    }

    /** 只查本次变更的实体代次；一个 UPSERT 只定位一次所有旧字段。 */
    internal fun current(entity: ReaderEntityKey, fields: Set<String>): Map<String, SyncFieldVersionEntity> {
        val sql = database.openHelper.writableDatabase
        val args = arrayOf(entity.space, entity.type, entity.id, entity.generation)
        val ids = sql.query("""SELECT rowid,fieldId FROM sync_field_version
            WHERE syncSpaceId=? AND entityType=? AND entitySyncId=? AND entityGeneration=?""", args).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1)
                    if (name in fields) put(name, cursor.getLong(0))
                }
            }
        }
        return ids.mapValues { (_, id) -> version(rows.readRow(SyncSnapshotSqlRows.Row(sql, "sync_field_version", id))) }
    }

    /** 只索引本字段的候选行号；一次联查签名来源，游标在 yield 前已经释放。 */
    fun candidates(input: Candidates): Sequence<SyncSnapshotRecord> = sequence {
        val sql = database.openHelper.writableDatabase
        val ids = sql.query("""SELECT c.rowid, CASE WHEN o.causalContextJson IS NOT c.causalContextJson
                OR o.logicalClock IS NOT c.logicalClock THEN o.rowid END
            FROM sync_field_candidate c LEFT JOIN sync_operation_log o ON o.operationId=c.sourceOperationId
            WHERE c.syncSpaceId=? AND c.entityType=? AND c.entitySyncId=? AND c.fieldId=? AND c.entityGeneration=?
              AND NOT EXISTS(SELECT 1 FROM sync_inbox_operation i WHERE i.operationId=c.sourceOperationId AND i.state='REJECTED')
            ORDER BY c.versionToken""", arguments(input.field) + input.generation).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getLong(0) to if (cursor.isNull(1)) null else cursor.getLong(1)) }
        }
        for ((id, source) in ids) {
            val row = rows.readRow(SyncSnapshotSqlRows.Row(sql, "sync_field_candidate", id))
            val evidence = when {
                source != null -> rows.readRow(SyncSnapshotSqlRows.Row(sql, "sync_operation_log", source), EVIDENCE)
                row["causalContextJson"] == JsonNull || row["logicalClock"] == JsonNull -> pendingEvidence(row)
                else -> null
            }
            val value = withEvidence(row, evidence)
            yield(SyncSnapshotRecord("FIELD_VERSION", text(row, "versionToken"), value))
        }
    }

    /** 原始 Genesis 可能没有时钟，沿用寄存器起点，避免下游按数字读取 JSON null。 */
    private fun withEvidence(row: JsonObject, evidence: JsonObject?): JsonObject {
        if (evidence != null) return JsonObject(row + evidence)
        if (row["logicalClock"] != JsonNull) return row
        return JsonObject(row + ("logicalClock" to JsonPrimitive(GENESIS_CLOCK)))
    }

    /** 只有缺少证据的旧寄存器才回查 Outbox；Genesis 没有 Dot，直接保留原值。 */
    private fun pendingEvidence(row: JsonObject): JsonObject? {
        val dot = SyncVersionToken.parseOperationDot(text(row, "versionToken")) ?: return null
        val sql = database.openHelper.writableDatabase
        val args = arrayOf(text(row, "syncSpaceId"), dot.actorIncarnationId, dot.replicationLaneId, dot.sequence)
        val id = sql.query("""SELECT rowid FROM sync_outbox WHERE syncSpaceId=? AND actorIncarnationId=?
            AND replicationLaneId=? AND sequence=?""", args).use { if (it.moveToFirst()) it.getLong(0) else null } ?: return null
        val context = rows.readRow(SyncSnapshotSqlRows.Row(sql, "sync_outbox", id), listOf("causalContextJson"))
        return JsonObject(context + ("logicalClock" to JsonPrimitive(dot.sequence)))
    }

    /** 胜者直接保留候选的真实来源，即使日志已经 GC 也不丢失来源标识。 */
    internal fun selected(record: SyncSnapshotRecord): SyncFieldVersionEntity = version(record.value)

    /** 分段原始行转换保持数据库字段原义，不补造 Operation 或签名。 */
    private fun version(row: JsonObject): SyncFieldVersionEntity = SyncFieldVersionEntity(
        text(row, "syncSpaceId"), text(row, "entityType"), text(row, "entitySyncId"), text(row, "fieldId"),
        row.getValue("entityGeneration").jsonPrimitive.long, text(row, "versionToken"), optionalText(row, "sourceOperationId"),
        text(row, "valueJson"), row.getValue("updatedAt").jsonPrimitive.long, optionalText(row, "causalContextJson"),
        row["logicalClock"]?.jsonPrimitive?.longOrNull)

    private fun arguments(field: Field): Array<Any> = arrayOf(field.syncSpaceId, field.entityType, field.entitySyncId, field.fieldId)
    private fun text(row: JsonObject, field: String): String = row.getValue(field).jsonPrimitive.content
    private fun optionalText(row: JsonObject, field: String): String? = row[field]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content

    companion object {
        /** Genesis 原始 token 编码的字段数与关系来源前缀长度。 */
        private const val GENESIS_TOKEN_PARTS = 6
        private const val ORIGIN_PARTS = 4
        /** Genesis 没有原始操作时钟。 */
        private const val GENESIS_CLOCK = 0L
        /** 旧寄存器缺失的因果证据，不读取签名载荷。 */
        private val EVIDENCE = listOf("causalContextJson", "logicalClock")
    }
}
