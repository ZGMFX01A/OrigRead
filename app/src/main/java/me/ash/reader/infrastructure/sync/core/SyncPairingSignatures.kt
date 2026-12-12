package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject

/** 双端握手、确认及取消沿用相同的时钟容差。 */
private const val MAX_CLOCK_SKEW_MS = 120_000L

/** 以时间窗口检查外部时间戳，避免绝对值减法溢出。 */
internal fun freshPairingTime(timestamp: Long, now: Long = System.currentTimeMillis()): Boolean =
    timestamp in (now - MAX_CLOCK_SKEW_MS)..(now + MAX_CLOCK_SKEW_MS)

/** 取消允许一次有效变更及认证后的幂等重放。 */
internal enum class PairingCancelTransition {
    /** 等待中的会话允许取消。 */
    APPLY,
    /** 有效签名重放不再改变已取消状态。 */
    IDEMPOTENT,
    /** 交互窗口已结束，不能再取消。 */
    EXPIRED,
}

/** 取消的终态约束独立于本次请求的身份校验。 */
internal fun pairingCancelTransition(status: String, expiresAt: Long, now: Long): PairingCancelTransition {
    if (status == "CANCELLED") return PairingCancelTransition.IDEMPOTENT
    require(status in setOf("WAITING_CONFIRMATION", "WAITING_PEER")) {
        "PAIRING_SESSION_TERMINAL: pairing session can no longer be cancelled"
    }
    return if (expiresAt <= now) PairingCancelTransition.EXPIRED else PairingCancelTransition.APPLY
}

/** 拒绝单个请求不表示用户已拒绝配对；只有验签通过才允许生成新快照。 */
internal data class PairingDecision(val next: ActivePairingSession, val error: String? = null)

// 会话 ID、空间、设备和时钟必须共同匹配，才允许使用本次请求继续验签。
private fun ActivePairingSession.accepts(request: PairingConfirmRequest): Boolean =
    request.sessionId == sessionId && request.syncSpaceId == syncSpaceId &&
        request.deviceId == remoteDeviceId && freshPairingTime(request.timestamp)

/** 所有确认入口先验证会话、设备、时间、原始报文签名，再解释用户选择和 SAS。 */
internal fun inspectConfirmation(session: ActivePairingSession, request: PairingConfirmRequest): PairingDecision {
    if (!session.accepts(request)) return PairingDecision(session, "Pairing confirmation identity or timestamp is invalid")
    val key = SyncPairing.decodePublicKeySpki(session.remoteStaticPublicKey)
    if (!SyncPairing.verifySignature(key, SyncPairing.pairingConfirmPayload(request), request.signature)) {
        return PairingDecision(session, "Confirm signature verification failed")
    }
    val refusal = when {
        session.sasCode != request.sasCode -> "SAS code mismatch"
        !request.confirmed -> "Peer rejected pairing"
        else -> null
    }
    if (!session.pending) return PairingDecision(session, refusal)
    if (refusal != null) return PairingDecision(session.ended("REJECTED", refusal), refusal)
    if (session.ownerGrantCommitted) return PairingDecision(session)
    return PairingDecision(session.copy(remoteConfirmed = true, failureMessage = null))
}

// 已落地的授权只能由撤销操作解除，取消或拒绝不可误报本机已移除授权。
internal fun ActivePairingSession.pairingFailure(reason: String): String =
    if (ownerGrantCommitted) "本机已授权，对端尚未完成配对：$reason。如需移除访问权限，请撤销设备授权。" else reason

/** 已认证拒绝、取消和对端过期均清除双方确认标记。 */
internal fun ActivePairingSession.ended(status: String, reason: String?): ActivePairingSession =
    copy(
        status = status, localConfirmed = false, remoteConfirmed = false,
        failureMessage = if (ownerGrantCommitted) pairingFailure(reason ?: status) else reason,
    )

/** 首次成功与成功重放通过相同签名路径签出新时间戳，不再次触发授权提交。 */
internal fun pairingReceipt(
    session: ActivePairingSession,
    now: Long,
    sign: (ByteArray) -> String,
): PairingConfirmResponse {
    // 返回给对方的是本机是否已经提交；本机界面继续等待对方自己的签名完成回执。
    val status = when {
        !session.pending -> session.status
        session.ownerGrantCommitted -> "CONFIRMED"
        else -> "WAITING_PEER"
    }
    if (status != "CONFIRMED" && status != "WAITING_PEER") {
        return PairingConfirmResponse(session.sessionId, status, session.failureMessage)
    }
    val payload = SyncPairing.pairingConfirmResponsePayload(session.sessionId, status, now)
    return PairingConfirmResponse(
        sessionId = session.sessionId, status = status, timestamp = now,
        signature = sign(payload), message = session.failureMessage.takeUnless { session.ownerGrantCommitted },
    )
}

/** 旧版对端经固定公钥 TLS 返回拒绝、过期或取消；等待和完成必须另验响应签名。 */
internal fun verifyPairingReceipt(session: ActivePairingSession, response: PairingConfirmResponse) {
    require(response.sessionId == session.sessionId) { "Pairing response session ID does not match" }
    if (response.status in setOf("REJECTED", "EXPIRED", "CANCELLED")) return
    require(response.status in setOf("CONFIRMED", "WAITING_PEER")) { "Unknown pairing response status: ${response.status}" }
    require(freshPairingTime(response.timestamp)) { "Pairing response timestamp is expired" }
    val payload = SyncPairing.pairingConfirmResponsePayload(response.sessionId, response.status, response.timestamp)
    val key = SyncPairing.decodePublicKeySpki(session.remoteStaticPublicKey)
    require(!response.signature.isNullOrBlank() && SyncPairing.verifySignature(key, payload, response.signature)) {
        "Pairing response signature verification failed"
    }
}

/** 即使已取消也先对重复请求验签。 */
internal fun verifyPairingCancellation(session: ActivePairingSession, request: PairingCancelRequest) {
    require(request.deviceId == session.remoteDeviceId && freshPairingTime(request.timestamp) &&
        request.reason.isNotBlank() && request.signature.isNotBlank()
    ) { "AUTH_FAILED: cancel request identity or timestamp is invalid" }
    val key = SyncPairing.decodePublicKeySpki(session.remoteStaticPublicKey)
    require(SyncPairing.verifySignature(key, SyncPairing.pairingCancelPayload(request), request.signature)) {
        "AUTH_FAILED: cancel request signature verification failed"
    }
}

/** 所有签名均使用握手发起时的安装密钥。 */
class SyncPairingSignatures @Inject constructor(private val keys: SyncDeviceSigningKeyStore) {
    /** 重放和等待均重新签出本次回执。 */
    internal fun receipt(session: ActivePairingSession, device: String): PairingConfirmResponse =
        pairingReceipt(session, System.currentTimeMillis()) { keys.signBase64(device, it) }

    /** 首次确认与轮询构造同一签名请求。 */
    internal fun confirm(session: ActivePairingSession, device: String): PairingConfirmRequest {
        val request = PairingConfirmRequest(
            sessionId = session.sessionId, syncSpaceId = session.syncSpaceId, deviceId = device,
            sasCode = session.sasCode, confirmed = true, timestamp = System.currentTimeMillis(), signature = "",
        )
        return request.copy(signature = keys.signBase64(device, SyncPairing.pairingConfirmPayload(request)))
    }

    /** 取消签名覆盖设备、会话及用户选择的原因。 */
    internal fun cancel(id: String, device: String, reason: String): PairingCancelRequest {
        val request = PairingCancelRequest(
            sessionId = id, deviceId = device, reason = reason, timestamp = System.currentTimeMillis(),
        )
        return request.copy(signature = keys.signBase64(device, SyncPairing.pairingCancelPayload(request)))
    }
}
