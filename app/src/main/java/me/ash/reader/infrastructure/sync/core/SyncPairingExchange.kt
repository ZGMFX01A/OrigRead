package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 负责需要对端凭据的交互；网络期间不持有会话状态锁或 Room 事务。 */
class SyncPairingExchange @Inject constructor(
    private val peer: SyncPairingPeer,
    private val signatures: SyncPairingSignatures,
    private val trust: SyncPairingTrust,
) {
    internal suspend fun start(target: PairingTarget, offer: PairingOffer): PairingStartResponse =
        peer.start(target, offer.request)

    internal fun receipt(session: ActivePairingSession, origin: PairingOrigin): PairingConfirmResponse =
        signatures.receipt(session, origin.deviceId)

    /** 本机终态先落在会话表，发送通知只影响对端是否能及时退出核对。 */
    internal suspend fun cancel(attempt: PairingAttempt, reason: String) {
        val request = signatures.cancel(attempt.session.sessionId, attempt.origin.deviceId, reason)
        peer.cancel(attempt.session, request)
    }

    /** 手动重试与后台轮询串行；迟到的回包不能覆盖先到达的已认证终态。 */
    internal suspend fun confirm(attempt: PairingAttempt, sessions: SyncPairingSessions): ActivePairingSession =
        attempt.confirmation.withLock {
            val session = sessions.locked(attempt) { it }
            if (!session.pending) return@withLock session
            // 若对端先确认且本机是 OWNER，须在通知对端拉取 AUTH 之前写入其授权。
            // 不依赖对端的下一轮查询恰好先到达。
            if (session.remoteConfirmed && !session.ownerGrantCommitted && trust.isOwner(attempt)) {
                val authorized = authorize(attempt, sessions)
                if (!authorized.pending) return@withLock authorized
            }
            val response = peer.confirm(session, signatures.confirm(session, attempt.origin.deviceId))
            verifyPairingReceipt(session, response)
            val next = sessions.locked(attempt) { current ->
                if (!current.pending) current else sessions.save(attempt, current.applyPairingReceipt(response))
            }
            if (next.pending && response.status == "CONFIRMED") authorize(attempt, sessions, peerAcknowledged = true) else next
        }

    /** 入站回调与出站响应只允许一次授权提交；拉取期间仍可接受对端取消。 */
    internal suspend fun authorize(
        attempt: PairingAttempt,
        sessions: SyncPairingSessions,
        peerAcknowledged: Boolean = false,
    ): ActivePairingSession =
        attempt.authorization.withLock {
            val current = sessions.locked(attempt) { it }
            if (!current.pending || current.ownerGrantCommitted) return@withLock current
            val owner = trust.isOwner(attempt)
            val objects = if (owner) emptyList()
                else peer.authorization(current, attempt.origin.deviceId)
            sessions.locked(attempt) { latest ->
                if (!latest.pending || latest.ownerGrantCommitted) return@locked latest
                // 已开始的本地事务必须与本地成功发布一起收尾，不能在提交后因 UI 取消丢失结果。
                withContext(NonCancellable) {
                    val committed = latest.afterLocalCommit(owner && !peerAcknowledged)
                    trust.commit(attempt, objects) { sessions.save(attempt, committed) }
                    committed
                }
            }
        }
}


/** OWNER 未收到签名回执时只完成了本地授权，不代表对端已经导入授权历史。 */
internal fun ActivePairingSession.afterLocalCommit(awaitPeer: Boolean): ActivePairingSession =
    if (awaitPeer) copy(status = "WAITING_PEER", ownerGrantCommitted = true, failureMessage = null)
    else copy(status = "CONFIRMED", failureMessage = null)

/** 只有签名成功回执能将本地已授权的等待会话推进为成功，拒绝和过期保留对端诊断。 */
internal fun ActivePairingSession.applyPairingReceipt(response: PairingConfirmResponse): ActivePairingSession =
    when (response.status) {
        "CONFIRMED" -> copy(
            remoteConfirmed = true, status = if (ownerGrantCommitted) "CONFIRMED" else "WAITING_PEER",
            failureMessage = response.message,
        )
        "WAITING_PEER" -> copy(status = "WAITING_PEER", failureMessage = response.message?.let { pairingFailure(it) })
        else -> ended(response.status, response.message ?: response.status)
    }
