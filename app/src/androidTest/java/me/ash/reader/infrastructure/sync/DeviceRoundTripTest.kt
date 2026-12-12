package me.ash.reader.infrastructure.sync

import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.net.Socket
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ash.reader.infrastructure.android.AndroidApp
import me.ash.reader.infrastructure.android.MainActivity
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.core.AndroidSyncEndpointConfig
import org.junit.Assume.assumeNotNull
import org.junit.Test

/** 仅由本机双端联调脚本启动；测试 APK 不监听网络，不接收任意命令。 */
class DeviceRoundTripTest {
    // 启动后等待 Android 前台网络状态生效。
    private val listenerTimeoutMs = 15_000L
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AndroidApp
    private val manager get() = app.syncManager

    /** 控制连接只传地址、人工确认码和结果；业务走正式配对、HTTPS 与 Room。 */
    @Test fun synchronizeWithDesktop() {
        val controlPort = InstrumentationRegistry.getArguments().getString("controlPort")
        assumeNotNull(controlPort)
        ActivityScenario.launch(MainActivity::class.java).use {
            Socket("127.0.0.1", requireNotNull(controlPort).toInt()).use { socket ->
                val input = socket.getInputStream().bufferedReader()
                val output = socket.getOutputStream().bufferedWriter()
                runBlocking {
                    try {
                        app.accountService.currentAccountFlow.first { it != null }
                        manager.activateGenesis()
                        manager.setLanSyncEnabled(true).join()
                        val port = withTimeout(listenerTimeoutMs) { manager.syncState.first { it.isLanEnabled }.lanPort }
                        fun send(text: String) { output.write(text + "\n"); output.flush() }
                        send("READY $port")
                        val session = requireNotNull(manager.initiatePairing("127.0.0.1", input.readLine().toInt()))
                        send("PAIR ${session.sessionId} ${session.sasCode}")
                        check(input.readLine() == "MATCH")
                        manager.confirmPairing(session.sessionId)
                        send("CONFIRM")
                        check(input.readLine() == "TRUST")
                        synchronize()
                        send("INSTALLED ${verifyArticlesAndStar()}")
                        check(input.readLine() == "PULL")
                        synchronize()
                        send("CHECK")
                        check(input.readLine() == "PUSH")
                        synchronize()
                        verifyReturn()
                        synchronize()
                        send("DONE ${verifyReturn()}")
                        val cloud = InstrumentationRegistry.getArguments().getString("cloudPort")
                        if (cloud != null) cloudRoundTrip(cloud, input, ::send)
                    } finally {
                        manager.setLanSyncEnabled(false).join()
                    }
                }
            }
        }
    }

    /** 完整消费尾日志，端点没有尝试或存在失败都不算通过。 */
    private suspend fun synchronize() {
        do {
            val summary = manager.syncNow()
            check(summary.succeeded > 0 && summary.completed) {
                "同步失败：$summary，${manager.listRunHistory().firstOrNull { it.status == "FAILED" }}"
            }
        } while (summary.moreWork)
    }

    /** 只读取本次测试来源，逐条核对链接、标题及内容后由业务接口收藏。 */
    private suspend fun verifyArticlesAndStar(): Int {
        val account = app.accountService.getCurrentAccount()
        val db = AndroidDatabase.getInstance(app)
        val id = requireNotNull(account.id)
        val feed = db.feedDao().queryAll(id).single { it.name == "OrigRead LAN fixture" }
        val articles = db.articleDao().queryAllByFeedId(id, feed.id)
        val expected = InstrumentationRegistry.getArguments().getString("count")!!.toInt()
        check(articles.size == expected) { "expected=$expected actual=${articles.size}" }
        val titles = articles.associateBy { it.title }
        repeat(expected) { index ->
            val article = titles.getValue("Sync item $index")
            check(article.link == "https://example.org/roundtrip/$index")
            check(article.rawDescription.contains("原文🌍-$index-终"))
        }
        app.localRssService.markAsStarred(account, titles.getValue("Sync item 0").id, true)
        return articles.size
    }

    /** 桌面端修改已读后，重复同步必须继续保留两端各自更改的字段。 */
    private suspend fun verifyReturn(): Int {
        val db = AndroidDatabase.getInstance(app)
        val id = app.accountService.getCurrentAccountId()
        val feed = db.feedDao().queryAll(id).single { it.name == "OrigRead LAN fixture" }
        val rows = db.articleDao().queryAllByFeedId(id, feed.id)
        val row = rows.single { it.title == "Sync item 0" }
        check(row.isStarred && !row.isUnread)
        return rows.size
    }

    /** 保留配对端点、关闭 LAN 后，收藏和已读只能经过独立服务器。 */
    private suspend fun cloudRoundTrip(port: String, input: java.io.BufferedReader, send: (String) -> Unit) {
        val lan = manager.listEndpoints().single { it.transport == "LAN" }
        manager.setLanSyncEnabled(false).join()
        send("OFFLINE")
        check(input.readLine() == "CLOUD")
        manager.saveEndpoint(AndroidSyncEndpointConfig(syncSpaceId = lan.syncSpaceId, baseUrl = "http://127.0.0.1:$port"))
        synchronize()
        val account = app.accountService.getCurrentAccount()
        val db = AndroidDatabase.getInstance(app)
        val id = requireNotNull(account.id)
        val feed = db.feedDao().queryAll(id).single { it.name == "OrigRead LAN fixture" }
        suspend fun article() = db.articleDao().queryAllByFeedId(id, feed.id).single { it.title == "Sync item 1" }
        app.localRssService.markAsStarred(account, article().id, true)
        synchronize()
        send("CLOUD_STAR")
        check(input.readLine() == "CLOUD_READ")
        synchronize()
        val row = article()
        check(row.isStarred && !row.isUnread)
        send("CLOUD_DONE")
    }
}
