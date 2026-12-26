package me.ash.reader.infrastructure.sync.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.core.SyncPagedMergeDelivery.Stage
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
        val runtime: SyncRuntimeDao = mock()
        val owner: SyncSnapshotSpaceOwner = mock()
        val merger: SyncPagedRecoveryMerge = mock()
        val deliveries: SyncPagedMergeDelivery = mock()
        val receiveJournal: SyncPagedSnapshotJournal = mock()
        val acceptance: SyncAuthProtocolObject = mock()
        val paged = SyncPagedSessionSnapshots(db, store, transfer).also {
            it.genesis = mock()
            it.exporter = mock()
            it.installer = mock()
            it.promotion = mock()
            it.validation = mock()
            it.merger = merger
            it.owners = owner
            it.deliveries = deliveries
            it.receiveJournal = receiveJournal
        }
        val recovery = SyncPagedInstallRecovery(db, store, owner).also {
            it.installer = paged.installer
            it.validation = paged.validation
            it.deliveries = deliveries
            it.receiveJournal = receiveJournal
            it.jobs = mock()
            it.auth = mock()
            it.remote = mock()
            it.localPolicy = mock()
        }
        val lane = SyncReplicationLane.ARTICLE_STATE.wireName
        val lanes = setOf(lane)
        private val binding = SyncLocalSpaceBindingEntity(1, "space", "ACTIVE", createdAt = 1, updatedAt = 1)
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
        var refreshCoverage: suspend () -> Unit = {}
        var tailReady = true
        val context = SyncPagedSessionSnapshots.Context(
            session = peer, now = 1L, authorize = { authorize() },
            fetchBlobs = { error("unexpected download") }, uploadBlobs = { uploads += it },
            identity = SyncPagedMergeSession("space", 1, "peer", null, lanes), refreshCoverage = { refreshCoverage() },
            tailReady = { tailReady },
        )

        /** 固定 preview 与晋升 ID 分离；本机安装返回自己的 journal 目标。 */
        suspend fun prepare() {
            whenever(db.syncRuntimeDao()).thenReturn(runtime)
            whenever(runtime.findBinding(1)).thenReturn(binding)
            whenever(runtime.findBindingBySpace("space")).thenReturn(binding)
            whenever(deliveries.pending(context.identity)).thenReturn(emptyList())
            whenever(owner.afterPending<Any?>(eq("space"), any())).doSuspendableAnswer {
                it.getArgument<suspend () -> Any?>(1).invoke()
            }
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

        /** 真实恢复入口分辨主动合并和被动安装，模拟上次安装已 READY 而新安装只持有 fence。 */
        suspend fun fencedPeer(): SyncSessionPeer {
            val genesis: SyncGenesisDao = mock()
            val previous = SyncRecoveryCapsuleEntity(
                capsuleId = "snapshot-install:space", syncSpaceId = "space", targetSnapshotBundleId = "previous",
                coverageJson = "{}", operationIdsJson = "[]", pendingOutboxIdsJson = "[]",
                recoveryStateJson = "{}", reason = "SNAPSHOT_INSTALL_READY", createdAt = 1L,
            )
            whenever(db.syncGenesisDao()).thenReturn(genesis)
            whenever(genesis.findRecoveryCapsule("space", previous.capsuleId)).thenReturn(previous)
            whenever(owner.current("space")).thenReturn(SyncSnapshotSpaceOwner.Record(
                space = "space", identity = "install:root:$lane", phase = "INSTALL", generation = 1L, state = "PAUSED",
            ))
            whenever(owner.installFence("space")).thenReturn(SyncSnapshotSpaceOwner.InstallFence(1, "root", lane, 1L))
            whenever(store.findVerifiedByRoot("space", "root")).thenReturn(preview)
            whenever(runtime.findDeviceIdentity()).thenReturn(
                SyncDeviceIdentityEntity(deviceId = "owner", witnessId = "witness", createdAt = 1L, updatedAt = 1L),
            )
            val identity = SyncConfirmedIdentity("peer", "key")
            whenever(peer.authenticatedLanPeer).thenReturn(identity)
            whenever(recovery.auth.isPairedMember("space", identity)).thenReturn(true)
            whenever(recovery.remote.trustedPeer("space", "peer")).thenReturn(SyncPeerKey("key"))
            whenever(recovery.auth.findActiveGrant("space", "peer")).thenReturn(ActiveAuthGrant("grant", 1L, false))
            whenever(recovery.localPolicy.read("space")).thenReturn(emptyMap())
            whenever(peer.getRemoteStateVector()).thenReturn(SyncStateVectorResponse())
            val caps = SyncPeerCapabilities(syncCompatibilityVersion = SYNC_COMPATIBILITY_VERSION, pagedSnapshots = true)
            return SyncSessionPeer(session = peer, negotiation = SyncSessionNegotiation("space", "owner", "peer", caps),
                binding = binding, options = SyncSessionOptions(), localPolicy = emptyMap())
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

    /** 暂停 owner 先还原原双根；未完成时绝不能先创建新的 Genesis capture。 */
    @Test fun pausedMergeResumesOriginalRootsBeforeCapture(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        val local = f.preview.copy(snapshotBundleId = "local", sourceSnapshotBundleId = "origin", authorDeviceId = "local")
        val target = f.preview.copy(snapshotBundleId = "target", sourceSnapshotBundleId = "remote-origin", authorDeviceId = "peer")
        val record = SyncSnapshotSpaceOwner.Record("space", "merge:old", "MERGE", 4L, "PAUSED")
        val fixed = SyncPagedRecoveryMerge.FixedInput(
            SyncPagedRecoveryMerge.Options(local, target, 2L),
            SyncPagedRecoveryMerge.OwnerContext(f.context.identity, record.identity),
        )
        whenever(f.owner.current("space")).thenReturn(record)
        whenever(f.merger.pendingInput(record, f.context.identity)).thenReturn(fixed)
        whenever(f.merger.merge(any(), any())).thenReturn(f.preview)
        f.paged.resumeMerge(f.context)
        verify(f.paged.genesis, never()).runPaged(any())
        verify(f.merger).merge(argThat { local.snapshotBundleId == "local" && target.snapshotBundleId == "target" }, any())
    }

    /** 合并期新草稿必须跨批构建、签名，再交尾部保全；安装已经开始则不得重新捕获半成品。 */
    @Test fun preJournalRecoveryPreservesReaderAndEditionBeforeTail(): Unit = runBlocking {
        val f = Fixture()
        val reader = mock<ReaderOperationBuilder>()
        val business = mock<AndroidSyncBusinessApplier>()
        val signer = mock<SyncOperationSigner>()
        val installer = SyncPagedSnapshotInstaller(f.db, f.store, mock()).also {
            it.capture = SyncLocalCapture(reader, business, signer)
            it.coverage = mock()
            it.extensions = emptySet()
            it.tail = mock()
        }
        val events = mutableListOf<String>()
        whenever(reader.buildPending(eq("space"), any(), any())).thenAnswer { events += "reader"; 1 }.thenReturn(0)
        whenever(business.buildExtensionPendingOperations(eq("space"), any(), any())).thenAnswer {
            events += "edition"
            1
        }.thenReturn(0)
        whenever(signer.signPending(eq("space"), any(), any())).thenAnswer { events += "sign"; 2 }.thenReturn(0)
        val current = SyncCoverageVector(applied = f.coverage)
        whenever(installer.coverage.current("space")).thenReturn(current)
        whenever(installer.coverage.merge(any(), eq(current))).thenReturn(current)
        whenever(installer.tail.prepare(any())).thenAnswer { events += "tail"; Unit }
        val options = SyncPagedSnapshotInstaller.Options(1, f.preview, 1L)
        assertEquals(current, installer.prepareTail(options, null).previous)
        val started = SyncRecoveryCapsuleEntity(
            "snapshot-install:space", "space", "preview", "{}", "[]", "[]", "{}", "SNAPSHOT_INSTALL_STARTED", 1L,
        )
        installer.prepareTail(options, started)
        assertEquals(listOf("reader", "edition", "sign", "tail", "tail"), events)
        verify(reader, times(2)).buildPending(eq("space"), any(), any())
        verify(business, times(2)).buildExtensionPendingOperations(eq("space"), any(), any())
        verify(signer, times(2)).signPending(eq("space"), any(), any())
        verify(installer.coverage, times(2)).requireBuiltOutbox("space")
    }

    /** 固定在事务开始前暂停 CONFIG、撤销对端或替换回执，真实激活服务均不得发布 ACTIVE。 */
    @Test fun pagedActivationRechecksAuthorizationInsidePublication(): Unit = runBlocking {
        for (change in listOf("policy", "revoke", "source", "none")) {
            val f = Fixture()
            f.prepare()
            val session = f.fencedPeer()
            val view = SyncRemoteWindow(session).also { it.refresh() }
            val ready = f.stagingReceipt(session)
            val installer = AndroidSnapshotInstallService(f.db, mock(), mock())
            val snapshots = SyncSessionSnapshots(f.db, installer, f.paged).also {
                it.owners = f.owner
                it.pagedRecovery = f.recovery
            }
            installer.transactionRunner = { commit ->
                verify(f.paged.validation).verifyAuthor(any())
                when (change) {
                    "policy" -> whenever(f.recovery.localPolicy.read("space")).thenReturn(mapOf("CONFIG" to "PAUSED"))
                    "revoke" -> whenever(f.recovery.auth.findActiveGrant("space", "peer")).thenReturn(null)
                    "source" -> {
                        val old = SyncSnapshotInstallJournal.scope(ready)
                        val replaced = old.copy(source = checkNotNull(old.source).copy(peer = "other"))
                        whenever(f.db.syncGenesisDao().findRecoveryCapsule("space", ready.capsuleId))
                            .thenReturn(ready.copy(recoveryStateJson = Json.encodeToString(replaced)))
                    }
                }
                commit()
            }
            val error = runCatching { snapshots.activate(session, view, "preview") }.exceptionOrNull()
            if (change == "none") {
                assertNull(error)
                verify(f.runtime).upsertBinding(argThat { lifecycleState == "ACTIVE" })
                continue
            }
            val expected = mapOf("policy" to "LANE_POLICY_BLOCKED", "revoke" to "AUTH_REVOKED", "source" to "SNAPSHOT_JOB_CONFLICT")
            assertTrue(error.toString(), error?.message.orEmpty().startsWith(expected.getValue(change)))
            verify(f.runtime, never()).upsertBinding(any())
            assertEquals("STAGING", f.runtime.findBinding(1)?.lifecycleState)
        }
    }

    /** 以已验证的本机 preview 和完整原始回执创建待激活状态，设备与传输对端各自持有授权。 */
    private suspend fun Fixture.stagingReceipt(session: SyncSessionPeer): SyncRecoveryCapsuleEntity {
        val staging = session.binding.copy(lifecycleState = "STAGING")
        val lanes = listOf("AUTH", "CORE_META", "CONFIG")
        val scope = SyncSnapshotInstalledScope("root", lanes, SyncInstallSource.outbound(session))
        val ready = SyncRecoveryCapsuleEntity("snapshot-install:space", "space", "preview", "{}", "[]", "[]",
            Json.encodeToString(scope), "SNAPSHOT_INSTALL_READY", 1L)
        val manifest = preview.copy(lanes = lanes.map { SyncSnapshotLanePages(it, "{}", emptyList(), 0L) })
        val bundle = SyncSnapshotBundleEntity("preview", "space", "WORKING", PAGED_SNAPSHOT_FORMAT, 1, "cut", "policy",
            "[]", "[]", rootHash = "root", createdByDeviceId = "owner", createdAt = 1)
        val inbox = mock<SyncInboxDao>()
        whenever(db.syncInboxDao()).thenReturn(inbox)
        whenever(inbox.listPending("space", 1)).thenReturn(emptyList())
        whenever(owner.installFence("space")).thenReturn(null)
        whenever(runtime.findBinding(1)).thenReturn(staging)
        whenever(runtime.findBindingBySpace("space")).thenReturn(staging)
        whenever(db.syncGenesisDao().findBundle("preview")).thenReturn(bundle)
        whenever(db.syncGenesisDao().findRecoveryCapsule("space", ready.capsuleId)).thenReturn(ready)
        whenever(store.verifiedInput("space", "preview")).thenReturn(manifest)
        whenever(recovery.remote.trustedPeer("space", "owner")).thenReturn(SyncPeerKey("owner-key"))
        whenever(recovery.auth.findActiveGrant("space", "owner")).thenReturn(ActiveAuthGrant("owner-grant", 1L, true))
        return ready
    }

    /** 旧 READY 不能盖过另一根的新 fence；账户、设备和策略通过后按原根安装。 */
    @Test fun newFenceTakesPriorityOverPreviousReady(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        val peer = f.fencedPeer()
        assertEquals("preview", f.recovery.resume(peer)?.snapshotBundleId)
        verify(f.paged.installer).install(argThat { manifest == f.preview && accountId == peer.account })
        verify(f.store, never()).verifiedInput("space", "previous")
    }

    /** 续跑仍需有效对端 grant，即使本机 preview 已通过上一次验证也不能借旧授权安装。 */
    @Test fun revokedPeerCannotResumeFencedInstall(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        val peer = f.fencedPeer()
        whenever(f.recovery.auth.isPairedMember("space", SyncConfirmedIdentity("peer", "key"))).thenReturn(false)
        val failure = runCatching { f.recovery.resume(peer) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().startsWith("AUTH_REVOKED"))
        verify(f.paged.installer, never()).install(any())
    }

    /** 查询远端向量期间另一轮安装已经完成，之前选中的根不得重新进入安装器。 */
    @Test fun completedSuccessorInvalidatesSelectionDuringRefresh(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        val peer = f.fencedPeer()
        val selected = checkNotNull(f.owner.current("space"))
        whenever(f.peer.getRemoteStateVector()).thenAnswer {
            whenever(f.owner.current("space")).thenReturn(
                selected.copy(identity = "install:new:${f.lane}", generation = selected.generation + 1L, state = "COMPLETED"),
            )
            SyncStateVectorResponse()
        }
        val failure = runCatching { f.recovery.resume(peer) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().startsWith("SNAPSHOT_JOB_CONFLICT"))
        verify(f.paged.installer, never()).install(any())
    }

    /** 主动连接记录保留原端点和格式，即使另一条连接回显相同设备也不能接管。 */
    @Test fun installReceiptBindsAccountDeviceFormatAndEndpoint(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        val peer = f.fencedPeer()
        val source = SyncInstallSource.outbound(peer)
        source.requirePeer(peer)
        for (changed in listOf(source.copy(account = 2), source.copy(peer = "other"),
            source.copy(endpoint = "other"), source.copy(paged = false))) {
            assertThrows(IllegalStateException::class.java) { changed.requirePeer(peer) }
        }
    }

    /** 验证真实 owner 编解码与固定输入识别，拒绝换端点、换账户、换域以及缺失单侧依赖。 */
    @Test fun originalOwnerRefusesChangedInputsOrEndpoint() {
        val f = Fixture()
        val merger = SyncPagedRecoveryMerge(f.db, f.store, mock())
        val session = f.context.identity
        val local = f.preview.copy(snapshotBundleId = "local", rootHash = "first")
        val target = f.preview.copy(snapshotBundleId = "target", rootHash = "second", authorDeviceId = "peer")
        val identity = SyncPagedMergeOwnerIdentity(
            space = session.space, localBundleId = "local", localRootHash = "first", targetBundleId = "target",
            targetRootHash = "second", peerDeviceId = "peer", accountId = 1, endpointId = null,
            lanes = session.lanes.sorted(), pipelineRevision = SyncPagedRecoveryMerge.PIPELINE_REVISION,
        )
        val record = SyncSnapshotSpaceOwner.Record(
            space = "space", identity = SyncPagedMergeOwnerIdentityCodec.encode(identity),
            phase = "CANCEL_REQUESTED", generation = 1L, state = "PAUSED",
        )
        whenever(f.store.lifecycle).thenReturn(f.lifecycle)
        whenever(f.store.verifiedInput("space", "local")).thenReturn(local)
        whenever(f.store.verifiedInput("space", "target")).thenReturn(target)
        whenever(f.lifecycle.inputs(any())).thenReturn(emptyList())
        assertEquals(target, merger.pendingInput(record, session)?.options?.target)
        for (changed in listOf(session.copy(accountId = 2), session.copy(endpointId = "lan:peer"),
            session.copy(peerDeviceId = "other"), session.copy(lanes = setOf("AUTH")))) {
            assertThrows(IllegalStateException::class.java) { merger.pendingInput(record, changed) }
        }
        whenever(f.lifecycle.inputs(any())).thenReturn(listOf("target"))
        assertThrows(IllegalStateException::class.java) { merger.pendingInput(record, session) }
        whenever(f.lifecycle.inputs(any())).thenReturn(listOf("local", "target"))
        whenever(f.store.verifiedInput("space", "target")).thenReturn(target.copy(rootHash = "changed"))
        assertThrows(IllegalStateException::class.java) { merger.pendingInput(record, session) }
    }

    /** 重新协商范围与原会话不同时，在任何本机捕获前明确拒绝。 */
    @Test fun changedScopeStopsBeforeNewCapture(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        val input = SyncPagedSessionSnapshots.Baseline(1, "space", setOf("LIBRARY"))
        val failure = runCatching { f.paged.mergeLocal(f.context, input) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().startsWith("LANE_POLICY_BLOCKED"))
        verify(f.paged.genesis, never()).runPaged(any())
    }

    /** 发完跨断点正文后先刷新 coverage，再结清 durable delivery。 */
    @Test fun mergeDeliveryRefreshesCoverageBeforeCleanup(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        val events = mutableListOf<String>()
        val identity = SyncPagedMergeOwnerIdentity("space", "local", "local-root", "target", "target-root",
            1, "peer", null, f.lanes.toList(), 3)
        val pending = SyncPagedMergeDelivery.Pending(
            capsuleId = "delivery", identity = identity, local = f.preview, preview = f.preview,
            target = f.preview.copy(snapshotBundleId = "target", authorDeviceId = "peer"), stage = Stage.MERGE_PUBLISHED,
        )
        whenever(f.deliveries.pending(f.context.identity)).thenReturn(listOf(pending))
        f.paged.resumeMerge(f.context)
        verify(f.paged.installer, never()).install(any())
        verify(f.transfer, never()).push(any())
        f.refreshCoverage = { events += "coverage" }
        doAnswer { events += "cleanup" }.whenever(f.deliveries).completed(any(), any(), any())
        whenever(f.store.records(any())).thenReturn(emptySequence())
        f.tailReady = false
        f.paged.flushLazyBlobs(f.context)
        verify(f.deliveries, never()).completed(any(), any(), any())
        verify(f.lifecycle, never()).finishDownload("target")
        assertTrue(f.context.mergeDeliveries.isNotEmpty())
        f.tailReady = true
        f.paged.flushLazyBlobs(f.context)
        assertEquals(listOf("coverage", "coverage", "cleanup"), events)
        verify(f.lifecycle).finishDownload("target")
        assertTrue(f.context.mergeDeliveries.isEmpty())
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
