package me.ash.reader.infrastructure.sync.core

/** 临时投影的撤销只需操作身份和授权来源，不读取整条 operationJson 和业务正文。 */
data class SyncProvisionalEffect(
    val operationId: String,
    val actorIncarnationId: String,
    val replicationLaneId: String,
    val sequence: Long,
    val operationType: String?,
    val authorDeviceId: String?,
    val authEpoch: Long?,
)

/** 成员撤销只约束该成员；换代约束所有旧世代。前缀缺省按协议表示尚未接受任何操作。 */
internal class SyncRollbackBoundary private constructor(
    private val event: SyncAuthProtocolObject,
    private val coverage: SyncCoverage,
    val reason: String,
) {
    val space: String get() = event.syncSpaceId

    /** 未稳定操作在 GC 前必须保留原日志，缺件时不能跳过回滚并提交撤销。 */
    fun excludes(op: SyncProvisionalEffect): Boolean {
        val author = checkNotNull(op.authorDeviceId) { "REBASE_UNSAFE: missing operation log for ${op.operationId}" }
        val affected = if (event.objectType == SyncAuthObjectType.MEMBER_REVOKE) {
            author == event.targetDeviceId
        } else {
            // 旧库无世代的临时记录先于所有显式世代。
            op.authEpoch == null || op.authEpoch < event.authEpoch
        }
        return affected && op.sequence > (coverage[op.replicationLaneId]?.get(op.actorIncarnationId) ?: 0L)
    }

    companion object {
        /** 切点、原因与原事件一起确定，其他 AUTH 类型不能触发撤销。 */
        fun forEvent(event: SyncAuthProtocolObject): SyncRollbackBoundary = when (event.objectType) {
            SyncAuthObjectType.MEMBER_REVOKE -> {
                checkNotNull(event.targetDeviceId) { "MEMBER_REVOKE requires targetDeviceId" }
                SyncRollbackBoundary(event, checkNotNull(event.revokeCutoffByActorLane), "AUTH_REVOKED")
            }
            SyncAuthObjectType.OWNER_TRANSFER, SyncAuthObjectType.OWNER_RECOVERY ->
                SyncRollbackBoundary(event, event.previousEpochFinalAcceptedPrefixByActorLane, "AUTH_EPOCH_CUT")
            else -> error("AUTH_FAILED: ${event.objectType} does not revoke operations")
        }
    }
}
