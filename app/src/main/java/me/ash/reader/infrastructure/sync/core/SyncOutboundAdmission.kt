package me.ash.reader.infrastructure.sync.core

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** LAN 票据绑定发现时的开关代次；同一地址重新开启后不能共享旧代次的结果。 */
internal data class SyncOutboundTarget(val endpoint: SyncEndpointEntity, val lan: SyncLanSessions.Ticket?) {
    data class Key(val config: AndroidSyncEndpointConfig, val ticket: SyncLanSessions.Ticket?)
    val key = Key(endpoint.connectionConfig(), lan)
}

/** 传输名称沿用配置保存时的大小写规则，时间戳更新不改变一次连接的身份。 */
internal fun SyncEndpointEntity.connectionConfig(): AndroidSyncEndpointConfig =
    toConfig().copy(transport = transport.trim().uppercase())

/** 端点主键同时拥有游标和历史；只共享同一配置的在途结果，不共享凭据或运行协程。 */
internal class SyncOutboundAdmission {
    private val peers = SyncPeerSessions()
    private val active = ConcurrentHashMap<SyncOutboundTarget.Key, CompletableDeferred<AndroidSyncSessionRunResult?>>()

    /** 手动和持久写入机会都须越过前一轮固定目标；只有 LAN 定时扫描可等待已有执行。 */
    suspend fun run(
        queued: SyncOutboundTarget,
        periodic: Boolean,
        execute: suspend ((SyncOutboundTarget) -> Unit) -> AndroidSyncSessionRunResult?,
    ): AndroidSyncSessionRunResult? {
        val running = if (periodic) active[queued.key] else null
        if (running != null) {
            try {
                return running.await()
            } catch (cancelled: CancellationException) {
                // 等待者取消直接退出；仅执行者被取消时，本次定时机会仍然有效。
                currentCoroutineContext().ensureActive()
                if (cancelled.suppressed.isNotEmpty()) throw SyncRunBoundaryFailure("SYNC_OWNER_CLEANUP", cancelled)
            }
        }
        return peers.run(queued.endpoint.endpointId) { own(execute) }
    }

    /** 发布窗口覆盖从准备到历史终态写入，等待者取消不反向取消实际所有者。 */
    private suspend fun own(
        execute: suspend ((SyncOutboundTarget) -> Unit) -> AndroidSyncSessionRunResult?,
    ): AndroidSyncSessionRunResult? {
        currentCoroutineContext().ensureActive()
        val result = CompletableDeferred<AndroidSyncSessionRunResult?>()
        var admitted: SyncOutboundTarget? = null
        try {
            // 等待期间配置可能变化；只有持有执行权并复核实际配置后才能让定时扫描共享。
            return execute { current ->
                admitted = current
                active[current.key] = result
            }.also { result.complete(it) }
        } catch (failure: Throwable) {
            // 同一轮的所有订阅者都必须收到实际异常，不能把失败替换成空结果。
            result.completeExceptionally(failure)
            throw failure
        } finally {
            admitted?.let { active.remove(it.key) }
        }
    }
}
