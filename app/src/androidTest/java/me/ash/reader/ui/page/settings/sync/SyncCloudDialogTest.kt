package me.ash.reader.ui.page.settings.sync

import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import me.ash.reader.infrastructure.sync.core.AndroidSyncEndpointConfig
import me.ash.reader.infrastructure.sync.core.AndroidSyncSettingsScope
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SyncCloudDialogTest {
    @get:Rule val compose = createComposeRule()
    private val scope = AndroidSyncSettingsScope(1, "space-a", 1L)

    /** NAS 明文提示不能挡住保存；地址和代理令牌分别提交。 */
    @Test fun saveHttpAddress() {
        var saved: Pair<String, String>? = null
        compose.setContent {
            MaterialTheme {
                SyncCloudDialog(SyncCloudForm(scope, null, saving = false), { url, token -> saved = url to token }, {})
            }
        }
        val save = compose.onNodeWithText("保存")
        save.assertIsNotEnabled()
        val address = "http://192.168.1.10:18787"
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement(address)
        compose.onNodeWithText("HTTP 不加密", substring = true).assertIsDisplayed()
        save.assertIsDisplayed().assertIsEnabled()
        val image = compose.onNode(isDialog()).captureToImage().asAndroidBitmap()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.openFileOutput("nas-dialog.png", android.content.Context.MODE_PRIVATE).use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        save.performClick()
        compose.runOnIdle { assertEquals(address to "", saved) }
    }

    /** 更换服务器地址后，旧代理令牌不能随原端点 ID 自动提交。 */
    @Test fun changingAddressRequiresAnExplicitToken() {
        val endpoint = AndroidSyncEndpointConfig(
            endpointId = "cloud-a",
            syncSpaceId = "space-a",
            baseUrl = "https://sync.example/api",
            accessToken = "old-proxy-token",
        )
        var saved: Pair<String, String>? = null
        compose.setContent {
            MaterialTheme {
                SyncCloudDialog(SyncCloudForm(scope, endpoint, saving = false), { url, token -> saved = url to token }, {})
            }
        }

        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("https://other.example/api")
        compose.onNodeWithText("保存").performClick()

        compose.runOnIdle { assertEquals("https://other.example/api" to "", saved) }
    }

    /** 归一化后仍是同一地址时沿用已存令牌，避免无意义重输。 */
    @Test fun sameNormalizedAddressKeepsItsToken() {
        val endpoint = AndroidSyncEndpointConfig(
            endpointId = "cloud-a",
            syncSpaceId = "space-a",
            baseUrl = "https://sync.example/api",
            accessToken = "existing-proxy-token",
        )
        var saved: Pair<String, String>? = null
        compose.setContent {
            MaterialTheme {
                SyncCloudDialog(SyncCloudForm(scope, endpoint, saving = false), { url, token -> saved = url to token }, {})
            }
        }

        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("")
        compose.onNodeWithText("保存").assertIsNotEnabled()
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("https://sync.example/api/")
        compose.onNodeWithText("保存").performClick()

        compose.runOnIdle { assertEquals("https://sync.example/api" to "existing-proxy-token", saved) }
    }

    /** 同一域名切换子路径后，旧令牌不能传给新的代理目标。 */
    @Test fun changingProxyPathClearsToken() {
        val endpoint = AndroidSyncEndpointConfig(
            syncSpaceId = "space-a", baseUrl = "http://nas.example/a", accessToken = "proxy-a",
        )
        var saved: Pair<String, String>? = null
        compose.setContent {
            MaterialTheme { SyncCloudDialog(SyncCloudForm(scope, endpoint, saving = false), { url, token -> saved = url to token }, {}) }
        }
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("http://nas.example/b")
        compose.onNodeWithText("保存").performClick()
        compose.runOnIdle { assertEquals("http://nas.example/b" to "", saved) }
    }

    /** 切出再切回同一账号和地址，新选择代次不能接收旧表单中尚未提交的令牌。 */
    @Test fun accountGenerationResetsUnsubmittedCredentials() {
        val selection = mutableStateOf(scope)
        val endpoint = AndroidSyncEndpointConfig(syncSpaceId = "space-a", baseUrl = "https://sync.example")
        var saved: Pair<String, String>? = null
        compose.setContent {
            MaterialTheme {
                SyncCloudDialog(SyncCloudForm(selection.value, endpoint, saving = false), { url, token -> saved = url to token }, {})
            }
        }
        compose.onAllNodes(hasSetTextAction())[1].performTextReplacement("unsubmitted")
        compose.runOnIdle { selection.value = scope.copy(selectionGeneration = 3L) }
        compose.onNodeWithText("保存").performClick()
        compose.runOnIdle { assertEquals("https://sync.example" to "", saved) }
    }

    /** 改为明文协议也属于新地址，用户显式输入的令牌只属于该目标。 */
    @Test fun protocolChangeRequiresItsOwnToken() {
        val endpoint = AndroidSyncEndpointConfig(
            syncSpaceId = "space-a", baseUrl = "https://nas.example/a", accessToken = "proxy-a",
        )
        val saves = mutableListOf<Pair<String, String>>()
        compose.setContent {
            MaterialTheme {
                SyncCloudDialog(SyncCloudForm(scope, endpoint, saving = false), { url, token -> saves += url to token }, {})
            }
        }
        val fields = compose.onAllNodes(hasSetTextAction())
        fields[0].performTextReplacement("http://nas.example/a")
        compose.onNodeWithText("保存").performClick()
        fields[1].performTextReplacement("proxy-http")
        compose.onNodeWithText("保存").performClick()
        fields[0].performTextReplacement("http://nas.example/b")
        compose.onNodeWithText("保存").performClick()
        compose.runOnIdle {
            assertEquals(listOf("http://nas.example/a" to "", "http://nas.example/a" to "proxy-http",
                "http://nas.example/b" to ""), saves)
        }
    }

    /** 用户主动清空后，即使再次粘贴同一地址也不能恢复旧令牌。 */
    @Test fun clearingTokenWinsOverSameAddressRestore() {
        val endpoint = AndroidSyncEndpointConfig(
            syncSpaceId = "space-a", baseUrl = "https://nas.example/a", accessToken = "proxy-a",
        )
        var saved: Pair<String, String>? = null
        compose.setContent {
            MaterialTheme {
                SyncCloudDialog(SyncCloudForm(scope, endpoint, saving = false), { url, token -> saved = url to token }, {})
            }
        }
        val fields = compose.onAllNodes(hasSetTextAction())
        fields[1].performTextReplacement("")
        fields[0].performTextReplacement("")
        fields[0].performTextReplacement("nas.example/a/")
        compose.onNodeWithText("保存").performClick()
        compose.runOnIdle { assertEquals("https://nas.example/a" to "", saved) }
    }
}
