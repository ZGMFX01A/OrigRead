package me.ash.reader.infrastructure.sync.core

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred

/** 只广播端口和临时发现标识。监听器代次持有唯一注册，回调只能完成自己的请求。 */
@Singleton
class AndroidNsdAdvertisementProvider @Inject constructor(@ApplicationContext context: Context) {
    private val manager = context.getSystemService(NsdManager::class.java)
    @Volatile private var current: Registration? = null
    val discoveryId: String? get() = current?.id

    /** 系统受理后到回调返回之间取消，仍由本次注册负责注销。 */
    internal suspend fun register(port: Int) {
        require(port in LAN_PORT_RANGE) { "LAN Sync port must be valid" }
        unregister()
        val nsd = checkNotNull(manager) { "NsdManager is not available on this device" }
        val registration = Registration()
        nsd.registerService(registration.service(port), NsdManager.PROTOCOL_DNS_SD, registration)
        current = registration
        try {
            registration.result.await()
        } catch (failure: Throwable) {
            // 注册失败时系统已移除监听；主动取消则释放仍在系统内的注册。
            withSyncRelease({ unregister() }) { throw failure }
        }
    }

    /** 生命周期所有者串行调用；先解除本机标识，再向系统发送一次注销。 */
    fun unregister() {
        val registration = current ?: return
        current = null
        if (!registration.rejected) checkNotNull(manager).unregisterService(registration)
    }

    /** 回调对象不持有管理器或协程作用域，旧回调不能写入后来启动的注册。 */
    private class Registration : NsdManager.RegistrationListener {
        val id = "and-" + UUID.randomUUID().toString().replace("-", "").take(ID_LENGTH)
        val result = CompletableDeferred<Unit>()
        @Volatile var rejected = false
            private set

        /** 广播中不携带稳定设备 ID、真实名称、空间和密钥。 */
        fun service(bootstrapPort: Int): NsdServiceInfo = NsdServiceInfo().apply {
            serviceName = GENERIC_NAME
            serviceType = ORIGREAD_NSD_TYPE
            port = bootstrapPort
            setAttribute("deviceId", id)
            setAttribute("name", GENERIC_NAME)
            setAttribute("tls", "1")
        }

        override fun onServiceRegistered(info: NsdServiceInfo) {
            result.complete(Unit)
        }

        /** 失败码交给运行时显示，系统不接受对已拒绝注册再次注销。 */
        override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
            rejected = true
            result.completeExceptionally(IllegalStateException("Android NSD registration failed: code $errorCode"))
        }

        override fun onServiceUnregistered(info: NsdServiceInfo) = Unit

        /** 异步注销回调可能晚于下一代启动，仅记录本次错误。 */
        override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
            Log.e("OrigReadSync", "NSD unregistration failed: $errorCode")
        }
    }

    private companion object {
        /** 匿名发现标识沿用原协议的随机十六进制位数。 */
        const val ID_LENGTH = 12
        /** 统一的设备展示名，避免暴露用户设置的名称。 */
        const val GENERIC_NAME = "OrigRead Android"
    }
}
