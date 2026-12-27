package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** 发现地址采用引导端口，握手后使用双方签名确认的 TLS 监听端口。 */
internal data class PairingTarget(val host: String, val bootstrapPort: Int, val displayName: String? = null)

/** 统一处理网卡绑定、证书固定、响应消费和连接释放。 */
class SyncPairingPeer @Inject constructor(
    private val client: OkHttpClient,
    private val networkMonitor: LanNetworkMonitor,
    private val keys: SyncDeviceSigningKeyStore,
) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    /** 首次接触必须核对挑战身份与后续转录中的静态身份。 */
    internal suspend fun start(target: PairingTarget, request: PairingStartRequest): PairingStartResponse {
        val baseUrl = SyncPairing.formatLanTlsUrl(target.host, target.bootstrapPort)
        val lan = networkMonitor.bindLanClient(client, target.host)
        return SyncLanTlsTransport.connect(lan, baseUrl).use { peer ->
            val body = post(peer, "start", json.encodeToString(PairingStartRequest.serializer(), request))
            val response = json.decodeFromString(PairingStartResponse.serializer(), body)
            require(response.responderDeviceId == peer.identity.deviceId &&
                response.responderStaticPublicKey == peer.identity.publicKeySpkiBase64
            ) { "Pairing responder identity does not match its signed TLS bootstrap identity" }
            response
        }
    }

    /** 轮询和用户点击都发送同一类签名确认，状态查询不能充当确认。 */
    internal suspend fun confirm(session: ActivePairingSession, request: PairingConfirmRequest): PairingConfirmResponse =
        connect(session).use { peer ->
            val body = post(peer, "confirm", json.encodeToString(PairingConfirmRequest.serializer(), request))
            json.decodeFromString(PairingConfirmResponse.serializer(), body)
        }

    /** 本机取消后等待远端明确应答。 */
    internal suspend fun cancel(session: ActivePairingSession, request: PairingCancelRequest) {
        connect(session).use { peer ->
            post(peer, "cancel", json.encodeToString(PairingCancelRequest.serializer(), request))
        }
    }

    /** 只接受相同空间的完整授权历史，账本签名由写入事务校验。 */
    internal suspend fun authorization(session: ActivePairingSession, deviceId: String): List<SyncAuthProtocolObject> =
        connect(session).use { peer ->
            val endpoint = AndroidSyncHttpEndpointSession(
                client = peer.client, baseUrl = peer.baseUrl, syncSpaceId = session.syncSpaceId,
                deviceId = deviceId, signingKeys = keys,
            )
            try {
                val objects = endpoint.getAuthLedger().objects
                require(objects.isNotEmpty()) { "OWNER_APPROVAL_REQUIRED: the peer has no AUTH history for this Sync Space" }
                require(objects.all { it.syncSpaceId == session.syncSpaceId }) { "AUTH_SPACE_MISMATCH: peer returned another Sync Space" }
                require(objects.first().objectType == SyncAuthObjectType.SPACE_ROOT) { "AUTH_FAILED: peer AUTH history does not start with SPACE_ROOT" }
                objects
            } finally {
                endpoint.close()
            }
        }

    /** 后续连接必须与 SAS 核对过的公钥和设备 ID 同时匹配。 */
    private suspend fun connect(session: ActivePairingSession): AndroidSyncPinnedLanClient {
        val host = checkNotNull(session.remoteHost) { "Pairing peer address is unavailable" }
        val port = checkNotNull(session.remotePort) { "Pairing peer port is unavailable" }
        return SyncLanTlsTransport.connect(
            baseClient = networkMonitor.bindLanClient(client, host),
            secureBaseUrl = SyncPairing.formatSyncUrl(host, port),
            pin = SyncLanTlsTransport.PeerPin(
                deviceId = session.remoteDeviceId,
                publicKeySpkiBase64 = session.remoteStaticPublicKey,
            ),
        )
    }

    /** 消费正文期间也能取消真实 Call，HTTP 失败保留对端原始诊断。 */
    private suspend fun post(peer: AndroidSyncPinnedLanClient, action: String, jsonBody: String): String {
        val request = Request.Builder().url("${peer.baseUrl}/v1/pairing/$action")
            .post(jsonBody.toRequestBody("application/json".toMediaType())).build()
        return peer.client.consumeSyncResponse(request) { response ->
            val text = response.body?.string().orEmpty()
            check(response.isSuccessful) { "Pairing $action failed: HTTP ${response.code} $text" }
            text
        }
    }
}
