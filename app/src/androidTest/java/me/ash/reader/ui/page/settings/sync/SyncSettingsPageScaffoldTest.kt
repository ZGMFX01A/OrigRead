package me.ash.reader.ui.page.settings.sync

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.test.platform.app.InstrumentationRegistry
import me.ash.reader.R
import me.ash.reader.infrastructure.sync.core.AndroidSyncEndpointConfig
import me.ash.reader.infrastructure.sync.core.AndroidSyncSettingsScope
import me.ash.reader.infrastructure.sync.core.SyncManagerState
import me.ash.reader.infrastructure.sync.core.SyncSpaceLifecycleState
import me.ash.reader.infrastructure.sync.core.SyncSettingsDevice
import me.ash.reader.infrastructure.sync.core.SyncTrustedDeviceEntity
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SyncSettingsPageScaffoldTest {
    @get:Rule val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scope = AndroidSyncSettingsScope(731, "ui-fixture-space", 1L)
    private val endpoint = AndroidSyncEndpointConfig(
        endpointId = "ui-fixture-cloud", syncSpaceId = "ui-fixture-space", baseUrl = "https://sync.example/reader",
    )
    private val intents = ScaffoldIntents()
    private val modes = mutableListOf<Boolean>()

    /** 模式切换、真实资源标题与可滚动的底部同步入口都要可见。 */
    @Test fun simpleAndAdvancedModesKeepTheirMainEntries() {
        showPage(SyncSpaceLifecycleState.ACTIVE, SyncSettingsEndpointState(scope, listOf(endpoint)))
        compose.onNodeWithText(context.getString(R.string.origread_sync_lan_devices)).assertIsDisplayed()
        scrollTo(context.getString(R.string.origread_sync_edit))
        compose.onNodeWithText(context.getString(R.string.origread_sync_configured)).assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.origread_sync_remove_endpoint)).performClick()
        compose.runOnIdle { assertEquals(listOf("remove:${endpoint.endpointId}"), intents.events) }
        saveScaffoldScreenshot("sync-settings-simple.png")

        compose.onNodeWithText(context.getString(R.string.origread_sync_advanced)).performClick()
        scrollTo(context.getString(R.string.origread_sync_identity))
        saveScaffoldScreenshot("sync-settings-advanced.png")
        scrollTo(context.getString(R.string.origread_sync_manual))
        compose.onNodeWithText(context.getString(R.string.origread_sync_diagnostics)).assertIsDisplayed()
        scrollTo(context.getString(R.string.origread_sync_now))
        compose.onNodeWithText(endpoint.baseUrl).assertIsDisplayed()
        saveScaffoldScreenshot("sync-settings-advanced-bottom.png")

        compose.onNodeWithText(context.getString(R.string.origread_sync_simple)).performClick()
        scrollTo(context.getString(R.string.origread_sync_lan_devices))
        compose.runOnIdle { assertEquals(listOf(true, false), modes) }
    }

    /** 成员可以查看信任记录，但不能向 OWNER 发出撤销意图。 */
    @Test fun memberCannotRevokeTrustedOwner() {
        val owner = SyncTrustedDeviceEntity(
            id = "space:owner", syncSpaceId = endpoint.syncSpaceId, deviceId = "owner", staticPublicKey = "owner-key",
            fingerprint = "owner-fingerprint", displayName = "创建者", platform = "ANDROID",
            trustState = "TRUSTED", pairedAt = 1L, lastSeenAt = 1L,
        )
        showPage(SyncSpaceLifecycleState.ACTIVE, SyncSettingsEndpointState(scope, emptyList()), listOf(owner))
        compose.onNodeWithText(context.getString(R.string.origread_sync_advanced)).performClick()
        scrollTo(context.getString(R.string.origread_sync_device_status, "ANDROID", context.getString(R.string.origread_sync_trusted)))
        compose.onNodeWithText(context.getString(R.string.origread_sync_revoke)).assertDoesNotExist()
    }

    /** 账本已换钥，原配对既不能立即同步也不能发起只接受 TRUSTED 的撤销。 */
    @Test fun changedKeyRequiresRePairing() {
        val device = SyncTrustedDeviceEntity(
            id = "space:old", syncSpaceId = "ui-fixture-space", deviceId = "old", staticPublicKey = "old-key",
            fingerprint = "old-fingerprint", displayName = "测试电脑", platform = "DESKTOP",
            trustState = "PROVISIONAL", pairedAt = 1L, lastSeenAt = 1L,
        )
        showPage(SyncSpaceLifecycleState.ACTIVE, SyncSettingsEndpointState(scope, emptyList()), listOf(device))
        compose.onNodeWithText(context.getString(R.string.origread_sync_advanced)).performClick()
        scrollTo(context.getString(R.string.origread_sync_device_status, "DESKTOP", context.getString(R.string.origread_sync_repair_required)))
        compose.onNodeWithText(context.getString(R.string.origread_sync_revoke)).assertDoesNotExist()
        scrollTo(context.getString(R.string.origread_sync_key_changed))
        saveScaffoldScreenshot("sync-settings-repair.png")
    }

    /** 端点查询失败时不允许把空列表当成首次添加。 */
    @Test fun failedEndpointReadIsNotAnEmptyConfiguration() {
        val endpointError = "Endpoint lookup failed"
        showPage(SyncSpaceLifecycleState.ACTIVE, SyncSettingsEndpointState(scope, null, endpointError))
        scrollTo(endpointError)
        compose.onNodeWithText(context.getString(R.string.origread_sync_configure)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.origread_sync_advanced)).performClick()
        scrollTo(endpointError)
        compose.onNodeWithText(context.getString(R.string.origread_sync_cloud_endpoint)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.origread_sync_reload)).performClick()
        compose.runOnIdle { assertEquals(listOf("retry"), intents.events) }
    }

    /** 原有捕获中断后两种模式都只续跑 Genesis。 */
    @Test fun interruptedCaptureResumesGenesisInBothModes() {
        assertGenesisRecovery(SyncSpaceLifecycleState.GENESIS_CAPTURING)
    }

    /** 控制库已领取、绑定尚未写入会话时，两种模式都应进入同一恢复入口。 */
    @Test fun preparingSpaceResumesGenesisInBothModes() {
        assertGenesisRecovery(SyncSpaceLifecycleState.PREPARING)
    }

    /** 核对两个入口都提交本机初始化意图，而非触发对端同步。 */
    private fun assertGenesisRecovery(lifecycle: SyncSpaceLifecycleState) {
        showPage(lifecycle, SyncSettingsEndpointState(scope, emptyList()))
        compose.onNodeWithText(context.getString(R.string.origread_sync_resume_setup)).performClick()
        compose.onNodeWithText(context.getString(R.string.origread_sync_advanced)).performClick()
        compose.onNodeWithText(context.getString(R.string.origread_sync_resume_space)).performClick()
        compose.runOnIdle { assertEquals(listOf("genesis", "genesis"), intents.events) }
    }

    /** 接收阶段不发起本机捕获，只继续同步对端日志。 */
    @Test fun stagingContinuesSyncInBothModes() {
        assertReceiveRecovery(SyncSpaceLifecycleState.STAGING)
    }

    /** STARTED 对应的 REBASE_PREPARE 尚未进入 STAGING，也必须继续接收而不是捕获。 */
    @Test fun rebasePrepareContinuesSyncInBothModes() {
        assertReceiveRecovery(SyncSpaceLifecycleState.REBASE_PREPARE)
    }

    /** 两个安装阶段共用同一条恢复操作。 */
    private fun assertReceiveRecovery(lifecycle: SyncSpaceLifecycleState) {
        showPage(lifecycle, SyncSettingsEndpointState(scope, emptyList()))
        compose.onNodeWithText(context.getString(R.string.origread_sync_resume_restore)).performClick()
        compose.onNodeWithText(context.getString(R.string.origread_sync_advanced)).performClick()
        compose.onNodeWithText(context.getString(R.string.origread_sync_resume_received)).performClick()
        compose.runOnIdle { assertEquals(listOf("sync", "sync"), intents.events) }
    }

    /** 使用实际设置列表和用户意图边界，不连接设备或替换 Android 系统类。 */
    private fun showPage(
        lifecycle: SyncSpaceLifecycleState,
        endpoints: SyncSettingsEndpointState,
        devices: List<SyncTrustedDeviceEntity> = emptyList(),
    ) {
        val localState = SyncSettingsPageLocalState(initialAdvancedMode = false) { modes += it }
        val actions = SyncSettingsPageActions(intents, localState) { action -> action() }
        val managerState = SyncManagerState(
            localAccountId = scope.localAccountId,
            deviceId = "ui-fixture-device",
            syncSpaceId = scope.syncSpaceId,
            syncSpaceLifecycleState = lifecycle.name,
            trustedDevices = devices,
        )
        val page = SyncSettingsLoad.Ready(managerState, endpoints, emptyList())
        compose.setContent {
            MaterialTheme {
                val model = SyncSettingsContentState(page, localState.advancedMode, SyncSettingsActionState())
                SyncSettingsScaffold(model, actions) {}
            }
        }
    }

    /** LazyColumn 不组合屏外项目，先根据真实文本滚动再核对可见性。 */
    private fun scrollTo(title: String) {
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(title))
        compose.onNodeWithText(title).assertIsDisplayed()
    }

    /** 图片直接写入 instrumentation targetContext.filesDir，供主控回收并检查实际布局。 */
    private fun saveScaffoldScreenshot(fileName: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        context.openFileOutput(fileName, android.content.Context.MODE_PRIVATE).use {
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, IMAGE_QUALITY, it))
        }
    }

    /** 记录用户的恢复/重新读取意图，其他动作如果被误触则直接让测试失败。 */
    private class ScaffoldIntents : SyncSettingsPageIntents {
        val events = mutableListOf<String>()
        override fun retrySettings() { events += "retry" }
        override fun activateGenesis(scope: AndroidSyncSettingsScope) { events += "genesis" }
        override fun toggleLan(enabled: Boolean) = error("Scaffold rendering must not toggle LAN")
        override fun scanLan() = error("Scaffold rendering must not scan LAN")
        override fun connectManual(host: String, port: Int, displayName: String?) = error("Scaffold rendering must not connect")
        override fun initiatePairing(host: String, port: Int) = error("Scaffold rendering must not pair")
        override fun confirmPairing(sessionId: String) = error("Scaffold rendering must not confirm pairing")
        override fun cancelPairing(sessionId: String, reason: String) = error("Scaffold rendering must not cancel pairing")
        override fun revokeTrustedDevice(target: SyncSettingsDevice) = error("Scaffold rendering must not revoke a device")
        override fun forgetTrustedDevice(target: SyncSettingsDevice) = error("Scaffold rendering must not forget a device")
        override fun syncNow() { events += "sync" }
        override fun saveEndpoint(edit: SyncSettingsEndpointEdit, scope: AndroidSyncSettingsScope, endpointId: String?) =
            error("Scaffold rendering must not save an endpoint")
        override fun removeEndpoint(endpointId: String, scope: AndroidSyncSettingsScope) {
            events += "remove:$endpointId"
        }
        override fun clearActionError() = error("Scaffold rendering must not clear an error")
    }

    companion object {
        /** PNG 本身无损；该值沿用现有仪器截图的编码参数。 */
        private const val IMAGE_QUALITY = 100
    }
}
