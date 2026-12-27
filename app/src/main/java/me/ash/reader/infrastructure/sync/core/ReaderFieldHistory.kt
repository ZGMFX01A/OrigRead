package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 从实体索引读历史；只在当前 Reader 事务内逐条解析，绝不缓存历史正文。 */
internal class ReaderFieldHistory(
    private val database: AndroidDatabase,
    private val rows: SyncSnapshotSqlRows,
) {
    /** 一条历史操作可能给多个字段提供候选，原始载荷和来源只解码一次。 */
    suspend fun retain(entity: ReaderEntityKey, fields: Set<String>) {
        val sql = database.openHelper.writableDatabase
        val args = arrayOf<Any>(entity.space, entity.type, entity.id, entity.generation)
        rows.forEachRowId(SyncSnapshotSqlRows.Selection(sql, APPLIED, args)) { id ->
            val row = rows.readRow(SyncSnapshotSqlRows.Row(sql, "sync_operation_log", id), LOG_COLUMNS)
            append(entity, fields, row)
        }
        rows.forEachRowId(SyncSnapshotSqlRows.Selection(sql, PENDING, args)) { id ->
            val row = rows.readRow(SyncSnapshotSqlRows.Row(sql, "sync_outbox", id), OUTBOX_COLUMNS)
            append(entity, fields, row)
        }
    }

    /** 本机未签名操作仍有真实 Dot；已签名来源保留原始 operationId 和逻辑时钟。 */
    private suspend fun append(entity: ReaderEntityKey, fields: Set<String>, row: JsonObject) {
        val mutation = (row["operationType"] ?: row.getValue("mutationType")).jsonPrimitive.content
        if (mutation !in FIELD_MUTATIONS) return
        // 原独立关系没有可归属到 Article 的字段，不能将其 Dot 移入其他实体的历史。
        if (mutation == "RELATION_SET" && entity.type != "feed") return
        val payload = ReaderFieldPayload.parse(row.getValue("payloadJson").jsonPrimitive.content)
        val changes = ReaderFieldPayload.fields(entity, mutation, payload).filterKeys { it in fields }
        if (changes.isEmpty()) return
        val actor = row.getValue("actorIncarnationId").jsonPrimitive.content
        val lane = row.getValue("replicationLaneId").jsonPrimitive.content
        val sequence = row.getValue("sequence").jsonPrimitive.long
        val token = SyncVersionToken.operation(actor, lane, sequence)
        val source = row["operationId"]?.jsonPrimitive?.content
            ?: SyncOperationCanonicalizer.operationId(entity.space, SyncOperationDot(actor, lane, sequence))
        val context = row.getValue("causalContextJson").jsonPrimitive.content
        val clock = row["logicalClock"]?.jsonPrimitive?.long ?: sequence
        val now = System.currentTimeMillis()
        val candidates = changes.map { (field, value) ->
            val version = SyncFieldVersionEntity(entity.space, entity.type, entity.id, field, entity.generation,
                token, source, SyncOperationCanonicalizer.canonicalJson(value.toString()), now, context, clock)
            SyncFieldCandidateEntity(version)
        }
        database.syncInboxDao().upsertFieldCandidates(candidates)
    }

    private companion object {
        /** 配置删除和别名边不提供业务字段。 */
        val FIELD_MUTATIONS = setOf("FIELD_SET", "UPSERT", "RELATION_SET")
        /** 不为字段投影解码签名、授权与依赖等无关列，超长文本仍由分段读取器处理。 */
        val COMMON_COLUMNS = listOf("actorIncarnationId", "replicationLaneId", "sequence", "payloadJson", "causalContextJson")
        val LOG_COLUMNS = COMMON_COLUMNS + listOf("operationId", "operationType", "logicalClock")
        val OUTBOX_COLUMNS = COMMON_COLUMNS + "mutationType"
        /** 保留本地签名操作和已应用的远端操作，排除等待、拒绝及已撤销来源。 */
        const val APPLIED = """SELECT o.rowid FROM sync_operation_log o
            WHERE o.syncSpaceId=? AND o.entityType=? AND o.entitySyncId=? AND o.entityGeneration=? AND o.buildStatus<>'REJECTED'
            AND NOT EXISTS(SELECT 1 FROM sync_inbox_operation i WHERE i.operationId=o.operationId AND i.state<>'APPLIED')
            ORDER BY o.rowid"""
        /** 已计入 Genesis 的离线记录没有增量 Dot 义务，不能再作为普通操作参与裁决。 */
        const val PENDING = """SELECT rowid FROM sync_outbox WHERE syncSpaceId=? AND entityType=?
            AND entitySyncId=? AND entityGeneration=? AND status='PENDING_BUILD' AND genesisIncludedAt IS NULL ORDER BY rowid"""
    }
}
