package me.ash.reader.ui.page.settings.sync

import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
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
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SyncCloudDialogTest {
    @get:Rule val compose = createComposeRule()

    /** NAS 明文提示不能挡住保存；地址和代理令牌分别提交。 */
    @Test fun saveHttpAddress() {
        var saved: Pair<String, String>? = null
        compose.setContent {
            MaterialTheme {
                SyncCloudDialog(SyncCloudForm(null, true), { url, token -> saved = url to token }, {})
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
                SyncCloudDialog(SyncCloudForm(endpoint, true), { url, token -> saved = url to token }, {})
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
                SyncCloudDialog(SyncCloudForm(endpoint, true), { url, token -> saved = url to token }, {})
            }
        }

        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("https://sync.example/api/")
        compose.onNodeWithText("保存").performClick()

        compose.runOnIdle { assertEquals("https://sync.example/api" to "existing-proxy-token", saved) }
    }
}
