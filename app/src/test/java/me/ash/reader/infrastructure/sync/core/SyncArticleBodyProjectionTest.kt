package me.ash.reader.infrastructure.sync.core

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.rss.ReaderContentCache
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.*

class SyncArticleBodyProjectionTest {
    @get:Rule val temp = TemporaryFolder()

    private class Fixture(
        cache: ReaderContentCache,
        options: SyncSessionOptions = SyncSessionOptions(now = 7L),
        capabilities: SyncPeerCapabilities = SyncPeerCapabilities(),
    ) {
        val database: AndroidDatabase = mock()
        val runtime: SyncRuntimeDao = mock()
        val inbox: SyncInboxDao = mock()
        val blobs: SyncBlobDao = mock()
        val store: SyncLocalBlobStore = mock()
        val session: SyncEndpointSession = mock()
        val business: AndroidSyncBusinessApplier = mock()
        val authority: SyncSessionAuthority = mock()
        val state: SyncBlobStateService = mock()
        val manifest = SyncBlobPayloadCodec.articleFullContentReference("新正文").manifest
        val aliases: AndroidSyncAliasResolver = mock()
        val eviction: SyncLocalEvictionService = mock()
        val selection = SyncArticleBodySelection(database, aliases, eviction).also { it.fields = mock() }
        val projection = SyncArticleBodyProjection(database, store, cache).also {
            it.selection = selection
            it.policies = mock()
            it.state = state
        }
        val peer = SyncSessionPeer(
            session = session,
            negotiation = SyncSessionNegotiation("space", "local", "remote", capabilities),
            binding = SyncLocalSpaceBindingEntity(1, "space", "ACTIVE", createdAt = 1, updatedAt = 1),
            options = options, localPolicy = emptyMap(),
        )
        val view = SyncRemoteWindow(peer)
        val first = owner("first")
        val second = owner("second")

        /** 两篇当前文章共享同一正文，在不同路径分别覆盖可见缓存。 */
        suspend fun prepare() {
            whenever(database.syncProjectionMutex).thenReturn(Mutex())
            whenever(database.syncRuntimeDao()).thenReturn(runtime)
            whenever(database.syncInboxDao()).thenReturn(inbox)
            whenever(database.syncBlobDao()).thenReturn(blobs)
            whenever(runtime.findBindingBySpace("space")).thenReturn(peer.binding)
            whenever(blobs.listReferencesForBlob("space", manifest.hash)).thenReturn(listOf(first, second))
            whenever(projection.policies.read("space")).thenReturn(emptyMap())
            whenever(session.getRemoteStateVector()).thenReturn(SyncStateVectorResponse())
            whenever(store.readVerified(manifest.hash)).thenReturn("新正文".toByteArray())
            for (id in listOf("first", "second")) {
                val mapping = SyncIdentityMappingEntity("space", "article", id, id, generation = 1L, createdAt = 1L, updatedAt = 1L)
                whenever(aliases.componentMembers("space", "article", id, 1L)).thenReturn(setOf(id))
                whenever(blobs.listReferencesForOwner("space", "ARTICLE_STATE", "article", id, 1L)).thenReturn(listOf(owner(id)))
                whenever(aliases.resolveMapping("space", "article", id, 1L)).thenReturn(mapping)
                whenever(eviction.isEvicted("space", "article", id, 1L, SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND))
                    .thenReturn(false)
            }
            view.refresh()
        }

        /** 单条分页记录只携带一个拥有者，实际物化以当前库内全部有效引用为准。 */
        fun index(owner: SyncBlobReferenceEntity): SyncSnapshotBlobIndex {
            val ref = SyncBlobReferenceWire(owner.replicationLaneId, owner.ownerEntityType, owner.ownerEntitySyncId,
                owner.ownerEntityGeneration, owner.referenceKind, owner.hash)
            return SyncSnapshotBlobIndex(owner.replicationLaneId, Json.encodeToString(listOf(manifest)), Json.encodeToString(listOf(ref)))
        }

        /** 固定文章引用代次，测试会替换其中某个当前映射。 */
        fun owner(id: String) = SyncBlobReferenceEntity("space", "ARTICLE_STATE", "article", id, 1L,
            SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND, manifest.hash, 1L)

        /** 真实缓存投影与失败状态处理，远端测试仅替换分块传输边界。 */
        fun resources(transfer: SyncBlobTransferCoordinator = SyncBlobTransferCoordinator(state)) =
            SyncBlobResources(business, state, transfer).also { it.articles = projection }

        /** 实际会话的进度和域策略。 */
        fun io(resources: SyncBlobResources) =
            SyncSessionBlobIO(peer, resources, SyncSessionBlobIO.Events(view, SyncSessionProgressLog(peer), authority))
    }

    /** 首个附件已发送时撤销旧快照发布资格，同一片的下一项也不能再预约。 */
    @Test fun revokedSnapshotCannotReserveNextBlob(): Unit = runBlocking {
        val f = Fixture(mock(), capabilities = SyncPeerCapabilities(blobUploadReservations = true))
        f.prepare()
        val other = SyncBlobPayloadCodec.articleFullContentReference("另一篇正文").manifest
        val first = SyncBlobReferenceWire(
            replicationLaneId = "ARTICLE_STATE", ownerEntityType = "article", ownerEntitySyncId = "first",
            ownerEntityGeneration = 1L, referenceKind = f.first.referenceKind, hash = f.manifest.hash,
        )
        val second = first.copy(ownerEntitySyncId = "second", hash = other.hash)
        val index = SyncSnapshotBlobIndex(
            "ARTICLE_STATE", Json.encodeToString(listOf(f.manifest, other)), Json.encodeToString(listOf(first, second)),
        )
        whenever(f.state.transferAllowed("space", f.manifest.hash, f.view.policy)).thenReturn(true)
        whenever(f.business.readLocalBlob("article", f.manifest.hash)).thenReturn("新正文".toByteArray())
        var active = true
        whenever(f.session.pushBlob(any())).thenAnswer {
            active = false
            null
        }
        val snapshots = SyncSnapshotBlobs(f.business, f.io(f.resources()))
        val error = runCatching { snapshots.upload(index) { check(active) { "AUTH_REVOKED" } } }.exceptionOrNull()
        assertEquals("AUTH_REVOKED", error?.message)
        verify(f.session).reserveBlobUpload(SyncBlobUploadReservationWire(f.manifest, listOf(first)))
        verify(f.session, never()).reserveBlobUpload(argThat { manifest.hash == other.hash })
        verify(f.session).getBlobStatus(f.manifest.hash)
        verify(f.session, never()).getBlobStatus(other.hash)
        verify(f.session).pushBlob(any())
    }

    /** 分片导出时获准不代表取到本机文件后仍获准；读盘期间撤销不能发第一块。 */
    @Test fun revokedSnapshotStopsAfterLocalRead(): Unit = runBlocking {
        val f = Fixture(mock())
        f.prepare()
        val file = temp.newFile().apply { writeText("新正文") }
        whenever(f.state.transferAllowed("space", f.manifest.hash, f.view.policy)).thenReturn(true)
        var active = true
        whenever(f.business.localBlobFile("article", f.manifest.hash)).thenAnswer {
            active = false
            file
        }
        val snapshots = SyncSnapshotBlobs(f.business, f.io(f.resources()))
        val error = runCatching {
            snapshots.upload(f.index(f.first)) { check(active) { "AUTH_REVOKED" } }
        }.exceptionOrNull()
        assertEquals("AUTH_REVOKED", error?.message)
        verify(f.session).getBlobStatus(f.manifest.hash)
        verify(f.session, never()).pushBlob(any())
        verify(f.business, never()).readLocalBlob(any(), any())
    }

    /** 两个域共用一份必传内容，远端状态应答期间其中一域暂停，不能借另一域发包。 */
    @Test fun operationStatusWaitRechecksEveryOwnerLane(): Unit = runBlocking {
        val f = Fixture(mock(), capabilities = SyncPeerCapabilities(blobUploadReservations = true))
        f.prepare()
        val ref = SyncBlobPayloadCodec.articleFullContentReference("新正文")
        val article = SyncOperationEnvelope(
            operationId = "article-op", syncSpaceId = "space", authorDeviceId = "local", actorIncarnationId = "actor",
            replicationLaneId = "ARTICLE_STATE", sequence = 1L, logicalClock = 1L, causalContextJson = "{}", dependencyDotsJson = "[]",
            entityType = "article", entitySyncId = "first", entityGeneration = 1L, operationType = "UPSERT",
            payloadSchemaVersion = 1, payloadJson = Json.encodeToString(mapOf("blobRefs" to listOf(ref))),
            schemaVersion = 1, createdWallClock = 1L, payloadHash = "hash", signingDigest = "digest", authorSignature = "sig",
        )
        val message = article.copy(
            operationId = "message-op", replicationLaneId = "AI_HISTORY", entityType = "message", entitySyncId = "message",
            payloadJson = Json.encodeToString(mapOf("blobRefs" to listOf(ref.copy(referenceKind = "context")))),
        )
        whenever(f.state.transferAllowed("space", f.manifest.hash, f.view.policy)).thenReturn(true)
        whenever(f.business.readLocalBlob("article", f.manifest.hash)).thenReturn("新正文".toByteArray())
        var active = true
        val lanes = setOf("ARTICLE_STATE", "AI_HISTORY")
        whenever(f.authority.authorize(lanes, f.view)).thenAnswer { check(active) { "LANE_POLICY_BLOCKED" } }
        whenever(f.session.getBlobStatus(f.manifest.hash)).thenAnswer {
            active = false
            null
        }
        val queue = SyncOperationBlobs(f.view, f.business, f.io(f.resources()))
        val error = runCatching { queue.upload(listOf(article, message)) }.exceptionOrNull()
        assertEquals("LANE_POLICY_BLOCKED", error?.message)
        verify(f.session).reserveBlobUpload(argThat { references.map { it.replicationLaneId }.toSet() == lanes })
        verify(f.session, never()).pushBlob(any())
    }

    /** 使用真实文件缓存，以首次写入的旧正文检验命中路径是否会覆盖。 */
    private fun cache(): ReaderContentCache {
        val context = mock<Context>()
        whenever(context.cacheDir).thenReturn(temp.root)
        return ReaderContentCache(context, Dispatchers.IO)
    }

    /** 字节本地命中也必须替换旧缓存、补齐另一篇文章，并且同一哈希只解码一次。 */
    @Test fun localHitUpdatesAllOwnersOnce(): Unit = runBlocking {
        val cache = cache()
        val f = Fixture(cache)
        f.prepare()
        cache.write("旧正文", "first", 1)
        whenever(f.business.localBlobFile("article", f.manifest.hash)).thenReturn(temp.newFile())
        val snapshots = SyncSnapshotBlobs(f.business, f.io(f.resources()))
        val lanes = f.view.lanes
        snapshots.fetchPaged(f.index(f.first)) { f.authority.authorize(lanes, f.view) }
        snapshots.fetchPaged(f.index(f.second)) { f.authority.authorize(lanes, f.view) }
        verify(f.authority).authorize(lanes, f.view)
        assertEquals("新正文", cache.read("first", 1))
        assertEquals("新正文", cache.read("second", 1))
        verify(f.store).readVerified(f.manifest.hash)
        verify(f.state).markArticlesProjected("space", f.manifest, 7L)
        verify(f.session, never()).fetchBlob(any(), any(), anyOrNull())
    }

    /** 下载等待期间替换了引用，落盘回调只能覆盖仍引用该哈希的文章。 */
    @Test fun networkCompletionRechecksCurrentReferences(): Unit = runBlocking {
        val cache = cache()
        val f = Fixture(cache)
        f.prepare()
        cache.write("后来写入", "first", 1)
        cache.write("旧正文", "second", 1)
        val transfer = mock<SyncBlobTransferCoordinator>()
        val file = temp.newFile()
        whenever(f.business.createArticleBlobStagingFile(f.manifest.hash)).thenReturn(file)
        whenever(f.business.installFetchedArticleBlob(f.manifest.hash, file)).thenReturn(f.manifest.totalBytes)
        whenever(transfer.fetchToFile(any(), any(), any())).doSuspendableAnswer { call ->
            whenever(f.blobs.listReferencesForBlob("space", f.manifest.hash)).thenReturn(listOf(f.second))
            call.getArgument<suspend (File) -> Unit>(2).invoke(file)
        }
        val lanes = f.view.lanes
        SyncSnapshotBlobs(f.business, f.io(f.resources(transfer))).fetchPaged(f.index(f.first)) {
            f.authority.authorize(lanes, f.view)
        }
        // 此处替换了分块传输，单独验证文件就位后仍先核实权限再读取正式副本。
        val publication = inOrder(f.business, f.authority, f.store)
        publication.verify(f.business).installFetchedArticleBlob(f.manifest.hash, file)
        publication.verify(f.authority).authorize(lanes, f.view)
        publication.verify(f.store).readVerified(f.manifest.hash)
        assertEquals("后来写入", cache.read("first", 1))
        assertEquals("新正文", cache.read("second", 1))
    }

    /** 纯正文和非正文引用都走文件请求，传输边界必须拿到完整分页授权而非单一文章域。 */
    @Test fun pagedArticleRequestsRetainTheFullScope(): Unit = runBlocking {
        for (kind in listOf(SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND, "attachment")) {
            val f = Fixture(mock())
            f.prepare()
            val lanes = f.view.lanes
            val transfer = mock<SyncBlobTransferCoordinator>()
            whenever(f.business.shouldFetchBlob(eq("space"), any())).thenReturn(true)
            whenever(f.business.createArticleBlobStagingFile(f.manifest.hash)).thenReturn(temp.newFile())
            whenever(f.authority.authorize(lanes, f.view)).thenThrow(IllegalStateException("LANE_POLICY_BLOCKED"))
            // 仅取出文件请求执行其真实准入回调，不替代正式文件发布。
            whenever(transfer.fetchToFile(any(), any(), any())).doSuspendableAnswer { call ->
                call.getArgument<SyncBlobTransferCoordinator.Request>(0).authorize()
                fail("Article-only authorization bypassed paged scope")
            }
            val blobs = SyncSnapshotBlobs(f.business, f.io(f.resources(transfer)))
            val index = f.index(f.first.copy(referenceKind = kind))
            val error = runCatching {
                blobs.fetchPaged(index) { f.authority.authorize(lanes, f.view) }
            }.exceptionOrNull()
            assertEquals("LANE_POLICY_BLOCKED", error?.message)
            verify(transfer).fetchToFile(any(), any(), any())
            verify(f.business, never()).installFetchedArticleBlob(any(), any())
            verifyNoInteractions(f.store)
        }
    }

    /** 旧代次、驱逐和域暂停均不能恢复已弃用的阅读缓存。 */
    @Test fun staleGenerationEvictionAndPauseDoNotWrite(): Unit = runBlocking {
        val cache = mock<ReaderContentCache>()
        val f = Fixture(cache)
        f.prepare()
        whenever(f.aliases.resolveMapping("space", "article", "first", 1L)).thenReturn(null)
        whenever(f.eviction.isEvicted("space", "article", "second", 1L, SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND))
            .thenReturn(true)
        val io = f.io(f.resources())
        io.fetchArticle(f.manifest, false)
        verifyNoInteractions(cache, f.store)
        whenever(f.projection.policies.read("space")).thenReturn(mapOf("ARTICLE_STATE" to "PAUSED"))
        val error = runCatching { io.fetchArticle(f.manifest, false) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().startsWith("LANE_POLICY_BLOCKED"))
        verifyNoInteractions(cache)
    }

    /** 同代删除与不同字段胜者都高于快照中仍保留的旧引用。 */
    @Test fun staleReferenceCannotOverrideDeletionOrNewWinner(): Unit = runBlocking {
        val cache = mock<ReaderContentCache>()
        val f = Fixture(cache)
        f.prepare()
        val deleted = SyncTombstoneEntity("space", "article", "first", 1L, "delete", updatedAt = 1L)
        whenever(f.inbox.findTombstone("space", "article", "first")).thenReturn(deleted)
        val field = SyncFieldStateRows.Field("space", "article", "second", SYNC_ARTICLE_FULL_CONTENT_FIELD)
        whenever(f.selection.fields.find(field)).thenReturn(SyncFieldVersionEntity(
            "space", "article", "second", SYNC_ARTICLE_FULL_CONTENT_FIELD, 1L, "winner",
            valueJson = Json.encodeToString("replacement-hash"), updatedAt = 2L,
        ))
        f.io(f.resources()).fetchArticle(f.manifest, false)
        verifyNoInteractions(cache, f.store)
        verify(f.session, never()).fetchBlob(any(), any(), anyOrNull())
    }

    /** 缓存写失败须保留本空间的待补齐记录；物理副本继续服务其他账户。 */
    @Test fun materializationFailureCanResumeLocally(): Unit = runBlocking {
        val cache = mock<ReaderContentCache>()
        val f = Fixture(cache)
        f.prepare()
        whenever(cache.read(any<String>(), any())).thenReturn("旧正文")
        val failure = IllegalStateException("disk full")
        whenever(cache.write("新正文", "second", 1)).thenThrow(failure).thenReturn(Unit)
        whenever(f.business.localBlobFile("article", f.manifest.hash)).thenReturn(temp.newFile())
        val resources = f.resources()
        val io = f.io(resources)
        val error = runCatching { io.fetchArticle(f.manifest, false) }.exceptionOrNull()
        assertRecoveredFailure(failure, error)
        val recorded = argumentCaptor<Throwable>()
        verify(f.state).recordArticleFailure(eq("space"), eq(f.manifest.hash), recorded.capture())
        assertRecoveredFailure(failure, recorded.firstValue)
        verify(f.state, never()).markFailed(any(), any(), any())
        verify(f.state, never()).markReadyVerified(any(), any(), any())
        verify(f.state, never()).markArticlesProjected(any(), any(), any())
        whenever(f.state.listRetryableReferencedBlobs("space", f.peer.limit))
            .thenReturn(listOf(SyncBlobRetryCandidate(f.manifest, listOf(f.first, f.second))))
        SyncReferencedBlobRefill(resources, io).run(f.peer, f.view)
        verify(cache, times(2)).write("新正文", "second", 1)
        verify(f.state).markArticlesProjected("space", f.manifest, 7L)
    }

    /** 首项已驱逐，即使物理状态仍是缺件也不会占用唯一预算；下一条有效引用真正进入传输。 */
    @Test fun evictedHeadDoesNotConsumeRefillBudget(): Unit = runBlocking {
        val cache = cache()
        val f = Fixture(cache, SyncSessionOptions(maxOperations = 1, now = 7L))
        f.prepare()
        val stale = SyncBlobPayloadCodec.articleFullContentReference("已驱逐").manifest
        val first = SyncBlobRetryCandidate(stale, listOf(f.first.copy(hash = stale.hash)), lastAccessedAt = 1)
        val second = SyncBlobRetryCandidate(f.manifest, listOf(f.second), lastAccessedAt = 2)
        whenever(f.blobs.listReferencesForBlob("space", stale.hash)).thenReturn(first.references)
        whenever(f.blobs.listReferencesForBlob("space", f.manifest.hash)).thenReturn(second.references)
        whenever(f.eviction.isEvicted("space", "article", "first", 1L, f.first.referenceKind)).thenReturn(true)
        whenever(f.state.listRetryableReferencedBlobs("space", 1)).thenReturn(listOf(first))
        whenever(f.state.listRetryableReferencedBlobs("space", 1, first)).thenReturn(listOf(second))
        val transfer = mock<SyncBlobTransferCoordinator>()
        val file = temp.newFile()
        whenever(f.business.createArticleBlobStagingFile(f.manifest.hash)).thenReturn(file)
        whenever(f.business.installFetchedArticleBlob(f.manifest.hash, file)).thenReturn(f.manifest.totalBytes)
        whenever(transfer.fetchToFile(any(), any(), any())).doSuspendableAnswer { call ->
            call.getArgument<suspend (File) -> Unit>(2).invoke(file)
        }
        val resources = f.resources(transfer)
        SyncReferencedBlobRefill(resources, f.io(resources)).run(f.peer, f.view)
        verify(f.blobs).completeArticleProjection("space", stale.hash)
        verify(f.store, never()).readVerified(stale.hash)
        verify(transfer).fetchToFile(any(), any(), any())
        verify(f.state).markArticlesProjected("space", f.manifest, 7L)
        assertEquals("新正文", cache.read("second", 1))
    }

    /** 使用生产的清单校验、失败登记和按篇发布流程，仅替换文件及数据库边界。 */
    private fun Fixture.applier(cache: me.ash.reader.infrastructure.rss.ReaderCacheHelper) =
        AndroidSyncBusinessApplier(
            database = database, localBlobStore = store, blobState = SyncBlobStateService(database), localEviction = eviction,
            readerCacheHelper = cache, articleFilterRepository = mock(), websiteRuleRepository = mock(),
            jsonRuleRepository = mock(), rssHubSettingsRepository = mock(), rssHubSubscriptionRepository = mock(),
            websiteParsePreferenceRepository = mock(),
        )

    /** 缺清单或已验证正文与清单长度矛盾是快照错误；真实 DAO 故障也不能降为普通缺件。 */
    @Test fun snapshotManifestFailureNeverPublishesOrSilentlySkips(): Unit = runBlocking {
        val f = Fixture(mock())
        f.prepare()
        val cache = mock<me.ash.reader.infrastructure.rss.ReaderCacheHelper>()
        val applier = f.applier(cache)
        val hash = f.manifest.hash
        val input = AndroidSyncBusinessApplier.ArticleAttachment(
            syncSpaceId = "space", entitySyncId = "first", generation = 1, localAccountId = 1, localArticleId = "first", hash = hash,
        )
        val malformed = SyncBlobManifestEntity(hash = hash, totalBytes = f.manifest.totalBytes + 1L,
            availabilityPolicy = "LAZY", durability = "REHYDRATABLE", availabilityState = "READY")
        val failure = IllegalStateException("manifest read failed")
        whenever(f.blobs.findManifest(hash)).thenReturn(null).thenReturn(malformed).thenThrow(failure)
        val absent = runCatching { applier.materializeSnapshotArticleFullContent(input) }.exceptionOrNull()
        assertTrue(absent is SnapshotCorruptedError && absent.message.orEmpty().contains(hash))
        val invalid = runCatching { applier.materializeSnapshotArticleFullContent(input) }.exceptionOrNull()
        assertTrue(invalid is SnapshotCorruptedError && invalid.message.orEmpty().contains("size"))
        val error = runCatching { applier.materializeSnapshotArticleFullContent(input) }.exceptionOrNull()
        assertRecoveredFailure(failure, error)
        verify(f.blobs, times(3)).requireArticleProjection("space", hash)
        verify(f.blobs, never()).updateAvailability(any(), any(), anyOrNull(), anyOrNull(), any())
        verifyNoInteractions(cache)
    }

    /** 分页单篇缓存失败必须保留本空间待办，不能清掉同哈希其他文章的失败。 */
    @Test fun singleSnapshotOwnerNeverConfirmsSharedContent(): Unit = runBlocking {
        val f = Fixture(mock())
        f.prepare()
        val cache = mock<me.ash.reader.infrastructure.rss.ReaderCacheHelper>()
        val applier = f.applier(cache)
        val hash = f.manifest.hash
        val stored = SyncBlobManifestEntity(hash = hash, totalBytes = f.manifest.totalBytes, availabilityPolicy = "LAZY",
            durability = "REHYDRATABLE", availabilityState = "READY", referenceCount = 2L)
        whenever(f.blobs.findManifest(hash)).thenReturn(stored)
        val input = AndroidSyncBusinessApplier.ArticleAttachment(
            syncSpaceId = "space", entitySyncId = "first", generation = 1, localAccountId = 1, localArticleId = "first", hash = hash,
        )
        val failure = IllegalStateException("cache failed")
        whenever(cache.writeContentToCacheFromSync(1, "新正文", "first")).thenThrow(failure)
        whenever(cache.writeContentToCacheFromSync(1, "新正文", "second")).thenReturn(true)
        val actual = runCatching { applier.materializeSnapshotArticleFullContent(input) }.exceptionOrNull()
        assertRecoveredFailure(failure, actual)
        verify(f.blobs).requireArticleProjection("space", hash)
        applier.materializeSnapshotArticleFullContent(input.copy(entitySyncId = "second", localArticleId = "second"))
        verify(f.blobs, never()).completeArticleProjection(any(), any())
        verify(f.blobs, never()).updateAvailability(any(), any(), anyOrNull(), anyOrNull(), any())
    }

    /** 状态表自身写失败时必须保留首个投影错误，次生异常随原错误返回。 */
    @Test fun recordingFailureDoesNotMaskMaterializationError(): Unit = runBlocking {
        val state = mock<SyncBlobStateService>()
        val transfer = SyncBlobTransferCoordinator(state)
        val primary = IllegalStateException("cache write")
        val secondary = IllegalStateException("state write")
        whenever(state.markFailed("hash", "cache write", 1L)).thenThrow(secondary)
        val thrown = runCatching { transfer.failTransfer("hash", primary, 1L) }.exceptionOrNull()
        assertRecoveredFailure(primary, thrown)
        assertRecoveredFailure(secondary, primary.suppressed.single())
    }

    /** 协程恢复栈帧可能创建异常副本；同时检查外层类型、消息和原始根因身份。 */
    private fun assertRecoveredFailure(expected: Throwable, actual: Throwable?) {
        assertEquals(expected.javaClass, actual?.javaClass)
        assertEquals(expected.message, actual?.message)
        assertSame(expected, generateSequence(actual) { it.cause }.last())
    }
}
