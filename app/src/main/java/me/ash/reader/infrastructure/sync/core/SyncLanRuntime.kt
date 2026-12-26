package me.ash.reader.infrastructure.sync.core

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield

/** 进程内唯一的 LAN 生命周期所有者。开关顺序、网络资源和远端暂停各有独立边界。 */
class SyncLanRuntime @Inject constructor(
    internal val monitor: LanNetworkMonitor,
    internal val listener: AndroidSyncLanSocketListener,
    internal val pairing: AndroidSyncPairingCoordinator,
) {
    @Inject lateinit var accounts: SyncManagerAccounts
    @Inject lateinit var registry: AndroidSyncEndpointRegistry
    @Inject lateinit var discovery: SyncLanDiscovery
    @Inject lateinit var advertisement: AndroidNsdAdvertisementProvider

    private val state get() = accounts.state
    private lateinit var scope: CoroutineScope
    private val intents = Mutex()
    private val lifecycle = Mutex()
    private val activeScans = ConcurrentHashMap.newKeySet<Job>()
    private var route: LanNetworkDiagnostics? = null
    private var opening: Job? = null
    private var reconnect: Job? = null

    /** 重复开启只等待已经登记的注册，只有创建它的请求能够因取消而回收它。 */
    private class Opening(val job: Job, val owner: Boolean)

    /** 网络回调只负责通知；进入锁后读取最新快照，旧通知不能把监听器切回旧网络。 */
    internal fun observe(owner: CoroutineScope) {
        scope = owner
        owner.launch {
            combine(monitor.diagnostics, monitor.appForeground) { _, _ -> Unit }.collect {
                lifecycle.withLock { reportFailure { reconcile() } }
            }
        }
    }

    /** 开关在调用线程排队，IO 线程持久化。等待系统注册回调时不占用锁，允许关闭打断启动。 */
    internal fun setEnabled(enabled: Boolean): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        val starting = intents.withLock {
            yield()
            reportFailure { changeIntent(enabled) }
        }
        if (starting != null) awaitOpening(starting)
    }

    /** 取消开启动作时收回尚在注册的本轮监听，不能关闭已经切换到的新网络。 */
    private suspend fun awaitOpening(request: Opening) {
        val starting = request.job
        if (!request.owner) return starting.join()
        withSyncRelease({
            if (starting.isActive) lifecycle.withLock {
                if (opening === starting && starting.isActive) stop(null)
            }
        }) { starting.join() }
    }

    /** 启停故障发布到前台，后续网络变化仍由同一观察者处理。 */
    private suspend fun reportFailure(action: suspend () -> Opening?): Opening? = try {
        action()
    } catch (error: Exception) {
        // 取消不是网络故障，不能吞掉上层的停止信号。
        if (error is CancellationException) throw error
        val failures = listOf<Throwable>(error) + error.suppressed.toList()
        val diagnostic = failures.joinToString("; ") { it.message ?: it.javaClass.simpleName }
        state.update { it.copy(lastError = diagnostic) }
        null
    }

    /** 持久关闭之后即使远端暂停被取消，也必须等本地监听和所有扫描退出。 */
    private suspend fun changeIntent(enabled: Boolean): Opening? {
        if (enabled) monitor.updateDiagnostics()
        lifecycle.withLock {
            accounts.preferences.requested = enabled
            state.update { it.copy(isLanRequested = enabled) }
            if (enabled) return reconcile()
            opening?.cancel()
        }
        withSyncRelease({ lifecycle.withLock { stopReconnect() } }) { closeAndPause() }
        return null
    }

    /** 先撤下配对和入站。即使本地释放失败，也要作废出站票据并用原会话请求暂停。 */
    private suspend fun closeAndPause() {
        val local = try {
            withSyncRelease({ lifecycle.withLock { closeInbound(null) } }) { pairing.stop() }
            null
        } catch (failure: Throwable) {
            // 不能因监听或广播注销失败跳过暂停，保留首个错误在两步完成后报告。
            failure
        }
        try {
            // 入口同步作废票据，后续远端请求仍在调用方的可取消上下文中。
            registry.pauseLanSnapshots()
        } catch (pause: Throwable) {
            // 取消优先传播，普通暂停故障附在原错误上；同一取消可能由两处等待共同抛出。
            if (local == null || local === pause) throw pause
            if (pause is CancellationException || pause !is Exception) {
                pause.addSuppressed(local)
                throw pause
            }
            local.addSuppressed(pause)
        }
        if (local != null) throw local
    }

    /** 手动扫描不要求预先打开本机广播；同一次点击若先开再扫，须先完成监听准入。 */
    internal suspend fun discover(timeoutMs: Long): List<AndroidSyncDiscoveredPeer> = scan(timeoutMs, manual = true)

    /** 两类扫描都归入本轮监听；只有手动扫描需要按用户点击的次序等待开关。 */
    private suspend fun scan(timeoutMs: Long, manual: Boolean): List<AndroidSyncDiscoveredPeer> = coroutineScope {
        val origin = accounts.currentScope()
        val scan = currentCoroutineContext().job
        val starting = if (manual) intents.withLock { admitScan(scan, manual) } else admitScan(scan, manual)
        try {
            starting?.join()
            discovery.scan(timeoutMs, manual, origin)
        } finally {
            activeScans.remove(scan)
        }
    }

    /** 关停后旧重连任务不能重新进入扫描；手动发现仍可在未开启广播时独立执行。 */
    private suspend fun admitScan(scan: Job, manual: Boolean): Job? = lifecycle.withLock {
        if (!manual && !state.value.isLanRequested) throw CancellationException("LAN sync was stopped")
        activeScans.add(scan)
        opening
    }

    /** 同地址换网也要重建监听。后台、失去本地网络和切换接口均使旧扫描失效。 */
    private suspend fun reconcile(): Opening? {
        val diagnostics = monitor.diagnostics.value
        val foreground = monitor.appForeground.value
        val next = diagnostics.route
        val changed = route != null && route != next
        route = next
        state.update { it.copy(networkDiagnostics = diagnostics) }
        val reason = when {
            !foreground -> "LAN listener paused while OrigRead is in the background"
            !diagnostics.isLocalNetworkAvailable -> diagnostics.diagnosticMessage
                ?: "LAN listener paused because local network is unavailable"
            else -> null
        }
        if (changed || reason != null) stop(reason)
        if (reason != null || !state.value.isLanRequested) return null
        val existing = opening
        return if (existing == null) Opening(start(), owner = true) else Opening(existing, owner = false)
    }

    /** 监听器和配对入口在同一临界区交接。系统广播异步完成，关停可以直接取消并等待它。 */
    private suspend fun start(): Job {
        accounts.loadDeviceIdentity()
        require(!state.value.deviceId.isNullOrBlank()) { "Sync Device Identity is not initialized" }
        currentCoroutineContext().ensureActive()
        val port = listener.start()
        try {
            pairing.opened(listener.tlsPort)
            val registration = scope.launch { advertise(port) }
            opening = registration
            return registration
        } catch (failure: Throwable) {
            // 监听已取得但启动未交接，先回收两个端口再保留原始故障。
            withSyncRelease({ listener.stop() }) { throw failure }
        }
    }

    /** 广播失败不影响手填地址直连，保留系统错误供诊断。取消时不发布已启动状态。 */
    private suspend fun advertise(port: Int) {
        val error = try {
            advertisement.register(port)
            null
        } catch (failure: Exception) {
            // NSD 与监听器分属两种能力；显示注册错误，不把取消伪装成注册失败。
            if (failure is CancellationException) throw failure
            "NSD advertisement registration failed: ${failure.message ?: failure.javaClass.simpleName}"
        }
        currentCoroutineContext().ensureActive()
        state.update { it.copy(isLanEnabled = true, lanPort = port, lastError = error) }
        reconnect = scope.launch { pollLan() }
    }

    /** 暂停监听不改变用户偏好，也不发起用户关闭才需要的远端快照暂停。 */
    private suspend fun stop(reason: String?) {
        withSyncRelease({ stopReconnect() }) {
            withSyncRelease({ closeInbound(reason) }) {
                if (opening != null) pairing.stop()
            }
        }
    }

    /** 网络切换或远端暂停结束后，等出站会话彻底释放再允许下一轮运行。 */
    private suspend fun stopReconnect() {
        reconnect?.cancelAndJoin()
        reconnect = null
    }

    /** 在生命周期锁内取走唯一入口，后续清理不会重复注销或再次关闭端口。 */
    private suspend fun closeInbound(reason: String?) {
        val active = opening
        opening = null
        val scans = activeScans.map { it }
        scans.forEach { it.cancel() }
        try {
            withSyncRelease({ scans.joinAll() }) {
                if (active != null) closeListener(active)
            }
        } finally {
            state.update { current ->
                val message = reason?.takeIf { active != null || current.networkDiagnostics?.isLocalNetworkAvailable == false }
                current.withoutListener(message)
            }
        }
    }

    /** 先等待注册归还所有权；即使注销失败也关闭两个监听端口。 */
    private suspend fun closeListener(active: Job) {
        withSyncRelease({ listener.stop() }) {
            active.cancelAndJoin()
            advertisement.unregister()
        }
    }

    /** 会话流在 IO 刷新身份时可能挂起，关闭端口就要同步撤下本轮配对码。 */
    private fun SyncManagerState.withoutListener(message: String?): SyncManagerState {
        val pairing = phase == SyncStatusPhase.PAIRING || phase == SyncStatusPhase.WAITING_CONFIRMATION
        return copy(
            isLanEnabled = false, lanPort = null, discoveredPeers = emptyList(), activePairingSession = null,
            phase = if (pairing) SyncStatusPhase.IDLE else phase, lastError = message ?: lastError,
        )
    }

    /** 自动重连独占退避状态；停止或换网后新轮次重新计算间隔。 */
    private suspend fun pollLan() {
        var retryMs = RECONNECT_INITIAL_MS
        while (currentCoroutineContext().isActive && state.value.isLanEnabled && state.value.isLanRequested) {
            val nextDelay = try {
                val interval = reconnectLanOnce()
                retryMs = RECONNECT_INITIAL_MS
                interval
            } catch (cancelled: CancellationException) {
                // 停止或换网取消不进入失败退避，等待所有者完成清理再重新发现。
                throw cancelled
            } catch (failure: Exception) {
                // 重连失败明确显示在诊断状态，使用原退避策略避免离线设备造成发现风暴。
                state.update { if (it.isSyncing) it else it.copy(lastError = failure.message ?: failure.javaClass.simpleName) }
                val delayMs = retryMs
                retryMs = minOf(RECONNECT_MAX_MS, retryMs * RECONNECT_FACTOR)
                delayMs
            }
            delay(nextDelay)
        }
    }

    /** 只有已信任设备才触发自动发现；积压和空闲沿用不同的轮询间隔。 */
    private suspend fun reconnectLanOnce(): Long {
        accounts.refreshTrustedDevices()
        if (state.value.trustedDevices.none { it.trustState == "TRUSTED" }) return RECONNECT_INTERVAL_MS
        scan(DEFAULT_DISCOVERY_MS, manual = false)
        currentCoroutineContext().ensureActive()
        if (!state.value.isLanRequested) return RECONNECT_INTERVAL_MS
        val summary = registry.syncLan()
        check(summary.completed) { "LAN automatic sync failed: ${summary.failedEndpointIds}" }
        return if (summary.moreWork) RECONNECT_INITIAL_MS else RECONNECT_INTERVAL_MS
    }

    private companion object {
        /** 离线退避按原倍率增长。 */
        const val RECONNECT_FACTOR = 2
        /** 积压续跑和首次失败的等待间隔。 */
        const val RECONNECT_INITIAL_MS = 5_000L
        /** 离线设备的最大退避间隔。 */
        const val RECONNECT_MAX_MS = 60_000L
        /** 无积压时的自动发现间隔。 */
        const val RECONNECT_INTERVAL_MS = 30_000L
    }
}
