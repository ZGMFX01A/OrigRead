package me.ash.reader.infrastructure.sync.core

/** LAN 报文按操作 ID 分类。只要同一 ID 出现跨空间或已暂停域的信封，整组就不得提交。 */
internal class SyncLanOperationBatch(
    operations: List<SyncOperationEnvelope>,
    space: String,
    policy: Map<String, String>,
) {
    private val blocked = buildMap<String, SyncRejectedOperation> {
        for (operation in operations) {
            val id = operation.operationId
            if (operation.syncSpaceId != space) {
                put(id, SyncRejectedOperation(id, "SPACE_MISMATCH", "Operation Sync Space does not match endpoint"))
            } else if (policy[operation.replicationLaneId] != "ENABLED" && id !in this) {
                put(id, SyncRejectedOperation(id, "PAUSED_LANE", "Replication lane ${operation.replicationLaneId} is not enabled"))
            }
        }
    }

    // 同 ID 的签名内容冲突仍须交给接收事务识别，不能直接按 ID 去重。
    val admitted = operations.filterNot { it.operationId in blocked }

    /** 预拒绝和正式事务接纳的集合不相交；以业务应用完成后的覆盖向量回复。 */
    fun response(result: SyncIngestResult, coverage: SyncCoverageVector) = SyncOperationBatchResult(
        acceptedOperationIds = result.acceptedOperationIds,
        duplicateOperationIds = result.duplicateOperationIds,
        rejected = blocked.values + result.rejected,
        coverage = coverage,
    )
}
