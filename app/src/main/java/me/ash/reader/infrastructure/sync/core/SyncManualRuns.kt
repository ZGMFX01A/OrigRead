package me.ash.reader.infrastructure.sync.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** 管理手动请求的并发计数及前台进度；实际网络执行权由各端点独立管理。 */
internal class SyncManualRuns(
    private val registry: AndroidSyncEndpointRegistry,
    private val state: MutableStateFlow<SyncManagerState>,
) {
    private val manualStateLock = Any()
    private var manualRequests = 0

    /**
     * 手动触发全量对等端与云端同步反熵。
     *
     * @return 同步执行摘要
     */
    suspend fun syncNow(): AndroidSyncRunSummary {
        synchronized(manualStateLock) {
            manualRequests++
            if (manualRequests == 1) {
                state.update { it.copy(isSyncing = true, phase = SyncStatusPhase.CONNECTING, lastError = null) }
            }
        }
        var summary: AndroidSyncRunSummary? = null
        var failure: Exception? = null
        try {
            // 每个请求都要获得能覆盖本次调用前写入的结果；排队由 registry 按端点负责。
            val result = registry.syncAll { progress ->
                state.update { it.copy(phase = progressPhase(progress.stage)) }
            }
            summary = result
            return result
        } catch (cancelled: CancellationException) {
            // 取消等待者不得覆盖仍在执行的手动任务状态。
            throw cancelled
        } catch (error: Exception) {
            // 本地执行或历史错误需要同时对前台和调用者可见。
            failure = error
            throw error
        } finally {
            finishManualSync(summary, failure)
        }
    }

    /** 手动请求全部退出时才发布终态，避免旧轮次覆盖后续轮次的进行中状态。 */
    private fun finishManualSync(summary: AndroidSyncRunSummary?, failure: Exception?) {
        synchronized(manualStateLock) {
            manualRequests--
            state.update { it.manualResult(summary, failure) }
        }
    }

    /** 有其他请求时只记录最后实际完成的摘要，取消本身不伪造失败或成功。 */
    private fun SyncManagerState.manualResult(summary: AndroidSyncRunSummary?, failure: Exception?): SyncManagerState =
        when {
            manualRequests != 0 -> copy(lastSyncSummary = summary ?: lastSyncSummary)
            summary != null -> copy(
                isSyncing = false,
                lastSyncSummary = summary,
                phase = resultPhase(summary),
                lastError = if (summary.completed) null else "Sync partially failed: ${summary.failedEndpointIds}",
            )
            failure != null -> copy(
                isSyncing = false,
                phase = SyncStatusPhase.FAILED,
                lastError = failure.message ?: "Sync execution failed",
            )
            else -> copy(isSyncing = false, phase = SyncStatusPhase.IDLE)
        }

    /** 协议进度转为前台阶段，连接及准备均沿用连接中状态。 */
    private fun progressPhase(stage: String): SyncStatusPhase = when (stage) {
        "NEGOTIATING" -> SyncStatusPhase.NEGOTIATING
        "AUTHORIZING" -> SyncStatusPhase.AUTHORIZING
        "SYNCING_SNAPSHOT" -> SyncStatusPhase.SYNCING_SNAPSHOT
        "SYNCING_BLOBS" -> SyncStatusPhase.SYNCING_BLOBS
        "SYNCING_OPERATIONS" -> SyncStatusPhase.SYNCING_OPERATIONS
        "FINALIZING" -> SyncStatusPhase.APPLYING
        else -> SyncStatusPhase.CONNECTING
    }

    /** 业务失败优先于续跑，授权稳定等待不等同于业务失败。 */
    private fun resultPhase(summary: AndroidSyncRunSummary): SyncStatusPhase = when {
        !summary.completed -> SyncStatusPhase.FAILED
        summary.moreWork -> SyncStatusPhase.MORE_WORK
        summary.authStabilityPending -> SyncStatusPhase.AUTH_STABILITY_PENDING
        else -> SyncStatusPhase.COMPLETED
    }
}
