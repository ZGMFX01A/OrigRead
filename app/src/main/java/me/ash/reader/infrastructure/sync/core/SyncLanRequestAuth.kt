package me.ash.reader.infrastructure.sync.core

import java.net.URI
import javax.inject.Inject
import javax.inject.Singleton

/** 两端的挑战与请求使用相同的 URL 安全 nonce 约束。 */
internal val LAN_NONCE = Regex("^[A-Za-z0-9._~-]{16,128}$")
/** 请求体承诺和正文寻址都使用小写十六进制摘要。 */
internal val LAN_BLOB_HASH = Regex("^[0-9a-f]{64}$")

/** 本次请求的验签证据，读取正文后不能换成空间中的另一把密钥。 */
internal data class LanAdmission(
    val space: String, val identity: SyncConfirmedIdentity,
    val timestamp: String, val nonce: String, val digest: String,
) {
    val key = "$space\u0000${identity.deviceId}"

    /** 头部认证和字节读取结束都检查有效期，慢上传不能绕开现有窗口。 */
    fun requireFresh(now: Long) {
        val skew = SyncHttpAuthCanonicalizer.MAX_CLOCK_SKEW_MS
        val sent = timestamp.toLongOrNull()
        check(sent != null && sent in (now - skew)..(now + skew)) { "REQUEST_EXPIRED" }
    }
}

/** 一次验签绑定正文承诺，读取后只核对字节、授权和重放。 */
@Singleton
class SyncLanRequestAuth @Inject constructor(
    private val keys: SyncDeviceSigningKeyStore,
    private val ledger: AndroidSyncAuthLedgerService,
    private val peers: SyncRemoteApplyCoordinator,
) {
    private val nonces = SyncHttpAuthCanonicalizer.NonceCache()
    private val slots = SyncLanPeerAdmission()

    /** 每次准入仍校验持久记录和当前 AUTH，过期缓存不能提供许可。 */
    internal fun register(space: String, device: String, key: SyncPeerKey) = peers.registerPeer(space, device, key)

    /** 身份、时间戳和签名验证全部通过后再占用对应设备的读取名额。 */
    internal suspend fun admit(request: SyncHttpRequest): LanAdmission {
        val segments = URI.create(request.target).path.split('/').filter(String::isNotBlank)
        check(segments.size >= 3 && segments[0] == "v1" && segments[1] == "spaces") { "UNKNOWN_ROUTE" }
        requireSyncCompatibilityHeader(request.headers[SYNC_COMPATIBILITY_HEADER])
        val space = segments[2]
        val device = request.required(SyncHttpAuthCanonicalizer.HEADER_DEVICE_ID)
        val peer = checkNotNull(peers.trustedPeer(space, device)) { "AUTH_FAILED" }
        val identity = SyncConfirmedIdentity(device, peer.publicKeySpkiBase64)
        check(peer.status == "ACTIVE" && ledger.isPairedMember(space, identity)) { "AUTH_REVOKED" }
        val evidence = LanAdmission(
            space = space, identity = identity, timestamp = request.required(SyncHttpAuthCanonicalizer.HEADER_TIMESTAMP),
            nonce = request.required(SyncHttpAuthCanonicalizer.HEADER_NONCE), digest = request.required("x-sync-body-sha256"),
        )
        verifyHeaders(request, evidence)
        check(slots.acquire(evidence.key)) { "OVERLOADED: Peer concurrent request limit reached" }
        return evidence
    }

    /** 签名使用原始目标字符串，保留路径编码和查询顺序。 */
    private fun verifyHeaders(request: SyncHttpRequest, ticket: LanAdmission) {
        ticket.requireFresh(System.currentTimeMillis())
        check(LAN_NONCE.matches(ticket.nonce) && LAN_BLOB_HASH.matches(ticket.digest)) { "AUTH_FAILED" }
        val material = SyncHttpAuthCanonicalizer.canonicalSigningMaterial(
            method = request.method, path = request.target, timestamp = ticket.timestamp,
            nonce = ticket.nonce, bodySha256 = ticket.digest,
        )
        val signature = request.required(SyncHttpAuthCanonicalizer.HEADER_SIGNATURE)
        check(keys.verifyBase64(ticket.identity.publicKeySpkiBase64, material.toByteArray(), signature)) { "INVALID_SIGNATURE" }
    }

    /** 读取正文时可能已提交撤销或换钥；只在字节与授权均有效时正式消费 nonce。 */
    internal suspend fun complete(request: SyncHttpRequest, ticket: LanAdmission): LanSpaceCall {
        val now = System.currentTimeMillis()
        ticket.requireFresh(now)
        if (ticket.digest != SyncHttpAuthCanonicalizer.sha256Hex(request.bodyBytes)) {
            throw LanRejection(401, "INVALID_SIGNATURE", "Request body differs from signed digest")
        }
        check(ledger.isPairedMember(ticket.space, ticket.identity)) { "AUTH_REVOKED" }
        if (!nonces.checkAndRecord("${ticket.key}\u0000${ticket.nonce}", now)) {
            throw LanRejection(401, "REPLAY_DETECTED", "Request nonce has already been used")
        }
        val uri = URI.create(request.target)
        return LanSpaceCall(
            space = ticket.space, peer = ticket.identity.deviceId, segments = uri.path.split('/').filter(String::isNotBlank),
            query = uri.query, request = request,
        )
    }

    internal fun release(ticket: LanAdmission) = slots.release(ticket.key)

    private fun SyncHttpRequest.required(name: String) = checkNotNull(headers[name]) { "AUTH_FAILED: missing $name" }
}
