package me.ash.reader.infrastructure.sync

import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import java.io.BufferedReader
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Date
import android.util.Base64
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ash.reader.infrastructure.android.AndroidApp
import me.ash.reader.domain.model.article.Article
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.model.group.Group
import me.ash.reader.infrastructure.android.MainActivity
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.core.AndroidSyncEndpointConfig
import me.ash.reader.infrastructure.sync.core.SyncDeviceTestGraph
import org.junit.Assume.assumeNotNull
import org.junit.Test

/** 仅由本机双端联调脚本启动；测试 APK 不监听网络，不接收任意命令。 */
class DeviceRoundTripTest {
    // 启动后等待 Android 前台网络状态生效。
    private val listenerTimeoutMs = 15_000L
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AndroidApp
    private val manager get() = app.syncManager
    private val phoneOwner get() = InstrumentationRegistry.getArguments().getString("phoneOwner") == "true"

    /** 控制连接只传地址、人工确认码和结果；业务走正式配对、HTTPS 与 Room。 */
    @Test fun synchronizeWithDesktop() {
        val controlPort = InstrumentationRegistry.getArguments().getString("controlPort")
        assumeNotNull(controlPort)
        ActivityScenario.launch(MainActivity::class.java).use {
            Socket("127.0.0.1", requireNotNull(controlPort).toInt()).use { socket ->
                val input = socket.getInputStream().bufferedReader()
                val output = socket.getOutputStream().bufferedWriter()
                runBlocking { runConversation(input) { output.write(it + "\n"); output.flush() } }
            }
        }
    }

    /** DONE 是固定的原始往返边界；日常增量和 Cloud 在其后独立计时。 */
    private suspend fun runConversation(input: BufferedReader, send: (String) -> Unit) {
        try {
            app.accountService.currentAccountFlow.first { it != null }
            if (phoneOwner) prepareOwnerArticle()
            manager.activateGenesis()
            manager.setLanSyncEnabled(true).join()
            val port = withTimeout(listenerTimeoutMs) { manager.syncState.first { it.isLanEnabled }.lanPort }
            send("READY $port")
            // 由加入方主动发起配对，响应方保留自己的空间。
            val session = if (phoneOwner) {
                withTimeout(listenerTimeoutMs) { manager.syncState.first { it.activePairingSession != null }.activePairingSession!! }
            } else requireNotNull(manager.initiatePairing("127.0.0.1", input.readLine().toInt()))
            send("PAIR ${session.sessionId} ${session.sasCode}")
            check(input.readLine() == "MATCH")
            manager.confirmPairing(session.sessionId)
            send("CONFIRM")
            check(input.readLine() == "TRUST")
            if (phoneOwner) return cloudRoundTrip(input, send)
            synchronize()
            send("INSTALLED ${verifyArticlesAndStar()}")
            check(input.readLine() == "PULL")
            synchronize()
            send("CHECK")
            check(input.readLine() == "PUSH")
            synchronize()
            synchronize()
            send("DONE ${verifyReturn()}")
            val cloud = InstrumentationRegistry.getArguments().getString("cloud")
            if (cloud == "true") cloudRoundTrip(input, send) else dailyChanges(input, send)
        } finally {
            manager.setLanSyncEnabled(false).join()
        }
    }

    /** 由手机创建真实的来源和文章，桌面只能通过云端收到这份基线。 */
    private suspend fun prepareOwnerArticle() {
        val id = app.accountService.getCurrentAccountId()
        val db = AndroidDatabase.getInstance(app)
        val group = Group("owner-group", "手机空间", id)
        val feed = Feed(id = "owner-feed", name = "OrigRead LAN fixture", url = "https://example.org/phone",
            groupId = group.id, accountId = id)
        db.groupDao().insert(group)
        db.feedDao().insert(feed)
        db.articleDao().insert(Article(id = "owner-article", date = Date(), title = "Sync item 1",
            rawDescription = "来自手机的正文", shortDescription = "正文", link = "https://example.org/roundtrip/1",
            feedId = feed.id, accountId = id))
    }

    /** 只点查改动行；两个手动同步都须完成，不能把排队或后台尚在执行当作成功。 */
    private suspend fun dailyChanges(input: BufferedReader, send: (String) -> Unit) {
        check(input.readLine() == "SINGLE")
        synchronize()
        val db = AndroidDatabase.getInstance(app)
        val account = app.accountService.getCurrentAccount()
        val id = requireNotNull(account.id)
        val feed = db.feedDao().queryAll(id).single { it.name == "OrigRead LAN fixture" }
        val link = "https://example.org/roundtrip/0"
        val row = db.articleDao().queryArticlesByLinks(listOf(link), feed.id, id).single()
        check(row.isUnread && row.isStarred)
        send("SINGLE_OK")
        check(input.readLine() == "SMALL")
        app.localRssService.markAsStarred(account, row.id, false)
        app.localRssService.batchMarkAsRead(setOf(row.id), false, id)
        coroutineScope {
            val first = async { synchronize() }
            val second = async { synchronize() }
            first.await()
            second.await()
        }
        val after = requireNotNull(db.articleDao().queryById(row.id)).article
        check(!after.isStarred && !after.isUnread)
        send("SMALL_OK")
        check(input.readLine() == "RESTORE")
        synchronize()
        send("RESTORED ${verifyReturn()}")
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
    private suspend fun verifyArticlesAndStar(): String {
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
        return bodyEvidence(articles.map { it.title to it.rawDescription })
    }

    /** 桌面端修改已读后，重复同步必须继续保留两端各自更改的字段。 */
    private suspend fun verifyReturn(): String {
        val db = AndroidDatabase.getInstance(app)
        val id = app.accountService.getCurrentAccountId()
        val feed = db.feedDao().queryAll(id).single { it.name == "OrigRead LAN fixture" }
        val rows = db.articleDao().queryAllByFeedId(id, feed.id)
        val row = rows.single { it.title == "Sync item 0" }
        check(row.isStarred && !row.isUnread)
        return bodyEvidence(rows.map { it.title to it.rawDescription })
    }

    /** 以标题排序，每个 UTF-8 正文前加长度，避免单条边界变化被总长度掩盖。 */
    private fun bodyEvidence(rows: List<Pair<String, String>>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        for ((_, body) in rows.sortedBy { it.first }) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
            digest.update(bytes)
            total += bytes.size
        }
        return "${rows.size} $total ${Base64.encodeToString(digest.digest(), Base64.NO_WRAP)}"
    }

    /** 保留配对端点、关闭 LAN 后，收藏和已读只能经过独立服务器。 */
    private suspend fun cloudRoundTrip(input: BufferedReader, send: (String) -> Unit) {
        val lan = manager.listEndpoints().single { it.transport == "LAN" }
        manager.setLanSyncEnabled(false).join()
        send("OFFLINE")
        check(input.readLine() == "CLOUD")
        val url = requireNotNull(input.readLine())
        val cloud = AndroidSyncEndpointConfig(syncSpaceId = lan.syncSpaceId, baseUrl = url)
        val scope = manager.observeSettingsScope().first { it?.syncSpaceId == lan.syncSpaceId }!!
        check(manager.syncState.value.isOwner == phoneOwner)
        val setup = if (phoneOwner) requireNotNull(input.readLine()) else null
        manager.saveEndpointForSettings(cloud, scope, setup)
        check(manager.listEndpoints().single { it.endpointId == cloud.endpointId }.accessToken == null)
        synchronize()
        stopLanDuringCloud(lan, cloud)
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

    /** 先完成双端离线后的云同步，再单独打开手机监听；已禁用的配对端点不能参与这次传输。 */
    private suspend fun stopLanDuringCloud(lan: AndroidSyncEndpointConfig, cloud: AndroidSyncEndpointConfig) {
        val registry = EntryPointAccessors.fromApplication(app, SyncDeviceTestGraph::class.java).registry()
        val history = AndroidDatabase.getInstance(app).syncRunHistoryDao()
        manager.saveEndpoint(lan.copy(enabled = false))
        try {
            manager.setLanSyncEnabled(true).join()
            check(manager.syncState.value.isLanEnabled) { "手机 LAN 未成功开启" }
            var interruptedRun: String? = null
            val summary = registry.syncAll { progress ->
                if (progress.stage == "AUTHORIZING") {
                    // 协商已真实返回、授权交换尚未开始，暂停和恢复必须跨越同一条历史记录。
                    val active = checkNotNull(history.findLatestForEndpoint(cloud.endpointId))
                    check(active.transport == "CLOUD" && active.status == "RUNNING" && active.stage == progress.stage)
                    interruptedRun = active.runId
                    manager.setLanSyncEnabled(false).join()
                    val stopped = manager.syncState.value
                    check(!stopped.isLanRequested && !stopped.isLanEnabled && stopped.lanPort == null)
                    check(stopped.lastError == null) { "LAN 关闭失败：${stopped.lastError}" }
                }
            }
            check(summary.attempted == 1 && summary.succeeded == 1 && summary.completed) { "Cloud 同步失败：$summary" }
            val finished = checkNotNull(history.find(checkNotNull(interruptedRun)))
            check(finished.status == "SUCCEEDED" && finished.finishedAt != null) { "关闭 LAN 中断了 Cloud：$finished" }
        } finally {
            if (manager.syncState.value.isLanRequested) manager.setLanSyncEnabled(false).join()
            manager.saveEndpoint(lan)
        }
    }
}
