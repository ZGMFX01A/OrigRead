package me.ash.reader.infrastructure.sync.core

import android.content.Context
import android.content.SharedPreferences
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
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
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
    private val keyStore = mock(SyncDeviceSigningKeyStore::class.java)
    private val runtimeDao = mock(SyncRuntimeDao::class.java)

    private val selection = MutableStateFlow(AccountSelection(1, 1L))
    private val initialTarget = AndroidSyncManager.GenesisTarget(AndroidSyncSettingsScope(1, null, 1L))
    private lateinit var syncManager: AndroidSyncManager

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
        syncManager = AndroidSyncManager(context, database, lanListener, registry, keyStore, accountService)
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
        val discovery = mock(AndroidNsdDiscoveryProvider::class.java)
        whenever(discovery.discover(any())).thenReturn(AndroidSyncDiscoveryResult(emptyList()))
        syncManager.discoveryProvider = discovery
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
        val advMock = mock(AndroidNsdAdvertisementProvider::class.java)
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
        whenever(
            advMock.register(
                port = eq(8888),
                deviceId = any(),
                displayName = any(),
                syncSpaceIds = any(),
                tls = any(),
                fingerprint = anyOrNull(),
            )
        ).thenReturn(true)
        syncManager.advertisementProvider = advMock

        syncManager.setLanSyncEnabled(true).join()
        return advMock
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

    /** 管理器构造即在 IO 协程读取会话流，必须先完成同一配对对象的全部桩配置。 */
    private suspend fun installPairingCoordinator(configure: suspend (AndroidSyncPairingCoordinator) -> Unit) {
        val accounts = mock(AccountService::class.java)
        whenever(accounts.getCurrentAccountId()).thenReturn(1)
        whenever(accounts.currentAccountIdFlow).thenReturn(MutableStateFlow<Int?>(1))
        whenever(accounts.committedSelection).thenReturn(MutableStateFlow(AccountSelection(1, 1L)))
        val pairing = mock(AndroidSyncPairingCoordinator::class.java)
        whenever(pairing.activeSessionsFlow).thenReturn(MutableStateFlow(emptyList()))
        configure(pairing)
        syncManager = AndroidSyncManager(
            context = context, database = database, lanListener = lanListener, registry = registry,
            keyStore = keyStore, accountService = accounts, pairingCoordinator = pairing,
        )
    }

    /** 取消发生在停止配对期间，也必须完成监听与广播关闭。 */
    @Test fun cancellationDuringPairingStopStillClosesListener(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        installPairingCoordinator { pairing ->
            whenever(pairing.stop()).doSuspendableAnswer {
                entered.complete(Unit)
                awaitCancellation()
            }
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
        installPairingCoordinator { pairing ->
            whenever(pairing.begin(1)).thenThrow(IllegalStateException("LAN_DISABLED"))
        }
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
            val discMock = mock(AndroidNsdDiscoveryProvider::class.java)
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
            `when`(discMock.discover(any())).thenReturn(
                AndroidSyncDiscoveryResult(peers = listOf(peer))
            )
            syncManager.discoveryProvider = discMock

            val peers = syncManager.discoverLanPeers(1000L)

            assertEquals(1, peers.size)
            assertEquals("dev-peer-1", peers[0].deviceId)
            assertEquals(listOf(peer), syncManager.syncState.value.discoveredPeers)
            assertFalse(syncManager.syncState.value.isDiscovering)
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
