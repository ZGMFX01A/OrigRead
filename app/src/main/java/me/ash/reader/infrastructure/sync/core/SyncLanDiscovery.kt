package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** 手动和自动发现使用同一个解析器。串行范围包括对端核验，避免旧轮次最后覆盖新地址。 */
class SyncLanDiscovery @Inject constructor(
    private val accounts: SyncManagerAccounts,
    private val provider: AndroidNsdDiscoveryProvider,
    private val probe: SyncLanPeerProbe,
) {
    @Inject lateinit var advertisement: AndroidNsdAdvertisementProvider
    private val state get() = accounts.state
    private val scans = Mutex()

    /** 扫描只负责自己的搜索标识；自动重连不抢占手动同步和配对阶段。 */
    internal suspend fun scan(
        timeoutMs: Long,
        manual: Boolean,
        origin: AndroidSyncSettingsScope?,
    ): List<AndroidSyncDiscoveredPeer> {
        return scans.withLock {
            // 排队或等待广播期间切换了账户、绑定或代次，旧请求不能借用新页面上下文。
            if (manual && !isCurrent(origin)) throw CancellationException("LAN discovery account changed")
            val result = search(timeoutMs, manual)
            currentCoroutineContext().ensureActive()
            publish(origin, result, manual)
            if (result.peers.isNotEmpty() && origin != null && isCurrent(origin)) {
                val errors = probe.verify(result.peers, origin)
                if (errors.isNotEmpty()) publishErrors(origin, result.diagnosticMessage, errors)
            }
            result.peers
        }
    }

    /** 前台的搜索标志只涵盖 NSD 窗口；后续真实探测不阻塞候选展示。 */
    private suspend fun search(timeoutMs: Long, manual: Boolean): AndroidSyncDiscoveryResult {
        state.update {
            val phase = if (manual && !it.isSyncing) SyncStatusPhase.DISCOVERING else it.phase
            it.copy(isDiscovering = true, phase = phase)
        }
        return try {
            discover(timeoutMs)
        } finally {
            state.update {
                val phase = if (it.phase == SyncStatusPhase.DISCOVERING) SyncStatusPhase.IDLE else it.phase
                it.copy(isDiscovering = false, phase = phase)
            }
        }
    }

    /** 选择代次和已加载的持久绑定都必须仍然属于发起扫描的页面。 */
    private fun isCurrent(origin: AndroidSyncSettingsScope?): Boolean =
        origin == accounts.currentScope() && (origin == null || origin.isCurrent(accounts.accountService))

    /** 临时标识只排除本机广播，绝不据此确认对端身份。 */
    private suspend fun discover(timeoutMs: Long): AndroidSyncDiscoveryResult {
        val found = try {
            provider.discover(timeoutMs)
        } catch (failure: Exception) {
            // 系统扫描失败交给诊断区；停机取消必须直接中断重连。
            if (failure is CancellationException) throw failure
            AndroidSyncDiscoveryResult(emptyList(), diagnosticMessage = failure.message ?: failure.javaClass.simpleName)
        }
        val self = advertisement.discoveryId
        return found.copy(peers = found.peers.filterNot { it.deviceId == self })
    }

    /** 自动发现只发布自己的诊断，不清空刚结束的手动操作错误。 */
    private fun publish(origin: AndroidSyncSettingsScope?, result: AndroidSyncDiscoveryResult, manual: Boolean) {
        state.update {
            if (!isCurrent(origin)) return@update it
            val error = when {
                it.isSyncing -> it.lastError
                manual -> result.diagnosticMessage
                else -> it.lastError ?: result.diagnosticMessage
            }
            it.copy(discoveredPeers = result.peers, lastError = error)
        }
    }

    /** 单个离线设备不能使其余设备丢失；合并当前扫描的诊断和逐台探测错误。 */
    private fun publishErrors(origin: AndroidSyncSettingsScope, message: String?, errors: List<String>) {
        state.update {
            if (it.isSyncing || !isCurrent(origin)) it
            else it.copy(lastError = (listOfNotNull(message) + errors).joinToString("; "))
        }
    }
}

/** 广播地址只有在签名挑战、固定证书和持久授权核验全部通过后才能修改已配对的端点。 */
class SyncLanPeerProbe @Inject constructor(
    private val accounts: SyncManagerAccounts,
    private val registry: AndroidSyncEndpointRegistry,
    private val networkMonitor: LanNetworkMonitor,
) {
    @Inject lateinit var httpClient: OkHttpClient
    private val database = accounts.database

    /** 逐个验证广播候选；单台设备离线不掩盖错误，也不阻止其他设备更新。 */
    internal suspend fun verify(peers: List<AndroidSyncDiscoveredPeer>, origin: AndroidSyncSettingsScope): List<String> =
        withContext(Dispatchers.IO) {
            val errors = mutableListOf<String>()
            for (peer in peers) {
                currentCoroutineContext().ensureActive()
                if (!origin.isCurrent(accounts.accountService)) break
                verifyOne(peer, origin)?.let(errors::add)
            }
            errors
        }

    /** 失败信息只属于本次候选，取消则结束整个发现作用域。 */
    private suspend fun verifyOne(peer: AndroidSyncDiscoveredPeer, origin: AndroidSyncSettingsScope): String? = try {
        probeDiscoveredPeer(peer, origin)
        null
    } catch (failure: Exception) {
        // 生命周期取消必须向上传播；其余对端故障逐台显示地址和原因。
        if (failure is CancellationException) throw failure
        "${peer.host}:${peer.port}: ${failure.message ?: failure.javaClass.simpleName}"
    }

    /** 匿名广播只提供地址；签名挑战、固定 TLS 和现有设备身份必须同时成立。 */
    private suspend fun probeDiscoveredPeer(peer: AndroidSyncDiscoveredPeer, origin: AndroidSyncSettingsScope) {
        val client = networkMonitor.bindLanClient(httpClient, peer.host)
        val url = SyncPairing.formatLanTlsUrl(peer.host, peer.port)
        SyncLanTlsTransport.connect(client, url).use { tls ->
            val known = accounts.state.value.trustedDevices.firstOrNull {
                it.syncSpaceId == origin.syncSpaceId && it.deviceId == tls.identity.deviceId
            }
            if (known != null) {
                check(known.trustState == "TRUSTED") {
                    if (known.trustState == "PROVISIONAL") "设备密钥已更换，请重新配对" else "LAN peer trust has been revoked"
                }
                check(known.staticPublicKey == tls.identity.publicKeySpkiBase64) {
                    "LAN peer identity key changed; re-pair this device before syncing"
                }
            }
            requireLanHealth(tls)
            if (known != null) updateDiscoveredEndpoint(known, url, origin)
        }
    }

    /** 发现只更新仍受信任的本空间端点，并保留用户设置的禁用状态。 */
    private suspend fun updateDiscoveredEndpoint(device: SyncTrustedDeviceEntity, url: String, origin: AndroidSyncSettingsScope) {
        database.withTransaction {
            origin.requireBinding(database, accounts.accountService)
            val key = SyncLanEndpointKey(device.syncSpaceId, device.deviceId)
            val trusted = database.syncTrustedDeviceDao().find(device.syncSpaceId, device.deviceId)
            check(trusted?.trustState == "TRUSTED" && trusted.staticPublicKey == device.staticPublicKey) {
                "LAN peer authorization changed during discovery"
            }
            val existing = registry.list().firstOrNull { key.matches(it) }
            if (existing?.baseUrl != url) {
                registry.save(AndroidSyncEndpointConfig(
                    endpointId = existing?.endpointId ?: key.legacy, syncSpaceId = device.syncSpaceId,
                    baseUrl = url, transport = "LAN", enabled = existing?.enabled ?: true,
                ))
            }
            database.syncTrustedDeviceDao().updateLastSeen(device.syncSpaceId, device.deviceId, System.currentTimeMillis())
            check(origin.isCurrent(accounts.accountService)) { "Sync account changed during LAN discovery" }
        }
    }
}
