package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import kotlinx.coroutines.CancellationException
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 当前可投影并识别旧版修复的操作和载荷版本。 */
private const val OPERATION_SCHEMA = 1

/** 普通会话沿用原本的投影批量，LAN 监听器使用协商的协议上限。 */
private const val DEFAULT_PROJECTION_LIMIT = 100

/** 本轮固定的账户空间、通道政策和处理时钟。 */
data class SyncProjectionRequest(
    val space: String,
    val limit: Int = DEFAULT_PROJECTION_LIMIT,
    val now: Long = System.currentTimeMillis(),
    val policy: Map<String, String> = emptyMap(),
    val sharedConfigDeferred: Boolean = false,
) {
    /** 业务投影只读取轻量主键，待补附件才按相同顺序读取原始签名信封。 */
    internal fun pageAfter(last: SyncInboxPosition?) = pendingAfter(last, "operationId,replicationLaneId,actorIncarnationId,sequence")

    internal fun payloadAfter(last: SyncInboxPosition) = pendingAfter(last, "*")

    /** 以最后一个 Dot 做续读键。列名由上方固定投影选择，域名和游标均按值绑定。 */
    private fun pendingAfter(last: SyncInboxPosition?, columns: String): SimpleSQLiteQuery {
        val paused = policy.filterValues { it != "ENABLED" }.keys
        val exclude = if (paused.isEmpty()) "" else "AND replicationLaneId NOT IN (${paused.joinToString { "?" }})"
        val sql = """SELECT $columns
            FROM sync_inbox_operation WHERE syncSpaceId=? AND state='PENDING'
              AND (replicationLaneId,actorIncarnationId,sequence) > (?,?,?) $exclude
            ORDER BY replicationLaneId,actorIncarnationId,sequence LIMIT ?"""
        return SimpleSQLiteQuery(sql, arrayOf(space, last?.replicationLaneId.orEmpty(),
            last?.actorIncarnationId.orEmpty(), last?.sequence ?: 0L, *paused.toTypedArray(), limit))
    }
}

/** 一次投影的状态只存在本轮，后续页面不因前面整页都在等待依赖而饥饿。 */
internal class SyncInboxProjection(
    private val database: AndroidDatabase,
    private val authority: SyncOperationAuthority,
    private val request: SyncProjectionRequest,
) {
    private val space = request.space
    private val now = request.now
    private val inbox = database.syncInboxDao()
    private val applied = linkedSetOf<String>()
    private val deferred = mutableListOf<String>()
    private val failed = mutableListOf<String>()

    /** 由调用方持有投影屏障；每条业务投影和对应 Reader 回执在同一事务完成。 */
    suspend fun run(handler: SyncRemoteApplyHandler): SyncApplyResult {
        require(request.limit > 0)
        var after: SyncInboxPosition? = null
        while (applied.size < request.limit) {
            val page = inbox.listPendingPage(request.pageAfter(after))
            if (page.isEmpty()) break
            after = page.last()
            for (row in page) {
                // 旧入组的依赖段可能跨页，不能拆分同一事务的回执或再次处理本页的已完成行。
                if (applied.size >= request.limit) break
                if (row.operationId in applied) continue
                project(row, handler)
            }
        }
        return SyncApplyResult(applied.toList(), deferred.toList(), failed.toList())
    }

    /** actor 有缺口时不读载荷和授权历史；丢失日志不能当成已经应用。 */
    private suspend fun project(row: SyncInboxPosition, handler: SyncRemoteApplyHandler) {
        val id = row.operationId
        val isolated = database.syncIntegrityDao().isolation(space, row.actorIncarnationId) != null
        if (isolated || row.sequence != SyncCoverageProgress.processed(database, row.scope(space, now)) + 1L) {
            deferred += id
            return
        }
        val op = database.syncOperationDao().findById(id)
        if (op == null) {
            inbox.markFailure(id, "Operation log row is missing")
            failed += id
            return
        }
        try {
            if (database.withTransaction { commit(row, op, handler) }) applied += id
        } catch (missing: SyncMissingParentException) {
            // 只有真实的父行缺失才尝试旧入组恢复，普通依赖和业务失败走原来的诊断路径。
            recoverJoin(row, missing, handler)
        } catch (error: Exception) {
            // 取消由会话处理。实际投影失败必须留下可定位的错误，不伪装成依赖延迟。
            if (error is CancellationException) throw error
            recordProjectionError(id, error)
        }
    }

    /** 新事务未找到合法连续段时保留首次诊断；业务错误和取消不能解释为正常延期。 */
    private suspend fun recoverJoin(row: SyncInboxPosition, missing: SyncMissingParentException, handler: SyncRemoteApplyHandler) {
        val ids = try {
            SyncLegacyJoin(database, authority, request).recover(row, missing, handler)
        } catch (failure: Exception) {
            // 事务回滚后记录整段阻塞原因，取消仍交会话处理。
            if (failure is CancellationException) throw failure
            recordProjectionError(row.operationId, failure)
            return
        }
        if (ids == null) recordProjectionError(row.operationId, missing) else applied += ids
    }

    /** 缺依赖或确实被其他空间的安装围栏阻止时保留待办，不提前推进前缀。 */
    private suspend fun recordProjectionError(id: String, error: Exception) {
        if (error is SyncApplyDeferredException || request.sharedConfigDeferred && error is SyncSnapshotInstallingException) {
            recordFailure(id, "DEFERRED", error)
            deferred += id
        } else {
            recordFailure(id, "FAILED", error)
            failed += id
        }
    }

    /** 状态检查、业务写入、前缀和正式回执在同一次提交里；撤销不计作成功应用。 */
    private suspend fun commit(row: SyncInboxPosition, op: SyncOperationEntity, handler: SyncRemoteApplyHandler): Boolean {
        val id = row.operationId
        if (inbox.findState(id) != "PENDING") return false
        if (database.syncIntegrityDao().isolation(space, row.actorIncarnationId) != null) {
            throw SyncApplyDeferredException("DOT_COLLISION: actor remains isolated")
        }
        if (!materialize(op, handler)) {
            SyncCoverageProgress.advanceLocked(database, row.scope(space, now))
            return false
        }
        check(inbox.markApplied(id, now) == 1) { "Pending Inbox operation changed during projection: $id" }
        SyncCoverageProgress.advanceLocked(database, row.scope(space, now))
        inbox.upsertApplyJournal(SyncApplyJournalEntity(id, space, "COMMITTED", now, now))
        return true
    }

    /** 一条操作只读取一份事务内账本，授权切点和稳定性证明不得来自不同修订。 */
    private suspend fun materialize(op: SyncOperationEntity, handler: SyncRemoteApplyHandler): Boolean {
        if (database.syncRuntimeDao().findBindingBySpace(space)?.lifecycleState == SyncSpaceLifecycleState.GENESIS_CAPTURING.name) {
            throw SyncApplyDeferredException("Genesis fixed-view capture is in progress; remote Apply is deferred")
        }
        authority.requireAuthor(op)
        val decision = authority.history(space).decide(op)
        val code = decision.rejection
        if (code != null) {
            check(inbox.markRejected(op.operationId, code, "rejected:${op.operationId}:$code", now) == 1) {
                "Pending Inbox operation changed before rejection: ${op.operationId}"
            }
            return false
        }
        if (op.dependencyDotsJson != "[]") {
            val applied = SyncProjectionRequirements.knowledge(database.syncRuntimeDao(), space)
            SyncProjectionRequirements.requireDependencies(op, applied)
        }
        SyncProjectionRequirements.requireSupported(op)
        if (decision.checkpoint == null && !handler.canApplyProvisionally(op)) {
            throw SyncApplyDeferredException("AUTH_PROVISIONAL: effect requires AuthStabilityCheckpoint before materialization")
        }
        decision.checkpoint?.let { inbox.markAuthorizationStable(op.operationId, it) }
        inbox.upsertApplyJournal(SyncApplyJournalEntity(op.operationId, space, "STARTED", now))
        // 只有业务写入可由后续修复替代，不能绕过授权、依赖或稳定性检查。
        handler.projectVerifiedOperation(database, op)
        return true
    }

    /** 状态和诊断使用同一事务。记录错误本身失败时，保留最初的业务异常。 */
    private suspend fun recordFailure(id: String, state: String, error: Exception) {
        val message = (error.message ?: error.javaClass.name).take(DIAGNOSTIC_LENGTH)
        try {
            database.withTransaction {
                inbox.markFailure(id, message)
                inbox.upsertApplyJournal(SyncApplyJournalEntity(id, space, state, now, now, message))
            }
        } catch (journalFailure: Exception) {
            // 诊断失败同样不能吞掉，且保留原始业务错误供定位。
            journalFailure.addSuppressed(error)
            throw journalFailure
        }
    }

    private companion object {
        /** 沿用原有 Inbox 错误记录长度。 */
        const val DIAGNOSTIC_LENGTH = 2_000
    }
}

/** 核销待办的协议条件不随业务投影入口变化。 */
internal object SyncProjectionRequirements {
    /** 已应用前缀与本机写者代表当前确实可见的依赖，不以仅收到或保留的日志替代。 */
    suspend fun knowledge(runtime: SyncRuntimeDao, space: String): SyncCoverage =
        runtime.readerCutPrefixes(space).groupBy { it.lane }.mapValues { (_, rows) ->
            rows.associate { it.actor to it.sequence }
        }

    /** 普通投影和快照核销共用显式依赖规则；因果上下文仅用于裁决。 */
    fun requireDependencies(op: SyncOperationEntity, knowledge: SyncCoverage) {
        if (!SyncApplyDependencies.satisfied(op.dependencyDotsJson, knowledge)) {
            throw SyncApplyDeferredException("Awaiting explicit operation dependencies")
        }
    }

    /** 未知版本的操作仍保留到支持该版本的客户端，不能写为已处理。 */
    fun requireSupported(op: SyncOperationEntity) {
        if (op.schemaVersion != OPERATION_SCHEMA || op.payloadSchemaVersion != OPERATION_SCHEMA ||
            SyncMutationType.entries.none { it.name == op.operationType }) {
            throw SyncApplyDeferredException("Unsupported operation schema; retained for a compatible client")
        }
    }
}

/** Inbox 和两种快照尾部只在完成各自授权、依赖检查后调用。空操作的原回执仍由外层事务提交。 */
internal suspend fun SyncRemoteApplyHandler.projectVerifiedOperation(database: AndroidDatabase, operation: SyncOperationEntity) {
    // 只能由同一作者链、同实体代次、已签名且未被拒绝的后继操作替代业务写入。
    if (operation.schemaVersion == OPERATION_SCHEMA && operation.payloadSchemaVersion == OPERATION_SCHEMA &&
        operation.operationType == SyncMutationType.UPSERT.name && operation.payloadJson == """{"fields":{}}""" &&
        database.syncOperationDao().hasLaterNonEmptyUpsert(operation.operationId)) return
    apply(operation)
}
