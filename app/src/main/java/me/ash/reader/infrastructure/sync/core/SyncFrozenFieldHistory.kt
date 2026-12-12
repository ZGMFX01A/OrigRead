package me.ash.reader.infrastructure.sync.core

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import javax.inject.Inject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/** 只在一次固定 cut 的单个逻辑实体内复用字段，避免每个字段重新查 schema、寄存器和回滚记录。 */
class SyncFrozenFieldHistory @Inject constructor(private val rows: SyncSnapshotSqlRows) {
    class Scope(val database: SupportSQLiteDatabase, val space: String, val entity: SyncGenesisProjectionEntity) {
        val arguments get() = arrayOf<Any>(space, entity.entityType, entity.entitySyncId, entity.generation)
    }

    private data class Record(val rowId: Long, val value: JsonObject?)
    private data class Read(val scope: Scope, val table: String)

    /** 当前寄存器与回滚旧值分别建索引；只缓存业务实际使用的字段，不取旧代次的值。 */
    fun snapshot(scope: Scope, fields: Set<String>): Snapshot {
        val versions = index(Read(scope, "sync_field_version"), fields)
        val rollback = baselines(scope)
        return Snapshot(versions, rollback)
    }

    /** 大值只保存原始行定位符，消费到该字段时才分块解码。 */
    class Snapshot internal constructor(
        private val versions: Map<String, () -> JsonObject>,
        private val rollback: Map<String, () -> JsonObject>,
    ) {
        /** 取消可能发生在实体写入之后，读取下一字段前必须检查。 */
        fun current(field: String): JsonObject? {
            SyncSnapshotCancellation.checkpoint()
            return versions[field]?.invoke()
        }

        private val emitted = mutableSetOf<String>()

        /** 同一字段的胜者与历史候选共享一个真实旧值，输出一次即可。 */
        fun takePrior(field: String): JsonObject? {
            SyncSnapshotCancellation.checkpoint()
            val prior = rollback[field] ?: return null
            return if (emitted.add(field)) prior() else null
        }
    }

    /** 候选可有任意长的历史；按复合主键推进，每页关闭 Cursor 后才交给可挂起的写入方。 */
    suspend fun candidates(scope: Scope, consume: suspend (JsonObject) -> Unit) {
        val read = Read(scope, "sync_field_candidate")
        var after: Long? = null
        do {
            SyncSnapshotCancellation.checkpoint()
            val seek = if (after == null) "" else CANDIDATE_SEEK
            val args = if (after == null) scope.arguments else scope.arguments + after
            val page = scope.database.query("$CANDIDATES $seek ORDER BY fieldId,versionToken LIMIT $BATCH_ROWS", args).use {
                buildList { while (it.moveToNext()) add(record(it, read)) }
            }
            for (record in page) {
                SyncSnapshotCancellation.checkpoint()
                consume(value(read, record))
            }
            after = page.lastOrNull()?.rowId
        } while (page.size == BATCH_ROWS)
    }

    /** 即使同一实体保留了已移除的字段，也不能把整张候选表加载进内存。 */
    private fun index(read: Read, fields: Set<String>): Map<String, () -> JsonObject> {
        val scope = read.scope
        return scope.database.query(VERSIONS, scope.arguments).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    SyncSnapshotCancellation.checkpoint()
                    val field = fieldName(cursor, read, cursor.getLong(ROW_ID))
                    if (field !in fields) continue
                    val record = record(cursor, read)
                    put(field) { value(read, record) }
                }
            }
        }
    }

    /** 旧值也可能属于不再投影的历史候选。按真实键保存行号，只有被引用的旧值才读取正文。 */
    private fun baselines(scope: Scope): Map<String, () -> JsonObject> =
        scope.database.query(BASELINES, scope.arguments).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    SyncSnapshotCancellation.checkpoint()
                    val id = cursor.getLong(ROW_ID)
                    val field = fieldName(cursor, Read(scope, "sync_field_rollback_baseline"), id)
                    put(field) { rows.readRow(SyncSnapshotSqlRows.Row(scope.database, "sync_field_rollback_baseline", id)) }
                }
            }
        }

    /** SQL 对超出预读预算的值只返回 rowid，复用原有的 UTF-8/NUL 分块路径。 */
    private fun value(read: Read, record: Record): JsonObject =
        record.value ?: rows.readRow(SyncSnapshotSqlRows.Row(read.scope.database, read.table, record.rowId))

    /** 极长字段名同样按字节切块；读到的键必须与 PK 的 SQLite 排序一致。 */
    private fun fieldName(cursor: Cursor, read: Read, id: Long): String {
        if (!cursor.isNull(FIELD)) return cursor.getBlob(FIELD).toString(Charsets.UTF_8)
        val row = SyncSnapshotSqlRows.Row(read.scope.database, read.table, id)
        return rows.readRow(row, listOf("fieldId")).getValue("fieldId").jsonPrimitive.content
    }

    /** 以 BLOB 读取 SQLite TEXT，保留 NUL，NULL 逻辑时钟与零时钟严格区分。 */
    private fun record(cursor: Cursor, read: Read): Record {
        val entity = read.scope.entity
        val id = cursor.getLong(ROW_ID)
        // 同一巨型字段可以有数百个历史版本。整页只保留行号，不为每一版预先复制长键。
        if (cursor.isNull(FIELD) || cursor.isNull(VALUE)) return Record(id, null)
        val field = cursor.getBlob(FIELD).toString(Charsets.UTF_8)
        val data = buildMap {
            put("fieldId", JsonPrimitive(field))
            put("valueJson", JsonPrimitive(cursor.getBlob(VALUE).toString(Charsets.UTF_8)))
            put("entityType", JsonPrimitive(entity.entityType))
            put("entitySyncId", JsonPrimitive(entity.entitySyncId))
            put("entityGeneration", JsonPrimitive(entity.generation))
            put("versionToken", JsonPrimitive(cursor.getBlob(TOKEN).toString(Charsets.UTF_8)))
            put("causalContextJson", if (cursor.isNull(CONTEXT)) JsonNull else JsonPrimitive(cursor.getBlob(CONTEXT).toString(Charsets.UTF_8)))
            put("logicalClock", if (cursor.isNull(CLOCK)) JsonNull else JsonPrimitive(cursor.getLong(CLOCK)))
        }
        return Record(id, JsonObject(data))
    }

    companion object {
        /** 同时预取的候选数，配合紧凑值预算，不限制一条合法正文的总长。 */
        private const val BATCH_ROWS = 256
        /** 与现有逐列预读预算一致。 */
        private const val INLINE_BYTES = 2048
        /** 查询先返回行号和字段键，随后依次是值、token、因果上下文和时钟。 */
        private const val ROW_ID = 0
        private const val FIELD = 1
        private const val VALUE = 2
        private const val TOKEN = 3
        private const val CONTEXT = 4
        private const val CLOCK = 5
        /** 固定视图的字段历史按实体和代次隔离。 */
        private const val SCOPE = "syncSpaceId=? AND entityType=? AND entitySyncId=? AND entityGeneration=?"
        /** 不让大字段、长因果向量进入 CursorWindow；NULL 值列是分块读取标志。 */
        private const val SMALL = "length(CAST(valueJson AS BLOB))<=$INLINE_BYTES AND length(CAST(versionToken AS BLOB))<=$INLINE_BYTES AND COALESCE(length(CAST(causalContextJson AS BLOB)),0)<=$INLINE_BYTES"
        /** 一个超长的业务字段名也不占满预读窗口。 */
        private const val NAME = "CASE WHEN length(CAST(fieldId AS BLOB))<=$INLINE_BYTES THEN CAST(fieldId AS BLOB) END"
        /** 只选择承诺字段，不读取无关的本地时间与来源元数据。 */
        private const val COLUMNS = """rowid,$NAME,CASE WHEN $SMALL THEN CAST(valueJson AS BLOB) END,
            CASE WHEN length(CAST(versionToken AS BLOB))<=$INLINE_BYTES THEN CAST(versionToken AS BLOB) END,
            CASE WHEN length(CAST(causalContextJson AS BLOB))<=$INLINE_BYTES THEN CAST(causalContextJson AS BLOB) END,logicalClock"""
        /** 同一字段至多有一个当前寄存器和一条真实旧值。 */
        private const val VERSIONS = "SELECT $COLUMNS FROM sync_field_version WHERE $SCOPE"
        private const val BASELINES = "SELECT rowid,$NAME FROM sync_field_rollback_baseline WHERE $SCOPE"
        /** 保留已经 GC 的候选；还在 Inbox 且未应用的候选不能成为快照事实。 */
        private const val CANDIDATES = """SELECT $COLUMNS FROM sync_field_candidate c WHERE $SCOPE
            AND (sourceOperationId IS NULL OR NOT EXISTS (
                SELECT 1 FROM sync_inbox_operation i WHERE i.operationId=c.sourceOperationId AND i.state<>'APPLIED'))"""
        /** 键由固定副本按二进制顺序比较，避免把完整载荷保存在分页游标里。 */
        private const val CANDIDATE_SEEK = "AND (fieldId,versionToken)>(SELECT fieldId,versionToken FROM sync_field_candidate WHERE rowid=?)"
    }
}
