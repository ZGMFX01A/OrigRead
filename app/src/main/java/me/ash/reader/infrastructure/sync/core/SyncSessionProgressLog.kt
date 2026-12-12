package me.ash.reader.infrastructure.sync.core

data class AndroidSyncSessionRunResult(
    val pushedOperationIds: List<String>,
    val pulledOperationIds: List<String>,
    val appliedOperationIds: List<String>,
    val deferredOperationIds: List<String>,
    val rejectedOperationIds: List<String>,
    val remotePolicyByLane: Map<String, String>,
    val remoteCapabilities: SyncPeerCapabilities,
    val blobBytesSent: Long = 0L,
    val blobBytesReceived: Long = 0L,
    val status: String = "COMPLETE",
    val maintenanceStatus: String = "UP_TO_DATE",
)

class SyncSessionBaselineMissingException(message: String) : IllegalStateException(message)

class SyncSessionSnapshotInstallException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** 单次执行的唯一计数器；记录成功事实供进度、摘要及 MORE_WORK 使用。 */
internal class SyncSessionProgressLog(private val peer: SyncSessionPeer) {
    private val pushed = mutableListOf<String>()
    private val pulled = mutableListOf<String>()
    private val applied = mutableListOf<String>()
    private val deferred = mutableListOf<String>()
    private val rejected = mutableListOf<String>()
    private var sent = 0L
    private var received = 0L
    var moreWork = false
        private set

    /** 后续阶段不能覆盖此前已经用尽的批次预算。 */
    fun deferRemainder() { moreWork = true }

    /** 只接纳完整通过归属校验的回执。 */
    fun acknowledged(ids: List<String>) { pushed += ids }

    /** 收到的远端批次尚须验签和落库。 */
    fun downloaded(page: SyncOperationPage) { pulled += page.operations.map { it.operationId } }

    /** 记录已验证的业务拒绝。 */
    fun rejected(rows: List<SyncRejectedOperation>) { rejected += rows.mapNotNull { it.operationId } }

    /** 预检与尾部使用同一套业务统计。 */
    fun projected(batch: SyncApplyResult) {
        applied += batch.appliedOperationIds
        deferred += batch.deferredOperationIds
    }

    /** 分块实际发送量，不含断点以前的字节。 */
    fun sent(bytes: Int) { sent += bytes }

    /** 分块实际接收量。 */
    fun received(bytes: Int) { received += bytes }

    /** 消费方失败直接终止会话，不能让传输错误处理误判为缺少附件。 */
    suspend fun report(stage: String) {
        peer.options.onProgress(SyncSessionProgress(
            stage = stage,
            remoteDeviceId = peer.negotiation.remoteDeviceId,
            pushedOperations = pushed.size,
            pulledOperations = pulled.size,
            appliedOperations = applied.size,
            rejectedOperations = rejected.size,
            blobBytesSent = sent,
            blobBytesReceived = received,
        ))
    }

    /** 在最后一次维护和附件消费之后生成摘要。 */
    fun result(view: SyncRemoteWindow, maintenance: String) = AndroidSyncSessionRunResult(
        pushedOperationIds = pushed.toList(),
        pulledOperationIds = pulled.toList(),
        appliedOperationIds = applied.toList(),
        deferredOperationIds = deferred.toList(),
        rejectedOperationIds = rejected.toList(),
        remotePolicyByLane = view.policy,
        remoteCapabilities = peer.capabilities,
        blobBytesSent = sent,
        blobBytesReceived = received,
        status = if (moreWork) "MORE_WORK" else "COMPLETE",
        maintenanceStatus = maintenance,
    )
}
