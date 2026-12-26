package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import me.ash.reader.infrastructure.di.ApplicationScope

@Serializable
data class ActivePairingSession(
    val sessionId: String,
    val localAccountId: Int,
    val syncSpaceId: String,
    val role: String, // "INITIATOR" or "RESPONDER"
    val remoteDeviceId: String,
    val remoteDisplayName: String,
    val remotePlatform: String,
    val remoteStaticPublicKey: String,
    val remoteFingerprint: String,
    val localFingerprint: String,
    val sasCode: String,
    val status: String,
    val localConfirmed: Boolean,
    val remoteConfirmed: Boolean,
    val expiresAt: Long,
    val remoteHost: String? = null,
    val remotePort: Int? = null,
    val sessionKeyBase64: String? = null,
    val failureMessage: String? = null,
    /** 仅本机使用，OWNER 已授予访问 AUTH 的权限但尚未收到对端导入回执。 */
    @Transient val ownerGrantCommitted: Boolean = false,
)

/** 只有等待中的会话可以超时或继续确认。 */
internal val ActivePairingSession.pending: Boolean
    get() = status == "WAITING_CONFIRMATION" || status == "WAITING_PEER"

// 每次启动都产生新对象，重用相同端口也不能接收上一轮握手。
internal class PairingListener(val port: Int) {
    init { require(port in PAIRING_LISTENER_PORTS) { "Local TLS listener port is invalid" } }
}

internal data class PairingIntent(val origin: PairingOrigin, val listener: PairingListener) {
    /** 同端口重启、同 ID 切回都必须视为旧意图失效。 */
    fun matches(active: PairingListener?, account: Int, generation: Long): Boolean =
        active === listener && origin.binding.localAccountId == account && origin.accountGeneration == generation
}

/** 账户和并发控制均为本机状态，不参与任何序列化。 */
internal class PairingAttempt(val intent: PairingIntent, initial: ActivePairingSession) {
    val origin get() = intent.origin
    val confirmation = Mutex()
    val authorization = Mutex()
    @Volatile var session = initial
    var poll: Job? = null
}

/** 在单一临界区中发布不可变会话快照；网络请求在锁外运行。 */
@Singleton
class SyncPairingSessions @Inject constructor(
    private val accounts: SyncPairingAccountBinding,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private val sessions = linkedMapOf<String, PairingAttempt>()
    private val mutex = Mutex()
    private val published = MutableStateFlow<List<ActivePairingSession>>(emptyList())
    internal val active = published.asStateFlow()
    @Volatile private var listener: PairingListener? = null

    init {
        // 切换账户时，即使短时间内切回原账号，也要清理旧选择下的轮询。
        scope.launch { accounts.selection.collect { discardStale() } }
    }

    /** 只有生命周期所有者可以登记监听端口，配对本身无权启动服务。 */
    internal fun opened(port: Int) {
        listener = PairingListener(port)
    }

    /** 先终止新请求准入，再等待在途轮询结束，防止旧请求跨代次落地。 */
    internal suspend fun stop() {
        listener = null
        // 用户关闭意图已经生效，退出前必须等旧轮询真正释放。
        withContext(NonCancellable) { discardStale() }
    }

    internal fun accountId(): Int = accounts.accountId()

    /** 读取真实监听代次，再绑定账号、空间和安装身份。 */
    internal suspend fun begin(accountId: Int): PairingIntent {
        val current = checkNotNull(listener) { "LAN_DISABLED: Local TLS listener is not running" }
        val intent = PairingIntent(accounts.capture(accountId), current)
        requireCurrent(intent)
        return intent
    }

    /** 迟到的展示结果也需要匹配启动时的账号选择和监听代次。 */
    internal fun current(intent: PairingIntent): Boolean =
        intent.matches(listener, accounts.accountId(), accounts.selection.value.generation)

    /** 手动探测、握手返回和事务提交都必须属于同一个监听与账号选择。 */
    internal fun requireCurrent(intent: PairingIntent) {
        check(current(intent)) { "Pairing account or LAN listener changed" }
    }

    /** 阻止过期探测重新启用已暂停、删除或换过空间的端点。 */
    internal suspend fun requireOrigin(intent: PairingIntent) {
        accounts.requireOrigin(intent.origin)
        requireCurrent(intent)
    }

    /** 原绑定仍有效时才发布握手，已登记 ID 不能被另一个握手覆盖。 */
    internal suspend fun add(attempt: PairingAttempt) = mutex.withLock {
        requireOrigin(attempt.intent)
        val id = attempt.session.sessionId
        check(id !in sessions) { "Pairing session already exists" }
        sessions[id] = attempt
        publish()
    }

    /** 当前账户以外的查询和远端回调均不可见；使用对外快照避免读取可变控制对象。 */
    internal fun snapshot(id: String): ActivePairingSession? {
        val account = accounts.accountId()
        return active.value.find { it.sessionId == id && it.localAccountId == account }?.effective()
    }

    /** 网络调用取得会话句柄，稍后按对象身份复核，不能只依赖可跨代复用的 ID。 */
    internal suspend fun find(id: String): PairingAttempt? = mutex.withLock {
        sessions[id]?.takeIf { current(it.intent) }
    }

    /** 确认、拒绝、取消、授权提交按相同顺序更新，仅待确认态检查原绑定。 */
    internal suspend fun <T> locked(attempt: PairingAttempt, action: suspend (ActivePairingSession) -> T): T =
        mutex.withLock {
            val current = attempt.session
            check(sessions[current.sessionId] === attempt && accounts.accountId() == current.localAccountId) {
                "Pairing session is no longer current"
            }
            val effective = current.effective()
            if (effective !== current) save(attempt, effective)
            requireCurrent(attempt.intent)
            if (effective.pending) accounts.requireOrigin(attempt.origin)
            action(effective)
        }

    /** 调用方持有状态锁；写入后一次性发布所有会话，终态不再参与轮询。 */
    internal fun save(attempt: PairingAttempt, next: ActivePairingSession): ActivePairingSession {
        attempt.session = next
        publish()
        return next
    }

    /** 失败只属于原会话；切换、删除或取消后的迟到失败不写回当前账户。 */
    internal suspend fun failure(
        attempt: PairingAttempt,
        error: Exception,
        waiting: Boolean = false,
    ): ActivePairingSession = mutex.withLock {
        val current = attempt.session
        if (sessions[current.sessionId] !== attempt || current.localAccountId != accounts.accountId()) {
            throw CancellationException("Pairing context changed", error)
        }
        if (current.status == "CONFIRMED") {
            // 持久提交不可撤销；通知或缓存发布失败仍需可见。
            val message = "配对信任已保存，但后续处理失败：${error.message ?: error.javaClass.simpleName}"
            return@withLock save(attempt, current.copy(failureMessage = message))
        }
        if (!current.pending) return@withLock current
        val status = if (waiting) "WAITING_PEER" else current.status
        val message = error.message ?: error.javaClass.simpleName
        save(attempt, current.copy(status = status, failureMessage = current.pairingFailure(message)).effective())
    }

    /** 手动重试和自动查询共享唯一轮询任务。 */
    internal suspend fun startPolling(attempt: PairingAttempt, action: suspend () -> Unit) = locked(attempt) {
        if (it.status == "WAITING_PEER" && attempt.poll?.isActive != true) {
            attempt.poll = scope.launch(Dispatchers.IO) { action() }
        }
    }

    /** 监听停止或切换账户时先切断可见性，再取消并等待轮询释放网络资源。 */
    private suspend fun discardStale() {
        val jobs = mutex.withLock {
            val generation = accounts.selection.value.generation
            val stale = sessions.values.filter { it.intent.listener !== listener || it.origin.accountGeneration != generation }
            stale.forEach { sessions.remove(it.session.sessionId) }
            publish()
            stale.mapNotNull { it.poll }
        }
        jobs.forEach { it.cancelAndJoin() }
    }

    /** 最近发起的会话优先，不能让旧错误覆盖之后的新配对。 */
    private fun publish() {
        published.value = sessions.values.map { it.session.effective() }.asReversed()
    }

    /** 已完成的会话即使重放时超过交互窗口，也仍可返回已签名的成功回执。 */
    private fun ActivePairingSession.effective(): ActivePairingSession =
        if (pending && expiresAt <= System.currentTimeMillis()) {
            ended("EXPIRED", "Pairing session expired")
        } else this
}


/** 会话按创建时间倒序。最近一个待确认会话优先；不能借用历史成功、错误或取消的状态。 */
internal fun SyncManagerState.withPairingSessions(sessions: List<ActivePairingSession>): SyncManagerState {
    val selected = sessions.firstOrNull { it.pending } ?: sessions.firstOrNull()
    val visible = selected?.takeIf { it.pending || it.status == "CONFIRMED" }
    val status = when {
        selected?.pending == true -> SyncStatusPhase.WAITING_CONFIRMATION
        selected?.status == "CONFIRMED" -> SyncStatusPhase.COMPLETED
        else -> phaseWithoutPairing()
    }
    val error = if (selected != null || activePairingSession != null) selected?.failureMessage else lastError
    return copy(activePairingSession = visible, phase = status, lastError = error)
}

/** 没有活动会话时把被配对打断的扫描阶段交还扫描者；其余在途操作保留自己的进度。 */
private fun SyncManagerState.phaseWithoutPairing(): SyncStatusPhase = when {
    isDiscovering && (phase == SyncStatusPhase.PAIRING || phase == SyncStatusPhase.WAITING_CONFIRMATION) ->
        SyncStatusPhase.DISCOVERING
    isSyncing || isDiscovering -> phase
    else -> SyncStatusPhase.IDLE
}
