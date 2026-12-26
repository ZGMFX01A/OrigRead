package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 保留协议原有的 LAN 单页上限，拉取、接收和投影使用相同上限。 */
internal const val LAN_OPERATION_BATCH = 500

/** 日志留存索引只携带序号；需要在公告时执行导出检查的配置附带原始载荷。 */
data class SyncRelayPosition(val sequence: Long, val entityType: String, val operationType: String, val configJson: String?)

/** LAN 的可拉取上界包含基线后的连续尾部。ACK、撤销和云恢复仍只读真实的持有前缀。 */
internal class SyncLanRelay(
    private val database: AndroidDatabase,
    private val space: String,
    private val readPolicy: suspend (String) -> Map<String, String>,
) {
    private val dao = database.syncOperationDao()

    /** 与服务端相同，允许已安装基线的设备继续拉取；只持有快照时不扩大日志上界。 */
    suspend fun state(): SyncStateVectorResponse = database.withTransaction {
        val view = visibility()
        val rows = view.coverage.map { row -> row.copy(retainedPrefix = relayEnd(row)) }
        SyncStateVectorResponse(coverage = rows.toCoverageVector(), policyByLane = view.policy)
    }

    private data class Visibility(
        val policy: Map<String, String>,
        val isolated: Set<String>,
        val coverage: List<SyncCoverageEntity>,
    )

    /** 隔离限制转发，不抹掉已收回执，否则其它设备会反复推送隔离前已收的操作。 */
    private suspend fun visibility(): Visibility {
        val policy = readPolicy(space)
        val isolated = database.syncIntegrityDao().list(space).mapTo(hashSetOf()) { it.actorIncarnationId }
        val rows = database.syncInboxDao().listCoverage(space).map { row ->
            if (row.actorIncarnationId in isolated || policy[row.replicationLaneId] != "ENABLED") {
                row.copy(retainedPrefix = 0L, snapshotPrefix = 0L, stableGcPrefix = 0L)
            } else row
        }
        return Visibility(policy, isolated, rows)
    }

    /** 只读基线以后的序号。本机写入不经过 Inbox，不能按接收回执截掉已签名的本机尾部。 */
    private suspend fun relayEnd(row: SyncCoverageEntity): Long {
        val baseline = maxOf(row.snapshotPrefix, row.stableGcPrefix)
        if (baseline == 0L) return row.retainedPrefix
        // 保留前缀只证明本机持有日志，不能替代从基线后第一条开始的配置导出检查。
        var end = baseline
        while (end < Long.MAX_VALUE) {
            val range = SyncRangeWire(actorIncarnationId = row.actorIncarnationId, replicationLaneId = row.replicationLaneId,
                fromSequence = end + 1L, toSequence = Long.MAX_VALUE)
            val positions = dao.relaySequences(query(TAIL, range, LAN_OPERATION_BATCH))
            val next = checkedEnd(end, positions)
            val complete = next - end == LAN_OPERATION_BATCH.toLong()
            end = next
            if (!complete) break
        }
        return if (end > baseline) end else row.retainedPrefix
    }

    /** 缺口后的记录不在本轮公告内；连续尾部中的受限记录必须显式失败，不能静默截尾。 */
    private fun checkedEnd(after: Long, positions: List<SyncRelayPosition>): Long {
        var end = after
        for (row in positions) {
            if (row.sequence != end + 1L) break
            if (row.configJson != null) {
                SyncConfigExport.checkSigned(row.entityType, row.operationType, row.configJson)
            }
            end = row.sequence
        }
        return end
    }

    sealed interface Reply {
        /** 请求落在仅由基线覆盖的缺口，必须先安装，不能以稀疏的尾日志冒充成功。 */
        data object BaselineRequired : Reply
        /** 可以直接按序提交的签名日志。 */
        data class Page(val value: SyncOperationPage) : Reply
    }

    /** 取数和基线判断使用同一个数据库视图；不在持锁期间执行网络或 JSON 编码。 */
    suspend fun read(ranges: List<SyncRangeWire>): Reply {
        require(ranges.size <= LAN_OPERATION_BATCH) { "Too many operation ranges" }
        val rows = linkedMapOf<String, SyncOperationEntity>()
        val coverage = database.withTransaction {
            val view = visibility()
            val vector = view.coverage.toCoverageVector()
            for (range in ranges) {
                if (rows.size == LAN_OPERATION_BATCH) break
                if (view.policy[range.replicationLaneId] != "ENABLED" || range.actorIncarnationId in view.isolated) continue
                require(range.fromSequence > 0 && range.toSequence >= range.fromSequence) { "Invalid operation range" }
                val limit = LAN_OPERATION_BATCH - rows.size
                val page = dao.signedRange(query(ROWS, range, limit))
                val window = if (range.toSequence - range.fromSequence < limit) range
                    else range.copy(toSequence = range.fromSequence + (limit - 1))
                if (needsBaseline(window, vector, page)) return@withTransaction null
                page.associateByTo(rows) { it.operationId }
            }
            vector
        } ?: return Reply.BaselineRequired
        return Reply.Page(SyncOperationPage(operations = rows.values.map(SyncConfigExport::envelope), coverage = coverage))
    }

    /** 即使历史头仍有零散的字段来源，也不能跨过快照内的第一个缺口。 */
    private fun needsBaseline(range: SyncRangeWire, vector: SyncCoverageVector, rows: List<SyncOperationEntity>): Boolean {
        fun prefix(coverage: SyncCoverage) = coverage[range.replicationLaneId]?.get(range.actorIncarnationId) ?: 0L
        val last = minOf(range.toSequence, maxOf(prefix(vector.snapshot), prefix(vector.stableGc)))
        if (last < range.fromSequence) return false
        val count = (last - range.fromSequence + 1L).toInt()
        return (0 until count).any { rows.getOrNull(it)?.sequence != range.fromSequence + it }
    }

    private data class Selection(val columns: String, val bindings: List<String> = emptyList())

    /** 配置类型取产品白名单；网络区间、参数和值全部绑定，列表达式只来自本地常量。 */
    private fun query(selection: Selection, range: SyncRangeWire, limit: Int) = SimpleSQLiteQuery(
        selection.columns + ELIGIBLE,
        arrayOf(*selection.bindings.toTypedArray(), space, range.actorIncarnationId, range.replicationLaneId,
            range.fromSequence, range.toSequence, limit),
    )

    private companion object {
        /** 范围协商和实际发送共用准入条件，不能把已拒绝或隔离的记录交给第三台设备。 */
        const val ELIGIBLE = """ FROM sync_operation_log op
            WHERE op.syncSpaceId=? AND op.actorIncarnationId=? AND op.replicationLaneId=?
            AND op.sequence BETWEEN ? AND ? AND op.buildStatus='SIGNED'
            AND NOT EXISTS (SELECT 1 FROM sync_inbox_operation i WHERE i.operationId=op.operationId AND i.state='REJECTED')
            AND op.authorSignature IS NOT NULL AND op.authorSignature<>''
            ORDER BY op.sequence LIMIT ?"""
        /** CASE 在 SQLite 内截断非配置列，身份列表与真正导出时的检查对象一致。 */
        val TAIL = Selection(
            "SELECT op.sequence,op.entityType,op.operationType,CASE WHEN op.entityType IN (" +
                SyncConfigExport.CONFIG_TYPES.joinToString(",") { "?" } + ") THEN op.payloadJson END AS configJson",
            SyncConfigExport.CONFIG_TYPES.toList(),
        )
        /** 实际传输读取整条签名记录。 */
        val ROWS = Selection("SELECT op.*")
    }
}
