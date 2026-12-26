package me.ash.reader.infrastructure.sync.core

import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.*

/** 使用真实分块、日志、旧快照和缺件补齐流程，在网络响应和相邻拥有者之间改变准入。 */
class SyncBlobDownloadAuthorizationTest {
    private class Fixture(streaming: Boolean = false, paged: Boolean = false) {
        val lanes = linkedSetOf("CORE_META", "AI_HISTORY")
        val session = mock<SyncEndpointSession>()
        val policies = mock<SyncLocalLanePolicy>()
        val business = mock<AndroidSyncBusinessApplier>()
        val state = mock<SyncBlobStateService>()
        val resources = SyncBlobResources(business, state, SyncBlobTransferCoordinator(state))
        val dao = mock<SyncGenesisDao>()
        val installer = mock<AndroidSnapshotInstallService>()
        val remote = mock<SyncRemoteApplyCoordinator>()
        val ref = SyncBlobPayloadCodec.utf8TextReference(
            field = "body", referenceKind = "context", text = "data", durability = SyncBlobDurability.SYNC_DURABLE,
        )
        val manifest = ref.manifest
        val peer = SyncSessionPeer(
            session = session,
            negotiation = SyncSessionNegotiation(
                syncSpaceId = "space", localDeviceId = "local", remoteDeviceId = "cloud",
                capabilities = SyncPeerCapabilities(
                    streamingSnapshots = streaming, maxBlobChunkBytes = 2, pagedSnapshots = paged,
                    syncCompatibilityVersion = if (paged) SYNC_COMPATIBILITY_VERSION else null,
                ),
            ),
            binding = SyncLocalSpaceBindingEntity(1, "space", "ACTIVE", createdAt = 1, updatedAt = 1),
            options = SyncSessionOptions(now = 7L), localPolicy = emptyMap(),
        )
        val view = SyncRemoteWindow(peer)
        val progress = SyncSessionProgressLog(peer)
        val ledger = mock<AndroidSyncAuthLedgerService>()
        val authority = SyncSessionAuthority(peer, ledger, policies)
        val io = SyncSessionBlobIO(peer, resources, SyncSessionBlobIO.Events(view, progress, authority))
        var active = true
        var paused = false

        /** 远端视图仍允许传输；本机实时策略和旧快照作者的状态独立变化。 */
        suspend fun prepare() {
            whenever(session.getRemoteStateVector()).thenReturn(SyncStateVectorResponse())
            view.refresh()
            whenever(policies.read("space")).thenAnswer {
                if (paused) mapOf("AI_HISTORY" to "PAUSED") else emptyMap<String, String>()
            }
            whenever(state.transferAllowed("space", manifest.hash, view.policy)).thenReturn(true)
            whenever(business.shouldFetchBlob(eq("space"), any())).thenReturn(true)
            whenever(business.hasProjectionForEntity("message")).thenReturn(true)
            whenever(remote.trustedPeer("space", "writer")).thenReturn(SyncPeerKey("key"))
        }

        /** 同一份正文有两个连续块，末块收到后还需实时授权才准许发布。 */
        fun chunk(offset: Long, text: String) = SyncBlobChunkWire(
            hash = manifest.hash, offset = offset, totalBytes = manifest.totalBytes,
            bytesBase64 = Base64.getEncoder().encodeToString(text.toByteArray()),
            isFinal = offset + text.length == manifest.totalBytes,
        )

        /** 日志的正文不可延迟，直接进入同步下载。 */
        fun operation() = SyncOperationEnvelope(
            operationId = "op", syncSpaceId = "space", authorDeviceId = "writer", actorIncarnationId = "actor",
            replicationLaneId = "AI_HISTORY", sequence = 1, logicalClock = 1, causalContextJson = "{}", dependencyDotsJson = "[]",
            entityType = "message", entitySyncId = "first", entityGeneration = 1, operationType = "UPSERT",
            payloadSchemaVersion = 1, payloadJson = Json.encodeToString(mapOf("blobRefs" to listOf(ref))),
            schemaVersion = 1, createdWallClock = 1, payloadHash = "hash", signingDigest = "digest", authorSignature = "sig",
        )

        /** 首片无附件，第二片含一个扩展拥有者。 */
        fun wire(): SyncSnapshotBundleWire {
            val owner = SyncBlobReferenceWire(
                replicationLaneId = "AI_HISTORY", ownerEntityType = "message", ownerEntitySyncId = "first",
                ownerEntityGeneration = 1, referenceKind = ref.referenceKind, hash = manifest.hash,
            )
            val core = SyncSnapshotShardWire(
                replicationLaneId = "CORE_META", frontierJson = "{}", entityStateJson = "{}", fieldVersionStateJson = "{}",
                causalMetadataJson = "{}", genesisCoverageJson = "{}", deletionGenerationSummaryJson = "{}", contentHash = "core",
            )
            val extra = core.copy(
                replicationLaneId = "AI_HISTORY", contentHash = "extra",
                blobManifestIndexJson = Json.encodeToString(listOf(manifest)), blobReferenceIndexJson = Json.encodeToString(listOf(owner)),
            )
            return SyncSnapshotBundleWire(
                snapshotBundleId = "bundle", syncSpaceId = "space", snapshotClass = "GC_BASELINE", rootHash = "root",
                policyHash = "policy", capturedAt = 1, shards = listOf(core, extra), crossDbCutId = "cut", authorDeviceId = "writer",
            )
        }

        /** 云端不是原作者；所有后续授权必须仍覆盖整包而不是只核对附件的 AI 域。 */
        fun recovery(): SyncLegacyBaselineRecovery {
            val snapshots = SyncSnapshotBlobs(business, io)
            val input = SyncLegacyBaselineRecovery.Input(
                remote = remote, installer = installer, staging = SyncStreamStaging(peer, dao, snapshots),
                blobs = snapshots, progress = progress,
                admission = SyncSnapshotInstallJournal.Admission { original, selected ->
                    assertEquals("writer", original.createdByDeviceId)
                    assertEquals("root", original.rootHash)
                    assertEquals(lanes, selected)
                    check(active) { "AUTH_REVOKED" }
                },
            )
            return SyncLegacyBaselineRecovery(peer, input, mock())
        }
    }

    /** 首块在途时暂停拥有域，不允许继续 GET 或发布未完成内容。 */
    @Test fun pausedOperationCannotFetchSecondChunk(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        whenever(f.session.fetchBlob(f.manifest.hash, 0L, 2L)).thenAnswer {
            f.paused = true
            f.chunk(0L, "da")
        }
        val queue = SyncOperationBlobs(f.view, f.business, f.io)
        val failure = runCatching { queue.fetch(listOf(f.operation())) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().startsWith("LANE_POLICY_BLOCKED"))
        verify(f.session).fetchBlob(f.manifest.hash, 0L, 2L)
        verify(f.session, never()).fetchBlob(f.manifest.hash, 2L, 2L)
        verify(f.business, never()).persistFetchedBlob(any(), any())
        verify(f.state, never()).markReadyVerified(any(), any(), any())
    }

    /** 分页附件自身属于 AI 域，但首块返回时暂停文章域，整轮固定范围失效后不能再拉下一块。 */
    @Test fun pagedDownloadCannotShrinkScopeBetweenChunks(): Unit = runBlocking {
        val f = Fixture(paged = true)
        f.prepare()
        val peerKey = SyncConfirmedIdentity(f.peer.negotiation.remoteDeviceId, "key")
        whenever(f.session.authenticatedLanPeer).thenReturn(peerKey)
        whenever(f.ledger.isPairedMember("space", peerKey)).thenReturn(true)
        whenever(f.policies.read("space")).thenAnswer {
            if (f.paused) mapOf("ARTICLE_STATE" to "PAUSED") else emptyMap<String, String>()
        }
        val paged = mock<SyncPagedSessionSnapshots>()
        val snapshots = SyncSessionSnapshots(mock(), f.installer, paged)
        val links = SyncSessionSnapshots.Links(
            blobs = SyncSnapshotBlobs(f.business, f.io), auth = f.authority, push = mock(), progress = f.progress,
            tailReady = { error("Unexpected tail check") },
        )
        // 从实际会话装配处取得分页回调，不能在测试中自行拼接扩大后的授权范围。
        val exchange = snapshots.open(f.peer, f.view, links) as SyncPagedExchange
        exchange.flush()
        val context = argumentCaptor<SyncPagedSessionSnapshots.Context>()
        verify(paged).flushLazyBlobs(context.capture())
        whenever(f.session.fetchBlob(f.manifest.hash, 0L, 2L)).thenAnswer {
            f.paused = true
            f.chunk(0L, "da")
        }
        val index = SyncSnapshotBlobIndex.fromShard(f.wire().shards.last())
        val failure = runCatching { context.firstValue.fetchBlobs(index) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().startsWith("LANE_POLICY_BLOCKED"))
        verify(f.session).fetchBlob(f.manifest.hash, 0L, 2L)
        verify(f.session, never()).fetchBlob(f.manifest.hash, 2L, 2L)
        verify(f.business, never()).persistFetchedBlob(any(), any())
        verify(f.state, never()).markReadyVerified(any(), any(), any())
    }

    /** 已收齐且摘要匹配的旧单包附件仍不能越过末块等待期间的作者撤销。 */
    @Test fun legacyFinalResponseCannotPublishAfterRevocation(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        whenever(f.session.getLatestSnapshot("GC_BASELINE", f.lanes.toList())).thenReturn(f.wire())
        whenever(f.session.fetchBlob(f.manifest.hash, 0L, 2L)).thenReturn(f.chunk(0L, "da"))
        whenever(f.session.fetchBlob(f.manifest.hash, 2L, 2L)).thenAnswer {
            f.active = false
            f.chunk(2L, "ta")
        }
        val failure = runCatching { f.recovery().baseline(f.lanes) }.exceptionOrNull()
        assertEquals("AUTH_REVOKED", failure?.cause?.message)
        verify(f.session).fetchBlob(f.manifest.hash, 2L, 2L)
        verify(f.business, never()).persistFetchedBlob(any(), any())
        verify(f.state, never()).markReadyVerified(any(), any(), any())
        verifyNoInteractions(f.installer)
    }

    /** 查询下一片断点期间撤销，必须在缺片请求前停止，不能进入 READY。 */
    @Test fun streamRechecksWriterAfterLookingUpEachShard(): Unit = runBlocking {
        val f = Fixture(streaming = true)
        f.prepare()
        val wire = f.wire()
        val stream = SyncSnapshotWireCodec.toStreamManifest(wire).copy(sourceSnapshotBundleId = "source")
        whenever(f.session.getLatestSnapshotStreamManifest("GC_BASELINE", f.lanes.toList())).thenReturn(stream)
        whenever(f.session.fetchSnapshotStreamShard("source", "CORE_META")).thenReturn(wire.shards.first())
        whenever(f.dao.findStreamShardForStreaming("space", "bundle", "AI_HISTORY")).thenAnswer {
            f.active = false
            null
        }
        val failure = runCatching { f.recovery().baseline(f.lanes) }.exceptionOrNull()
        assertEquals("AUTH_REVOKED", failure?.cause?.message)
        verify(f.dao).upsertStreamShard(argThat { replicationLaneId == "CORE_META" })
        verify(f.session, never()).fetchSnapshotStreamShard("source", "AI_HISTORY")
        verify(f.dao, never()).upsertStreamStage(argThat { state == "READY" })
        verifyNoInteractions(f.installer)
    }

    /** 本地命中的扩展附件也要逐个发布，首个拥有者落库期间暂停后不得继续物化。 */
    @Test fun localRefillRechecksAfterPreviousOwner(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        val first = SyncBlobReferenceEntity(
            syncSpaceId = "space", replicationLaneId = "AI_HISTORY", ownerEntityType = "message", ownerEntitySyncId = "first",
            ownerEntityGeneration = 1, referenceKind = "context", hash = f.manifest.hash, createdAt = 1,
        )
        val second = first.copy(ownerEntitySyncId = "second")
        val item = SyncBlobRetryCandidate(f.manifest, listOf(first, second))
        whenever(f.state.listRetryableReferencedBlobs("space", f.peer.limit)).thenReturn(listOf(item))
        whenever(f.business.canApplyWithoutBlob("message", "context")).thenReturn(true)
        whenever(f.business.readLocalBlob("message", f.manifest.hash)).thenReturn("data".toByteArray())
        doAnswer { f.paused = true; Unit }.whenever(f.business).refillExtension(eq(first), eq(f.manifest), any())
        val refill = SyncReferencedBlobRefill(f.resources, f.io)
        val failure = runCatching { refill.run(f.peer, f.view) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().startsWith("LANE_POLICY_BLOCKED"))
        verify(f.business).refillExtension(eq(first), eq(f.manifest), any())
        verify(f.business, never()).refillExtension(eq(second), eq(f.manifest), any())
        verify(f.session, never()).fetchBlob(any(), any(), anyOrNull())
        verify(f.state, never()).markReadyVerified(any(), any(), any())
    }
}
