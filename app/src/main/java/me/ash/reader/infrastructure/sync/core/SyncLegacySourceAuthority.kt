package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 原始来源与快照作者分开核验。远端走正式操作验签，本机原作必须属于本机密钥及实际 actor。 */
class SyncLegacySourceAuthority @Inject constructor(
    private val database: AndroidDatabase,
    private val remote: SyncRemoteApplyCoordinator,
    private val authority: SyncOperationAuthority,
) {
    @Inject lateinit var signer: SyncOperationSigner

    /** 本机日志没有 Inbox，不能因此把未知远端作者当成本机，也不能因缺少 Inbox 否认本机已签名写入。 */
    internal suspend fun verify(source: SyncRecoveryOperation) {
        val operation = source.operation
        check(operation.buildStatus == SyncOperationBuildStatus.SIGNED.name && operation.authorSignature != null) {
            "REBASE_UNSAFE: original Snapshot operation is not signed"
        }
        if (source.inboxState != null) {
            check(source.inboxState in setOf("PENDING", "APPLIED")) { "AUTH_REVOKED: Snapshot operation is rejected" }
            remote.verifySnapshotOperation(SyncOperationWireCodec.toWire(operation))
            return
        }
        val device = database.syncRuntimeDao().findDeviceIdentity()
        val actor = database.syncRuntimeDao().findActor(operation.actorIncarnationId)
        check(device?.deviceId == operation.authorDeviceId && actor != null && actor.deviceId == operation.authorDeviceId &&
            actor.syncSpaceId == operation.syncSpaceId) { "AUTH_FAILED: Snapshot Dot is not a local operation" }
        check(signer.verify(signer.publicKeySpkiBase64(operation.authorDeviceId), operation)) {
            "AUTH_FAILED: invalid local Snapshot source signature"
        }
        authority.requireAuthor(operation)
    }

    /** 全部域的待办已逐条证明后，才把本次承诺的前缀合入已应用知识。每次检查只批读两组轻量前缀。 */
    internal suspend fun requireDependencies(scope: LegacyInstallScope, sources: Collection<SyncRecoveryOperation>) {
        val waiting = sources.filter { it.inboxState == "PENDING" && it.operation.dependencyDotsJson != "[]" }
        if (waiting.isEmpty()) return
        val applied = SyncProjectionRequirements.knowledge(database.syncRuntimeDao(), scope.space)
        val known = applied.mapValues { it.value.toMutableMap() }.toMutableMap()
        for ((lane, actors) in scope.coverage) {
            val prefix = known.getOrPut(lane) { mutableMapOf() }
            for ((actor, sequence) in actors) prefix[actor] = maxOf(prefix[actor] ?: 0L, sequence)
        }
        for ((lane, actor, rejected) in database.syncOperationDao().firstRejectedForSnapshot(scope.space)) {
            val prefix = known[lane] ?: continue
            prefix[actor] = minOf(prefix[actor] ?: 0L, rejected - 1L)
        }
        for (source in waiting) SyncProjectionRequirements.requireDependencies(source.operation, known)
    }

    /** 预检与每次正式提交分别读取持久历史。PENDING 的撤销切点不能从 Inbox 状态推断。 */
    internal suspend fun decisions(space: String, sources: Collection<SyncRecoveryOperation>): Map<String, String?> {
        if (sources.isEmpty()) return emptyMap()
        val history = authority.history(space)
        return sources.associate { source ->
            val operation = source.operation
            val decision = history.decide(operation)
            check(decision.rejection == null) { "AUTH_REVOKED: Snapshot operation exceeds current authorization cutoff" }
            operation.operationId to decision.checkpoint
        }
    }
}
