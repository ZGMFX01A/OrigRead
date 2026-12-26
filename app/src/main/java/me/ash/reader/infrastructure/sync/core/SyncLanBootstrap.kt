package me.ash.reader.infrastructure.sync.core

import java.net.URI
import javax.inject.Inject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** 本次已绑定端口对上的安装身份；重启不能改变已接收请求的 TLS 证书。 */
internal data class LanServer(val device: String, val tls: AndroidSyncLanServerIdentity)

/** 配对地址与 TCP 对端绑定，不使用报文自报的主机地址。 */
internal data class LanConnection(val server: LanServer, val socket: java.net.Socket, val tls: Boolean)

/** 明文只可查看存活状态和请求签名挑战；配对虽然还没有成员授权，仍必须使用 TLS。 */
class SyncLanBootstrap @Inject constructor(
    private val keys: SyncDeviceSigningKeyStore,
    private val pairing: dagger.Lazy<AndroidSyncPairingCoordinator>,
) {
    /** 只允许既有两条明确的明文请求，不接受附带查询参数的挑战。 */
    internal fun covers(request: SyncHttpRequest, tls: Boolean): Boolean {
        if (request.method == "GET" && request.target == "/healthz") return true
        if (request.method == "POST" && request.target == "/v1/auth/challenge") return true
        check(tls) { "UPGRADE_REQUIRED: LAN business routes require TLS" }
        return request.target.startsWith("/v1/pairing/")
    }

    /** 健康探针不返回稳定身份；签名挑战返回本次监听的固定证书。 */
    internal suspend fun handle(connection: LanConnection, request: SyncHttpRequest): LanHttpResponse =
        when (request.target) {
            "/healthz" -> lanJson(200, buildJsonObject { put("ok", true); put("protocol", "origread-sync-v1") })
            "/v1/auth/challenge" -> challenge(connection.server, request.body)
            else -> pairing(connection, request)
        }

    /** 使用生产安装密钥签名，两端共用同一种帧格式。 */
    private fun challenge(server: LanServer, body: String): LanHttpResponse {
        val nonce = SyncStrictJson.parse(body).jsonObject["nonce"]?.jsonPrimitive
        if (nonce == null || !nonce.isString || !LAN_NONCE.matches(nonce.content)) {
            return lanJson(400, LanHttpError("BAD_REQUEST", "Invalid challenge nonce"))
        }
        val now = System.currentTimeMillis()
        val payload = SyncPairing.authChallengePayload(server.device, nonce.content, now)
        return lanJson(200, buildJsonObject {
            put("deviceId", server.device)
            put("publicKeySpkiBase64", keys.publicKeySpkiBase64(server.device))
            put("tlsCertificateDerBase64", server.tls.certificateDerBase64)
            put("nonce", nonce.content)
            put("timestamp", now)
            put("signature", keys.signBase64(server.device, payload))
        })
    }

    /** 协调器持有会话和确认状态，只返回允许公开的配对信息。 */
    private suspend fun pairing(connection: LanConnection, request: SyncHttpRequest): LanHttpResponse {
        val coordinator = pairing.get()
        val uri = URI.create(request.target)
        return when (request.method to uri.path) {
            "POST" to "/v1/pairing/start" -> {
                val input = lanWire.decodeFromString<PairingStartRequest>(request.body)
                val socket = connection.socket
                lanJson(200, coordinator.handleStartRequest(input, checkNotNull(socket.inetAddress.hostAddress), socket.port))
            }
            "POST" to "/v1/pairing/confirm" -> lanJson(200, coordinator.handleConfirmRequest(
                lanWire.decodeFromString<PairingConfirmRequest>(request.body),
            ))
            "POST" to "/v1/pairing/cancel" -> {
                coordinator.handleCancelRequest(lanWire.decodeFromString<PairingCancelRequest>(request.body))
                LanHttpResponse(204, "", "")
            }
            "GET" to "/v1/pairing/status" -> {
                val id = uri.query.orEmpty().split('&').firstOrNull { it.startsWith("sessionId=") }?.substringAfter('=')
                val dto = coordinator.getPublicStatus(requireNotNull(id) { "Missing pairing session ID" })
                if (dto == null) LanHttpResponse(404, "application/json", """{"error":"NOT_FOUND"}""") else lanJson(200, dto)
            }
            else -> LanHttpResponse(404, "application/json", "{}")
        }
    }
}
