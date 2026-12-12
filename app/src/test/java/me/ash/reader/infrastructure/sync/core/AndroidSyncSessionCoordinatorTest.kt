package me.ash.reader.infrastructure.sync.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.ash.reader.domain.model.account.Account
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.domain.repository.AccountDao
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.db.LocalConfigStateDao
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.*

class AndroidSyncSessionCoordinatorTest {
    private class Fixture {
        val db: AndroidDatabase = mock()
        val operations: SyncOperationDao = mock()
        val inbox: SyncInboxDao = mock()
        val cursors: SyncPeerCursorDao = mock()
        val blobs: SyncBlobDao = mock()
        val runtime: SyncRuntimeDao = mock()
        val genesis: SyncGenesisDao = mock()
        val accounts: AccountDao = mock()
        val localConfig: LocalConfigStateDao = mock()
        val builder: ReaderOperationBuilder = mock()
        val signer: SyncOperationSigner = mock()
        val remote: SyncRemoteApplyCoordinator = mock()
        val applier: AndroidSyncBusinessApplier = mock()
        val auth: AndroidSyncAuthLedgerService = mock()
        val externalConfig: SyncExternalConfigReconciler = mock()
        val session: SyncEndpointSession = mock()
        val installer: AndroidSnapshotInstallService = mock()
        val paged: SyncPagedSessionSnapshots = mock()
        val exporter: SyncGenesisSnapshotService = mock()
        val gc: SyncStableGcCoordinator = mock()
        private val state = SyncBlobStateService(db)
        private val capture = SyncLocalCapture(builder, applier, signer)
        private val projection = SyncSessionInbox(db, remote, externalConfig)
        private val endpoints = SyncLogEndpoints(db, capture, projection).also { it.remote = remote }
        private val snapshots = SyncSessionSnapshots(db, installer, paged).also {
            it.remote = remote
            it.genesis = exporter
            it.owners = mock()
        }
        private val handshake = SyncSessionHandshake(db, SyncLocalLanePolicy(db), auth)
        val coordinator = AndroidSyncSessionCoordinator(handshake, endpoints, snapshots).also {
            it.resources = SyncBlobResources(applier, state, SyncBlobTransferCoordinator(state))
            it.maintenance = SyncStableMaintenance(db, SyncMaintenanceSchedule(db), gc).also { maintenance ->
                maintenance.ledger = auth
                maintenance.paged = paged
                maintenance.genesis = exporter
            }
        }

        init {
            stubEmptySyncSql(db)
            whenever(db.syncOperationDao()).thenReturn(operations)
            whenever(db.syncInboxDao()).thenReturn(inbox)
            whenever(db.syncPeerCursorDao()).thenReturn(cursors)
            whenever(db.syncBlobDao()).thenReturn(blobs)
            whenever(db.syncRuntimeDao()).thenReturn(runtime)
            whenever(db.syncGenesisDao()).thenReturn(genesis)
            whenever(db.accountDao()).thenReturn(accounts)
            whenever(db.localConfigStateDao()).thenReturn(localConfig)
            runBlocking {
                whenever(snapshots.owners.afterPending<Unit>(eq("space"), any())).doSuspendableAnswer {
                    it.getArgument<suspend () -> Unit>(1).invoke()
                }
                whenever(runtime.findDeviceIdentity()).thenReturn(
                    SyncDeviceIdentityEntity(
                        deviceId = "local",
                        witnessId = "witness-local",
                        createdAt = 1L,
                        updatedAt = 1L,
                    )
                )
                whenever(runtime.findBindingBySpace("space")).thenReturn(
                    SyncLocalSpaceBindingEntity(
                        localAccountId = 1,
                        syncSpaceId = "space",
                        lifecycleState = "ACTIVE",
                        createdAt = 1L,
                        updatedAt = 1L,
                    )
                )
                whenever(accounts.queryById(1)).thenReturn(Account(1, "Local", AccountType.Local))
                whenever(inbox.listPending(eq("space"), any())).thenReturn(emptyList())
                whenever(inbox.listPendingAllowed(eq("space"), any(), any())).thenReturn(emptyList())
                whenever(blobs.listRetryableReferencedManifests(eq("space"), any()))
                    .thenReturn(emptyList())
                whenever(operations.listSigned(any(), any(), any())).thenReturn(emptyList())
                whenever(operations.pushActors(any())).thenReturn(emptyList())
                whenever(genesis.listRecoveryCapsules(any())).thenReturn(emptyList())
                whenever(genesis.findRecoveryCapsule(any(), any())).thenAnswer { call ->
                    runBlocking { genesis.listRecoveryCapsules(call.getArgument(0)) }
                        .firstOrNull { it.capsuleId == call.getArgument<String>(1) }
                }
                whenever(session.negotiateProtocolAndCapabilities()).thenReturn(SyncSessionNegotiation("space", "local", "peer", SyncPeerCapabilities()))
                whenever(session.getAuthLedger()).thenReturn(SyncAuthLedgerPage())
                whenever(auth.getAuthLedger("space")).thenReturn(SyncAuthLedgerPage())
                whenever(session.getRemoteStateVector()).thenReturn(SyncStateVectorResponse())
                whenever(remote.coverage("space")).thenReturn(SyncCoverageVector())
                whenever(builder.buildPending(any(), any(), any())).thenReturn(0)
                whenever(applier.buildExtensionPendingOperations(any(), any(), any())).thenReturn(0)
                whenever(signer.signPending(any(), any(), any())).thenReturn(0)
                whenever(remote.applyPendingWithBusinessApplier(eq("space"), any(), any(), any()))
                    .thenReturn(SyncApplyResult(emptyList(), emptyList(), emptyList()))
            }
        }
        /** 标准 LAN 的分页必选能力。 */
        suspend fun lan() {
            val caps = SyncPeerCapabilities(syncCompatibilityVersion = SYNC_COMPATIBILITY_VERSION, pagedSnapshots = true)
            whenever(session.negotiateProtocolAndCapabilities()).thenReturn(SyncSessionNegotiation("space", "local", "peer", caps))
        }

        /** 使维护走到真实发布边界，发布或压缩的失败由各测试独立指定。 */
        suspend fun owner() {
            whenever(auth.findActiveGrant("space", "local")).thenReturn(ActiveAuthGrant("grant", 1, true))
            whenever(auth.getAuthLedger("space")).thenReturn(SyncAuthLedgerPage(authStabilityCheckpointId = "proof"))
            val cut = SyncGenesisCutoverResult("space", "session", "baseline", "cut", "working", 0)
            whenever(exporter.runPaged(any())).thenReturn(cut)
            whenever(exporter.run(any(), anyOrNull(), any(), any())).thenReturn(cut)
        }

        /** 模拟日志已获 ACK、附件仍留在本轮队列的时点，不预置任何分页正文。 */
        suspend fun queuedAttachment(io: SyncSessionBlobIO): Pair<SyncOperationBlobs, SyncSessionAuthority> {
            lan()
            whenever(remote.trustedPeer("space", "peer")).thenReturn(SyncPeerKey("key"))
            whenever(auth.findActiveGrant("space", "peer")).thenReturn(ActiveAuthGrant("peer-grant", 1L, false))
            val peer = handshake.open("space", session, SyncSessionOptions())
            val view = SyncRemoteWindow(peer)
            view.refresh()
            val queue = SyncOperationBlobs(view, applier, io)
            val ref = SyncBlobPayloadCodec.utf8TextReference("text", "attachment", "body", SyncBlobDurability.REHYDRATABLE)
            val payload = Json.encodeToString(mapOf("blobRefs" to listOf(ref)))
            whenever(applier.canApplyWithoutBlob("message", "attachment")).thenReturn(true)
            queue.upload(listOf(envelope().copy(replicationLaneId = "AI_HISTORY", entityType = "message", payloadJson = payload)))
            return queue to handshake.authority(peer, remote)
        }

        /** 完整签名操作的最小输入，便于按用例替换空间和 ID。 */
        fun envelope(space: String = "space") = SyncOperationEnvelope(
            operationId = "op", syncSpaceId = space, authorDeviceId = "peer", actorIncarnationId = "actor",
            replicationLaneId = "LIBRARY", sequence = 1, logicalClock = 1, causalContextJson = "{}", dependencyDotsJson = "[]",
            entityType = "group", entitySyncId = "group", entityGeneration = 0, operationType = "UPSERT",
            payloadSchemaVersion = 1, payloadJson = "{}", schemaVersion = 1, createdWallClock = 0,
            payloadHash = "hash", signingDigest = "digest", authorSignature = "signature",
        )
        /** 远端声明一个连续前缀并返回带持久游标的页面。 */
        suspend fun offer(op: SyncOperationEnvelope) {
            whenever(session.getRemoteStateVector()).thenReturn(SyncStateVectorResponse(
                coverage = SyncCoverageVector(retained = mapOf("LIBRARY" to mapOf("actor" to 1L))),
            ))
            whenever(session.requestOperations(any(), anyOrNull())).thenReturn(SyncOperationPage(listOf(op), serverCursor = SyncCursorWire("epoch", 1, "hash")))
        }
    }

    /** 进度消费者失败必须停止协议，不能继续协商并最终报告成功。 */
    @Test fun progressFailureStopsBeforeNegotiation(): Unit = runBlocking {
        val f = Fixture()
        val failure = IllegalStateException("progress failed")
        val thrown = runCatching {
            f.coordinator.run("space", f.session, SyncSessionOptions(onProgress = { throw failure }))
        }.exceptionOrNull()
        assertSame(failure, thrown)
        verify(f.session, never()).negotiateProtocolAndCapabilities()
    }

    @Test fun pendingInboxIsRetriedEvenWithoutNetworkChanges(): Unit = runBlocking {
        val f = Fixture()
        f.coordinator.run("space", f.session)
        verify(f.remote, atLeastOnce()).applyPendingWithBusinessApplier(eq("space"), any(), any(), any())
    }

    @Test fun newSessionActivatesPersistedStagingBaseline(): Unit = runBlocking {
        val f = Fixture()
        whenever(f.runtime.findBindingBySpace("space")).thenReturn(SyncLocalSpaceBindingEntity(
            1, "space", "STAGING", createdAt = 1, updatedAt = 1))
        whenever(f.genesis.listRecoveryCapsules("space")).thenReturn(listOf(SyncRecoveryCapsuleEntity(
            "snapshot-install:space", "space", "bundle", "{}", "[]", "[]",
            "{\"rootHash\":\"root\",\"installedLanes\":[\"CORE_META\",\"AUTH\"]}", "SNAPSHOT_INSTALL_READY", 1)))
        f.coordinator.run("space", f.session)
        verify(f.installer).activateAfterTail(eq(1), eq("bundle"), any(), eq(emptyList()))
    }

    @Test fun snapshotOnlyCoverageEntersBaselineRecovery(): Unit = runBlocking {
        val f = Fixture()
        whenever(f.session.getRemoteStateVector()).thenReturn(SyncStateVectorResponse(
            coverage = SyncCoverageVector(snapshot = mapOf("LIBRARY" to mapOf("actor" to 10L)))))
        // Stop at the recovery boundary: no operation range exists to request.
        whenever(f.session.getLatestSnapshot(anyOrNull(), any())).thenThrow(IllegalStateException("snapshot lookup reached"))
        val error = runCatching { f.coordinator.run("space", f.session) }.exceptionOrNull()
        assertEquals("snapshot lookup reached", error?.message)
        verify(f.session, never()).requestOperations(any(), anyOrNull())
    }

    @Test fun newSessionResumesUnfinishedInstallBeforeTrustingCoverage(): Unit = runBlocking {
        val f = Fixture()
        val binding = SyncLocalSpaceBindingEntity(1, "space", "REBASE_PREPARE", createdAt = 1, updatedAt = 1)
        whenever(f.runtime.findBindingBySpace("space")).thenReturn(binding)
        val bundle = SyncSnapshotBundleEntity("bundle", "space", "WORKING", 1, 1, "cut", "policy", "[]", "[]",
            rootHash = "root", createdByDeviceId = "peer", createdAt = 1)
        whenever(f.genesis.findBundle("bundle")).thenReturn(bundle)
        whenever(f.genesis.listShards("bundle")).thenReturn(emptyList())
        whenever(f.genesis.listRecoveryCapsules("space")).thenReturn(listOf(SyncRecoveryCapsuleEntity(
            "snapshot-install:space", "space", "bundle", "{}", "[]", "[]",
            "{\"rootHash\":\"root\",\"installedLanes\":[\"CORE_META\",\"AUTH\"]}", "SNAPSHOT_INSTALL_STARTED", 1)))
        whenever(f.installer.install(eq(1), eq(bundle), any(), any(), anyOrNull()))
            .thenThrow(IllegalStateException("unfinished projection resumed"))
        val error = runCatching { f.coordinator.run("space", f.session) }.exceptionOrNull()
        assertEquals("unfinished projection resumed", error?.message)
        verify(f.installer).install(eq(1), eq(bundle), any(), any(), eq(setOf("CORE_META", "AUTH")))
        verify(f.session, never()).reportAppliedCoverage(any())
        whenever(f.installer.install(eq(1), eq(bundle), any(), any(), anyOrNull()))
            .thenReturn(AndroidSnapshotInstallResult("bundle", "space", 0, listOf("CORE_META", "AUTH")))
        f.coordinator.run("space", f.session)
        verify(f.installer).activateAfterTail(eq(1), eq("bundle"), any(), eq(emptyList()))
    }

    @Test fun wrongSpaceNegotiationDoesNotImportAuthorization(): Unit = runBlocking {
        val f = Fixture()
        whenever(f.session.negotiateProtocolAndCapabilities()).thenReturn(SyncSessionNegotiation("other", "local", "peer", SyncPeerCapabilities()))
        assertThrows(IllegalStateException::class.java) { runBlocking { f.coordinator.run("space", f.session) } }
        verify(f.session, never()).getAuthLedger()
    }

    @Test fun failedIngestionNeverPersistsCursor(): Unit = runBlocking {
        val f = Fixture()
        f.offer(f.envelope())
        whenever(f.remote.ingest(any(), any())).thenThrow(IllegalStateException("disk write failed"))
        assertThrows(IllegalStateException::class.java) { runBlocking { f.coordinator.run("space", f.session, SyncSessionOptions(endpointId = "endpoint")) } }
        verify(f.cursors, never()).saveCursor(any())
    }

    @Test fun receivedPageCannotWriteAnotherSpace(): Unit = runBlocking {
        val f = Fixture()
        f.offer(f.envelope("other"))
        assertThrows(IllegalStateException::class.java) { runBlocking { f.coordinator.run("space", f.session) } }
        verify(f.remote, never()).ingest(any(), any())
    }

    @Test fun invalidSignatureCannotAdvanceCursor(): Unit = runBlocking {
        val f = Fixture()
        f.offer(f.envelope())
        whenever(f.remote.ingest(any(), any())).thenReturn(SyncIngestResult(emptyList(), emptyList(), listOf(SyncRejectedOperation("op", "AUTH_FAILED", "bad signature")), SyncCoverageVector()))
        assertThrows(IllegalStateException::class.java) { runBlocking { f.coordinator.run("space", f.session, SyncSessionOptions(endpointId = "endpoint")) } }
        verify(f.cursors, never()).saveCursor(any())
    }

    /** 只有每个发送 ID 正好获得一次接受或重复回执时才推进。 */
    @Test fun receiptsRequireExactBatchMembership() {
        val operation = Fixture().envelope()
        val batch = listOf(operation, operation.copy(operationId = "second"))
        val valid = SyncOperationBatchResult(listOf("second"), listOf("op"))
        assertEquals(listOf("second", "op"), SyncLogPush.checkedReceipts(batch, valid))
        val invalid = listOf(
            valid.copy(acceptedOperationIds = emptyList()),
            valid.copy(acceptedOperationIds = listOf("second", "outside")),
            valid.copy(duplicateOperationIds = listOf("op", "second")),
            valid.copy(duplicateOperationIds = listOf("outside")),
            valid.copy(rejected = listOf(SyncRejectedOperation("op", "DENIED", "refused"))),
        )
        for (result in invalid) assertThrows(IllegalStateException::class.java) {
            SyncLogPush.checkedReceipts(batch, result)
        }
    }

    /** 模拟 CORE 已安装而 FULL 从未送达；只能靠本次合并补齐远端会话基线。 */
    private suspend fun Fixture.offerUnseenChat(onInstall: () -> Unit) {
        lan()
        val target: SyncPagedSnapshotManifest = mock()
        val merged: SyncPagedSnapshotManifest = mock()
        whenever(merged.snapshotBundleId).thenReturn("merged")
        whenever(paged.latest(any(), any())).thenReturn(target)
        whenever(paged.observe(any(), eq(1), eq(target))).thenReturn(
            SyncPagedSessionSnapshots.Observation(mergeRequired = true, staged = "core"),
        )
        whenever(paged.mergeLocal(any(), any())).thenReturn(merged)
        whenever(paged.install(any(), any(), eq(merged))).thenAnswer { onInstall(); "merged" }
        whenever(paged.push(any(), any())).thenReturn("merged")
    }

    /** 零前缀不代表能激活：已有 FIELD_SET 缺少会话，等待下一轮会反复卡在同一个待办。 */
    @Test fun missingConversationRequiresMergeBeforeActivation(): Unit = runBlocking {
        val f = Fixture()
        var installed = false
        f.offerUnseenChat { installed = true }
        val op = f.envelope().copy(replicationLaneId = "AI_HISTORY", entityType = "conversation",
            entitySyncId = "missing", operationType = "FIELD_SET")
        val pending = SyncInboxOperationEntity(operationId = op.operationId, syncSpaceId = op.syncSpaceId,
            actorIncarnationId = op.actorIncarnationId, replicationLaneId = op.replicationLaneId,
            sequence = op.sequence, state = "PENDING", operationJson = SyncOperationWireCodec.encode(op), receivedAt = 1L)
        whenever(f.inbox.listPending(eq("space"), any())).thenAnswer { if (installed) emptyList() else listOf(pending) }
        whenever(f.remote.applyPendingWithBusinessApplier(eq("space"), any(), any(), any())).thenAnswer {
            SyncApplyResult(emptyList(), if (installed) emptyList() else listOf(op.operationId), emptyList())
        }
        assertEquals("COMPLETE", f.coordinator.run("space", f.session).status)
        verify(f.paged).mergeLocal(any(), any())
        verify(f.installer).activateAfterTail(eq(1), eq("merged"), any(), eq(emptyList()))
        verify(f.installer, never()).activateAfterTail(eq(1), eq("core"), any(), any())
    }

    /** 队列为空但刷新后出现了未接收前缀，同样必须合并；安装后才允许读到该覆盖。 */
    @Test fun refreshedTailGapRequiresMergeWithoutExternalFull(): Unit = runBlocking {
        val f = Fixture()
        var installed = false
        f.offerUnseenChat { installed = true }
        val history = mapOf("AI_HISTORY" to mapOf("actor" to 1L))
        val advanced = SyncStateVectorResponse(SyncCoverageVector(retained = history))
        whenever(f.session.getRemoteStateVector()).thenReturn(SyncStateVectorResponse(), advanced)
        whenever(f.remote.coverage("space")).thenAnswer {
            if (installed) SyncCoverageVector(received = history) else SyncCoverageVector()
        }
        assertEquals("COMPLETE", f.coordinator.run("space", f.session).status)
        verify(f.paged).mergeLocal(any(), any())
        verify(f.installer).activateAfterTail(eq(1), eq("merged"), any(), eq(emptyList()))
    }

    /** 首轮只有 CORE 时先完成它的尾部，未见的 AI 域必须显式续跑；FULL 已到后不再重复捕获。 */
    @Test fun stagedCoreYieldsToFullWithoutClaimingComplete(): Unit = runBlocking {
        val f = Fixture()
        f.lan()
        val target: SyncPagedSnapshotManifest = mock()
        whenever(f.paged.latest(any(), any())).thenReturn(target)
        whenever(f.paged.observe(any(), eq(1), eq(target))).thenReturn(
            SyncPagedSessionSnapshots.Observation(mergeRequired = true, staged = "core"),
            SyncPagedSessionSnapshots.Observation(mergeRequired = false, staged = "full"),
        )
        val first = f.coordinator.run("space", f.session)
        assertEquals("MORE_WORK", first.status)
        verify(f.installer).activateAfterTail(eq(1), eq("core"), any(), eq(emptyList()))
        val second = f.coordinator.run("space", f.session)
        assertEquals("COMPLETE", second.status)
        verify(f.installer).activateAfterTail(eq(1), eq("full"), any(), eq(emptyList()))
        verify(f.paged, never()).mergeLocal(any(), any())
    }

    /** 没有原 STAGING 记录、远端缺少目标时，本轮恢复产生的 preview 必须激活。 */
    @Test fun missingPagedTargetActivatesLocalPreview(): Unit = runBlocking {
        val f = Fixture()
        f.lan()
        val snapshot = SyncCoverageVector(snapshot = mapOf("LIBRARY" to mapOf("actor" to 1L)))
        whenever(f.session.getRemoteStateVector()).thenReturn(SyncStateVectorResponse(snapshot), SyncStateVectorResponse())
        whenever(f.paged.recover(any(), any())).thenReturn("local-preview")
        f.coordinator.run("space", f.session)
        verify(f.installer).activateAfterTail(eq(1), eq("local-preview"), any(), eq(emptyList()))
        verify(f.paged).release(any())
    }

    /** 旧 Cloud 全范围晋升失败必须保留原因，不压缩也不写每日机会。 */
    @Test fun cloudPromotionFailureLeavesMaintenanceDue(): Unit = runBlocking {
        val f = Fixture()
        f.owner()
        val caps = SyncPeerCapabilities(replicationLanes = listOf("CORE_META", "LIBRARY", "ARTICLE_STATE", "CONFIG", "AUTH"))
        whenever(f.session.negotiateProtocolAndCapabilities()).thenReturn(SyncSessionNegotiation("space", "local", "peer", caps))
        val failure = IllegalStateException("promotion failed")
        whenever(f.exporter.promoteToGcBaselinePersisted(any(), any(), any(), anyOrNull())).thenThrow(failure)
        val error = runCatching { f.coordinator.run("space", f.session, SyncSessionOptions(automaticMaintenance = true)) }.exceptionOrNull()
        assertSame(failure, error)
        verifyNoInteractions(f.gc)
        verify(f.localConfig, never()).write(any())
    }

    /** 没有稳定证明时显式等待，不把缺少授权当作已完成。 */
    @Test fun maintenanceWaitsForOwnerAndCurrentCheckpoint(): Unit = runBlocking {
        val f = Fixture()
        val options = SyncSessionOptions(automaticMaintenance = true)
        assertEquals("AUTH_STABILITY_PENDING", f.coordinator.run("space", f.session, options).maintenanceStatus)
        verifyNoInteractions(f.exporter)
        f.owner()
        whenever(f.auth.getAuthLedger("space")).thenReturn(SyncAuthLedgerPage())
        repeat(2) {
            assertEquals("AUTH_STABILITY_PENDING", f.coordinator.run("space", f.session, options).maintenanceStatus)
        }
        verifyNoInteractions(f.exporter, f.gc)
        verify(f.localConfig, never()).write(any())
    }

    /** 两种范围都发布，最后一次清单产生的正文须在压缩之前完成。 */
    @Test fun maintenanceFlushesFinalPublicationBeforeCompaction(): Unit = runBlocking {
        val f = Fixture()
        f.lan()
        f.owner()
        whenever(f.paged.promoteGc(any(), any(), any())).thenReturn("core", "full")
        whenever(f.paged.push(any(), any())).thenReturn("core", "full")
        val options = SyncSessionOptions(now = 123L, automaticMaintenance = true)
        f.coordinator.run("space", f.session, options)
        val order = inOrder(f.paged, f.gc, f.localConfig)
        order.verify(f.paged).push(any(), argThat { bundleId == "core" })
        order.verify(f.paged).push(any(), argThat { bundleId == "full" })
        order.verify(f.paged).flushLazyBlobs(any())
        order.verify(f.gc).compact("full", options.now)
        order.verify(f.localConfig).write(argThat { key == "sync-maintenance:space" && value == "123" })
        order.verify(f.paged).release(any())
    }

    /** 历史回退反推后，尾部激活目标也必须来自本次 preview。 */
    @Test fun rewindActivatesRecoveredPreview(): Unit = runBlocking {
        val f = Fixture()
        f.lan()
        val history = mapOf("LIBRARY" to mapOf("actor" to 1L))
        val vector = SyncStateVectorResponse(SyncCoverageVector(retained = history))
        whenever(f.session.getRemoteStateVector()).thenReturn(vector)
        whenever(f.session.requestOperations(any(), anyOrNull())).thenThrow(IllegalStateException("CURSOR_REWIND"))
        whenever(f.remote.coverage("space")).thenReturn(SyncCoverageVector(), SyncCoverageVector(received = history))
        whenever(f.paged.recover(any(), any())).thenReturn("rewind-preview")
        whenever(f.cursors.deleteCursor("lan:peer")).thenReturn(1)
        val options = SyncSessionOptions(endpointId = "lan:peer", allowStableGc = true)
        f.coordinator.run("space", f.session, options)
        verify(f.cursors).deleteCursor("lan:peer")
        verify(f.installer).activateAfterTail(eq(1), eq("rewind-preview"), any(), eq(emptyList()))
    }

    /** 离线压缩按已排序账本的最新 checkpoint 判断，不用数据库返回的物理尾行。 */
    @Test fun offlineMaintenanceRequiresMatchingCurrentProof(): Unit = runBlocking {
        val f = Fixture()
        val baseline = SyncSnapshotBundleEntity(
            "stable", "space", "GC_BASELINE", 1, 1, "cut", "policy", "[]", "[]",
            rootHash = "root", createdByDeviceId = "local", createdAt = 1, authStabilityCheckpointId = "proof",
        )
        whenever(f.genesis.findLatestOwnedPagedBundle("space", "local", "GC_BASELINE")).thenReturn(baseline)
        whenever(f.auth.getAuthLedger("space")).thenReturn(
            SyncAuthLedgerPage(authStabilityCheckpointId = "different"),
            SyncAuthLedgerPage(authStabilityCheckpointId = "proof"),
        )
        f.coordinator.maintainLocal("space", 1L)
        verifyNoInteractions(f.gc)
        f.coordinator.maintainLocal("space", 86_400_001L)
        verify(f.gc).compact("stable", 86_400_001L)
    }

    /** 对端回退后缩短了 retained，旧目标之外的操作不得继续请求。 */
    @Test fun rewindDropsOldUpperBound(): Unit = runBlocking {
        val f = Fixture()
        val local = mapOf("LIBRARY" to mapOf("actor" to 1L))
        val previous = mapOf("LIBRARY" to mapOf("actor" to 2L))
        whenever(f.remote.coverage("space")).thenReturn(SyncCoverageVector(received = local))
        whenever(f.session.getRemoteStateVector()).thenReturn(
            SyncStateVectorResponse(SyncCoverageVector(retained = previous)),
            SyncStateVectorResponse(SyncCoverageVector(retained = local)),
        )
        whenever(f.session.requestOperations(any(), anyOrNull())).thenThrow(IllegalStateException("SERVER_HISTORY_REWIND"))
        val result = f.coordinator.run("space", f.session)
        assertEquals("COMPLETE", result.status)
        verify(f.session).requestOperations(listOf(SyncRangeWire("actor", "LIBRARY", 2L, 2L)), null)
        verify(f.session, times(2)).getRemoteStateVector()
    }

    /** 回退后新头增加尾日志，仅在换历史时替换目标，普通页面不能再扩大范围。 */
    @Test fun rewindPullsNewTailWithoutFollowingMovingHead(): Unit = runBlocking {
        val f = Fixture()
        val previous = mapOf("LIBRARY" to mapOf("actor" to 1L))
        val current = mapOf("LIBRARY" to mapOf("actor" to 2L))
        val page = listOf(f.envelope(), f.envelope().copy(operationId = "op2", sequence = 2L))
        whenever(f.session.getRemoteStateVector()).thenReturn(
            SyncStateVectorResponse(SyncCoverageVector(retained = previous)),
            SyncStateVectorResponse(SyncCoverageVector(retained = current)),
        )
        whenever(f.session.requestOperations(any(), anyOrNull()))
            .thenThrow(IllegalStateException("CURSOR_REWIND"))
            .thenReturn(SyncOperationPage(page))
        val after = SyncCoverageVector(received = current, applied = current, retained = current)
        whenever(f.remote.coverage("space")).thenReturn(SyncCoverageVector(), SyncCoverageVector(), after)
        whenever(f.remote.ingest(eq(page), any())).thenReturn(SyncIngestResult(listOf("op", "op2"), emptyList(), emptyList(), after))
        val result = f.coordinator.run("space", f.session)
        assertEquals(listOf("op", "op2"), result.pulledOperationIds)
        verify(f.session).requestOperations(listOf(SyncRangeWire("actor", "LIBRARY", 1L, 2L)), null)
        verify(f.session, times(2)).getRemoteStateVector()
    }

    /** 日志 ACK 后的 AUTH 对账可能已撤销 Peer；没有分页附件时也须阻止上传。 */
    @Test fun revokedPeerCannotConsumeDeferredOperationAttachment(): Unit = runBlocking {
        val f = Fixture()
        val io = mock<SyncSessionBlobIO>()
        val (queue, authority) = f.queuedAttachment(io)
        authority.exchange()
        whenever(f.auth.findActiveGrant("space", "peer")).thenReturn(null)
        val error = runCatching { queue.flushUploads(authority) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().startsWith("AUTH_REVOKED"))
        verifyNoInteractions(io)
    }

    /** 本机策略在捕获后暂停了真正拥有附件的域，不能借用未暂停的文章域上传。 */
    @Test fun pausedOwnerCannotConsumeDeferredOperationAttachment(): Unit = runBlocking {
        val f = Fixture()
        val io = mock<SyncSessionBlobIO>()
        val (queue, authority) = f.queuedAttachment(io)
        whenever(f.localConfig.read("sync.lane-policy:space")).thenReturn("""{"AI_HISTORY":"PAUSED"}""")
        val error = runCatching { queue.flushUploads(authority) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().startsWith("LANE_POLICY_BLOCKED"))
        verifyNoInteractions(io)
    }
}
