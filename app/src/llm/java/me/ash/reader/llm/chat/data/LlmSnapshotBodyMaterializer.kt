package me.ash.reader.llm.chat.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.room.withTransaction
import javax.inject.Inject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.ash.reader.infrastructure.sync.core.SyncPagedSnapshotWire
import me.ash.reader.infrastructure.sync.core.SyncSnapshotSqlRows

/** 正文物化仅访问 Chat，调用方先完成文件和 Reader winner 校验并关闭 Reader 事务。 */
internal class LlmSnapshotBodyMaterializer @Inject constructor(
    private val chat: LlmChatDatabase,
    private val rows: SyncSnapshotSqlRows,
) {
    private data class Target(val table: String, val column: String, val id: String)

    /** 只更新当前正文列，不读回同一行中可能已超出 CursorWindow 的另一份快照。 */
    suspend fun write(body: LlmSnapshotBodyObligation, text: String) {
        val (table, column, id) = target(body)
        val values = ContentValues().apply { put(column, text) }
        val changed = chat.openHelper.writableDatabase.update(
            table, SQLiteDatabase.CONFLICT_ABORT, values, "id=?", arrayOf(id),
        )
        check(changed == 1) { "SNAPSHOT_BODY_OWNER_MISSING: ${body.entityType}" }
    }

    /** 回执提交前由 SQLite 做二进制比较，只把匹配结果读入游标，保留内嵌 NUL 后的差异。 */
    suspend fun requireText(body: LlmSnapshotBodyObligation, expected: String) {
        val (table, column, id) = target(body)
        val query = "SELECT 1 FROM $table WHERE id=? AND $column=? COLLATE BINARY"
        val matches = chat.openHelper.readableDatabase.query(query, arrayOf(id, expected)).use { it.moveToFirst() }
        check(matches) { "SNAPSHOT_BODY_WRITE_MISMATCH" }
    }

    /** 审计在同一 Chat 视图内按字节块读取目标列；关闭事务后再核对实际长度和摘要。 */
    suspend fun requireBody(body: LlmSnapshotBodyObligation) {
        val text = chat.withTransaction {
            val (table, column, id) = target(body)
            val sql = chat.openHelper.readableDatabase
            val rowId = sql.query("SELECT rowid FROM $table WHERE id=?", arrayOf(id)).use { cursor ->
                check(cursor.moveToFirst()) { "SNAPSHOT_BODY_OWNER_MISSING: ${body.entityType}" }
                cursor.getLong(0)
            }
            val row = rows.readRow(SyncSnapshotSqlRows.Row(sql, table, rowId), listOf(column))
            checkNotNull(row.getValue(column).jsonPrimitive.contentOrNull) { "SNAPSHOT_BODY_PENDING: missing materialized text" }
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        check(bytes.size.toLong() == body.totalBytes && SyncPagedSnapshotWire.hashBytes(bytes) == body.hash) {
            "SNAPSHOT_BODY_CORRUPTED: materialized body differs from winner"
        }
    }

    /** 映射和代次决定本地行；表名、列名只取自固定映射，不把快照输入拼入 SQL。 */
    private suspend fun target(body: LlmSnapshotBodyObligation): Target {
        val mapping = checkNotNull(chat.syncIdentityMappingDao().findBySyncId(body.space, body.entityType, body.entitySyncId)) {
            "SNAPSHOT_BODY_OWNER_MISSING: ${body.entityType}/${body.entitySyncId}"
        }
        check(mapping.generation == body.generation) { "SNAPSHOT_BODY_STALE_GENERATION" }
        val field = LlmSnapshotBodyField.resolve(body.entityType, body.referenceKind, body.field)
        return when (field) {
            LlmSnapshotBodyField.CONTENT -> Target("llm_context_refs", "content_snapshot", mapping.localId)
            LlmSnapshotBodyField.PROMPT -> Target("llm_context_refs", "prompt_content_snapshot", mapping.localId)
            LlmSnapshotBodyField.EVIDENCE -> Target("llm_evidence_blocks", "text_snapshot", mapping.localId)
            LlmSnapshotBodyField.QUOTE -> Target("llm_citation_refs", "quote_snapshot", mapping.localId)
        }
    }
}
