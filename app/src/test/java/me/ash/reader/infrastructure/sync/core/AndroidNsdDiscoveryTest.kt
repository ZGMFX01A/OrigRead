package me.ash.reader.infrastructure.sync.core

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.InetAddress
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/** 使用真实发现作用域，仅替换测试进程没有的系统 NSD 服务。 */
class AndroidNsdDiscoveryTest {
    private val manager = mock<NsdManager>()
    private val listener = argumentCaptor<NsdManager.ResolveListener>()

    /** 取消发现应在调用返回前注销同一监听，不等原有定时窗口。 */
    @Test fun cancelledDiscoveryClosesItsOwnListener() = runTest {
        val context = mock<Context>()
        val monitor = mock<LanNetworkMonitor>()
        whenever(context.getSystemService(NsdManager::class.java)).thenReturn(manager)
        whenever(monitor.checkLocalNetworkPermission()).thenReturn(true)
        val provider = AndroidNsdDiscoveryProvider(context, monitor)
        val scan = async(start = CoroutineStart.UNDISPATCHED) { provider.discover() }
        val callbacks = argumentCaptor<NsdManager.DiscoveryListener>()
        verify(manager).discoverServices(any<String>(), any(), callbacks.capture())
        scan.cancelAndJoin()
        verify(manager).stopServiceDiscovery(callbacks.firstValue)
    }

    /** 旧系统取消后，真实回调到达前不能占用第二个解析槽。 */
    @Test fun legacyCancellationKeepsSlotUntilLateCallback() = runTest {
        val resolver = NsdServiceResolver(manager, canStop = false)
        val service = mock<NsdServiceInfo>()
        val first = async(start = CoroutineStart.UNDISPATCHED) { resolver.resolve(service) }
        verify(manager).resolveService(any(), listener.capture())
        first.cancelAndJoin()
        assertTrue(resolver.resolve(service).blocked)
        verify(manager, never()).stopServiceResolution(any())
        listener.firstValue.onServiceResolved(service)
        val next = async(start = CoroutineStart.UNDISPATCHED) { resolver.resolve(service) }
        verify(manager, times(2)).resolveService(any(), listener.capture())
        val result = mock<NsdServiceInfo>()
        listener.allValues.last().onServiceResolved(result)
        assertEquals(result, next.await().info)
    }

    /** 支持取消的系统主动释放解析，不能等已过期的系统回调。 */
    @Test fun modernCancellationStopsResolver() = runTest {
        val resolver = NsdServiceResolver(manager, canStop = true)
        val service = mock<NsdServiceInfo>()
        val attempt = async(start = CoroutineStart.UNDISPATCHED) { resolver.resolve(service) }
        verify(manager).resolveService(any(), listener.capture())
        attempt.cancelAndJoin()
        verify(manager).stopServiceResolution(listener.firstValue)
    }

    /** 服务离开后旧解析不能复活；同一设备剩余服务仍可使用。 */
    @Test fun lostServiceCannotOverwriteRemainingAddress() {
        val candidates = NsdCandidates()
        val first = service("first", "192.168.1.21")
        val other = service("other", "192.168.1.22")
        candidates.found(first)
        candidates.found(other)
        candidates.resolved(first, first)
        candidates.resolved(other, other)
        assertEquals("192.168.1.21", candidates.peers().single().host)
        candidates.lost(first)
        candidates.resolved(first, first)
        assertEquals("192.168.1.22", candidates.peers().single().host)
    }

    /** 同名实例可同时出现在有线与无线网络，任一网络丢失不得移除另一条地址。 */
    @Test fun losingOneNetworkKeepsSameNamedServiceOnAnother() {
        val candidates = NsdCandidates { it.network }
        val wired = service("same", "192.168.1.21")
        val wifi = service("same", "192.168.1.22")
        val ethernet = mock<Network>()
        val wireless = mock<Network>()
        whenever(wired.network).thenReturn(ethernet)
        whenever(wifi.network).thenReturn(wireless)
        candidates.found(wired)
        candidates.found(wifi)
        candidates.resolved(wifi, wifi)
        candidates.resolved(wired, wired)
        assertEquals("192.168.1.21", candidates.peers().single().host)
        val lost = service("same", "192.168.1.21")
        whenever(lost.network).thenReturn(ethernet)
        candidates.lost(lost)
        assertEquals("192.168.1.22", candidates.peers().single().host)
    }

    /** 原地址排序靠前也要立即失效，迟到回调不得把同一实例切回旧地址。 */
    @Test fun updatedServiceDoesNotRetainPreviouslyPreferredAddress() {
        val candidates = NsdCandidates()
        val old = service("same", "192.168.1.21")
        val replacement = service("same", "192.168.1.22")
        candidates.found(old)
        candidates.resolved(old, old)
        candidates.found(replacement)
        assertTrue(candidates.peers().isEmpty())
        candidates.resolved(replacement, replacement)
        candidates.resolved(old, old)
        assertEquals("192.168.1.22", candidates.peers().single().host)
    }

    /** 两个服务共享临时发现标识，不使用持久设备身份。 */
    private fun service(name: String, host: String): NsdServiceInfo {
        val info = mock<NsdServiceInfo>()
        whenever(info.serviceName).thenReturn(name)
        whenever(info.host).thenReturn(InetAddress.getByName(host))
        whenever(info.port).thenReturn(8787)
        whenever(info.attributes).thenReturn(mapOf("deviceId" to "temporary".toByteArray()))
        return info
    }
}
