package me.ash.reader.infrastructure.sync.core

import android.content.Context
import android.content.SharedPreferences
import java.net.ConnectException
import java.net.Socket
import javax.net.ssl.SSLContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.ash.reader.domain.model.account.Account
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.domain.repository.AccountDao
import me.ash.reader.domain.service.AccountSelection
import me.ash.reader.domain.service.AccountService
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.ui.page.settings.sync.SyncSettingsLoad
import me.ash.reader.ui.page.settings.sync.SyncSettingsViewModel
import me.ash.reader.ui.page.settings.sync.syncSettingsRecovery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever

/**
 * AndroidSyncManager 生命周期管理与状态机单元测试。
 */
class AndroidSyncManagerTest {
    private val context = mock(Context::class.java)
    private val database = mock(AndroidDatabase::class.java)
    private val lanListener = mock(AndroidSyncLanSocketListener::class.java)
    private val registry = mock(AndroidSyncEndpointRegistry::class.java)
    private val monitor = mock(LanNetworkMonitor::class.java)
    private val pairing = mock(AndroidSyncPairingCoordinator::class.java)
    private val advertisement = mock(AndroidNsdAdvertisementProvider::class.java)
    private val discovery = mock(AndroidNsdDiscoveryProvider::class.java)
    private val probe = mock(SyncLanPeerProbe::class.java)
    private val sessions = MutableStateFlow<List<ActivePairingSession>>(emptyList())
    private val foreground = MutableStateFlow(true)
    private val diagnostics = MutableStateFlow(LanNetworkDiagnostics(
        networkType = "WIFI", isWifiOrEthernet = true, isLocalNetworkAvailable = true,
        ipv4Addresses = listOf("192.168.1.1"), selectedInterface = "wlan0", networkHandles = listOf(1L),
    ))
    private val runtimeDao = mock(SyncRuntimeDao::class.java)

    private val selection = MutableStateFlow(AccountSelection(1, 1L))
    private val initialTarget = AndroidSyncManager.GenesisTarget(AndroidSyncSettingsScope(1, null, 1L))
    private lateinit var syncManager: AndroidSyncManager
    private lateinit var accounts: SyncManagerAccounts

    /** 启动真实观察者之前完成所有流与依赖配置。 */
    @Before
    fun setup() {
        `when`(database.syncRuntimeDao()).thenReturn(runtimeDao)
        val preferences = mock(SharedPreferences::class.java)
        val editor = mock(SharedPreferences.Editor::class.java)
        whenever(context.getSharedPreferences(any(), any())).thenReturn(preferences)
        whenever(preferences.edit()).thenReturn(editor)
        whenever(editor.putBoolean(any(), any())).thenReturn(editor)
        val accountService = mock(AccountService::class.java).also {
            whenever(it.getCurrentAccountId()).thenAnswer { requireNotNull(selection.value.accountId) }
            whenever(it.currentAccountIdFlow).thenReturn(MutableStateFlow<Int?>(1))
            whenever(it.committedSelection).thenReturn(selection)
        }
        whenever(monitor.diagnostics).thenReturn(diagnostics)
        whenever(monitor.appForeground).thenReturn(foreground)
        whenever(pairing.activeSessionsFlow).thenReturn(sessions)
        runBlocking {
            // 观察者会在 IO 线程立即读取 diagnostics，所有桩必须在启动它之前完成注册。
            whenever(monitor.updateDiagnostics()).thenAnswer { diagnostics.value }
            whenever(probe.verify(any(), any())).thenReturn(emptyList())
            accounts = SyncManagerAccounts(database, accountService, context)
            accounts.ledger = mock(AndroidSyncAuthLedgerService::class.java)
            syncManager = AndroidSyncManager(accounts, registry, runtime(lanListener))
            syncManager.syncState.first { it.localAccountId != null && it.networkDiagnostics != null }
        }
    }

    /** 正式装配与测试使用相同的解析器和监听所有权，支持传入真实双端口监听器。 */
    private fun runtime(listener: AndroidSyncLanSocketListener): SyncLanRuntime {
        val scans = SyncLanDiscovery(accounts, discovery, probe).also { it.advertisement = advertisement }
        return SyncLanRuntime(monitor, listener, pairing).also {
            it.accounts = accounts
            it.registry = registry
            it.discovery = scans
            it.advertisement = advertisement
        }
    }

    @Test
    fun `loadDeviceIdentity updates state with device and space ids`() {
        runBlocking {
            `when`(runtimeDao.findDeviceIdentity()).thenReturn(
                SyncDeviceIdentityEntity(
                    deviceId = "dev-test-123",
                    witnessId = "witness-test",
                    createdAt = 1000L,
                    updatedAt = 1000L,
                )
            )
            `when`(runtimeDao.findBinding(1)).thenReturn(
                SyncLocalSpaceBindingEntity(
                    localAccountId = 1,
                    syncSpaceId = "space-test-456",
                    lifecycleState = "GENESIS_CAPTURING",
                    createdAt = 1000L,
                    updatedAt = 1000L,
                )
            )

            syncManager.loadDeviceIdentity()

            val state = syncManager.syncState.value
            assertEquals("dev-test-123", state.deviceId)
            assertEquals("space-test-456", state.syncSpaceId)
            assertEquals("GENESIS_CAPTURING", state.syncSpaceLifecycleState)
        }
    }

    /** 接收端 STAGING 与本机 Genesis 捕获续跑必须由设置页区分。 */
    @Test fun `loadDeviceIdentity publishes staging lifecycle`() = runBlocking {
        whenever(runtimeDao.findBinding(1)).thenReturn(
            SyncLocalSpaceBindingEntity(
                localAccountId = 1,
                syncSpaceId = "space-staging",
                lifecycleState = "STAGING",
                createdAt = 1L,
                updatedAt = 1L,
            )
        )

        syncManager.loadDeviceIdentity()

        assertEquals("STAGING", syncManager.syncState.value.syncSpaceLifecycleState)
    }

    /** 原账户已切换时，捕获完成不能把新账户改成“初始化完成”。 */
    @Test fun lateGenesisSuccessDoesNotPublishToAnotherAccount() = runBlocking {
        val pause = pauseGenesis()
        val request = async { syncManager.activateGenesis(initialTarget) }
        val input = pause.started.await()
        assertEquals(1, input.localAccountId)
        selection.value = AccountSelection(2, 2L)
        syncManager.loadDeviceIdentity()
        pause.finish.complete(cut(requireNotNull(input.syncSpaceId)))
        request.await()
        assertEquals(2, syncManager.syncState.value.localAccountId)
        assertEquals(SyncStatusPhase.IDLE, syncManager.syncState.value.phase)
    }

    /** A→B→A 即使 ID 相同也必须隔离上一代失败。 */
    @Test fun lateGenesisFailureDoesNotPublishAfterReturningToAccount() = runBlocking {
        val pause = pauseGenesis()
        val request = async { runCatching { syncManager.activateGenesis(initialTarget) } }
        pause.started.await()
        selection.value = AccountSelection(2, 2L)
        selection.value = AccountSelection(1, 3L)
        syncManager.loadDeviceIdentity()
        pause.finish.completeExceptionally(IllegalStateException("capture failed"))
        assertEquals("capture failed", request.await().exceptionOrNull()?.message)
        assertEquals(SyncStatusPhase.IDLE, syncManager.syncState.value.phase)
        assertEquals(null, syncManager.syncState.value.lastError)
    }

    /** 取消不是捕获失败，调用方保留取消语义，当前账户不再显示忙碌或失败。 */
    @Test fun cancellingGenesisReleasesProgressWithoutFailure() = runBlocking {
        val pause = pauseGenesis()
        val request = async { syncManager.activateGenesis(initialTarget) }
        pause.started.await()
        assertEquals(SyncStatusPhase.SYNCING_SNAPSHOT, syncManager.syncState.value.phase)
        request.cancelAndJoin()
        assertTrue(request.isCancelled)
        assertEquals(SyncStatusPhase.IDLE, syncManager.syncState.value.phase)
        assertEquals(null, syncManager.syncState.value.lastError)
    }

    /** 首次创建从未绑定过渡到已绑定，原账户仍要得到完成状态。 */
    @Test fun initialGenesisPublishesItsOwnNewSpace() = runBlocking {
        val pause = pauseGenesis()
        val request = async { syncManager.activateGenesis() }
        val space = requireNotNull(pause.started.await().syncSpaceId)
        val trusted = mock(SyncTrustedDeviceDao::class.java)
        whenever(database.syncTrustedDeviceDao()).thenReturn(trusted)
        whenever(trusted.listBySpace(space)).thenReturn(emptyList())
        whenever(runtimeDao.findBinding(1)).thenReturn(
            SyncLocalSpaceBindingEntity(1, space, "ACTIVE", createdAt = 1L, updatedAt = 1L),
        )
        pause.finish.complete(cut(space))
        request.await()
        assertEquals(space, syncManager.syncState.value.syncSpaceId)
        assertEquals(SyncStatusPhase.COMPLETED, syncManager.syncState.value.phase)
    }

    /** 新绑定出现后扫描会覆盖共享 phase；再次点击续跑仍只能受理首次捕获。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun discoveringPeersDuringFirstBindingDoesNotRestartGenesis() = runTest {
        val pause = pauseGenesis()
        val binding = observeFirstBinding()
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val model = SyncSettingsViewModel(syncManager)
            val pages = model.settings.stateIn(backgroundScope).filterIsInstance<SyncSettingsLoad.Ready>()
            model.activateGenesis(pages.first().endpointSettings.scope)
            val space = requireNotNull(pause.started.await().syncSpaceId)
            binding.value = SyncLocalSpaceBindingEntity(1, space, "PREPARING", createdAt = 1L, updatedAt = 1L)
            val bound = pages.first { it.endpointSettings.scope.syncSpaceId == space }
            assertEquals(SyncStatusPhase.SYNCING_SNAPSHOT, bound.managerState.phase)
            model.scanLan()
            runCurrent()
            val idle = pages.first { it.managerState.phase == SyncStatusPhase.IDLE }
            val recovery = requireNotNull(syncSettingsRecovery(idle.managerState, model.actionState.value))
            assertTrue(recovery.busy)
            recovery.start(model, idle.endpointSettings.scope)
            runCurrent()
            pause.finish.complete(cut(space))
            model.actionState.first { it.activeActions.isEmpty() }
            verify(syncManager.genesisSnapshotService).runPaged(any())
            assertEquals(null, model.actionState.value.errorMessage)
        } finally {
            pause.finish.cancel()
            Dispatchers.resetMain()
        }
    }

    /** 页面停止订阅后才建空间并失败；重进保留原始原因，切号及切回都不能带回旧代次的错误。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun backgroundGenesisFailureFollowsOnlyItsFirstBinding() = runTest {
        val pause = pauseGenesis()
        val binding = observeFirstBinding()
        whenever(runtimeDao.observeBinding(2)).thenReturn(flowOf(null))
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val model = SyncSettingsViewModel(syncManager)
            val pages = model.settings.filterIsInstance<SyncSettingsLoad.Ready>()
            // first 返回时已停止收集绑定，模拟新空间上屏前切后台。
            model.activateGenesis(pages.first().endpointSettings.scope)
            val space = requireNotNull(pause.started.await().syncSpaceId)
            binding.value = SyncLocalSpaceBindingEntity(1, space, "PREPARING", createdAt = 1L, updatedAt = 1L)
            val message = "Failed to create space root"
            pause.finish.completeExceptionally(IllegalStateException(message))
            model.actionState.first { it.genesis == null }
            assertEquals(null, syncManager.syncState.value.syncSpaceId)

            val resumed = pages.first()
            assertEquals(space, resumed.managerState.syncSpaceId)
            assertEquals(SyncStatusPhase.FAILED, resumed.managerState.phase)
            assertEquals(message, resumed.managerState.lastError)
            assertEquals(message, model.actionState.value.errorMessage)

            for (next in listOf(AccountSelection(2, 2L), AccountSelection(1, 3L))) {
                selection.value = next
                val other = pages.first()
                assertEquals(next.accountId, other.managerState.localAccountId)
                assertEquals(null, other.managerState.genesisFailure)
                assertEquals(null, other.managerState.lastError)
                assertEquals(null, model.actionState.value.errorMessage)
            }
        } finally {
            pause.finish.cancel()
            Dispatchers.resetMain()
        }
    }

    /** 绑定查询与订阅共用一个值，保留真实管理器的发现阶段、账户选择和页面状态流。 */
    private suspend fun observeFirstBinding(): MutableStateFlow<SyncLocalSpaceBindingEntity?> {
        val binding = MutableStateFlow<SyncLocalSpaceBindingEntity?>(null)
        whenever(runtimeDao.observeBinding(1)).thenReturn(binding)
        whenever(runtimeDao.findBinding(1)).thenAnswer { binding.value }
        val trusted = mock(SyncTrustedDeviceDao::class.java)
        whenever(database.syncTrustedDeviceDao()).thenReturn(trusted)
        whenever(trusted.listBySpace(any())).thenReturn(emptyList())
        whenever(registry.observeCloudEndpoints(eq(1), any())).thenReturn(flowOf(emptyList()))
        whenever(registry.observeRunHistory(any(), any())).thenReturn(flowOf(emptyList()))
        whenever(discovery.discover(any())).thenReturn(AndroidSyncDiscoveryResult(emptyList()))
        return binding
    }

    /** 在真实管理器的分页执行边界挂起，用选择流控制迟到结果的归属。 */
    private suspend fun pauseGenesis(): GenesisPause {
        val accounts = mock(AccountDao::class.java)
        whenever(database.accountDao()).thenReturn(accounts)
        whenever(accounts.queryById(1)).thenReturn(Account(id = 1, name = "local", type = AccountType.Local))
        val service = mock(SyncGenesisSnapshotService::class.java)
        syncManager.genesisSnapshotService = service
        val pause = GenesisPause()
        whenever(service.runPaged(any())).doSuspendableAnswer {
            pause.started.complete(it.getArgument(0))
            pause.finish.await()
        }
        syncManager.loadDeviceIdentity()
        return pause
    }

    /** 管理器用真实返回的目标空间回读绑定，测试无需执行快照文件写入。 */
    private fun cut(space: String) = SyncGenesisCutoverResult(space, "session", "baseline", "cut", "bundle", 0)

    private class GenesisPause {
        val started = CompletableDeferred<SyncGenesisSnapshotService.PagedRunOptions>()
        val finish = CompletableDeferred<SyncGenesisCutoverResult>()
    }

    @Test
    fun `syncNow triggers registry syncAll and updates summary`() {
        runBlocking {
            val expectedSummary = AndroidSyncRunSummary(
                attempted = 2,
                succeeded = 2,
                failedEndpointIds = emptyList(),
            )
            whenever(registry.syncAll(any(), any())).thenReturn(expectedSummary)

            val summary = syncManager.syncNow()

            assertEquals(2, summary.attempted)
            assertEquals(2, summary.succeeded)
            assertEquals(expectedSummary, syncManager.syncState.value.lastSyncSummary)
            assertFalse(syncManager.syncState.value.isSyncing)
        }
    }

    /** 首轮未完成时再次手动触发，第二次必须返回自己的执行结果。 */
    @Test
    fun concurrentManualSyncReturnsTheActualSecondResult(): Unit = runBlocking {
        val finishFirst = CompletableDeferred<Unit>()
        val firstResult = AndroidSyncRunSummary(1, 1, emptyList())
        val secondResult = AndroidSyncRunSummary(1, 0, listOf("offline"))
        var calls = 0
        whenever(registry.syncAll(any(), any())).doSuspendableAnswer {
            if (++calls == 1) {
                finishFirst.await()
                firstResult
            } else secondResult
        }
        val first = async(start = CoroutineStart.UNDISPATCHED) { syncManager.syncNow() }
        val second = async(start = CoroutineStart.UNDISPATCHED) { syncManager.syncNow() }
        finishFirst.complete(Unit)
        assertEquals(firstResult, first.await())
        assertEquals(secondResult, second.await())
        assertFalse(syncManager.syncState.value.isSyncing)
    }

    @Test
    fun `endpoint management delegates to registry`() {
        runBlocking {
            val endpoint = AndroidSyncEndpointConfig(
                endpointId = "ep-cloud-1",
                syncSpaceId = "space-test",
                baseUrl = "http://10.0.2.2:8787",
                transport = "CLOUD",
                enabled = true,
            )
            `when`(registry.list()).thenReturn(listOf(endpoint))

            syncManager.saveEndpoint(endpoint)
            verify(registry).save(eq(endpoint), any())

            val list = syncManager.listEndpoints()
            assertEquals(1, list.size)
            assertEquals("ep-cloud-1", list[0].endpointId)

            syncManager.removeEndpoint("ep-cloud-1")
            verify(registry).remove("ep-cloud-1")
        }
    }

    @Test
    fun `setLanSyncEnabled toggles listener and advertisement`() {
        runBlocking {
            val advMock = startLan()
            assertTrue(syncManager.syncState.value.isLanEnabled)
            assertEquals(8888, syncManager.syncState.value.lanPort)

            syncManager.setLanSyncEnabled(false).join()

            assertFalse(syncManager.syncState.value.isLanEnabled)
            assertEquals(null, syncManager.syncState.value.lanPort)
            verify(lanListener).stop()
            verify(advMock).unregister()
        }
    }

    /** 以真实管理器启动重连任务，便于验证切换时对运行者的取消和等待。 */
    private suspend fun startLan(): AndroidNsdAdvertisementProvider {
        prepareLan()
        syncManager.setLanSyncEnabled(true).join()
        return advertisement
    }

    /** 已有绑定的业务数据与真实启动分开，便于在注册回调返回前发出关停。 */
    private suspend fun prepareLan() {
        val trusted = mock(SyncTrustedDeviceDao::class.java)
        whenever(database.syncTrustedDeviceDao()).thenReturn(trusted)
        whenever(trusted.listBySpace("space-lan-test")).thenReturn(emptyList())
        `when`(runtimeDao.findDeviceIdentity()).thenReturn(
            SyncDeviceIdentityEntity(
                deviceId = "dev-lan-test",
                witnessId = "witness-lan-test",
                createdAt = 1L,
                updatedAt = 1L,
            )
        )
        `when`(runtimeDao.findBinding(1)).thenReturn(
            SyncLocalSpaceBindingEntity(
                localAccountId = 1,
                syncSpaceId = "space-lan-test",
                lifecycleState = "ACTIVE",
                createdAt = 1L,
                updatedAt = 1L,
            )
        )
        `when`(lanListener.start(0)).thenReturn(8888)
    }

    /** 关停等待远端时再次开启，必须先释放旧监听，再用新端口落实最后一次意图。 */
    @Test fun reenableDuringLanPauseWaitsForShutdown(): Unit = runBlocking {
        val advertisement = startLan()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(registry.pauseLanSnapshots()).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
        }
        val stopping = syncManager.setLanSyncEnabled(false)
        entered.await()
        whenever(lanListener.start(0)).thenReturn(9999)
        val reopening = syncManager.setLanSyncEnabled(true)
        val queued = !reopening.isCompleted && !syncManager.syncState.value.isLanRequested
        release.complete(Unit)
        stopping.join()
        reopening.join()
        try {
            assertTrue(queued)
            assertTrue(syncManager.syncState.value.isLanRequested)
            assertTrue(syncManager.syncState.value.isLanEnabled)
            assertEquals(9999, syncManager.syncState.value.lanPort)
            verify(advertisement).unregister()
            verify(lanListener).stop()
        } finally {
            syncManager.setLanSyncEnabled(false).join()
        }
    }

    /** 取消发生在停止配对期间，也必须完成监听与广播关闭。 */
    @Test fun cancellationDuringPairingStopStillClosesListener(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        whenever(pairing.stop()).doSuspendableAnswer {
            entered.complete(Unit)
            awaitCancellation()
        }
        val advertisement = startLan()
        val stopping = syncManager.setLanSyncEnabled(false)
        entered.await()
        stopping.cancelAndJoin()
        verify(advertisement).unregister()
        verify(lanListener).stop()
        assertFalse(syncManager.syncState.value.isLanEnabled)
    }

    /** 手动入口在没有监听器时应给出诊断，不能自行启动 LAN。 */
    @Test fun manualPairingReportsAdmissionFailure(): Unit = runBlocking {
        whenever(pairing.begin(1)).thenThrow(IllegalStateException("LAN_DISABLED"))
        syncManager.loadDeviceIdentity()
        val failure = runCatching { syncManager.connectManualPeer("127.0.0.1", 8787) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals("LAN_DISABLED", failure?.message)
        assertEquals("LAN_DISABLED", syncManager.syncState.value.lastError)
        verify(lanListener, org.mockito.Mockito.never()).start(any())
    }

    /** 已关闭开关后即使等待远程暂停时被取消，仍须停止监听和广播并发布关闭状态。 */
    @Test fun cancellationDuringLanPauseStillStopsRuntime(): Unit = runBlocking {
        val advertisement = startLan()
        assertTrue(syncManager.syncState.value.isLanEnabled)
        val entered = CompletableDeferred<Unit>()
        whenever(registry.pauseLanSnapshots()).doSuspendableAnswer {
            entered.complete(Unit)
            awaitCancellation()
        }
        val stopping = syncManager.setLanSyncEnabled(false)
        entered.await()
        stopping.cancelAndJoin()
        assertTrue(stopping.isCancelled)
        verify(advertisement).unregister()
        verify(lanListener).stop()
        assertFalse(syncManager.syncState.value.isLanEnabled)
        assertFalse(syncManager.syncState.value.isLanRequested)
    }

    @Test
    fun `discoverLanPeers invokes discovery provider and updates peers`() {
        runBlocking {
            val peer = AndroidSyncDiscoveredPeer(
                endpointId = "ep-peer-1",
                deviceId = "dev-peer-1",
                displayName = "OrigRead Desktop",
                host = "192.168.1.100",
                port = 8787,
                tls = false,
                syncSpaceIds = listOf("space-test-456"),
                fingerprint = null,
            )
            `when`(discovery.discover(any())).thenReturn(
                AndroidSyncDiscoveryResult(peers = listOf(peer))
            )

            val peers = syncManager.discoverLanPeers(1000L)

            assertEquals(1, peers.size)
            assertEquals("dev-peer-1", peers[0].deviceId)
            assertEquals(listOf(peer), syncManager.syncState.value.discoveredPeers)
            assertFalse(syncManager.syncState.value.isDiscovering)
        }
    }

    /** 注册回调不返回时，关闭意图仍能结束正在启动的监听和配对。 */
    @Test fun shutdownCancelsPendingAdvertisement(): Unit = runBlocking {
        prepareLan()
        val entered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        whenever(advertisement.register(any())).doSuspendableAnswer {
            entered.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                released.complete(Unit)
            }
        }
        val opening = syncManager.setLanSyncEnabled(true)
        entered.await()
        syncManager.setLanSyncEnabled(false).join()
        opening.join()
        assertTrue(released.isCompleted)
        verify(pairing).stop()
        verify(lanListener).stop()
        assertFalse(syncManager.syncState.value.isLanEnabled)
    }

    /** 换网时手动扫描即使还在运行也必须退出，重连不复用旧端口。 */
    @Test fun sameAddressNewNetworkCancelsScanAndReopens(): Unit = runBlocking {
        startLan()
        val entered = CompletableDeferred<Unit>()
        whenever(discovery.discover(any())).doSuspendableAnswer {
            entered.complete(Unit)
            awaitCancellation()
        }
        val scan = async { syncManager.discoverLanPeers() }
        try {
            entered.await()
            whenever(lanListener.start(0)).thenReturn(9999)
            diagnostics.value = diagnostics.value.copy(networkHandles = listOf(2L))
            syncManager.syncState.first { it.lanPort == 9999 }
            scan.join()
            assertTrue(scan.isCancelled)
            assertFalse(syncManager.syncState.value.isDiscovering)
            verify(advertisement).unregister()
            verify(lanListener).stop()
        } finally {
            syncManager.setLanSyncEnabled(false).join()
        }
    }

    /** 后台暂停保留用户偏好，回前台恢复；不得向远端发送用户关闭才需要的快照暂停。 */
    @Test fun foregroundResumesWithoutRewritingLanIntent(): Unit = runBlocking {
        startLan()
        try {
            foreground.value = false
            val paused = syncManager.syncState.first { !it.isLanEnabled }
            assertTrue(paused.isLanRequested)
            assertEquals(null, paused.lanPort)
            foreground.value = true
            syncManager.syncState.first { it.isLanEnabled }
            verify(registry, org.mockito.Mockito.never()).pauseLanSnapshots()
            verify(lanListener).stop()
        } finally {
            syncManager.setLanSyncEnabled(false).join()
        }
    }

    /** 手动和重连共用发现临界区，自动发现不能抢占手动反熵进度。 */
    @Test fun reconnectSerializesWithUserScanAndPreservesManualProgress(): Unit = runBlocking {
        prepareLan()
        val device = mock(SyncTrustedDeviceEntity::class.java)
        whenever(device.trustState).thenReturn("TRUSTED")
        whenever(database.syncTrustedDeviceDao().listBySpace("space-lan-test")).thenReturn(listOf(device))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val syncing = CompletableDeferred<AndroidSyncRunSummary>()
        whenever(registry.syncAll(any(), any())).doSuspendableAnswer { syncing.await() }
        whenever(registry.syncLan()).thenReturn(AndroidSyncRunSummary(0, 0, emptyList()))
        whenever(discovery.discover(any())).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            AndroidSyncDiscoveryResult(emptyList())
        }
        val sync = async(start = CoroutineStart.UNDISPATCHED) { syncManager.syncNow() }
        syncManager.setLanSyncEnabled(true).join()
        try {
            entered.await()
            val manual = async(start = CoroutineStart.UNDISPATCHED) { syncManager.discoverLanPeers() }
            verify(discovery).discover(any())
            assertEquals(SyncStatusPhase.CONNECTING, syncManager.syncState.value.phase)
            release.complete(Unit)
            manual.await()
            verify(discovery, org.mockito.Mockito.times(2)).discover(any())
            assertEquals(SyncStatusPhase.CONNECTING, syncManager.syncState.value.phase)
        } finally {
            release.complete(Unit)
            syncing.complete(AndroidSyncRunSummary(0, 0, emptyList()))
            sync.await()
            syncManager.setLanSyncEnabled(false).join()
        }
    }

    /** 共享的第二个开启请求已经在等待系统注册；取消等待不应关闭第一个请求创建的端口。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun cancellingSecondEnableKeepsOriginalOpening() = runTest {
        prepareLan()
        val complete = CompletableDeferred<Unit>()
        whenever(advertisement.register(any())).doSuspendableAnswer { complete.await() }
        val runtime = runtime(lanListener)
        runtime.observe(backgroundScope)
        runCurrent()
        val owner = runtime.setEnabled(true)
        runCurrent()
        val waiter = runtime.setEnabled(true)
        runCurrent()
        try {
            verify(monitor, org.mockito.Mockito.times(2)).updateDiagnostics()
            assertFalse(waiter.isCompleted)
            waiter.cancelAndJoin()
            verify(lanListener, org.mockito.Mockito.never()).stop()
            complete.complete(Unit)
            owner.join()
            assertEquals(8888, syncManager.syncState.value.lanPort)
            verify(advertisement).register(8888)
        } finally {
            complete.complete(Unit)
            runtime.setEnabled(false).join()
        }
    }

    /** 手动扫描等广播时发生切号，恢复后不得向新账户发布设备或探测新账户端点。 */
    @Test fun accountSwitchWhileScanWaitsForAdvertisementDropsOriginalRequest(): Unit = runBlocking {
        prepareLan()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(advertisement.register(any())).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
        }
        val peer = mock(AndroidSyncDiscoveredPeer::class.java)
        whenever(discovery.discover(any())).thenReturn(AndroidSyncDiscoveryResult(listOf(peer)))
        val opening = syncManager.setLanSyncEnabled(true)
        entered.await()
        try {
            val scan = async(start = CoroutineStart.UNDISPATCHED) { syncManager.discoverLanPeers() }
            selection.value = AccountSelection(2, 2L)
            syncManager.loadDeviceIdentity()
            release.complete(Unit)
            opening.join()
            scan.join()
            assertTrue(scan.isCancelled)
            verify(discovery, org.mockito.Mockito.never()).discover(any())
            verify(probe, org.mockito.Mockito.never()).verify(any(), any())
            assertTrue(syncManager.syncState.value.discoveredPeers.isEmpty())
        } finally {
            release.complete(Unit)
            syncManager.setLanSyncEnabled(false).join()
        }
    }

    /** 在会话登记前取消握手，没有会话流事件也必须恢复空闲。 */
    @Test fun cancellingUnregisteredHandshakeClearsPairing(): Unit = runBlocking {
        whenever(pairing.begin(1)).doSuspendableAnswer { awaitCancellation() }
        val handshake = async(start = CoroutineStart.UNDISPATCHED) {
            syncManager.initiatePairing("127.0.0.1", 8787)
        }
        assertEquals(SyncStatusPhase.PAIRING, syncManager.syncState.value.phase)
        handshake.cancelAndJoin()
        assertTrue(handshake.isCancelled)
        assertEquals(SyncStatusPhase.IDLE, syncManager.syncState.value.phase)
        assertEquals(null, syncManager.syncState.value.lastError)
    }

    /** 手动扫描的阶段被握手暂时接管，未登记成功就取消时要先恢复扫描，再回到空闲。 */
    @Test fun interruptedPairingReturnsProgressToPendingScan(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(discovery.discover(any())).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            AndroidSyncDiscoveryResult(emptyList())
        }
        whenever(pairing.begin(1)).doSuspendableAnswer { awaitCancellation() }
        val scan = async { syncManager.discoverLanPeers() }
        entered.await()
        val handshake = async(start = CoroutineStart.UNDISPATCHED) {
            syncManager.initiatePairing("127.0.0.1", 8787)
        }
        assertEquals(SyncStatusPhase.PAIRING, syncManager.syncState.value.phase)
        handshake.cancelAndJoin()
        assertEquals(SyncStatusPhase.DISCOVERING, syncManager.syncState.value.phase)
        assertEquals(null, syncManager.syncState.value.activePairingSession)
        release.complete(Unit)
        scan.await()
        assertFalse(syncManager.syncState.value.isDiscovering)
        assertEquals(SyncStatusPhase.IDLE, syncManager.syncState.value.phase)
    }

    /** 第一次刷新停在身份查询；撤销配对后、下一次刷新前就不得再显示旧的 SAS。 */
    @Test fun stalePairingRefreshCannotRepublishCodeAfterStop(): Unit = runBlocking {
        prepareLan()
        val trusted = database.syncTrustedDeviceDao()
        val polling = CompletableDeferred<Unit>()
        whenever(trusted.listBySpace("space-lan-test")).doSuspendableAnswer {
            polling.complete(Unit)
            emptyList()
        }
        syncManager.setLanSyncEnabled(true).join()
        polling.await()
        val suspended = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val observed = CompletableDeferred<ActivePairingSession?>()
        val device = runtimeDao.findDeviceIdentity()
        whenever(runtimeDao.findDeviceIdentity()).doSuspendableAnswer {
            suspended.complete(Unit)
            release.await()
            device
        }
        whenever(trusted.listBySpace("space-lan-test")).doSuspendableAnswer {
            observed.complete(syncManager.syncState.value.activePairingSession)
            emptyList()
        }
        whenever(pairing.stop()).doSuspendableAnswer { sessions.value = emptyList() }
        val pending = mock(ActivePairingSession::class.java)
        whenever(pending.localAccountId).thenReturn(1)
        whenever(pending.status).thenReturn("WAITING_CONFIRMATION")
        sessions.value = listOf(pending)
        suspended.await()
        try {
            syncManager.setLanSyncEnabled(false).join()
            release.complete(Unit)
            assertEquals(null, observed.await())
            assertEquals(SyncStatusPhase.IDLE, syncManager.syncState.value.phase)
        } finally {
            release.complete(Unit)
        }
    }

    /** 注销系统广播失败时仍须停止端口并作废旧的同步票据。 */
    @Test fun advertisementFailureStillPausesOutboundSessions(): Unit = runBlocking {
        val message = "NSD unregister failed"
        org.mockito.Mockito.doThrow(IllegalStateException(message)).doNothing().`when`(advertisement).unregister()
        assertFailedStopInvalidatesTickets(message)
    }

    /** 端口释放本身出错同样不能跳过出站暂停。 */
    @Test fun listenerFailureStillPausesOutboundSessions(): Unit = runBlocking {
        val message = "Listener shutdown failed"
        org.mockito.Mockito.doThrow(IllegalStateException(message)).doNothing().`when`(lanListener).stop()
        assertFailedStopInvalidatesTickets(message)
    }

    /** 复用生产票据所有者，在登记作废后模拟远端暂停失败，核对错误和重新开启后的准入。 */
    private suspend fun assertFailedStopInvalidatesTickets(localMessage: String) {
        val outbound = SyncLanSessions { syncManager.syncState.value.isLanRequested }
        val pauseMessage = "Remote pause failed"
        whenever(registry.pauseLanSnapshots()).doSuspendableAnswer {
            outbound.pause()
            throw IllegalStateException(pauseMessage)
        }
        startLan()
        val old = checkNotNull(outbound.ticket())
        syncManager.setLanSyncEnabled(false).join()
        val calls = org.mockito.Mockito.inOrder(lanListener, registry)
        calls.verify(lanListener).stop()
        calls.verify(registry).pauseLanSnapshots()
        val diagnostic = checkNotNull(syncManager.syncState.value.lastError)
        assertTrue(diagnostic.contains(localMessage))
        assertTrue(diagnostic.contains(pauseMessage))
        syncManager.setLanSyncEnabled(true).join()
        try {
            assertTrue(syncManager.syncState.value.isLanEnabled)
            checkNotNull(outbound.ticket()).checkCurrent()
            assertThrows(IllegalStateException::class.java) { old.checkCurrent() }
        } finally {
            syncManager.setLanSyncEnabled(false).join()
        }
    }

    /** 暂停通知仍在等待时，真实 bootstrap 与 TLS 监听都已撤下，取消通知不会重新开放。 */
    @Test fun remotePauseDoesNotKeepEitherInboundPortOpen() = runTest {
        prepareLan()
        whenever(database.syncTrustedDeviceDao().listTrustedForSyncBindings()).thenReturn(emptyList())
        val listener = AndroidSyncLanSocketListener(
            database, SyncDeviceSigningKeyStore(), mock(SyncLanRequests::class.java),
        )
        listener.tlsServerIdentityProvider = {
            AndroidSyncLanServerIdentity(sslContext = SSLContext.getDefault(), certificateDerBase64 = "dGVzdC1jZXJ0")
        }
        val runtime = runtime(listener)
        runtime.observe(backgroundScope)
        val entered = CompletableDeferred<Unit>()
        whenever(registry.pauseLanSnapshots()).doSuspendableAnswer {
            entered.complete(Unit)
            awaitCancellation()
        }
        try {
            runtime.setEnabled(true).join()
            val ports = listOf(listener.boundPort, listener.tlsPort)
            assertTrue(ports.all { it > 0 })
            val stopping = runtime.setEnabled(false)
            entered.await()
            assertFalse(syncManager.syncState.value.isLanRequested)
            assertEquals(null, syncManager.syncState.value.lanPort)
            for (port in ports) {
                assertThrows(ConnectException::class.java) { Socket("127.0.0.1", port).close() }
            }
            stopping.cancelAndJoin()
            assertTrue(stopping.isCancelled)
            assertEquals(0, listener.boundPort)
            assertEquals(0, listener.tlsPort)
        } finally {
            listener.stop()
        }
    }

    @Test
    fun `registerPeer delegates to lanListener`() {
        syncManager.registerPeer("space-test", "dev-peer", "pk-peer")
        verify(lanListener).registerPeer(
            syncSpaceId = "space-test",
            deviceId = "dev-peer",
            key = SyncPeerKey(publicKeySpkiBase64 = "pk-peer", status = "ACTIVE"),
        )
    }
}
