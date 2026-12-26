package me.ash.reader.infrastructure.sync.core

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** 解析超时或系统报告忙碌时停止本轮解析，不与仍占用平台槽位的请求竞争。 */
internal data class NsdResolution(val info: NsdServiceInfo?, val error: String? = null, val blocked: Boolean = false)

/** 旧版 Android 的解析槽位跨扫描存活。平台回调不捕获候选表、页面或扫描作用域。 */
internal class NsdServiceResolver(private val manager: NsdManager, private val canStop: Boolean) {
    private val legacyBusy = AtomicBoolean(false)

    /** 沿用一次重试；成功或平台仍忙时不重发。 */
    suspend fun resolve(service: NsdServiceInfo): NsdResolution {
        val first = attempt(service)
        if (first.info != null || first.blocked) return first
        delay(RETRY_DELAY_MS)
        return attempt(service)
    }

    /** 新系统取消或超时主动停止解析；旧系统必须等真实回调归还解析槽。 */
    private suspend fun attempt(service: NsdServiceInfo): NsdResolution {
        if (!canStop && !legacyBusy.compareAndSet(false, true)) {
            return NsdResolution(null, "Android NSD previous resolution is still active", blocked = true)
        }
        val request = Resolution(if (canStop) null else legacyBusy)
        try {
            manager.resolveService(service, request)
        } catch (error: Throwable) {
            // 系统同步拒绝，尚未取得解析槽，不会再收到归还槽位的回调。
            request.releaseSlot()
            throw error
        }
        return withSyncRelease({
            if (canStop && !request.result.isCompleted) manager.stopServiceResolution(request)
        }) {
            withTimeoutOrNull(RESOLVE_TIMEOUT_MS) { request.result.await() }
                ?: NsdResolution(null, "Android NSD resolution timed out", blocked = true)
        }
    }

    /** 解析一旦结束即归还系统槽位，迟到结果只完成原来的请求。 */
    private class Resolution(private val slot: AtomicBoolean?) : NsdManager.ResolveListener {
        val result = CompletableDeferred<NsdResolution>()

        fun releaseSlot() {
            slot?.set(false)
        }

        override fun onServiceResolved(info: NsdServiceInfo) {
            releaseSlot()
            result.complete(NsdResolution(info))
        }

        /** 平台忙与单个服务解析失败不同，前者不可继续发送本轮请求。 */
        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
            releaseSlot()
            result.complete(NsdResolution(
                null, "Android NSD resolution failed: code $errorCode",
                blocked = errorCode == NsdManager.FAILURE_ALREADY_ACTIVE,
            ))
        }

        /** 系统停止请求失败时扫描通常已经退出，保留异步错误码。 */
        override fun onStopResolutionFailed(info: NsdServiceInfo, errorCode: Int) {
            Log.e("OrigReadSync", "NSD stop resolution failed: $errorCode")
        }
    }

    private companion object {
        /** 原有单次解析时限，不延长外层发现窗口。 */
        const val RESOLVE_TIMEOUT_MS = 1_800L
        /** 两次系统解析之间沿用原有间隔。 */
        const val RETRY_DELAY_MS = 120L
    }
}
