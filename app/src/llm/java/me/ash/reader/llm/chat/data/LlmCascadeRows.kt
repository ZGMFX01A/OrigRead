package me.ash.reader.llm.chat.data

import javax.inject.Inject
import me.ash.reader.infrastructure.sync.core.SyncApplyDeferredException
import me.ash.reader.infrastructure.sync.core.SyncMissingParentException
import me.ash.reader.infrastructure.sync.core.SyncPagedEntityDependencies
import me.ash.reader.infrastructure.sync.identity.SyncCanonicalIdentity
import me.ash.reader.infrastructure.sync.identity.SyncEntityType

/** Chat 的实体与外键关系。写入前核对依赖，删除前只遍历 rowid 和主键，不读取正文。 */
internal class LlmCascadeRows @Inject constructor(private val database: LlmChatDatabase) {
    data class Row(val type: String, val rowId: Long)
    private data class Edge(val parent: String, val child: String, val parentFields: List<String>, val childFields: List<String>)
    private val sql get() = database.openHelper.writableDatabase

    // 每个数据库实例的表结构在 Room 打开后已确定，不再按每个后代重复枚举九张表。
    private val children by lazy { TABLES.flatMap { (child, name) -> foreignKeys(child, name) }.groupBy { it.parent } }

    /** 可见映射可能先于会话、上下文或证据到达；必须有真实父行才能满足 Chat 的外键。 */
    fun requireLocalId(space: String, type: SyncEntityType, syncId: String?): String {
        val name = type.wireName
        if (syncId.isNullOrBlank()) throw SyncApplyDeferredException("Missing $name Sync ID dependency")
        val statement = """SELECT m.localId FROM sync_identity_mapping m
            JOIN ${table(name)} parent ON parent.id=m.localId
            WHERE m.syncSpaceId=? AND m.entityType=? AND m.syncId=?"""
        return sql.query(statement, arrayOf(space, name, syncId)).use { cursor ->
            if (!cursor.moveToFirst()) throw SyncMissingParentException("Missing $name entity $syncId",
                SyncPagedEntityDependencies.Parent(name, syncId, null))
            cursor.getString(0)
        }
    }

    /** 关系实体使用正式组合身份，其余实体按真实本地 id 定位。 */
    suspend fun roots(type: String, localId: String, consume: suspend (Row) -> Unit) {
        val table = table(type)
        if (type !in RELATION_TYPES) {
            sql.query("SELECT rowid FROM $table WHERE id=?", arrayOf(localId)).use { cursor ->
                while (cursor.moveToNext()) consume(Row(type, cursor.getLong(0)))
            }
            return
        }
        val columns = if (type == "conversation_article") listOf("conversation_id", "article_id") else listOf("annotation_id", "citation_ref_id")
        sql.query("SELECT rowid,${columns.joinToString(",")} FROM $table").use { cursor ->
            while (cursor.moveToNext()) {
                val id = SyncCanonicalIdentity.relationLocalId(checkNotNull(SyncEntityType.fromWireName(type)), cursor.getString(1), cursor.getString(2))
                if (id == localId) consume(Row(type, cursor.getLong(0)))
            }
        }
    }

    /** 引用可同时沿消息、上下文和证据三条路径到达，每个真实后代只生成一次清理义务。 */
    suspend fun visit(row: Row, consume: suspend (Row) -> Unit) {
        val visited = hashSetOf<Row>()
        val pending = ArrayDeque<Row>()
        pending.addLast(row)
        while (pending.isNotEmpty()) {
            val current = pending.removeLast()
            if (!visited.add(current)) continue
            consume(current)
            for (edge in children[current.type].orEmpty()) {
                enqueueChildren(current, edge) { pending.addLast(it) }
            }
        }
    }

    /** 复合外键完整匹配；结果只含轻量行号，业务回调运行时没有打开的后代游标。 */
    private fun enqueueChildren(row: Row, edge: Edge, enqueue: (Row) -> Unit) {
        val values = columns(row, edge.parentFields)
        val predicate = edge.childFields.joinToString(" AND ") { "$it=?" }
        sql.query("SELECT rowid FROM ${table(edge.child)} WHERE $predicate", values.toTypedArray()).use { cursor ->
            while (cursor.moveToNext()) enqueue(Row(edge.child, cursor.getLong(0)))
        }
    }

    /** 业务身份读取始终只包含主键，关系身份沿用正式规范 Hash。 */
    fun localId(row: Row): String = if (row.type in RELATION_TYPES) {
        val columns = if (row.type == "conversation_article") listOf("conversation_id", "article_id") else listOf("annotation_id", "citation_ref_id")
        val values = columns(row, columns)
        SyncCanonicalIdentity.relationLocalId(checkNotNull(SyncEntityType.fromWireName(row.type)), values[0], values[1])
    } else columns(row, listOf("id")).single()

    /** 删除只绑定真实 rowid；SQLite 按已声明的外键执行实际级联。 */
    fun delete(row: Row) { sql.execSQL("DELETE FROM ${table(row.type)} WHERE rowid=?", arrayOf(row.rowId)) }

    /** 只查询本地 schema 已声明的外键列，外部输入不参与 SQL 标识符。 */
    private fun columns(row: Row, names: List<String>): List<String> {
        return sql.query("SELECT ${names.joinToString(",")} FROM ${table(row.type)} WHERE rowid=?", arrayOf(row.rowId)).use { cursor ->
            check(cursor.moveToFirst()) { "Chat cascade row disappeared" }
            names.indices.map { cursor.getString(it) }
        }
    }

    /** 从实际 schema 读取 CASCADE 外键并按约束编号组合多列；只接受本地声明的标识符。 */
    private fun foreignKeys(child: String, childTable: String): List<Edge> =
        sql.query("PRAGMA foreign_key_list($childTable)").use { cursor ->
            val groups = linkedMapOf<Pair<String, Int>, MutableList<Pair<String, String>>>()
            while (cursor.moveToNext()) {
                if (cursor.getString(6) != "CASCADE") continue
                val parent = TABLES.entries.single { it.value == cursor.getString(2) }.key
                val parentField = cursor.getString(4)
                val childField = cursor.getString(3)
                check(COLUMN.matches(parentField) && COLUMN.matches(childField)) { "Invalid local cascade column" }
                groups.getOrPut(parent to cursor.getInt(0)) { mutableListOf() }.add(parentField to childField)
            }
            groups.map { (key, fields) -> Edge(key.first, child, fields.map { it.first }, fields.map { it.second }) }
        }

    private fun table(type: String): String = checkNotNull(TABLES[type]) { "Unsupported Chat cascade entity" }
    companion object {
        /** 真实 Chat schema 的外键列名仅包含小写字母和下划线。 */
        private val COLUMN = Regex("[a-z_]+")
        /** 两类关系使用正式组合主键，不能假定都有 id 列。 */
        private val RELATION_TYPES = setOf("conversation_article", "citation_annotation_ref")
        /** 产品实体与真实 Chat 表的唯一映射，所有 SQL 标识符来自该白名单。 */
        private val TABLES = mapOf("conversation" to "llm_conversations", "message" to "llm_messages",
            "tool_call" to "llm_tool_calls", "context_ref" to "llm_context_refs", "evidence_block" to "llm_evidence_blocks",
            "citation_ref" to "llm_citation_refs", "citation_annotation" to "llm_citation_annotations",
            "conversation_article" to "llm_conversation_articles", "citation_annotation_ref" to "llm_citation_annotation_refs")
    }
}
