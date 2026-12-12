package me.ash.reader.infrastructure.sync.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.*

/** 真实分页恢复和延迟队列；只替换持久库、网络和签名边界。 */
class SyncPagedSessionRecoveryTest {
    private class Fixture {
        val db: AndroidDatabase = mock()
        val store: SyncPagedSnapshotStore = mock()
        val lifecycle: SyncSnapshotLifecycle = mock()
        val transfer: SyncPagedSnapshotTransfer = mock()
        val peer: SyncEndpointSession = mock()
        val acceptance: SyncAuthProtocolObject = mock()
        val paged = SyncPagedSessionSnapshots(db, store, transfer).also {
            it.genesis = mock()
            it.exporter = mock()
            it.installer = mock()
            it.promotion = mock()
            it.validation = mock()
        }
        val lane = SyncReplicationLane.ARTICLE_STATE.wireName
        val lanes = setOf(lane)
        val coverage = mapOf(lane to mapOf("actor" to 1L))
        val preview = SyncPagedSnapshotManifest(
            formatVersion = PAGED_SNAPSHOT_FORMAT, snapshotBundleId = "preview", sourceSnapshotBundleId = "working",
            syncSpaceId = "space", snapshotClass = "WORKING", genesisBaselineId = "genesis", crossDbCutId = "cut",
            policyHash = "policy", capturedAt = 1L, lanes = listOf(SyncSnapshotLanePages(lane, "{}", emptyList(), 0)),
            coverage = coverage, requiredCoreShardIds = emptyList(), authStabilityCheckpoint = null,
            coverageCommitment = null, authorDeviceId = "owner", rootHash = "root", authorSignature = "signature",
        )
        val published = preview.copy(snapshotBundleId = "accepted", snapshotClass = "BOOTSTRAP_RECOVERY")
        val uploads = mutableListOf<SyncSnapshotBlobIndex>()
        var authorize: suspend () -> Unit = {}
        val context = SyncPagedSessionSnapshots.Context(
            session = peer, now = 1L, authorize = { authorize() },
            fetchBlobs = { error("unexpected download") }, uploadBlobs = { uploads += it },
        )

        /** 固定 preview 与晋升 ID 分离；本机安装返回自己的 journal 目标。 */
        suspend fun prepare() {
            whenever(db.syncProjectionMutex).thenReturn(Mutex())
            whenever(store.lifecycle).thenReturn(lifecycle)
            whenever(lifecycle.hold(any())).thenReturn("lease")
            whenever(acceptance.authObjectId).thenReturn("proof")
            whenever(paged.genesis.runPaged(any())).thenReturn(SyncGenesisCutoverResult("space", "session", "genesis", "cut", "working", 0))
            whenever(paged.exporter.manifest(any())).thenAnswer { call ->
                if (call.getArgument<SyncPagedSnapshotExport.Scope>(0).bundleId == "accepted") published else preview
            }
            whenever(paged.installer.install(any())).thenReturn(AndroidSnapshotInstallResult("preview", "space", 0, listOf(lane)))
            whenever(paged.promotion.variantId(preview, "BOOTSTRAP_RECOVERY")).thenReturn("accepted")
            whenever(paged.promotion.promote(any())).thenReturn(published)
        }

        /** retained 已覆盖时不能请求额外的 OWNER 授权。 */
        suspend fun recover(retained: SyncCoverage): String {
            val input = SyncPagedSessionSnapshots.Recovery(
                baseline = SyncPagedSessionSnapshots.Baseline(1, "space", lanes),
                pushOperations = {}, retained = { retained },
                accept = { id, _ ->
                    assertEquals("accepted", id)
                    acceptance
                },
            )
            return paged.recover(context, input)
        }

        /** 同一内容被两个不同的文章拥有者引用，两者都必须保留。 */
        fun records() {
            val manifest = SyncSnapshotRecord("BLOB_MANIFEST", "body", buildJsonObject { put("hash", "body") })
            val owners = listOf("first", "second").map { id ->
                SyncSnapshotRecord("BLOB_REFERENCE", id, buildJsonObject { put("hash", "body"); put("ownerEntitySyncId", id) })
            }
            whenever(store.records(any())).thenAnswer { call ->
                when (call.getArgument<SyncPagedSnapshotStore.RecordFilter>(0).kind) {
                    "BLOB_MANIFEST" -> sequenceOf(manifest)
                    "BLOB_REFERENCE" -> owners.asSequence()
                    else -> error("unexpected index")
                }
            }
        }
    }

    /** 只有准入后已经安装的全部域才消除合并，零前缀和其他域的同名基线都不算已观察。 */
    @Test fun observationUsesPublishedLanesAndLocalJournal(): Unit = runBlocking {
        val f = Fixture()
        val runtime: SyncRuntimeDao = mock()
        val genesis: SyncGenesisDao = mock()
        val journal: SyncRecoveryCapsuleEntity = mock()
        f.paged.owners = mock()
        f.paged.runtime = mock()
        whenever(f.db.syncRuntimeDao()).thenReturn(runtime)
        whenever(f.db.syncGenesisDao()).thenReturn(genesis)
        whenever(runtime.findBinding(1)).thenReturn(SyncLocalSpaceBindingEntity(1, "space", "STAGING", createdAt = 1, updatedAt = 2))
        whenever(genesis.findRecoveryCapsule("space", "snapshot-install:space")).thenReturn(journal)
        whenever(journal.reason).thenReturn("SNAPSHOT_INSTALL_READY")
        whenever(journal.targetSnapshotBundleId).thenReturn("installed-full")
        val record = SyncSnapshotRecord("GENESIS", "key", buildJsonObject { put("genesisBaselineId", "shared") })
        whenever(f.store.records(any())).thenAnswer { sequenceOf(record) }
        var published = mapOf("CORE_META" to listOf("shared"))
        whenever(f.paged.runtime.observedGenesisBaselines("space")).thenAnswer { published }
        whenever(f.paged.owners.afterPending<SyncPagedSessionSnapshots.Observation>(eq("space"), any()))
            .doSuspendableAnswer { it.getArgument<suspend () -> SyncPagedSessionSnapshots.Observation>(1).invoke() }
        val target = f.preview.copy(coverage = mapOf(f.lane to emptyMap()))
        val pending = f.paged.observe(f.context, 1, target)
        assertTrue(pending.mergeRequired)
        assertEquals("installed-full", pending.staged)
        published = published + (f.lane to listOf("shared"))
        val observed = f.paged.observe(f.context, 1, target)
        assertFalse(observed.mergeRequired)
        assertEquals("installed-full", observed.staged)
    }

    /** 无历史缺口时发送原始视图，不能误走接受变体。 */
    @Test fun retainedCoverageReturnsInstalledPreview(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        assertEquals("preview", f.recover(f.coverage))
        verify(f.transfer).push(argThat { manifest == f.preview })
        verify(f.peer, never()).acceptRecoverySnapshot(any(), any())
    }

    /** OWNER 接受的变体与本机要激活的根应当不同。 */
    @Test fun acceptedVariantDoesNotReplaceInstalledPreview(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        assertEquals("preview", f.recover(emptyMap()))
        verify(f.transfer).push(argThat { manifest == f.published })
        verify(f.peer).acceptRecoverySnapshot("accepted", f.acceptance)
    }

    /** 普通阶段无正文时，GC 新入队内容也应完整消费，且后续清空不重复发送。 */
    @Test fun finalPublicationRetainsEveryOwner(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        f.records()
        f.paged.flushLazyBlobs(f.context)
        val gc = f.preview.copy(snapshotClass = "GC_BASELINE", snapshotBundleId = "stable")
        whenever(f.paged.exporter.manifest(any())).thenReturn(gc)
        f.paged.push(f.context, SyncPagedSnapshotExport.Scope("stable", f.lanes))
        assertTrue(f.uploads.isEmpty())
        f.paged.flushLazyBlobs(f.context)
        f.paged.flushLazyBlobs(f.context)
        assertEquals(2, f.uploads.size)
        assertTrue("first" in f.uploads.first().blobReferenceIndexJson)
        assertTrue("second" in f.uploads.last().blobReferenceIndexJson)
    }

    /** 延迟阶段重新验证权限；撤销和取消必须终止消费，租约仍可释放。 */
    @Test fun revokedOrCancelledFlushCannotUpload(): Unit = runBlocking {
        for (failure in listOf(IllegalStateException("revoked"), CancellationException("cancelled"))) {
            val f = Fixture()
            f.prepare()
            f.records()
            f.paged.push(f.context, SyncPagedSnapshotExport.Scope("preview", f.lanes))
            f.authorize = { throw failure }
            val actual = runCatching { f.paged.flushLazyBlobs(f.context) }.exceptionOrNull()
            assertSame(failure, actual)
            assertTrue(f.uploads.isEmpty())
            f.paged.release(f.context)
            verify(f.lifecycle).release("preview", "lease")
        }
    }
}
