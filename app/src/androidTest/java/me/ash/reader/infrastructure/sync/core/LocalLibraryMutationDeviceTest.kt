package me.ash.reader.infrastructure.sync.core

import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Date
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.domain.model.account.Account
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.domain.model.article.Article
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.model.group.Group
import me.ash.reader.domain.repository.EVICTED_ARTICLE_PARENT
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.db.SqliteConfigDocumentStore
import me.ash.reader.infrastructure.json.JsonRuleRepository
import me.ash.reader.infrastructure.rsshub.RssHubSettingsRepository
import me.ash.reader.infrastructure.rsshub.RssHubSubscriptionRepository
import me.ash.reader.infrastructure.website.WebsiteParsePreferenceRepository
import me.ash.reader.infrastructure.website.WebsiteRuleRepository
import me.ash.reader.infrastructure.android.AndroidApp
import me.ash.reader.infrastructure.android.MainActivity
import me.ash.reader.infrastructure.sync.identity.SyncCanonicalIdentity
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 在真实 Room 表及独立见证目录验证本机写入，不借助远端重放制造本机状态。 */
class LocalLibraryMutationDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    @get:Rule val files = TemporaryFolder(app.cacheDir)
    private val isolated = object : ContextWrapper(app) {
        override fun getNoBackupFilesDir(): File = files.root
    }
    private val actor = SyncWritableActorContext(1, "space", "device", "actor", SyncSpaceLifecycleState.ACTIVE)
    private val feed = Feed(id = "feed", name = "订阅", url = "https://example.org/feed", groupId = "g", accountId = 1)
    private val rows = SyncSnapshotSqlRows()

    /** 保留原子见证文件和 Reader 事务的真实提交顺序。 */
    private fun fixture(work: suspend (AndroidDatabase, LocalMutationJournal) -> Unit) = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(app, AndroidDatabase::class.java).build()
        try {
            val witness = AndroidSyncRollbackWitnessStore(isolated)
            witness.replaceDevice(actor.deviceId, "installation")
            val journal = LocalMutationJournal(db, SyncOutboxAllocator(witness), SyncBlobStateService(db))
            work(db, journal)
        } finally {
            db.close()
        }
    }

    /** 回调抛出见证同类错误也不能重新执行业务；未绑定账户不读同步配置。 */
    @Test fun failedCallbackIsNotRepeatedOrReinterpreted() = fixture { db, journal ->
        val runtime = db.syncRuntimeDao()
        val witness = AndroidSyncRollbackWitnessStore(isolated)
        val authority = SyncActorAuthority(runtime, witness, setOf(db.syncOutboxDao()))
        val capture = LibrarySyncMutationCapture(app, db, SyncRuntimeCoordinator(db, authority)).also {
            it.identities = LocalMutationIdentities(db)
            it.journal = journal
        }
        db.accountDao().insert(Account(id = 1, name = "测试", type = AccountType.Local))
        runtime.upsertBinding(SyncLocalSpaceBindingEntity(1, "space", "ACTIVE", createdAt = 1, updatedAt = 1))
        val error = SyncActorRollbackDetectedException("callback")
        var calls = 0
        var reads = 0
        val field = LibrarySyncMutationCapture.ArticleField("isUnread", false) { reads++; emptyList() }
        for (account in listOf(1, 2)) {
            val thrown = runCatching {
                capture.captureArticleField<Unit>(account, field) {
                    calls++
                    throw error
                }
            }.exceptionOrNull()
            assertEquals(error, thrown)
        }
        assertEquals(2, calls)
        assertEquals(1, reads)
        assertEquals(1, runtime.listActors("space").size)
    }

    /** 在实际文档读取点记录屏障和事务状态，并验证本机网络历史无需等待业务写连接。 */
    @Test fun reconciliationReadsDocumentsUnderBarrierBeforeRoomWrite() = fixture { db, journal ->
        val reads = mutableListOf<Pair<Boolean, Boolean>>()
        val suffix = UUID.randomUUID().toString()
        val context = object : ContextWrapper(isolated) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                super.getSharedPreferences("$name-$suffix", mode)

            override fun getFilesDir(): File {
                reads.add(db.syncProjectionMutex.isLocked to db.inTransaction())
                return files.root
            }
        }
        val settings = RssHubSettingsRepository(context, db)
        val runtime = db.syncRuntimeDao()
        val authority = SyncActorAuthority(runtime, AndroidSyncRollbackWitnessStore(isolated), setOf(db.syncOutboxDao()))
        val coordinator = SyncRuntimeCoordinator(db, authority)
        db.accountDao().insert(Account(id = 1, name = "测试", type = AccountType.Local))
        runtime.upsertBinding(SyncLocalSpaceBindingEntity(1, "space", "ACTIVE", createdAt = 1, updatedAt = 1))
        coordinator.currentWritableContext(1)
        val pages = SyncPagedSnapshotStore(app)
        try {
            val fields = SyncFieldStateRows(db, rows)
            val documents = SqliteConfigDocumentStore(db)
            val reconciler = SyncExternalConfigReconciler(db, coordinator, journal)
            reconciler.websites = WebsiteRuleRepository(context, documents)
            reconciler.jsonRules = JsonRuleRepository(context, documents)
            reconciler.settings = settings
            reconciler.preferences = WebsiteParsePreferenceRepository(context, documents)
            reconciler.sources = RssHubSubscriptionRepository(context, settings, db)
            reconciler.identities = LocalMutationIdentities(db)
            reconciler.config = LocalConfigMutations(reconciler.identities)
            reconciler.feeds = LocalFeedConfigProjection(db, fields, SyncPagedFieldResolver(pages)).also { it.rows = rows }
            reads.clear()
            assertEquals(1, reconciler.reconcile("space"))
            assertEquals(0, reconciler.reconcile("space"))
            assertTrue(reads.isNotEmpty() && reads.all { it == (true to false) })
            concurrentHistory(db, settings)
        } finally {
            pages.database.close()
        }
    }

    /** 独立线程必须能在 Room 尚未释放事务时完成纯本机历史写入。 */
    private suspend fun concurrentHistory(db: AndroidDatabase, settings: RssHubSettingsRepository) {
        val executor = Executors.newSingleThreadExecutor()
        try {
            db.withTransaction {
                val task = executor.submit { settings.recordSuccess("https://example.org") }
                task.get(HISTORY_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            }
        } finally {
            executor.shutdown()
        }
    }

    /** 先插入普通业务行，再由正式分页创世生成映射。清理前没有任何本机 UPSERT 或父字段。 */
    @Test fun nativeGenesisRetainsClearedChildrenUntilFeedDeletion() {
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.IO) {
                val application = app.applicationContext as AndroidApp
                application.accountService.currentAccountFlow.first { it != null }
                val account = application.accountService.addAccount(Account(name = "清理后删源", type = AccountType.Local))
                val accountId = checkNotNull(account.id)
                val db = application.androidDatabase
                val source = feed.copy(id = "source-$accountId", accountId = accountId, groupId = "group-$accountId")
                db.groupDao().insert(Group(source.groupId, "本机清理", accountId))
                db.feedDao().insert(source)
                val manual = Article(id = "manual-$accountId", date = Date(), title = "手动", rawDescription = "正文",
                    shortDescription = "", link = "https://example.org/manual", feedId = source.id, accountId = accountId)
                val automatic = manual.copy(id = "auto-$accountId", link = "https://example.org/auto",
                    isUnread = false, updateAt = Date(0L))
                db.articleDao().insert(manual, automatic)
                val space = application.syncManager.activateGenesis().syncSpaceId
                val owners = listOf(manual, automatic).map {
                    checkNotNull(db.syncIdentityMappingDao().findByLocalId(space, "article", it.id))
                }
                for (owner in owners) assertNull(db.syncInboxDao().findFieldVersion(space, "article", owner.syncId, "feedSyncId"))
                val service = application.localRssService
                assertEquals(listOf(automatic.id), service.clearKeepArchivedArticles(accountId).map { it.id })
                service.deleteArticles(feed = source)
                assertEquals(0, db.articleDao().countByFeedId(accountId, source.id))
                assertEquals(owners.size, markerCount(db, space))
                for (owner in owners) assertNull(db.syncInboxDao().findTombstone(space, "article", owner.syncId))
                service.deleteFeed(source)
                assertEquals(0, markerCount(db, space))
                for (owner in owners) {
                    val tombstone = checkNotNull(db.syncInboxDao().findTombstone(space, "article", owner.syncId))
                    assertEquals(owner.generation, tombstone.entityGeneration)
                }
            }
        }
    }

    /** 只检查测试空间的清理凭证，其他账户的状态不能影响断言。 */
    private fun markerCount(db: AndroidDatabase, space: String): Int {
        val sql = "SELECT COUNT(*) FROM local_config_state WHERE `key` GLOB '$EVICTED_ARTICLE_PARENT' || hex(?) || ':*'"
        return db.openHelper.writableDatabase.query(sql, arrayOf(space)).use { cursor ->
            check(cursor.moveToFirst())
            cursor.getInt(0)
        }
    }

    /** A→F1，B→F2 是同一写者的后继。清空实体行后删除 F1 不能顺带删除 F2 的文章。 */
    @Test fun removedFeedUsesWinningAliasParentAfterCleanup() = fixture { db, journal ->
        val pages = SyncPagedSnapshotStore(app)
        try {
            val fields = SyncFieldStateRows(db, rows)
            val identities = LocalMutationIdentities(db)
            val deletes = LocalLibraryDeletes(db, identities, fields)
            deletes.retained = SyncRetainedFieldMerge(db, rows, fields).also {
                it.aliases = AndroidSyncAliasResolver(db)
                it.resolver = SyncPagedFieldResolver(pages)
            }
            val library = LocalLibraryMutations(LocalLibrarySelection(db), identities, deletes)
            val next = feed.copy(id = "F2", url = "https://example.org/next")
            val owner = movedArticle(db, journal, next)
            addAliasBody(db)
            db.articleDao().clearFeedArticles(1, next.id, false)
            for (source in listOf(feed, next)) {
                db.withTransaction {
                    val scope = SyncLibrarySelection(feedIds = setOf(source.id), cascade = true)
                    val result = library.edit(actor, scope) { db.feedDao().delete(source) }
                    val expected = if (source == feed) listOf("feed") else listOf("article", "feed")
                    assertEquals(expected, result.changes.map { it.owner.type })
                    journal.append(actor, result.changes)
                }
                val first = db.syncInboxDao().findTombstone("space", "article", owner.syncId)
                val other = db.syncInboxDao().findTombstone("space", "article", "B")
                if (source == feed) {
                    assertNull(first)
                    assertNull(other)
                } else assertEquals(checkNotNull(first).copy(entitySyncId = "B"), other)
            }
            val hash = SyncBlobPayloadCodec.articleFullContentReference("正文").manifest.hash
            assertEquals(1L, db.syncBlobDao().listReferencesForBlob("space", hash).single().ownerEntityGeneration)
        } finally {
            pages.database.close()
        }
    }

    /** 使用真实本机见证和寄存器分配两条顺序操作；B 只拥有逻辑父字段，没有独立业务行。 */
    private suspend fun movedArticle(db: AndroidDatabase, journal: LocalMutationJournal, next: Feed): SyncIdentityMappingEntity {
        db.syncRuntimeDao().upsertBinding(SyncLocalSpaceBindingEntity(1, "space", "ACTIVE", createdAt = 1, updatedAt = 1))
        db.groupDao().insert(Group("g", "分组", 1))
        db.feedDao().insert(feed, next)
        db.articleDao().insert(Article(id = "row", date = Date(), title = "测试", rawDescription = "正文",
            shortDescription = "", link = "https://example.org/article", feedId = next.id, accountId = 1))
        val owner = SyncIdentityMappingEntity("space", "article", "row", "A", createdAt = 1, updatedAt = 1)
        val parents = listOf(feed, next).map { owner.copy(entityType = "feed", localId = it.id, syncId = it.id) }
        db.syncInboxDao().insertLocalMappings(parents + owner + owner.copy(entityType = "group", localId = "g", syncId = "G"))
        aliases(db, "article", owner.syncId)
        val changes = parents.zip(listOf("A", "B")).map { (parent, id) ->
            val relation = buildJsonObject {
                put("feedSyncId", parent.syncId)
                put("feedGeneration", parent.generation)
            }
            LocalMutation(owner = owner.localKey().copy(id = id), lane = SyncReplicationLane.ARTICLE_STATE,
                type = SyncMutationType.UPSERT, fields = relation)
        }
        db.withTransaction { journal.append(actor, changes) }
        return owner
    }

    /** 同一哈希的下一代引用不能被当前组件的全局删除移除。 */
    private suspend fun addAliasBody(db: AndroidDatabase) {
        val blobs = SyncBlobStateService(db)
        val manifest = SyncBlobPayloadCodec.articleFullContentReference("正文").manifest
        blobs.registerManifest(manifest)
        for (generation in listOf(0L, 1L)) {
            blobs.addReference("space", SyncBlobReferenceWire(
                "ARTICLE_STATE", "article", "B", generation, SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND, manifest.hash,
            ))
        }
    }

    /** 仅 B 有逻辑配置，A 持物理行；稀疏偏好与显式缺席均不得反向发布。 */
    @Test fun reconciliationUsesLogicalAliasParentAndSparseDefaults() = fixture { db, journal ->
        val pages = SyncPagedSnapshotStore(app)
        try {
            val projection = LocalFeedConfigProjection(db, SyncFieldStateRows(db, rows), SyncPagedFieldResolver(pages))
                .also { it.rows = rows }
            aliases(db, "feed", "A")
            val physical = SyncIdentityMappingEntity("space", "feed", "local", "A", createdAt = 1, updatedAt = 1)
            val scope = projection.scope("space", mapOf(physical.localId to physical))
            val config = LocalConfigMutations(LocalMutationIdentities(db))
            val type = SyncEntityType.WEBSITE_PARSE_PREFERENCE
            val id = SyncCanonicalIdentity.configRuleSyncId(type, "B")
            db.syncInboxDao().upsertTombstone(SyncTombstoneEntity("space", type.wireName, id, 0L,
                SyncVersionToken.operation("old", "CONFIG", 1L), updatedAt = 1))
            for (absent in listOf(false, true)) {
                val value = buildJsonObject {
                    put("feedSyncId", "B")
                    put("feedGeneration", 0L)
                    if (absent) put("__syncAbsent", true) else put("preferredRuleId", "r")
                }
                db.withTransaction {
                    val edits = ConfigEdits(type, mapOf("B" to value), emptySet(), setOf("B"))
                    val changes = config.publish("space", edits)
                    assertEquals(1L, changes.single().owner.generation)
                    journal.append(actor, changes)
                }
                val actual = if (absent) emptyMap() else mapOf("local" to buildJsonObject {
                    put("preferredRuleId", "r")
                    put("preferredRuleName", JsonNull)
                    put("dynamicRenderingEnabled", false)
                })
                val diff = projection.reconcile(scope, type, actual)
                assertTrue(diff.changed.isEmpty() && diff.removed.isEmpty())
            }
        } finally {
            pages.database.close()
        }
    }

    /** 使用实际别名组件构建逻辑投影。 */
    private suspend fun aliases(db: AndroidDatabase, type: String, left: String) {
        AndroidSyncAliasResolver(db).recordSnapshotEdge(AndroidSyncAliasResolver.Edge(
            space = "space", payload = SyncAliasEdgePayloadV1(type, left, 0L, "B", 0L), sourceOperationId = null, now = 1L,
        ))
    }

    private companion object {
        /** 锁序退化时终止当前等待并释放 Room 事务，避免阻塞其余设备用例。 */
        const val HISTORY_TIMEOUT_SECONDS = 5L
    }
}
