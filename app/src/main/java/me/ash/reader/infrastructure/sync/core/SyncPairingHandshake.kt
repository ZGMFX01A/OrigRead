package me.ash.reader.infrastructure.sync.core

import java.security.KeyPair
import java.util.UUID
import javax.inject.Inject

/** R11 交互时间窗；成功重放只核验本次请求时间。 */
private const val SESSION_EXPIRY_MS = 180_000L
/** 设备默认显示名保留既有 ID 前缀长度。 */
private const val DEVICE_NAME_PREFIX = 6
/** 双方公开的是实际 TLS 监听端口。 */
internal val PAIRING_LISTENER_PORTS = 1..65_535

/** 临时私钥只存在于正在协商的握手内，不进入会话和公开状态。 */
internal data class PairingHello(
    val origin: PairingOrigin,
    val ephemeral: KeyPair,
    val publicKey: String,
    val port: Int,
) {
    val name: String get() = "OrigRead-Android-${origin.deviceId.take(DEVICE_NAME_PREFIX)}"
}

internal data class PairingOffer(val local: PairingHello, val request: PairingStartRequest)
internal data class PairingAnswer(val session: ActivePairingSession, val response: PairingStartResponse)

/** 独立维护握手签名、空间协商和密钥派生，不发布状态也不写入信任。 */
class SyncPairingHandshake @Inject constructor(
    private val keys: SyncDeviceSigningKeyStore,
    private val ledger: AndroidSyncAuthLedgerService,
) {
    /** 使用本轮由 LAN 生命周期分配的监听端口，不在握手中重新启动监听。 */
    private fun hello(intent: PairingIntent): PairingHello =
        PairingHello(
            origin = intent.origin, ephemeral = SyncPairing.generateEphemeralKeyPair(),
            publicKey = keys.publicKeySpkiBase64(intent.origin.deviceId), port = intent.listener.port,
        )

    /** 先签名原空间请求；目标空间由应答端协商。 */
    internal fun offer(intent: PairingIntent): PairingOffer {
        val origin = intent.origin
        val local = hello(intent)
        val fields = PairingStartRequest(
            syncSpaceId = origin.binding.syncSpaceId,
            initiatorDeviceId = origin.deviceId,
            initiatorDisplayName = local.name,
            initiatorPlatform = "ANDROID",
            initiatorEphemeralPublicKey = SyncPairing.encodePublicKeySpki(local.ephemeral.public),
            initiatorStaticPublicKey = local.publicKey,
            initiatorPort = local.port,
            nonce = UUID.randomUUID().toString().replace("-", ""),
            timestamp = System.currentTimeMillis(),
            signature = "",
        )
        val signature = keys.signBase64(origin.deviceId, SyncPairing.pairingStartInitiatorPayload(fields))
        return PairingOffer(local, fields.copy(signature = signature))
    }

    /** 应答端只接受签名保护的真实业务端口；临时 TCP 源端口不参与握手。 */
    internal suspend fun accept(intent: PairingIntent, request: PairingStartRequest, host: String): PairingAnswer {
        val origin = intent.origin
        validateStart(origin, request)
        val local = hello(intent)
        val response = answer(local, request)
        val session = ActivePairingSession(
            sessionId = response.sessionId, localAccountId = origin.binding.localAccountId,
            syncSpaceId = response.syncSpaceId, role = "RESPONDER",
            remoteDeviceId = request.initiatorDeviceId, remoteDisplayName = request.initiatorDisplayName,
            remotePlatform = request.initiatorPlatform, remoteStaticPublicKey = request.initiatorStaticPublicKey,
            remoteFingerprint = response.initiatorFingerprint, localFingerprint = response.responderFingerprint,
            sasCode = response.sasCode, status = "WAITING_CONFIRMATION", localConfirmed = false, remoteConfirmed = false,
            expiresAt = response.expiresAt, remoteHost = host, remotePort = request.initiatorPort,
            sessionKeyBase64 = sessionKey(local, request.initiatorEphemeralPublicKey, response.sasCode),
        )
        return PairingAnswer(session, response)
    }

    /** 跨空间时保留 Android 既有 OWNER 及显式加入模式判定。 */
    private suspend fun validateStart(origin: PairingOrigin, request: PairingStartRequest) {
        require(request.protocolVersion == SYNC_PROTOCOL_VERSION) { "Pairing protocol version mismatch" }
        require(freshPairingTime(request.timestamp)) { "Pairing request expired: clock skew too large" }
        require(request.initiatorPort in PAIRING_LISTENER_PORTS) { "Invalid initiator listening port" }
        val key = SyncPairing.decodePublicKeySpki(request.initiatorStaticPublicKey)
        require(SyncPairing.verifySignature(key, SyncPairing.pairingStartInitiatorPayload(request), request.signature)) {
            "Initiator signature verification failed"
        }
        val space = origin.binding.syncSpaceId
        if (request.syncSpaceId == space || request.mode in setOf("MATCH_OR_JOIN", "JOIN_TARGET")) return
        val owner = ledger.getAuthLedger(space).objects.lastOrNull()?.ownerDeviceId
        require(owner == origin.deviceId) { "Sync Space mismatch: local is $space, remote requested ${request.syncSpaceId}" }
    }

    /** 先计算 SAS，再对携带 SAS 的响应签名。 */
    private fun answer(local: PairingHello, request: PairingStartRequest): PairingStartResponse {
        val now = System.currentTimeMillis()
        val fields = PairingStartResponse(
            sessionId = UUID.randomUUID().toString(), syncSpaceId = local.origin.binding.syncSpaceId,
            responderDeviceId = local.origin.deviceId, responderDisplayName = local.name, responderPlatform = "ANDROID",
            responderEphemeralPublicKey = SyncPairing.encodePublicKeySpki(local.ephemeral.public),
            responderStaticPublicKey = local.publicKey, responderPort = local.port,
            nonce = UUID.randomUUID().toString().replace("-", ""), timestamp = now, sasCode = "",
            initiatorFingerprint = SyncPairing.deviceFingerprint(request.initiatorStaticPublicKey),
            responderFingerprint = SyncPairing.deviceFingerprint(local.publicKey),
            expiresAt = now + SESSION_EXPIRY_MS, signature = "",
        )
        val response = fields.copy(sasCode = transcriptSas(request, fields))
        val signature = keys.signBase64(local.origin.deviceId, SyncPairing.pairingStartResponderPayload(response))
        return response.copy(signature = signature)
    }

    /** 验证对端签名后从原始报文重算 SAS 和指纹，不信任对端传入的展示字段。 */
    internal fun finish(offer: PairingOffer, response: PairingStartResponse, host: String): ActivePairingSession {
        require(response.protocolVersion == SYNC_PROTOCOL_VERSION) { "Pairing protocol version mismatch" }
        require(response.responderPort in PAIRING_LISTENER_PORTS) { "Peer returned an invalid TLS listener port" }
        val key = SyncPairing.decodePublicKeySpki(response.responderStaticPublicKey)
        require(SyncPairing.verifySignature(key, SyncPairing.pairingStartResponderPayload(response), response.signature)) {
            "Responder signature verification failed during pairing"
        }
        val sas = transcriptSas(offer.request, response)
        require(sas == response.sasCode) { "SAS code mismatch" }
        return ActivePairingSession(
            sessionId = response.sessionId, localAccountId = offer.local.origin.binding.localAccountId,
            syncSpaceId = response.syncSpaceId, role = "INITIATOR",
            remoteDeviceId = response.responderDeviceId, remoteDisplayName = response.responderDisplayName,
            remotePlatform = response.responderPlatform, remoteStaticPublicKey = response.responderStaticPublicKey,
            remoteFingerprint = SyncPairing.deviceFingerprint(response.responderStaticPublicKey),
            localFingerprint = SyncPairing.deviceFingerprint(offer.local.publicKey),
            sasCode = sas, status = "WAITING_CONFIRMATION", localConfirmed = false, remoteConfirmed = false,
            expiresAt = response.expiresAt, remoteHost = host, remotePort = response.responderPort,
            sessionKeyBase64 = sessionKey(offer.local, response.responderEphemeralPublicKey, sas),
        )
    }

    /** 双端按相同顺序重建两条 Hello，空间加入时两条消息的空间 ID 可以不同。 */
    private fun transcriptSas(request: PairingStartRequest, response: PairingStartResponse): String {
        val initiator = SyncHandshakeHello(
            protocolVersion = request.protocolVersion, syncSpaceId = request.syncSpaceId,
            deviceId = request.initiatorDeviceId, ephemeralPublicKey = request.initiatorEphemeralPublicKey, nonce = request.nonce,
        )
        val responder = SyncHandshakeHello(
            protocolVersion = response.protocolVersion, syncSpaceId = response.syncSpaceId,
            deviceId = response.responderDeviceId, ephemeralPublicKey = response.responderEphemeralPublicKey, nonce = response.nonce,
        )
        val identities = listOf(request.initiatorStaticPublicKey, response.responderStaticPublicKey)
        return SyncPairing.sasCode(SyncHandshakeTranscript(initiator, responder, identities))
    }

    /** 派生失败直接拒绝会话，不保留缺失密钥的半成品。 */
    private fun sessionKey(local: PairingHello, remote: String, sas: String): String {
        val secret = SyncPairing.computeSharedSecret(local.ephemeral.private, SyncPairing.decodePublicKeySpki(remote))
        val info = SyncPairing.PAIRING_HKDF_INFO_SESSION_KEY.toByteArray(Charsets.UTF_8)
        return SyncPairing.encodeBase64(SyncPairing.hkdfSha256(secret, sas.toByteArray(Charsets.UTF_8), info))
    }
}
