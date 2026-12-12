package me.ash.reader.infrastructure.sync.core

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import javax.inject.Inject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.WeakHashMap

/** 单行字段按小块读取，巨大的消息/正文不会作为一个 CursorWindow 单元格返回。 */
class SyncSnapshotSqlRows @Inject constructor() {
    data class Row(val database: SupportSQLiteDatabase, val table: String, val rowId: Long)
    data class Selection(val database: SupportSQLiteDatabase, val sql: String, val arguments: Array<out Any?> = emptyArray())
    private data class Column(val row: Row, val name: String)
    private data class Shape(val table: String, val columns: List<String>?)
    private data class Projection(val sql: String, val columns: List<String>)
    private class Schema(val version: Long) {
        val tables = mutableMapOf<String, List<String>>()
        val projections = mutableMapOf<Shape, Projection>()
    }
    private val schemas = WeakHashMap<SupportSQLiteDatabase, Schema>()

    /**
     * 按原始字段或 Dot 顺序一次读出轻量行号。Room 的 WAL 读写可能使用不同连接，
     * 不能跨挂起点复用 TEMP 表。七万行约占 547 KiB，不加载任何正文或 JSON。
     */
    suspend fun forEachRowId(selection: Selection, consume: suspend (Long) -> Unit) {
        refreshSchema(selection.database)
        val ids = selection.database.query(selection.sql, selection.arguments).use { cursor ->
            val ordered = LongArray(cursor.count)
            while (cursor.moveToNext()) {
                if (cursor.position % ROW_ID_BATCH == 0) SyncSnapshotCancellation.checkpoint()
                ordered[cursor.position] = cursor.getLong(0)
            }
            ordered
        }
        // 回调可写入其他数据库；此时源 Cursor 已释放，不拉长连接租期。
        ids.forEachIndexed { index, id ->
            if (index % ROW_ID_BATCH == 0) SyncSnapshotCancellation.checkpoint()
            consume(id)
        }
    }

    /** 列名来自本地 schema；外部输入不参与 SQL 标识符拼接。 */
    fun readRow(row: Row, selectedColumns: List<String>? = null): JsonObject {
        val shape = Shape(row.table, selectedColumns)
        val projection = synchronized(schemas) { schemas[row.database]?.projections?.get(shape) }
            ?: compile(row, shape)
        return row.database.query(projection.sql, arrayOf(row.rowId)).use { cursor ->
            check(cursor.moveToFirst()) { "Snapshot source row disappeared: ${row.table}/${row.rowId}" }
            JsonObject(buildMap {
                projection.columns.forEachIndexed { index, name ->
                    put(name, scalar(cursor, index * COLUMN_PARTS, Column(row, name)))
                }
            })
        }
    }

    /** 按数据库 schema 和列顺序复用 SQL 形状，绝不跨连接缓存行值或 Cursor。 */
    private fun compile(row: Row, shape: Shape): Projection {
        val table = quotedIdentifier(row.table)
        val available = columns(row)
        val names = shape.columns?.toList() ?: available
        check(names.isNotEmpty()) { "Snapshot source table is missing: ${row.table}" }
        check(names.all { it in available }) { "Snapshot source projection has unknown columns: ${row.table}" }
        val select = names.joinToString(",") { name ->
            val identifier = quotedIdentifier(name)
            "typeof($identifier),CASE WHEN typeof($identifier)='text' THEN substr(CAST($identifier AS BLOB),1,$SCALAR_TEXT_BYTES) ELSE $identifier END,length(CAST($identifier AS BLOB))"
        }
        val projection = Projection("SELECT $select FROM $table WHERE rowid=?", names)
        val immutable = if (shape.columns == null) shape else Shape(shape.table, names)
        synchronized(schemas) { schemas[row.database]?.projections?.put(immutable, projection) }
        return projection
    }

    /** schema_version 改变时清空列缓存；固定 schema 的整批行只查询一次表结构。 */
    private fun columns(row: Row): List<String> {
        synchronized(schemas) { schemas[row.database]?.tables?.get(row.table) }?.let { return it }
        val names = row.database.query("PRAGMA table_info(${quotedIdentifier(row.table)})").use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name"))) }
        }
        synchronized(schemas) { schemas.getOrPut(row.database) { Schema(0L) }.tables[row.table] = names }
        return names
    }

    /** 每个固定源阶段检查一次 schema；登记 monitor 内不执行 SQL，避免锁顺序反转。 */
    fun refreshSchema(database: SupportSQLiteDatabase) {
        val version = database.query("PRAGMA schema_version").use { it.moveToFirst(); it.getLong(0) }
        synchronized(schemas) {
            if (schemas[database]?.version != version) schemas[database] = Schema(version)
        }
    }

    /** 普通标量由同一行查询返回，只有超过 CursorWindow 小块预算的文本继续分块。 */
    private fun scalar(cursor: Cursor, index: Int, column: Column): JsonElement = when (cursor.getString(index)) {
        "null" -> JsonNull
        "integer" -> JsonPrimitive(cursor.getLong(index + 1))
        "real" -> JsonPrimitive(cursor.getDouble(index + 1))
        "text" -> JsonPrimitive(if (cursor.getLong(index + 2) > SCALAR_TEXT_BYTES) readText(column)
            else (cursor.getBlob(index + 1) ?: byteArrayOf()).toString(Charsets.UTF_8))
        else -> error("Unsupported Snapshot source column type: ${column.row.table}/${column.name}")
    }


    /** 以 BLOB 字节切块保留 NUL，再由同一个 UTF-8 decoder 处理中文/emoji 跨块边界。 */
    private fun readText(column: Column): String {
        val row = column.row
        val table = quotedIdentifier(row.table)
        val name = quotedIdentifier(column.name)
        return SyncSnapshotTextChunks.read { offset, length ->
            row.database.query("SELECT substr(CAST($name AS BLOB),?,?),length(CAST($name AS BLOB)) FROM $table WHERE rowid=?",
                arrayOf(offset, length, row.rowId)).use {
                check(it.moveToFirst()) { "Snapshot source row disappeared: ${row.table}/${row.rowId}" }
                check(!it.isNull(1)) { "Snapshot source text became null: ${row.table}/${column.name}" }
                // 空文本与最后一块之后均为正常 EOF，不能依赖 Android 对空 BLOB 的返回值。
                if (offset > it.getLong(1)) byteArrayOf() else requireNotNull(it.getBlob(0)) {
                    "Snapshot source text chunk is null before EOF: ${row.table}/${column.name}"
                }
            }
        }
    }

    /** 仅允许本地表/列名的普通标识符，值始终通过参数绑定。 */
    private fun quotedIdentifier(value: String): String {
        require(value.matches(IDENTIFIER)) { "Invalid local Snapshot SQL identifier" }
        return "\"$value\""
    }

    companion object {
        /** 限定主库 schema 中可引用的简单表名和字段名。 */
        private val IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")
        /** 在行号读取和消费阶段按批检查取消。 */
        private const val ROW_ID_BATCH = 256
        /** 每列只预读 2 KiB，超长正文继续走原有无总量截断的 UTF-8 分块读取器。 */
        private const val SCALAR_TEXT_BYTES = 2048
        /** 每列投影依次包含 SQLite 类型、标量/文本首块与字节长度。 */
        private const val COLUMN_PARTS = 3
    }
}
