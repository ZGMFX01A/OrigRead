package me.ash.reader.infrastructure.sync.core

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** 本机进度、历史或释放失败不是远端离线，调用者必须看见本机错误。 */
internal class SyncRunBoundaryFailure(action: String, cause: Throwable) :
    IllegalStateException("$action: ${cause.message}", cause)

/** 独占一条历史记录；会话和 TLS 均回收之后才能落成功终态。 */
internal class SyncRunJournal(
    private val dao: SyncRunHistoryDao,
    private val endpoint: SyncEndpointEntity,
) {
    private lateinit var row: SyncRunHistoryEntity

    /** 只把已持久记录的端点错误折入失败摘要，取消、发布和清理失败继续上抛。 */
    suspend fun record(execute: suspend () -> AndroidSyncSessionRunResult): AndroidSyncSessionRunResult? {
        val previous = dao.findLatestForEndpoint(endpoint.endpointId)
        row = initialRow(if (previous?.status == "FAILED") previous.retryAttempt + 1 else 0)
        currentCoroutineContext().ensureActive()
        return try {
            // 从首次落盘就接管该 runId；Room 提交后恢复协程时收到取消也能补齐终态。
            publish("SYNC_HISTORY_START") { dao.upsert(row) }
            currentCoroutineContext().ensureActive()
            val result = execute()
            currentCoroutineContext().ensureActive()
            publish("SYNC_HISTORY_FINISH") { withContext(NonCancellable) { dao.upsert(completed(result)) } }
            result
        } catch (failure: Throwable) {
            // 记录原始失败；终态写入失败时两者必须同时可见。
            finishFailure(failure)
            if (failure !is Exception || failure is CancellationException ||
                failure is SyncRunBoundaryFailure || failure.suppressed.any { it is SyncRunBoundaryFailure }
            ) throw failure
            null
        }
    }

    /** 先持久化实际阶段，再通知前台；回调不能成为吞掉取消或数据库异常的边界。 */
    suspend fun report(progress: SyncSessionProgress, notify: suspend (SyncSessionProgress) -> Unit) {
        row = row.copy(
            stage = progress.stage,
            remoteDeviceId = progress.remoteDeviceId ?: row.remoteDeviceId,
            pushedOperations = progress.pushedOperations,
            pulledOperations = progress.pulledOperations,
            appliedOperations = progress.appliedOperations,
            rejectedOperations = progress.rejectedOperations,
            blobBytesSent = progress.blobBytesSent,
            blobBytesReceived = progress.blobBytesReceived,
        )
        publish("SYNC_HISTORY_PROGRESS") { dao.upsert(row) }
        currentCoroutineContext().ensureActive()
        publish("SYNC_PROGRESS_CALLBACK") { notify(progress) }
    }

    /** 准备完成后单独切换阶段，不给用户重复发送尚无协议数据的进度事件。 */
    suspend fun connecting() {
        row = row.copy(stage = "CONNECTING")
        publish("SYNC_HISTORY_CONNECTING") { dao.upsert(row) }
    }

    /** 失败和取消共用既有 FAILED 契约；阶段和错误码用于区分中断原因。 */
    private suspend fun finishFailure(failure: Throwable) {
        val failed = row.copy(
            stage = if (failure is CancellationException) "CANCELLED" else row.stage,
            status = "FAILED",
            finishedAt = System.currentTimeMillis(),
            errorCode = errorCode(failure),
            errorMessage = (failure.message ?: failure.javaClass.simpleName).take(MAX_MESSAGE_LENGTH),
        )
        try {
            withContext(NonCancellable) { dao.upsert(failed) }
        } catch (write: Throwable) {
            // 不让第二次写入错误替换连接、协议或取消的原始原因。
            failure.addSuppressed(write)
            throw failure
        }
    }

    /** 标识本机发布链故障，避免被批处理当作普通端点不可达。 */
    private suspend fun publish(action: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (failure: Exception) {
            // 取消保留其协程语义，其余异常带上失败操作交给调用者。
            if (failure is CancellationException) throw failure
            throw SyncRunBoundaryFailure(action, failure)
        }
    }

    /** 只从配对端点派生远端身份，云端等待协商结果。 */
    private fun initialRow(retry: Int) = SyncRunHistoryEntity(
        runId = UUID.randomUUID().toString(),
        syncSpaceId = endpoint.syncSpaceId,
        endpointId = endpoint.endpointId,
        remoteDeviceId = endpoint.pairedDeviceId(),
        transport = endpoint.transport.uppercase(),
        stage = "PREPARING",
        status = "RUNNING",
        startedAt = System.currentTimeMillis(),
        finishedAt = null,
        pushedOperations = 0,
        pulledOperations = 0,
        appliedOperations = 0,
        rejectedOperations = 0,
        blobBytesSent = 0L,
        blobBytesReceived = 0L,
        retryAttempt = retry,
        errorCode = null,
        errorMessage = null,
    )

    /** MORE_WORK 优先于维护等待，保留业务数据续跑信号。 */
    private fun completed(result: AndroidSyncSessionRunResult) = row.copy(
        stage = when {
            result.status == "MORE_WORK" -> "MORE_WORK"
            result.maintenanceStatus == "AUTH_STABILITY_PENDING" -> "AUTH_STABILITY_PENDING"
            else -> "COMPLETED"
        },
        status = "SUCCEEDED",
        finishedAt = System.currentTimeMillis(),
        pushedOperations = result.pushedOperationIds.size,
        pulledOperations = result.pulledOperationIds.size,
        appliedOperations = result.appliedOperationIds.size,
        rejectedOperations = result.rejectedOperationIds.size,
        blobBytesSent = result.blobBytesSent,
        blobBytesReceived = result.blobBytesReceived,
    )

    /** 沿用历史错误码格式，优先识别协议错误前缀。 */
    private fun errorCode(error: Throwable): String {
        val prefix = error.message?.substringBefore(':')?.trim().orEmpty()
        if (CODE_PATTERN.matches(prefix)) return prefix
        return error.javaClass.simpleName.uppercase().take(MAX_CODE_LENGTH)
    }

    private companion object {
        /** 持久历史沿用原有错误消息和错误码长度。 */
        const val MAX_MESSAGE_LENGTH = 1_000
        const val MAX_CODE_LENGTH = 64
        /** 协议错误码只接受大写标识符，避免将任意异常消息作为代码。 */
        val CODE_PATTERN = Regex("[A-Z][A-Z0-9_]{2,63}")
    }
}
