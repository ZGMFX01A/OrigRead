package me.ash.reader.infrastructure.sync.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.ash.reader.ui.page.settings.sync.SyncSettingsEndpointEdit
import me.ash.reader.ui.page.settings.sync.SyncSettingsLoad
import me.ash.reader.ui.page.settings.sync.SyncSettingsViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/** 仅挂起实际状态层的写入边界，验证重复点击与不同目标的受理结果。 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SyncSettingsActionTest {
    private val scope = AndroidSyncSettingsScope(1, "space-a", 1L)
    private val manager = mock<AndroidSyncManager>()

    /** 一个端点保存尚未结束时，另一个端点仍可删除；重复保存不能伪装为已受理。 */
    @Test fun delayedSaveDoesNotDiscardAnotherEndpoint() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val release = CompletableDeferred<Unit>()
        try {
            val model = boundViewModel()
            whenever(manager.saveEndpointForSettings(any(), eq(scope), isNull())).doSuspendableAnswer { release.await() }
            val edit = SyncSettingsEndpointEdit("http://nas.example/sync", null)
            assertTrue(model.saveEndpoint(edit, scope, "a"))
            runCurrent()
            assertFalse(model.saveEndpoint(edit, scope, "a"))
            assertFalse(model.saveEndpoint(edit, scope.copy(selectionGeneration = 2L), "b"))
            model.removeEndpoint("b", scope)
            runCurrent()
            verify(manager).removeEndpointForSettings("b", scope)
            assertEquals(1, model.actionState.value.activeActions.size)
            release.complete(Unit)
            runCurrent()
            assertTrue(model.actionState.value.activeActions.isEmpty())
            verify(manager).saveEndpointForSettings(any(), eq(scope), isNull())
        } finally {
            release.complete(Unit)
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    /** 重叠的两个设备动作各自执行，同一设备重复撤销仍只执行一次。 */
    @Test fun delayedRevocationDoesNotDiscardAnotherDevice() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val release = CompletableDeferred<Unit>()
        try {
            val model = boundViewModel()
            val first = device("a", "TRUSTED")
            val second = device("b", "REVOKED")
            whenever(manager.revokeTrustedDevice(first)).doSuspendableAnswer { release.await() }
            model.revokeTrustedDevice(first)
            runCurrent()
            model.revokeTrustedDevice(first)
            model.forgetTrustedDevice(second)
            runCurrent()
            verify(manager).revokeTrustedDevice(first)
            verify(manager).forgetTrustedDevice(second)
            assertEquals(1, model.actionState.value.activeActions.size)
        } finally {
            release.complete(Unit)
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    /** 从真实 ViewModel 订阅路径进入已绑定状态。 */
    private suspend fun boundViewModel(): SyncSettingsViewModel {
        val state = SyncManagerState(localAccountId = 1, syncSpaceId = "space-a", selectionGeneration = 1L)
        whenever(manager.syncState).thenReturn(MutableStateFlow(state))
        whenever(manager.observeSettingsScope()).thenReturn(flowOf(scope))
        whenever(manager.observeCloudEndpoints(scope)).thenReturn(flowOf(emptyList()))
        whenever(manager.observeHistoryForSpace(eq("space-a"), any())).thenReturn(flowOf(emptyList()))
        whenever(manager.isCurrentSettingsAccount(scope)).thenReturn(true)
        val model = SyncSettingsViewModel(manager)
        model.settings.filterIsInstance<SyncSettingsLoad.Ready>().first()
        return model
    }

    /** 设备快照必须包含原始授权，避免按设备 ID 临时重选空间。 */
    private fun device(id: String, trust: String) = SyncSettingsDevice(
        scope, SyncTrustedDeviceEntity(
            id = "space-a:$id", syncSpaceId = "space-a", deviceId = id, staticPublicKey = "key-$id",
            fingerprint = "fingerprint", displayName = id, platform = "DESKTOP", trustState = trust,
            pairedAt = 1L, lastSeenAt = 1L,
        ),
    )
}
