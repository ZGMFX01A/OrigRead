package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.ash.reader.infrastructure.db.AndroidDatabase
import okhttp3.OkHttpClient
import okhttp3.Request

/** 手动输入的设备候选及其已核验的本地信任，不把探测成功等同于已授权。 */
internal data class ManualPairingCandidate(val peer: AndroidSyncDiscoveredPeer, val trusted: Boolean)

/** 手动地址探测与已信任设备的端点更新，不持有页面状态。 */
class SyncManualPairingProbe @Inject constructor(
    private val database: AndroidDatabase,
    private val registry: AndroidSyncEndpointRegistry,
    private val sessions: SyncPairingSessions,
) {
    /** 校验挑战身份与健康响应。所有路径都在离开探测前释放 TLS 连接。 */
    internal suspend fun probe(
        input: PairingTarget,
        client: OkHttpClient,
        intent: PairingIntent,
    ): ManualPairingCandidate {
        require(input.host.isNotBlank()) { "Host must not be blank" }
        val baseUrl = SyncPairing.formatLanTlsUrl(input.host, input.bootstrapPort)
        return SyncLanTlsTransport.connect(client, baseUrl).use { tls ->
            requireLanHealth(tls)
            val candidate = peer(input, tls.identity)
            val trusted = updateKnownEndpoint(intent, tls)
            ManualPairingCandidate(candidate, trusted)
        }
    }

    /** 重新读取发起空间下的授权记录，不能借用当前页面可能已切换的受信任设备列表。 */
    private suspend fun updateKnownEndpoint(intent: PairingIntent, tls: AndroidSyncPinnedLanClient): Boolean =
        database.withTransaction {
            sessions.requireOrigin(intent)
            val binding = intent.origin.binding
            val device = tls.identity.deviceId
            val known = database.syncTrustedDeviceDao().find(binding.syncSpaceId, device)
            if (known?.trustState != "TRUSTED") return@withTransaction false
            check(known.staticPublicKey == tls.identity.publicKeySpkiBase64) {
                "LAN peer identity key changed; confirm a new pairing before syncing"
            }
            registry.save(
                AndroidSyncEndpointConfig(
                    endpointId = SyncLanEndpointKey(binding.syncSpaceId, device).legacy, syncSpaceId = binding.syncSpaceId, baseUrl = tls.baseUrl,
                    transport = "LAN", enabled = true,
                ),
            )
            // 注册端点也可能挂起，切账户或停机则回滚本次写入。
            sessions.requireCurrent(intent)
            true
        }

    /** 手动候选沿用发现列表的端口含义和设备指纹格式。 */
    private fun peer(input: PairingTarget, identity: AndroidSyncLanTlsIdentity): AndroidSyncDiscoveredPeer =
        AndroidSyncDiscoveredPeer(
            endpointId = "manual:${input.host}:${input.bootstrapPort}", deviceId = identity.deviceId,
            displayName = input.displayName?.takeIf { it.isNotBlank() } ?: "Manual-Peer-${input.bootstrapPort}",
            host = input.host, port = input.bootstrapPort, tls = true, syncSpaceIds = emptyList(),
            fingerprint = SyncPairing.deviceFingerprint(identity.publicKeySpkiBase64),
        )
}

/** 发现列表和手动输入必须确认相同的协议响应，取消时由真实 HTTP 调用释放正文。 */
internal suspend fun requireLanHealth(tls: AndroidSyncPinnedLanClient) {
    val request = Request.Builder().url("${tls.baseUrl}/healthz").get().build()
    tls.client.consumeSyncResponse(request) { response ->
        val body = response.body?.string().orEmpty()
        check(response.isSuccessful) { "LAN health check failed: HTTP ${response.code} $body" }
        val health = Json.parseToJsonElement(body).jsonObject
        check(health["ok"]?.jsonPrimitive?.content == "true" &&
            health["protocol"]?.jsonPrimitive?.content == "origread-sync-v1"
        ) { "LAN peer returned an invalid health response" }
    }
}
