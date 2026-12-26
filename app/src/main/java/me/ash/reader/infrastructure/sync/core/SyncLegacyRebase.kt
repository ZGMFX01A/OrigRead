package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.decodeFromString
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 已验证可重放的本地尾部，身份与内容来自同一次日志与 Inbox 关联读取。 */
internal data class LegacyTail(
    val previous: SyncCoverageVector,
    val operations: List<SyncOperationEntity>,
) {
    /** 安装范围内从快照前缀重放，范围外保留旧进度；每条操作仍独立核对依赖并提交。 */
    suspend fun replay(scope: LegacyInstallScope, apply: suspend (SyncOperationEntity) -> Unit) {
        val initial = previous.applied.filterKeys { it !in scope.lanes } + scope.coverage
        val progress = initial.mapValues { it.value.toMutableMap() }.toMutableMap()
        // 迭代中间移除已回放的操作，不逐条搬移数组尾部。
        val remaining = java.util.LinkedList(operations)
        while (remaining.isNotEmpty()) {
            val before = remaining.size
            val iterator = remaining.listIterator()
            while (iterator.hasNext()) {
                val operation = iterator.next()
                val prefix = progress[operation.replicationLaneId]?.get(operation.actorIncarnationId) ?: 0L
                if (operation.sequence != prefix + 1L) continue
                if (!SyncApplyDependencies.satisfied(operation.dependencyDotsJson, progress)) continue
                apply(operation)
                progress.getOrPut(operation.replicationLaneId) { linkedMapOf() }[operation.actorIncarnationId] = operation.sequence
                iterator.remove()
            }
            if (remaining.size == before) {
                val blocked = remaining.first()
                throw SyncRebaseUnsafeException(
                    "REBASE_UNSAFE: retained tail cannot be causally replayed at " +
                        "${blocked.replicationLaneId}/${blocked.actorIncarnationId}/${blocked.sequence}",
                )
            }
        }
    }
}

/** 先证明本地历史可恢复，再准许主库进入 REBASE_PREPARE。 */
class SyncLegacyRebase @Inject constructor(
    private val database: AndroidDatabase,
    private val capsules: SyncLegacyRecoveryCapsules,
    private val vectors: SyncPagedInstallCoverage,
) {
    /** 中断重试合并最初见证与当前进度，同时纳入中断后新到的本地操作。 */
    internal suspend fun prepare(scope: LegacyInstallScope, started: SyncRecoveryCapsuleEntity?, history: LegacyLocalHistory): LegacyTail {
        val pending = database.syncOutboxDao().listPending(scope.space, Int.MAX_VALUE).map { it.outboxId }
        val current = currentCoverageVector(scope.space)
        val rows = history.rows.filter { (op, _) ->
            op.replicationLaneId in scope.lanes &&
                op.sequence > (scope.coverage[op.replicationLaneId]?.get(op.actorIncarnationId) ?: 0L)
        }
        val changes = SyncLegacyRecoveryCapsules.LocalChanges(current, rows.map { it.operation.operationId }, pending)
        if (pending.isNotEmpty() || history.externalPending) {
            capsules.persist(scope, changes, "PENDING_OUTBOX_REQUIRES_PREPARATION")
            throw SyncRebaseUnsafeException("REBASE_UNSAFE: local Outbox must be built and signed before Snapshot rebase")
        }
        val previous = if (started == null) current else vectors.merge(legacySnapshotJson.decodeFromString(started.coverageJson), current)
        if (behindStableGc(scope, previous.stableGc)) {
            capsules.persist(scope, changes, "LOCAL_RECOVERY_SNAPSHOT_REQUIRED")
            throw SyncLocalRecoverySnapshotRequiredException(
                "LOCAL_RECOVERY_REQUIRED: target Snapshot is behind locally compacted stable history",
            )
        }
        check(rows.none { it.operation.buildStatus == SyncOperationBuildStatus.AWAITING_SIGNATURE.name }) {
            "REBASE_UNSAFE: retained operation is still awaiting signature"
        }
        val retained = rows.filter(::retainedOperation)
        requireComplete(scope, previous, retained)
        if (retained.isNotEmpty() && started == null) capsules.persist(scope, changes, "REBASE_PREPARE_RETAINED_TAIL")
        val replay = retained.filter { it.inboxState == null || it.inboxState == "APPLIED" }.map { it.operation }
        return LegacyTail(previous, replay)
    }

    /** 未签操作没有完整证据，拒绝的远端操作也不能计入可恢复历史。 */
    private fun retainedOperation(row: SyncRecoveryOperation) =
        row.operation.buildStatus == SyncOperationBuildStatus.SIGNED.name && row.inboxState != "REJECTED"

    /** 旧胶囊不输出零前缀。与分页路径共享合并规则，但保持原序列化形状。 */
    private suspend fun currentCoverageVector(syncSpaceId: String): SyncCoverageVector {
        val rows = database.syncInboxDao().listCoverage(syncSpaceId).groupBy { it.replicationLaneId }
        fun coverage(selector: (SyncCoverageEntity) -> Long): SyncCoverage =
            rows
                .mapValues { (_, values) ->
                    values.associate { value -> value.actorIncarnationId to selector(value) }
                        .filterValues { it > 0L }
                }
                .filterValues { it.isNotEmpty() }
        return SyncCoverageVector(
            received = coverage(SyncCoverageEntity::receivedPrefix),
            applied = coverage(SyncCoverageEntity::appliedPrefix),
            retained = coverage(SyncCoverageEntity::retainedPrefix),
            snapshot = coverage(SyncCoverageEntity::snapshotPrefix),
            stableGc = coverage(SyncCoverageEntity::stableGcPrefix),
        )
    }

    /** 未选中的暂停域不参与稳定前缀判定。 */
    private fun behindStableGc(scope: LegacyInstallScope, stable: SyncCoverage): Boolean = scope.lanes.any { lane ->
        stable[lane].orEmpty().any { (actor, prefix) -> prefix > (scope.coverage[lane]?.get(actor) ?: 0L) }
    }

    /** 已经应用的每个序号必须可以回放，仍保留但未应用的 Inbox 只能证明 retained，不能证明 applied。 */
    private fun requireComplete(scope: LegacyInstallScope, previous: SyncCoverageVector, rows: List<SyncRecoveryOperation>) {
        val streams = rows.groupBy { it.operation.replicationLaneId to it.operation.actorIncarnationId }
        for (lane in scope.lanes) {
            val actors = previous.retained[lane].orEmpty().keys + previous.applied[lane].orEmpty().keys +
                streams.keys.filter { it.first == lane }.map { it.second }
            for (actor in actors) {
                val target = scope.coverage[lane]?.get(actor) ?: 0L
                val required = Prefixes(
                    previous.retained[lane]?.get(actor) ?: 0L, previous.applied[lane]?.get(actor) ?: 0L,
                )
                requirePrefix(target, required, streams[lane to actor].orEmpty())
            }
        }
    }

    private data class Prefixes(val retained: Long, val applied: Long)

    /** DAO 已按域、作者和序号排序，空洞后的操作不能用于补齐连续历史。 */
    private fun requirePrefix(target: Long, required: Prefixes, rows: List<SyncRecoveryOperation>) {
        var retained = target
        var applied = target
        for ((operation, state) in rows) {
            val sequence = operation.sequence
            if (sequence == retained + 1L) retained = sequence
            if (state != null && state != "APPLIED") continue
            if (sequence != applied + 1L) {
                throw SyncLocalRecoverySnapshotRequiredException(
                    "LOCAL_RECOVERY_REQUIRED: retained Operation gap for ${operation.replicationLaneId}/${operation.actorIncarnationId}/$sequence",
                )
            }
            applied = sequence
        }
        if (retained < maxOf(required.retained, required.applied) || applied < required.applied) {
            throw SyncLocalRecoverySnapshotRequiredException(
                "LOCAL_RECOVERY_REQUIRED: target-uncovered history is no longer reconstructable: $required",
            )
        }
    }

    /** 主库只发布签名清单中的真实前缀，快照不能虚增 retained 或冲掉已处理进度。 */
    internal suspend fun baseline(scope: LegacyInstallScope, lanes: Set<String>) {
        val inbox = database.syncInboxDao()
        val current = inbox.listCoverage(scope.space).associateBy { it.replicationLaneId to it.actorIncarnationId }
        for ((lane, actors) in scope.coverage) {
            if (lane !in lanes) continue
            for ((actor, prefix) in actors) {
                if (prefix < 0L || actor.isBlank()) throw SnapshotCorruptedError("Invalid snapshot frontier")
                val row = current[lane to actor] ?: SyncCoverageEntity(scope.space, lane, actor, updatedAt = scope.now)
                SyncCoverageProgress.restore(inbox, row.copy(
                    receivedPrefix = maxOf(row.receivedPrefix, prefix), appliedPrefix = maxOf(row.appliedPrefix, prefix),
                    snapshotPrefix = prefix, updatedAt = scope.now,
                ))
            }
        }
    }

    /** 本地尾部提交后，在 STAGING 事务内合并旧进度；未安装域和 snapshot 前缀不动。 */
    internal suspend fun finish(scope: LegacyInstallScope, previous: SyncCoverageVector) {
        val inbox = database.syncInboxDao()
        val current = inbox.listCoverage(scope.space).associateBy { it.replicationLaneId to it.actorIncarnationId }
        for (lane in scope.lanes) {
            val actors = previous.received[lane].orEmpty().keys + previous.applied[lane].orEmpty().keys +
                previous.retained[lane].orEmpty().keys + previous.stableGc[lane].orEmpty().keys
            for (actor in actors) {
                val row = current[lane to actor] ?: SyncCoverageEntity(scope.space, lane, actor, updatedAt = scope.now)
                SyncCoverageProgress.restore(inbox, row.copy(
                    receivedPrefix = maxOf(row.receivedPrefix, previous.received[lane]?.get(actor) ?: 0L),
                    appliedPrefix = maxOf(row.appliedPrefix, previous.applied[lane]?.get(actor) ?: 0L),
                    retainedPrefix = maxOf(row.retainedPrefix, previous.retained[lane]?.get(actor) ?: 0L),
                    stableGcPrefix = maxOf(row.stableGcPrefix, previous.stableGc[lane]?.get(actor) ?: 0L),
                    updatedAt = scope.now,
                ))
            }
        }
    }
}
