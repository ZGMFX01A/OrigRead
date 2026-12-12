package me.ash.reader.infrastructure.rss

import android.content.Context
import java.util.Date
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ash.reader.domain.model.article.Article
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.core.*
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingDao
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.*

/** 真实投影与按需恢复调用同一缓存，通过挂起点固定检查和清除的交错顺序。 */
class ReaderCacheLifecycleTest {
    @get:Rule val temp = TemporaryFolder()

    private class Fixture(val cache: ReaderContentCache) {
        val db: AndroidDatabase = mock()
        val blobs: SyncBlobDao = mock()
        val runtime: SyncRuntimeDao = mock()
        val inbox: SyncInboxDao = mock()
        val mappings: SyncIdentityMappingDao = mock()
        val store: SyncLocalBlobStore = mock()
        val eviction: SyncLocalEvictionService = mock()
        val aliases: AndroidSyncAliasResolver = mock()
        val coordinator: SyncRuntimeCoordinator = mock()
        val selection = SyncArticleBodySelection(db, aliases, eviction).also { it.fields = mock() }
        val rss: RssHelper = mock()
        val mutations = LibrarySyncMutationCapture(
            applicationContext = mock(), database = db, coordinator = coordinator, allocator = mock(),
            localBlobStore = store, blobState = SyncBlobStateService(db), localEviction = eviction,
        )
        val helper = ReaderCacheHelper(
            contentCache = cache, ioDispatcher = Dispatchers.IO, rssHelper = rss, syncMutations = mutations,
            database = db, syncBlobStore = store, bodySelection = selection,
        )
        val projection = SyncArticleBodyProjection(db, store, cache).also {
            it.selection = selection
            it.state = mock()
            it.policies = mock()
        }
        val article = Article(id = "local", date = Date(0), title = "正文", rawDescription = "", shortDescription = "",
            link = "https://example.org/item", feedId = "feed", accountId = 1)
        val peer = SyncSessionPeer(
            session = mock(), negotiation = SyncSessionNegotiation("space", "local", "peer", SyncPeerCapabilities()),
            binding = SyncLocalSpaceBindingEntity(1, "space", "ACTIVE", createdAt = 1L, updatedAt = 1L),
            options = SyncSessionOptions(), localPolicy = emptyMap(),
        )
        val manifest = SyncBlobPayloadCodec.articleFullContentReference("正文").manifest
        val owner = SyncBlobReferenceEntity("space", "ARTICLE_STATE", "article", "sync", 1L,
            SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND, manifest.hash, 1L)
        val mutex = Mutex()
        var evicted = false
        var afterCheck: suspend () -> Unit = {}
        var afterMark: suspend () -> Unit = {}

        /** 已绑定但暂停捕获时仍保留生产写入屏障，不生成同步操作。 */
        suspend fun paused(state: String) {
            whenever(runtime.findBinding(1)).thenReturn(peer.binding.copy(lifecycleState = state))
            whenever(coordinator.withLocalMutation<Any?>(any(), any())).doSuspendableAnswer { call ->
                val write = call.getArgument<suspend (SyncWritableActorContext?) -> Any?>(1)
                mutex.withLock { write(null) }
            }
            whenever(eviction.clearEvicted("space", "article", "sync", 1L, owner.referenceKind)).thenAnswer {
                check(mutex.isLocked)
                evicted = false
                1
            }
        }

        /** 模拟持久 DAO 的当前代次与清除可见性，文件和同步协调逻辑使用生产代码。 */
        suspend fun prepare() {
            whenever(db.syncProjectionMutex).thenReturn(mutex)
            whenever(db.syncRuntimeDao()).thenReturn(runtime)
            whenever(db.syncIdentityMappingDao()).thenReturn(mappings)
            whenever(db.syncInboxDao()).thenReturn(inbox)
            whenever(db.syncBlobDao()).thenReturn(blobs)
            whenever(runtime.findBinding(1)).thenReturn(peer.binding)
            whenever(runtime.findBindingBySpace("space")).thenReturn(peer.binding)
            val mapping = SyncIdentityMappingEntity("space", "article", "local", "sync", generation = 1L, createdAt = 1L, updatedAt = 1L)
            whenever(mappings.findByLocalId("space", "article", "local")).thenReturn(mapping)
            whenever(mappings.findBySyncId("space", "article", "sync")).thenReturn(mapping)
            whenever(aliases.componentMembers("space", "article", "sync", 1L)).thenReturn(setOf("sync"))
            whenever(aliases.resolveMapping("space", "article", "sync", 1L)).thenReturn(mapping)
            whenever(projection.policies.read("space")).thenReturn(emptyMap())
            whenever(blobs.listReferencesForBlob("space", manifest.hash)).thenReturn(listOf(owner))
            whenever(blobs.listReferencesForOwner("space", "ARTICLE_STATE", "article", "sync", 1L)).thenReturn(listOf(owner))
            whenever(store.readVerified(manifest.hash)).thenReturn("正文".toByteArray())
            whenever(blobs.findManifest(manifest.hash)).thenReturn(SyncBlobManifestEntity(
                hash = manifest.hash, totalBytes = manifest.totalBytes, availabilityPolicy = "LAZY",
                durability = "REHYDRATABLE", availabilityState = "BLOB_FAILED", referenceCount = 2L,
            ))
            whenever(blobs.isArticleBodyEvicted(1, "local")).thenAnswer { evicted }
            whenever(blobs.pendingArticleBody(any(), anyOrNull())).thenReturn(false)
            whenever(blobs.evictArticleBody(eq(1), eq("local"), any())).doSuspendableAnswer {
                evicted = true
                afterMark()
            }
            whenever(eviction.isEvicted("space", "article", "sync", 1L, owner.referenceKind)).doSuspendableAnswer {
                val observed = evicted
                afterCheck()
                observed
            }
        }
    }

    /** 使用与阅读页相同的原子文件缓存，在独立临时目录检查最终文件事实。 */
    private suspend fun fixture(): Fixture {
        val context = mock<Context>()
        whenever(context.cacheDir).thenReturn(temp.newFolder())
        return Fixture(ReaderContentCache(context, Dispatchers.IO)).also { it.prepare() }
    }

    /** 投影或按需恢复先看到未驱逐，清除必须等本轮发布后再删，不能被晚到的写入覆盖。 */
    @Test fun evictionWinsAfterInFlightProjectionOrRestore(): Unit = runBlocking {
        for (onDemand in listOf(false, true)) {
            val f = fixture()
            val checked = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            f.afterCheck = { checked.complete(Unit); release.await() }
            val writer = async(start = CoroutineStart.UNDISPATCHED) {
                if (onDemand) assertEquals("正文", f.helper.readFullContent(f.article).getOrThrow())
                else assertTrue(f.projection.publish(f.peer, f.manifest))
            }
            checked.await()
            val deletion = async(start = CoroutineStart.UNDISPATCHED) { f.helper.deleteCacheFor("local", 1) }
            val waiting = !deletion.isCompleted && !f.evicted
            release.complete(Unit)
            writer.await()
            assertTrue(waiting)
            assertTrue(deletion.await())
            assertTrue(f.evicted)
            assertTrue(runCatching { f.cache.read("local", 1) }.exceptionOrNull() is ReaderCacheMissException)
        }
    }

    /** 先提交驱逐的清除即使尚未删文件，后到的读取和物化也必须等清除结束再看当前标记。 */
    @Test fun evictionWinsBeforeProjectionAndRestore(): Unit = runBlocking {
        val f = fixture()
        f.cache.write("旧正文", "local", 1)
        val marked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        f.afterMark = { marked.complete(Unit); release.await() }
        val deletion = async(start = CoroutineStart.UNDISPATCHED) { f.helper.deleteCacheFor("local", 1) }
        marked.await()
        val projection = async(start = CoroutineStart.UNDISPATCHED) { f.projection.publish(f.peer, f.manifest) }
        val reading = async(start = CoroutineStart.UNDISPATCHED) { f.helper.readFullContent(f.article) }
        val waiting = !projection.isCompleted && !reading.isCompleted
        release.complete(Unit)
        assertTrue(deletion.await())
        assertTrue(waiting)
        assertFalse(projection.await())
        assertTrue(reading.await().exceptionOrNull() is ReaderCacheMissException)
        assertTrue(runCatching { f.cache.read("local", 1) }.exceptionOrNull() is ReaderCacheMissException)
    }

    /** 删除失败保留原异常，磁盘残留不能重新作为可读正文或快照内容。 */
    @Test fun failedDeleteKeepsEvictionAndHidesOldCache(): Unit = runBlocking {
        val f = Fixture(mock())
        f.prepare()
        val failure = IllegalStateException("delete failed")
        whenever(f.cache.delete("local", 1)).thenThrow(failure)
        whenever(f.cache.read("local", 1)).thenReturn("旧正文")
        assertSame(failure, runCatching { f.helper.deleteCacheFor("local", 1) }.exceptionOrNull())
        assertTrue(f.evicted)
        assertTrue(f.helper.readFullContent(f.article).exceptionOrNull() is ReaderCacheMissException)
        val snapshot = f.mutex.withLock { f.helper.readFullContentForAccount(1, "local") }
        assertTrue(snapshot.exceptionOrNull() is ReaderCacheMissException)
        verifyNoInteractions(f.store)
    }

    /** 按需读取只恢复一篇，另一拥有者的 BLOB_FAILED 不能被提前改为 READY。 */
    @Test fun demandReadLeavesOtherOwnersRetryable(): Unit = runBlocking {
        val f = fixture()
        whenever(f.blobs.listReferencesForBlob("space", f.manifest.hash)).thenReturn(
            listOf(f.owner, f.owner.copy(ownerEntitySyncId = "second")),
        )
        assertEquals("正文", f.helper.readFullContent(f.article).getOrThrow())
        assertEquals("正文", f.cache.read("local", 1))
        verify(f.blobs, never()).updateAvailability(any(), any(), anyOrNull(), anyOrNull(), any())
    }

    /** 未绑定账户无需身份、授权或 Outbox；重复删除仍返回文件系统的实际结果。 */
    @Test fun unboundAccountCanReadAndDelete(): Unit = runBlocking {
        val f = fixture()
        val article = f.article.copy(accountId = 2)
        whenever(f.blobs.isArticleBodyEvicted(2, "local")).thenReturn(false)
        f.cache.write("本机正文", "local", 2)
        assertEquals("本机正文", f.helper.readFullContent(article).getOrThrow())
        assertTrue(f.helper.deleteCacheFor("local", 2))
        assertFalse(f.helper.deleteCacheFor("local", 2))
        assertTrue(f.helper.readFullContent(article).exceptionOrNull() is ReaderCacheMissException)
        verifyNoInteractions(f.store)
    }

    /** 分页安装退出 Reader 事务后才取一次投影屏障，回放写入不重入同一把锁。 */
    @Test fun pagedRestoreSerializesItsEvictionCheckAndWrite(): Unit = runBlocking {
        val f = fixture()
        val applier = mock<AndroidSyncBusinessApplier>()
        val identities = SyncPagedEntityIdentity(f.db).also { it.aliases = f.aliases }
        val restore = SyncPagedReaderRestore(f.db, identities, applier)
        val state = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"entitySyncId":"sync","generation":1,"fields":{"fullContentHash":"body"}}"""
        ) as kotlinx.serialization.json.JsonObject
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val expected = AndroidSyncBusinessApplier.ArticleAttachment(
            syncSpaceId = "space", entitySyncId = "sync", generation = 1L, localAccountId = 1, localArticleId = "local", hash = "body",
        )
        whenever(applier.materializeSnapshotArticleFullContent(expected)).doSuspendableAnswer {
            reached.complete(Unit)
            release.await()
            assertTrue(f.helper.writeContentToCacheFromSync(1, "正文", "local"))
        }
        val writer = async(start = CoroutineStart.UNDISPATCHED) {
            restore.materializeAttachment(SyncPagedReaderRestore.Options(accountId = 1, space = "space", value = state, now = 1L))
        }
        reached.await()
        val deletion = async(start = CoroutineStart.UNDISPATCHED) { f.helper.deleteCacheFor("local", 1) }
        val waiting = !deletion.isCompleted && !f.evicted
        release.complete(Unit)
        writer.await()
        assertTrue(waiting)
        assertTrue(deletion.await())
        assertTrue(runCatching { f.cache.read("local", 1) }.exceptionOrNull() is ReaderCacheMissException)
    }

    /** 标记失败不能假装已删除，更不能在文件丢失后又从未被驱逐的 Blob 恢复。 */
    @Test fun markerFailureStopsBeforeDeletingFile(): Unit = runBlocking {
        val f = fixture()
        f.cache.write("原正文", "local", 1)
        val failure = IllegalStateException("marker write failed")
        doThrow(failure).whenever(f.blobs).evictArticleBody(eq(1), eq("local"), any())
        val thrown = runCatching { f.helper.deleteCacheFor("local", 1) }.exceptionOrNull()
        assertSame(failure, thrown)
        assertEquals("原正文", f.cache.read("local", 1))
    }

    /** 非捕获账户重新抓取成功后仍能离线阅读，不写 Outbox；失败保留原代次的驱逐。 */
    @Test fun pausedAndPreparingRefetchClearOnlyAfterSuccessfulPublication(): Unit = runBlocking {
        for (state in listOf("PAUSED", "PREPARING")) {
            val f = fixture()
            f.paused(state)
            f.helper.deleteCacheFor("local", 1)
            assertTrue(f.evicted)
            f.helper.writeContentToCache("重新抓取", f.article)
            assertFalse(f.evicted)
            assertEquals("重新抓取", f.helper.readFullContent(f.article).getOrThrow())
            verify(f.db, never()).syncOutboxDao()
            verifyNoInteractions(f.store)
        }
        val f = Fixture(mock())
        f.prepare()
        f.paused("PAUSED")
        f.evicted = true
        val failure = IllegalStateException("cannot write")
        whenever(f.cache.write("重新抓取", f.article)).thenThrow(failure)
        assertSame(failure, runCatching { f.helper.writeContentToCache("重新抓取", f.article) }.exceptionOrNull())
        assertTrue(f.evicted)
    }

    /** 失败后磁盘仍有上一篇正文；补齐前快照不得消费它，用户读取按当前胜者重试并保留真实错误。 */
    @Test fun failedProjectionHidesOldBodyUntilRepaired(): Unit = runBlocking {
        val f = Fixture(mock())
        f.prepare()
        val failure = IllegalStateException("cache full")
        val hash = f.manifest.hash
        var cached = "旧正文"
        var pending = false
        f.projection.state = SyncBlobStateService(f.db)
        whenever(f.blobs.requireArticleProjection("space", hash)).thenAnswer { pending = true; Unit }
        whenever(f.blobs.pendingArticleBody(eq(1), anyOrNull())).thenAnswer { pending }
        whenever(f.cache.read("local", 1)).thenAnswer { cached }
        whenever(f.cache.write("正文", "local", 1)).thenThrow(failure).thenThrow(failure).thenAnswer { cached = "正文"; Unit }
        val thrown = runCatching { f.projection.publish(f.peer, f.manifest) }.exceptionOrNull()
        assertSame(failure, thrown)
        assertTrue(pending)
        assertEquals("旧正文", cached)
        assertTrue(f.helper.readFullContentForAccount(1, "local").exceptionOrNull() is ReaderCacheMissException)
        assertSame(failure, f.helper.readOrFetchFullContent(f.article).exceptionOrNull())
        assertEquals("正文", f.helper.readFullContent(f.article).getOrThrow())
        assertEquals("正文", f.helper.readFullContentForAccount(1, "local").getOrThrow())
        verify(f.blobs, never()).completeArticleProjection(any(), any())
        verifyNoInteractions(f.rss)
    }

    /** 缺清单、本机读错、写缓存失败均是可展示错误，不允许变成重新抓取。 */
    @Test fun restoreFailuresAreResultsAndDoNotFetchSource(): Unit = runBlocking {
        val missing = fixture()
        whenever(missing.blobs.findManifest(missing.manifest.hash)).thenReturn(null)
        val error = missing.helper.readOrFetchFullContentForReading(missing.article).exceptionOrNull()
        assertTrue(error is IllegalStateException && missing.manifest.hash in error.message.orEmpty())
        verifyNoInteractions(missing.rss)
        val reader = fixture()
        val readError = IllegalStateException("blob storage failed")
        whenever(reader.store.readVerified(reader.manifest.hash)).thenThrow(readError)
        val actual = reader.helper.readOrFetchFullContentForReading(reader.article).exceptionOrNull()
        assertEquals(readError.message, actual?.message)
        assertSame(readError, generateSequence(actual) { it.cause }.last())
        verifyNoInteractions(reader.rss)
        val writer = Fixture(mock())
        writer.prepare()
        whenever(writer.cache.read("local", 1)).doSuspendableAnswer { throw ReaderCacheMissException("absent") }
        val writeError = IllegalStateException("cache storage failed")
        whenever(writer.cache.write("正文", "local", 1)).thenThrow(writeError)
        assertSame(writeError, writer.helper.readOrFetchFullContentForReading(writer.article).exceptionOrNull())
        verifyNoInteractions(writer.rss)
    }

    /** 取消始终离开协程控制流，不能包装为一次可见获取失败。 */
    @Test fun cancellationEscapesRestoration(): Unit = runBlocking {
        val f = fixture()
        val cancellation = kotlinx.coroutines.CancellationException("stop")
        whenever(f.store.readVerified(f.manifest.hash)).thenThrow(cancellation)
        val thrown = runCatching { f.helper.readOrFetchFullContentForReading(f.article) }.exceptionOrNull()
        assertTrue(thrown is kotlinx.coroutines.CancellationException)
        assertSame(cancellation, generateSequence(thrown) { it.cause }.last())
        verifyNoInteractions(f.rss)
    }

    /** 重复历史引用必须服从字段胜者，不按字典顺序选择；同代墓碑不得恢复。 */
    @Test fun restoreUsesWinnerAndRespectsTombstone(): Unit = runBlocking {
        val f = fixture()
        val old = f.owner.copy(hash = "old")
        whenever(f.blobs.listReferencesForOwner("space", "ARTICLE_STATE", "article", "sync", 1L))
            .thenReturn(listOf(old, f.owner))
        val field = SyncFieldStateRows.Field("space", "article", "sync", SYNC_ARTICLE_FULL_CONTENT_FIELD)
        whenever(f.selection.fields.find(field)).thenReturn(SyncFieldVersionEntity(
            "space", "article", "sync", SYNC_ARTICLE_FULL_CONTENT_FIELD, 1L, "winner",
            valueJson = kotlinx.serialization.json.JsonPrimitive(f.manifest.hash).toString(), updatedAt = 1L,
        ))
        assertEquals("正文", f.helper.readFullContent(f.article).getOrThrow())
        verify(f.store, never()).readVerified("old")
        f.cache.delete("local", 1)
        whenever(f.inbox.findTombstone("space", "article", "sync")).thenReturn(
            SyncTombstoneEntity("space", "article", "sync", 1L, "delete", updatedAt = 1L))
        assertTrue(f.helper.readFullContent(f.article).exceptionOrNull() is ReaderCacheMissException)
    }

    /** 同一代的别名可持有正文引用；切换账户不能越过原空间绑定。 */
    @Test fun aliasReferenceIsScopedToTheRequestAccount(): Unit = runBlocking {
        val f = fixture()
        whenever(f.aliases.componentMembers("space", "article", "sync", 1L)).thenReturn(setOf("sync", "alias"))
        whenever(f.eviction.isEvicted("space", "article", "alias", 1L, f.owner.referenceKind)).thenReturn(false)
        whenever(f.blobs.listReferencesForOwner("space", "ARTICLE_STATE", "article", "sync", 1L)).thenReturn(emptyList())
        whenever(f.blobs.listReferencesForOwner("space", "ARTICLE_STATE", "article", "alias", 1L))
            .thenReturn(listOf(f.owner.copy(ownerEntitySyncId = "alias")))
        whenever(f.selection.fields.candidates(any())).thenReturn(emptySequence())
        assertEquals("正文", f.helper.readFullContent(f.article).getOrThrow())
        assertTrue(f.helper.readFullContent(f.article.copy(accountId = 2)).exceptionOrNull() is ReaderCacheMissException)
        verify(f.store).readVerified(f.manifest.hash)
    }
}
