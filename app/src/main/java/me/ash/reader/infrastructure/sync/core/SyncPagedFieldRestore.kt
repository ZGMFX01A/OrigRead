package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 每个字段的最后一条候选与胜者共同提交；中断后从同一业务键继续。 */
class SyncPagedFieldRestore @Inject constructor(
    private val database: AndroidDatabase,
    private val index: SyncSnapshotFieldIndex,
) {
    @Inject lateinit var batches: SyncSnapshotReaderBatches
    data class Options(val manifest: SyncPagedSnapshotManifest, val lane: String, val now: Long) {
        val bundleId get() = manifest.snapshotBundleId
        val space get() = manifest.syncSpaceId
    }

    /** 批次只决定写入边界，跨页候选的胜者仍由完整字段索引裁决。 */
    suspend fun restore(options: Options) {
        val filter = SyncPagedSnapshotStore.RecordFilter(options.bundleId, options.lane, "FIELD_VERSION")
        val phase = SyncSnapshotReaderBatches.Phase(options.manifest, "registers:v2:${options.lane}")
        batches.applyFields(phase, index.entries(filter)) { entries -> restoreBatch(options, entries) }
    }

    /** 两张表分别复用 Room 插入语句；任一写入失败都与本批游标一起回滚。 */
    private suspend fun restoreBatch(options: Options, entries: List<SyncSnapshotFieldIndex.Entry>) {
        val sources = operationSources(options.space, entries)
        val candidates = ArrayList<SyncFieldCandidateEntity>(entries.size)
        val winners = ArrayList<SyncFieldVersionEntity>(entries.size)
        for (entry in entries) {
            SyncSnapshotCancellation.checkpoint()
            val candidate = version(options, entry.record, sources)
            candidates.add(SyncFieldCandidateEntity(candidate))
            entry.winner?.let { winner ->
                winners.add(if (winner === entry.record) candidate else version(options, winner, sources))
            }
        }
        val inbox = database.syncInboxDao()
        inbox.upsertFieldCandidates(candidates)
        SyncSnapshotCancellation.checkpoint()
        if (winners.isNotEmpty()) inbox.upsertFieldVersionRows(winners)
        SyncSnapshotCancellation.checkpoint()
    }

    /** 胜者可能来自上一批，按其自身 token 在本批事务中重新定位来源；Genesis 不查日志。 */
    private fun operationSources(space: String, entries: List<SyncSnapshotFieldIndex.Entry>): Map<String, String> {
        val operations = mutableMapOf<String, SyncOperationDot>()
        // 只在本批复用同一操作，不跨事务缓存已压缩或新补入的日志。
        fun collectOperation(record: SyncSnapshotRecord) {
            val token = record.value.getValue("versionToken").jsonPrimitive.content
            if (token in operations) return
            val dot = SyncVersionToken.parseOperationDot(token) ?: return
            operations[token] = dot
        }
        for (entry in entries) {
            SyncSnapshotCancellation.checkpoint()
            collectOperation(entry.record)
            if (entry.winner != null && entry.winner !== entry.record) collectOperation(entry.winner)
        }
        return operations.entries.chunked(SOURCE_ROWS).flatMap { readSources(space, it) }.toMap()
    }

    /** 用完整 Dot 命中唯一索引并限定同步空间；只返回序号和真实操作 ID，避免大键进入 CursorWindow。 */
    private fun readSources(space: String, rows: List<Map.Entry<String, SyncOperationDot>>): List<Pair<String, String>> {
        val values = rows.joinToString(",") { "(?,?,?,?)" }
        val args = buildList<Any> {
            rows.forEachIndexed { index, (_, dot) ->
                add(index)
                add(dot.actorIncarnationId)
                add(dot.replicationLaneId)
                add(dot.sequence)
            }
            add(space)
        }
        val sql = """WITH requested(pos, actor, lane, seq) AS (VALUES $values)
            SELECT r.pos, o.operationId FROM requested r JOIN sync_operation_log o
            ON o.actorIncarnationId=r.actor AND o.replicationLaneId=r.lane AND o.sequence=r.seq
            WHERE o.syncSpaceId=?"""
        return database.openHelper.readableDatabase.query(sql, args.toTypedArray()).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(rows[cursor.getInt(0)].key to cursor.getString(1))
            }
        }
    }

    /** 来源 operation ID 不由 Snapshot 猜测，候选本身保留真实 token、时钟和 causal context。 */
    private fun version(options: Options, record: SyncSnapshotRecord, sources: Map<String, String>): SyncFieldVersionEntity {
        val value = record.value
        val token = value.getValue("versionToken").jsonPrimitive.content
        return SyncFieldVersionEntity(syncSpaceId = options.space, entityType = value.getValue("entityType").jsonPrimitive.content,
            entitySyncId = value.getValue("entitySyncId").jsonPrimitive.content,
            entityGeneration = value.getValue("entityGeneration").jsonPrimitive.long, fieldId = value.getValue("fieldId").jsonPrimitive.content,
            versionToken = token, sourceOperationId = sources[token], valueJson = value.getValue("valueJson").jsonPrimitive.content,
            causalContextJson = value["causalContextJson"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content,
            logicalClock = value["logicalClock"]?.jsonPrimitive?.longOrNull, updatedAt = options.now)
    }

    companion object {
        /** 每个 Dot 绑定四列，另绑定一个空间 ID，总数不超过 SQLite 的 999 个参数。 */
        private const val SOURCE_ROWS = 249
    }
}
