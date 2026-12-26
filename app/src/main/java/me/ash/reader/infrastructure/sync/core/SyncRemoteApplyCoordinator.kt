package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.withLock
import me.ash.reader.infrastructure.db.AndroidDatabase

data class SyncPeerKey(
    val publicKeySpkiBase64: String,
    val status: String = "ACTIVE",
    val authEpoch: Long = 0L,
    val revokeCutoffByActorLane: SyncCoverage = emptyMap(),
    val acceptedPrefixByEpoch: Map<Long, SyncCoverage> = emptyMap(),
)

data class SyncIngestResult(
    val acceptedOperationIds: List<String>,
    val duplicateOperationIds: List<String>,
    val rejected: List<SyncRejectedOperation>,
    val coverage: SyncCoverageVector,
)

data class SyncApplyResult(
    val appliedOperationIds: List<String>,
    val deferredOperationIds: List<String>,
    val failedOperationIds: List<String>,
)

fun interface SyncRemoteApplyHandler {
    suspend fun apply(operation: SyncOperationEntity)

    fun canApplyProvisionally(operation: SyncOperationEntity): Boolean = false
}

/** 网络接收与投影使用不同事务；快照和增量路径共享授权、隔离和回滚语义。 */
@Singleton
class SyncRemoteApplyCoordinator @Inject constructor(
    private val database: AndroidDatabase,
    private val authority: SyncOperationAuthority,
    private val businessApplier: AndroidSyncBusinessApplier,
) {
    @Inject lateinit var verifiedDecoder: SyncVerifiedOperationDecoder
    @Inject lateinit var receiver: SyncInboxReceiver

    fun registerPeer(syncSpaceId: String, deviceId: String, key: SyncPeerKey) = authority.register(syncSpaceId, deviceId, key)

    fun authorityRevision(space: String): Long = authority.revision(space)

    /** 从持久账本重建可见授权；快照证明只可复用未变化的修订。 */
    suspend fun prepareSnapshotAuthority(space: String) = authority.refresh(space)

    fun trustedPeer(syncSpaceId: String, deviceId: String): SyncPeerKey? = authority.trusted(syncSpaceId, deviceId)

    fun authorityFingerprint(syncSpaceId: String): String = authority.fingerprint(syncSpaceId)

    /** AUTH 事务提交后再发布给 LAN 的签名校验入口。 */
    fun applyAuthLedger(syncSpaceId: String, objects: List<SyncAuthProtocolObject>) = authority.publish(syncSpaceId, objects)

    /** 仅保存单个完整来源及其已验证公钥，不保存可并发变化的 actor 状态。 */
    internal data class SnapshotOperationProof(
        val envelope: SyncOperationEnvelope,
        val peer: SyncPeerKey,
        val result: Pair<SyncOperationEntity, String?>,
    )

    /** 快照 effect 仍由原作者签名及当前 AUTH 决定合法性，不由快照作者代为授权。 */
    suspend fun verifySnapshotOperation(envelope: SyncOperationEnvelope): Pair<SyncOperationEntity, String?> =
        snapshotOperationProof(envelope).result

    /** 仅调用者持有投影屏障或 Reader 事务时复用冻结授权；每字段仍检测锁外 ingest 的归属与 Dot 竞争。 */
    internal suspend fun verifySnapshotOperationWithinAuthorityBarrier(
        envelope: SyncOperationEnvelope,
        previous: SnapshotOperationProof?,
    ): SnapshotOperationProof {
        if (previous?.envelope != envelope) return snapshotOperationProof(envelope)
        val operation = previous.result.first
        verifyActorIntegrity(operation, previous.peer, System.currentTimeMillis())
        authority.requireAuthor(operation)
        check(previous.result.second != null || businessApplier.canApplyProvisionally(operation)) {
            "AUTH_PROVISIONAL: Snapshot effect requires stable authorization"
        }
        return previous
    }

    /** 完整检查产生仅供同一次安装复用的签名与 AUTH 证明，普通路径不跳过账本查询。 */
    private suspend fun snapshotOperationProof(envelope: SyncOperationEnvelope): SnapshotOperationProof {
        val history = authority.history(envelope.syncSpaceId)
        val peer = authority.peer(envelope, history)
        val operation = verifiedDecoder.decode(envelope, peer.publicKeySpkiBase64, envelope.createdWallClock)
        verifyActorIntegrity(operation, peer, System.currentTimeMillis())
        authority.requireAuthor(operation)
        val decision = history.decide(operation)
        check(decision.rejection == null) { "AUTH_REVOKED: Snapshot contains rejected original operation" }
        val checkpoint = decision.checkpoint
        check(checkpoint != null || businessApplier.canApplyProvisionally(operation)) { "AUTH_PROVISIONAL: Snapshot effect requires stable authorization" }
        return SnapshotOperationProof(envelope, peer, operation to checkpoint)
    }

    /** baseline 完成后保留原操作、真实 Inbox 和授权状态，保证未来撤销可回滚。 */
    suspend fun restoreSnapshotOperation(envelope: SyncOperationEnvelope, now: Long) {
        stageSnapshotOperation(envelope, now)
        database.syncInboxDao().markApplied(envelope.operationId, now)
    }

    /** 快照来源只恢复真实 Inbox 与授权，不把单个字段安装冒充整条操作完成。 */
    suspend fun stageSnapshotOperation(envelope: SyncOperationEnvelope, now: Long) {
        val proof = verifySnapshotOperation(envelope)
        val report = ingest(listOf(envelope), now)
        check(report.rejected.isEmpty() && database.syncInboxDao().findState(envelope.operationId) != "REJECTED") { "AUTH_FAILED: Snapshot operation was rejected" }
        proof.second?.let { database.syncInboxDao().markAuthorizationStable(envelope.operationId, it) }
    }

    /** LAN、服务器和快照来源共用接收事务，不以网络传输成功代替持久回执。 */
    suspend fun ingest(
        batch: List<SyncOperationEnvelope>,
        now: Long = System.currentTimeMillis(),
    ): SyncIngestResult = receiver.ingest(batch, now)

    /** 投影屏障串行恢复撤销及处理本轮日志，单条业务事务由投影器持有。 */
    suspend fun applyPending(request: SyncProjectionRequest, handler: SyncRemoteApplyHandler): SyncApplyResult =
        database.syncProjectionMutex.withLock {
            resumeRevokedRollbacks(request.space, request.now)
            SyncInboxProjection(database, authority, request).run(handler)
        }

    suspend fun applyPendingWithBusinessApplier(request: SyncProjectionRequest): SyncApplyResult =
        applyPending(request, businessApplier)

    /** 撤销恢复与接收可能并行；覆盖的读、计算和写入不能跨越 Reader 事务。 */
    private suspend fun resumeRevokedRollbacks(
        syncSpaceId: String,
        now: Long,
    ) {
        database.syncInboxDao().listRevokedRejected(syncSpaceId).forEach { inbox ->
            val remaining =
                database.syncInboxDao()
                    .findFieldVersionsBySourceOperation(syncSpaceId, inbox.operationId)
            remaining.forEach { field ->
                businessApplier.rollbackField(
                    syncSpaceId = syncSpaceId,
                    entityType = field.entityType,
                    entitySyncId = field.entitySyncId,
                    field = field.fieldId,
                    revokedOperationId = inbox.operationId,
                )
            }
            database.withTransaction {
                SyncCoverageProgress.advanceLocked(database, SyncCoverageProgress.Scope(
                    space = syncSpaceId, lane = inbox.replicationLaneId, actor = inbox.actorIncarnationId, now = now,
                ))
            }
        }
    }

    suspend fun coverage(syncSpaceId: String): SyncCoverageVector =
        database.syncInboxDao().listCoverage(syncSpaceId).toCoverageVector()

    /** 快照只有已核验的原作者才可写隔离证据。 */
    private suspend fun verifyActorIntegrity(operation: SyncOperationEntity, peer: SyncPeerKey, now: Long) {
        authority.conflict(operation, peer, now)?.let { error(it) }
    }

    /** 撤销及换代消费同一份经过验证的 AUTH 对象，不允许调用方拼接另一个空间的切点。 */
    suspend fun rollbackAuthorization(event: SyncAuthProtocolObject, now: Long): List<String> {
        val boundary = SyncRollbackBoundary.forEvent(event)
        val inputs = database.syncInboxDao().listAppliedProvisionalInbox(event.syncSpaceId)
        val affected = inputs.filter { boundary.excludes(it) }
        return rollbackProvisionalOperations(boundary, affected, now)
    }

    /** 先排除完整的无效尾部，再为失效字段选择替代候选。所有前缀与账本由同一 AUTH 事务提交。 */
    private suspend fun rollbackProvisionalOperations(
        boundary: SyncRollbackBoundary,
        operations: List<SyncProvisionalEffect>,
        now: Long,
    ): List<String> {
        val syncSpaceId = boundary.space
        val reason = boundary.reason
        val affected = mutableListOf<Pair<SyncProvisionalEffect, SyncFieldVersionEntity>>()
        for (op in operations) {
            val fields = database.syncInboxDao().findFieldVersionsBySourceOperation(syncSpaceId, op.operationId)
            if (fields.isEmpty() && op.operationType != SyncMutationType.FIELD_SET.name) {
                throw SyncRebaseUnsafeException(
                    "REBASE_UNSAFE: ${op.operationType} has no reconstructable field provenance"
                )
            }
            affected += fields.map { op to it }
        }

        // 先完成所有拒绝标记，避免一个被撤销的操作成为另一个操作的替补。
        for (op in operations) {
            database.syncInboxDao().markRevoked(
                operationId = op.operationId,
                reason = reason,
                digest = "rejected:${op.operationId}:$reason",
                at = now,
            )
        }
        for ((op, field) in affected) {
            businessApplier.rollbackField(
                syncSpaceId,
                field.entityType,
                field.entitySyncId,
                field.fieldId,
                op.operationId,
            )
        }
        for (op in operations.distinctBy { it.replicationLaneId to it.actorIncarnationId }) {
            SyncCoverageProgress.advanceLocked(database, SyncCoverageProgress.Scope(
                space = syncSpaceId, lane = op.replicationLaneId, actor = op.actorIncarnationId, now = now,
            ))
        }
        return operations.map { it.operationId }
    }

    /** 只晋升签名检查点实际覆盖的临时投影。 */
    suspend fun promoteStableAuthorization(
        syncSpaceId: String,
        checkpoint: SyncAuthProtocolObject,
    ): Int {
        require(checkpoint.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT)
        val coverage = authority.acceptedPrefix(checkpoint)
        var promoted = 0
        for (inbox in database.syncInboxDao().listAppliedProvisionalInbox(syncSpaceId)) {
            val prefix = coverage[inbox.replicationLaneId]?.get(inbox.actorIncarnationId) ?: 0L
            if (inbox.sequence <= prefix) {
                promoted += database.syncInboxDao().markAuthorizationStable(
                    inbox.operationId,
                    checkpoint.authObjectId,
                )
            }
        }
        return promoted
    }
}

/** 不对外报告零前缀，也不能把已接收进度用作应用进度。 */
internal fun List<SyncCoverageEntity>.toCoverageVector(): SyncCoverageVector {
    fun build(selector: (SyncCoverageEntity) -> Long): SyncCoverage =
        groupBy { it.replicationLaneId }.mapValues { (_, rows) ->
            rows.associate { it.actorIncarnationId to selector(it) }.filterValues { it > 0L }
        }.filterValues { it.isNotEmpty() }
    return SyncCoverageVector(
        received = build { it.receivedPrefix },
        applied = build { it.appliedPrefix },
        retained = build { it.retainedPrefix },
        snapshot = build { it.snapshotPrefix },
        stableGc = build { it.stableGcPrefix },
    )
}
