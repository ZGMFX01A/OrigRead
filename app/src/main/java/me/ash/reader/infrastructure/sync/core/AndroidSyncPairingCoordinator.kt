package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/** 既有签名确认请求的轮询间隔，不增加额外重试轮次。 */
private const val POLL_INTERVAL_MS = 1_000L

/** 串联交互握手和双向确认。状态、签名、网络、授权和事务分别由对应模块持有。 */
@Singleton
class AndroidSyncPairingCoordinator @Inject constructor(
    private val sessions: SyncPairingSessions,
    private val handshake: SyncPairingHandshake,
    private val exchange: SyncPairingExchange,
) {
    val activeSessionsFlow: StateFlow<List<ActivePairingSession>> = sessions.active

    fun getSession(sessionId: String): ActivePairingSession? = sessions.snapshot(sessionId)

    /** 监听完成后由管理器登记真实端口；不会由握手自行创建。 */
    internal fun opened(port: Int) = sessions.opened(port)

    /** 在 LAN 监听器释放前停止该代次的会话。 */
    suspend fun stop() = sessions.stop()

    /** 仅使用经过签名确认的业务端口，绝不信任临时 TCP 源端口。 */
    suspend fun handleStartRequest(
        request: PairingStartRequest,
        remoteHost: String,
        @Suppress("UNUSED_PARAMETER") remotePort: Int,
    ): PairingStartResponse {
        val intent = sessions.begin(sessions.accountId())
        val answer = handshake.accept(intent, request, remoteHost)
        sessions.add(PairingAttempt(intent, answer.session))
        return answer.response
    }

    internal suspend fun begin(account: Int): PairingIntent = sessions.begin(account)
    internal fun current(intent: PairingIntent): Boolean = sessions.current(intent)

    /** 发起时固定本地账户，返回后核对原绑定再显示 SAS。 */
    suspend fun initiatePairing(targetHost: String, targetPort: Int): ActivePairingSession =
        initiate(PairingTarget(targetHost, targetPort), sessions.begin(sessions.accountId()))

    /** 手填地址的探测与自动配对共用同一代次，防止跨账户重启握手。 */
    internal suspend fun initiate(target: PairingTarget, intent: PairingIntent): ActivePairingSession =
        withContext(Dispatchers.IO) {
            sessions.requireOrigin(intent)
            val offer = handshake.offer(intent)
            sessions.requireCurrent(intent)
            val response = exchange.start(target, offer)
            val session = handshake.finish(offer, response, target.host)
            sessions.add(PairingAttempt(intent, session))
            session
        }

    /** 未认证请求不能触发拒绝；已成功会话的合法重放只签回执，不再写入授权。 */
    suspend fun handleConfirmRequest(request: PairingConfirmRequest): PairingConfirmResponse {
        val attempt = sessions.find(request.sessionId)
            ?: return PairingConfirmResponse(request.sessionId, "EXPIRED", "Pairing session not found")
        val decision = sessions.locked(attempt) { current ->
            val result = inspectConfirmation(current, request)
            if (result.next !== current) sessions.save(attempt, result.next)
            result
        }
        decision.error?.let { return PairingConfirmResponse(request.sessionId, "REJECTED", it) }
        val next = decision.next
        if (!next.pending || !next.localConfirmed) return exchange.receipt(next, attempt.origin)
        val result = try {
            exchange.authorize(attempt, sessions)
        } catch (error: Exception) {
            // OWNER 尚未写入授权时双方仍需继续握手；返回签名等待状态并报告真实错误。
            if (error is CancellationException) throw error
            sessions.failure(attempt, error, waiting = true)
        }
        // OWNER 先确认或同时确认也必须收到对端的完成回执，不能仅依赖授权已入库。
        if (result.ownerGrantCommitted && result.pending) sessions.startPolling(attempt) { poll(attempt) }
        return exchange.receipt(result, attempt.origin)
    }

    /** 只有核对过同一 SAS 的本机用户才允许发出确认，终态重试不再发包。 */
    suspend fun confirmSession(sessionId: String): ActivePairingSession = withContext(Dispatchers.IO) {
        val attempt = sessions.find(sessionId) ?: error("Pairing session not found")
        val current = sessions.locked(attempt) { session ->
            check(session.status != "EXPIRED") { "Pairing session has expired" }
            if (!session.pending) session else sessions.save(attempt, session.copy(localConfirmed = true, failureMessage = null))
        }
        if (!current.pending) return@withContext current
        val result = try {
            exchange.confirm(attempt, sessions)
        } catch (error: Exception) {
            // 已先到达的成功回调高于迟到的网络错误；其余错误仍由前台处理。
            if (error is CancellationException) throw error
            val latest = sessions.failure(attempt, error)
            if (latest.status != "CONFIRMED") throw error
            latest
        }
        if (result.status == "WAITING_PEER") sessions.startPolling(attempt) { poll(attempt) }
        result
    }

    /** 只在已收到签名等待回执后轮询；失败保留原错误，取消立即退出。 */
    private suspend fun poll(attempt: PairingAttempt) {
        while (attempt.session.status == "WAITING_PEER") {
            val started = System.currentTimeMillis()
            try {
                exchange.confirm(attempt, sessions)
            } catch (error: Exception) {
                // 切换账户或停止 LAN 由会话所有者取消，此时不更新新页面。
                if (error is CancellationException) throw error
                sessions.failure(attempt, error)
            }
            if (attempt.session.status != "WAITING_PEER") return
            delay(POLL_INTERVAL_MS - (System.currentTimeMillis() - started))
        }
    }

    /** 合法重复取消仍返回成功，其他终态不得撤销。 */
    suspend fun handleCancelRequest(request: PairingCancelRequest) {
        val attempt = requireNotNull(sessions.find(request.sessionId)) { "PAIRING_SESSION_NOT_FOUND: pairing session does not exist" }
        sessions.locked(attempt) { session ->
            verifyPairingCancellation(session, request)
            when (pairingCancelTransition(session.status, session.expiresAt, System.currentTimeMillis())) {
                PairingCancelTransition.IDEMPOTENT -> Unit
                PairingCancelTransition.EXPIRED -> error("PAIRING_SESSION_EXPIRED: pairing session expired before cancellation")
                PairingCancelTransition.APPLY -> sessions.save(attempt, session.ended("CANCELLED", "对端已取消配对（${request.reason}）"))
            }
        }
    }

    /** 本机取消先结束会话，通知失败要保留本机终态及失败原因。 */
    suspend fun cancelSession(sessionId: String, reason: String = "USER_CANCELLED") = withContext(Dispatchers.IO) {
        val attempt = sessions.find(sessionId) ?: return@withContext
        val cancelled = sessions.locked(attempt) { session ->
            if (!session.pending) return@locked false
            sessions.save(attempt, session.ended("CANCELLED", null))
            true
        }
        if (!cancelled) return@withContext
        try {
            exchange.cancel(attempt, reason)
        } catch (error: Exception) {
            // 本机已取消，无权再恢复；保留对端未确认的详情。
            if (error is CancellationException) throw error
            sessions.locked(attempt) { session ->
                val message = "本机已取消配对，但未能通知对端：${error.message ?: error.javaClass.simpleName}"
                sessions.save(attempt, session.copy(failureMessage = message))
            }
            Unit
        }
    }

    /** 只公开展示字段，不泄露账户、静态私钥、会话密钥及本地并发句柄。 */
    fun getPublicStatus(sessionId: String): PublicPairingStatusDto? {
        val session = sessions.snapshot(sessionId) ?: return null
        val initiator = session.role == "INITIATOR"
        return PublicPairingStatusDto(
            sessionId = session.sessionId, syncSpaceId = session.syncSpaceId, role = session.role, status = session.status,
            peerDeviceId = session.remoteDeviceId, peerDisplayName = session.remoteDisplayName, peerPlatform = session.remotePlatform,
            sas = session.sasCode, sasCode = session.sasCode,
            initiatorFingerprint = if (initiator) session.localFingerprint else session.remoteFingerprint,
            responderFingerprint = if (initiator) session.remoteFingerprint else session.localFingerprint,
            expiresAt = session.expiresAt, isLocalConfirmed = session.localConfirmed, isPeerConfirmed = session.remoteConfirmed,
            targetHost = session.remoteHost, targetPort = session.remotePort,
        )
    }
}
