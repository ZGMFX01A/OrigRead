package me.ash.reader.infrastructure.sync.core

import android.content.ContextWrapper
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.rometools.rome.feed.synd.SyndFeedImpl
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import me.ash.reader.domain.model.account.Account
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.model.feed.SourceType
import me.ash.reader.domain.model.group.Group
import me.ash.reader.domain.service.LocalSourceService
import me.ash.reader.domain.service.rebindJsonSource
import me.ash.reader.infrastructure.android.AndroidApp
import me.ash.reader.infrastructure.android.MainActivity
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.db.SqliteConfigDocumentStore
import me.ash.reader.infrastructure.json.JsonArticleParser
import me.ash.reader.infrastructure.json.JsonRebindRequest
import me.ash.reader.infrastructure.json.JsonRule
import me.ash.reader.infrastructure.json.JsonRuleRepository
import me.ash.reader.infrastructure.json.JsonSourceHelper
import me.ash.reader.infrastructure.json.JsonSourceProbeResult
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 使用正式来源锁、Room 和真实规则文档，检查已确认 JSON 订阅的短提交区。 */
class LocalJsonSourceRepairDeviceTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AndroidApp
    @get:Rule val files = TemporaryFolder(app.cacheDir)
    private val graph by lazy { EntryPointAccessors.fromApplication(app, SyncDeviceTestGraph::class.java) }
    private val page = "https://example.org/page"
    private val rule = JsonRule(id = "repair-api", name = "修复", hosts = listOf("example.org"),
        endpoint = "/posts", itemsPath = "$.data[*]", titlePath = "$.title", linkPath = "$.url")
    private val probe = JsonSourceProbeResult(rule, "https://example.org/posts", SyndFeedImpl())

    /** 已完成首次创世的来源通过设置页实际入口重绑，订阅地址与本机寄存器必须指向同一探测结果。 */
    @Test fun confirmedRepairWaitsBeforeCaptureAndCommitsTogether() {
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.IO) {
                app.accountService.currentAccountFlow.first { it != null }
                val account = checkNotNull(app.accountService.addAccount(Account(name = "JSON 修复", type = AccountType.Local)).id)
                val db = app.androidDatabase
                val feed = Feed(id = "json-$account", name = "JSON", url = "https://example.org/original",
                    groupId = "group-$account", accountId = account, sourceType = SourceType.JSON)
                db.groupDao().insert(Group(feed.groupId, "测试", account))
                db.feedDao().insert(feed)
                val space = app.syncManager.activateGenesis().syncSpaceId
                val request = JsonRebindRequest(feed, page, probe)
                checkLockOrder(app.localRssService.localSourceService, request)
                app.localRssService.rebindJsonSource(request)
                assertEquals(probe.endpointUrl, db.feedDao().queryById(feed.id)?.url)
                assertEquals(rule, graph.jsonRules().subscriptionRule(feed.id, probe.endpointUrl))
                val mapping = checkNotNull(db.syncIdentityMappingDao().findByLocalId(space, "feed", feed.id))
                val field = checkNotNull(db.syncInboxDao().findFieldVersion(space, "feed", mapping.syncId, "url"))
                assertEquals(JsonPrimitive(probe.endpointUrl).toString(), field.valueJson)
            }
        }
    }

    /** 持有抓取使用的同源锁时，重绑不能先进入捕获，更不能占有 Room 后再等待抓取。 */
    private suspend fun checkLockOrder(service: LocalSourceService, request: JsonRebindRequest) = coroutineScope {
        val stopped = IllegalStateException("capture reached")
        val waiting = graph.jsonSources().withSubscriptionLock(request.feed.id) {
            val repair = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { service.rebindJsonSubscription(request) { throw stopped } }.exceptionOrNull()
            }
            assertFalse(repair.isCompleted)
            repair
        }
        assertSame(stopped, waiting.await())
    }

    /** 在首个文件路径读取点即检查线程及 monitor，防止退化时真的阻塞在第二条 SQLite 写连接上。 */
    @Test fun bindingAndRuleChangesKeepTheRoomConnection(): Unit = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(app, AndroidDatabase::class.java).build()
        lateinit var rules: JsonRuleRepository
        val context = object : ContextWrapper(app) {
            override fun getFilesDir(): File {
                check(db.inTransaction()) { "JSON binding left the caller's Room transaction" }
                check(!Thread.holdsLock(rules)) { "JSON repository monitor precedes SQLite" }
                return files.root
            }
        }
        try {
            rules = JsonRuleRepository(context, SqliteConfigDocumentStore(db))
            val helper = JsonSourceHelper(rules, JsonArticleParser(), OkHttpClient(), Dispatchers.IO)
            val feed = Feed(id = "json", name = "JSON", url = page, groupId = "group", accountId = 1, sourceType = SourceType.JSON)
            val request = JsonRebindRequest(feed, page, probe)
            helper.withSubscriptionLock(feed.id) {
                db.withTransaction {
                    rules.saveRule(rule)
                    helper.replaceLocked(request) { assertTrue(db.inTransaction()) }
                    rules.setEnabled(rule.id, false)
                    assertFalse(rules.listSyncRules().single().enabled)
                    assertEquals(rule, rules.subscriptionBinding(feed.id)?.rule)
                }
            }
            val reopened = JsonRuleRepository(app, SqliteConfigDocumentStore(db))
            assertEquals(rule, reopened.subscriptionBinding(feed.id)?.rule)
            assertFalse(reopened.listSyncRules().single().enabled)
        } finally {
            db.close()
        }
    }
}
