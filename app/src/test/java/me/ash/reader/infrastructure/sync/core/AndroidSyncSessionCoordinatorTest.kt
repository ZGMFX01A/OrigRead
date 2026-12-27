package me.ash.reader.infrastructure.sync.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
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
    /** 非 AUTH 场景也必须有真实、有序的签名历史，不能让两份空账本充当已完成授权。 */
    private companion object {
        val history: SyncAuthLedgerPage by lazy {
            val keys = SyncDeviceSigningKeyStore()
            val payload = """{"ownerPublicKeySpkiBase64":"${keys.publicKeySpkiBase64("local")}"}"""
            val root = SyncAuthWireCodec.sign(SyncAuthProtocolObject(
                authObjectId = "", syncSpaceId = "space", authEpoch = 0, objectType = SyncAuthObjectType.SPACE_ROOT,
                authorDeviceId = "local", ownerDeviceId = "local", payloadJson = payload, payloadHash = "",
                signingDigest = "", authorSignature = "",
            ), keys)
            val grant = SyncAuthWireCodec.sign(root.copy(
                authSequence = 1L, objectType = SyncAuthObjectType.MEMBER_GRANT, targetDeviceId = "peer",
                payloadJson = """{"publicKeySpkiBase64":"${keys.publicKeySpkiBase64("peer")}"}""",
            ), keys)
            SyncAuthLedgerPage(objects = listOf(root, grant), ownerDeviceId = "local")
        }
    }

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
        val legacyPromotion: LegacySnapshotPromotion = mock()
        val gc: SyncStableGcCoordinator = mock()
        private val state = SyncBlobStateService(db)
        private val capture = SyncLocalCapture(builder, applier, signer)
        private val projection = SyncSessionInbox(db, remote, externalConfig)
        private val endpoints = SyncLogEndpoints(db, capture, projection).also { it.remote = remote }
        val snapshots = SyncSessionSnapshots(db, installer, paged).also {
            it.pagedRecovery = mock()
            it.remote = remote
            it.legacySources = SyncLegacyPublication.Sources(exporter, mock(), legacyPromotion).also { sources -> sources.export = mock() }
            it.owners = mock()
            it.auth = auth
            it.policy = SyncLocalLanePolicy(db)
        }
        private val handshake = SyncSessionHandshake(db, SyncLocalLanePolicy(db), auth)
        val coordinator = AndroidSyncSessionCoordinator(handshake, endpoints, snapshots).also {
            it.resources = SyncBlobResources(applier, state, SyncBlobTransferCoordinator(state))
            it.maintenance = SyncStableMaintenance(db, SyncMaintenanceSchedule(db), gc).also { maintenance ->
                maintenance.ledger = auth
                maintenance.retention = mock()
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
                whenever(session.getAuthLedger()).thenReturn(history)
                whenever(auth.getAuthLedger("space")).thenReturn(history)
                whenever(auth.appendAuthObjects(eq("space"), eq(emptyList()), any())).thenReturn(history)
                whenever(session.getRemoteStateVector()).thenReturn(SyncStateVectorResponse())
                whenever(remote.coverage("space")).thenReturn(SyncCoverageVector())
                whenever(builder.buildPending(any(), any(), any())).thenReturn(0)
                whenever(applier.buildExtensionPendingOperations(any(), any(), any())).thenReturn(0)
                whenever(signer.signPending(any(), any(), any())).thenReturn(0)
                whenever(remote.applyPendingWithBusinessApplier(argThat { space == "space" }))
                    .thenReturn(SyncApplyResult(emptyList(), emptyList(), emptyList()))
            }
        }
        /** 标准 LAN 的分页必选能力。 */
        suspend fun lan() {
            val identity = SyncConfirmedIdentity("peer", "key")
            whenever(session.authenticatedLanPeer).thenReturn(identity)
            whenever(auth.isPairedMember("space", identity)).thenReturn(true)
            whenever(remote.trustedPeer("space", "peer")).thenReturn(SyncPeerKey("key"))
            whenever(auth.findActiveGrant("space", "peer")).thenReturn(ActiveAuthGrant("peer-grant", 1L, false))
            val caps = SyncPeerCapabilities(syncCompatibilityVersion = SYNC_COMPATIBILITY_VERSION, pagedSnapshots = true)
            whenever(session.negotiateProtocolAndCapabilities()).thenReturn(SyncSessionNegotiation("space", "local", "peer", caps))
        }

        /** 单包作者独立于自建服务；新回执持久化连接，旧回执必须另有流式凭据。 */
        suspend fun legacy(
            ready: Boolean,
            source: SyncInstallSource? = SyncInstallSource(1, "peer", null, paged = false, inbound = false),
            lanes: List<String> = listOf("CORE_META", "AUTH"),
        ): SyncSnapshotBundleEntity {
            val bundle = SyncSnapshotBundleEntity("bundle", "space", "WORKING", 1, 1, "cut", "policy", "[]", "[]",
                rootHash = "root", createdByDeviceId = "writer", createdAt = 1)
            val scope = SyncSnapshotInstalledScope(bundle.rootHash, lanes, source)
            val state = if (ready) "STAGING" else "REBASE_PREPARE"
            val reason = if (ready) "SNAPSHOT_INSTALL_READY" else "SNAPSHOT_INSTALL_STARTED"
            whenever(runtime.findBindingBySpace("space")).thenReturn(
                SyncLocalSpaceBindingEntity(1, "space", state, createdAt = 1, updatedAt = 1),
            )
            whenever(genesis.findBundle("bundle")).thenReturn(bundle)
            whenever(genesis.listShards("bundle")).thenReturn(emptyList())
            whenever(genesis.listRecoveryCapsules("space")).thenReturn(listOf(SyncRecoveryCapsuleEntity(
                "snapshot-install:space", "space", "bundle", "{}", "[]", "[]", Json.encodeToString(scope), reason, 1)))
            whenever(remote.trustedPeer("space", "writer")).thenReturn(SyncPeerKey("writer-key"))
            whenever(auth.findActiveGrant("space", "writer")).thenReturn(ActiveAuthGrant("writer-grant", 1, false))
            return bundle
        }

        /** 使维护走到真实发布边界，发布或压缩的失败由各测试独立指定。 */
        suspend fun owner() {
            whenever(auth.findActiveGrant("space", "local")).thenReturn(ActiveAuthGrant("grant", 1, true))
            whenever(auth.getAuthLedger("space")).thenReturn(history.copy(authStabilityCheckpointId = "proof"))
            val cut = SyncGenesisCutoverResult("space", "session", "baseline", "cut", "working", 0)
            whenever(exporter.runPaged(any())).thenReturn(cut)
            whenever(exporter.run(any(), any(), any())).thenReturn(cut)
        }

        /** 模拟日志已获 ACK、附件仍留在本轮队列的时点，不预置任何分页正文。 */
        suspend fun queuedAttachment(io: SyncSessionBlobIO): Pair<SyncOperationBlobs, SyncSessionAuthority> {
            lan()
            val peer = handshake.open("space", session, SyncSessionOptions())
            val view = SyncRemoteWindow(peer)
            view.refresh()
            val queue = SyncOperationBlobs(view, applier, io)
            val ref = SyncBlobPayloadCodec.utf8TextReference(
                SyncBlobPayloadCodec.TextTarget("text", "attachment", SyncBlobDurability.REHYDRATABLE), "body",
            )
            val payload = Json.encodeToString(mapOf("blobRefs" to listOf(ref)))
            whenever(applier.canApplyWithoutBlob("message", "attachment")).thenReturn(true)
            queue.upload(listOf(envelope().copy(replicationLaneId = "AI_HISTORY", entityType = "message", payloadJson = payload)))
            return queue to handshake.authority(peer)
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
    /** 稳定前缀支配零操作目标，仍不能省略该目标独有的旧 Genesis。 */
    @Test fun recoveryMergesAnObservedTargetEvenWithNoOperationGap(): Unit = runBlocking {
        val f = Fixture()
        f.owner()
        val peer = SyncSessionHandshake(f.db, SyncLocalLanePolicy(f.db), f.auth).open("space", f.session, SyncSessionOptions())
        val sources = f.snapshots.legacySources
        val push = mock<SyncLogPush>()
        val lanes = setOf("CORE_META", "AUTH")
        val target = SyncSnapshotBundleWire(
            snapshotBundleId = "old", syncSpaceId = "space", snapshotClass = "WORKING",
            rootHash = "old-root", policyHash = "policy", capturedAt = 1L, shards = emptyList(),
            genesisBaselineId = "older", authorDeviceId = "peer", crossDbCutId = "cut",
        )
        val merged = target.copy(snapshotBundleId = "merged", rootHash = "merged-root")
        whenever(sources.merge.persist(any())).thenReturn("merged")
        whenever(sources.export.manifest("merged", lanes)).thenReturn(SyncSnapshotWireCodec.toStreamManifest(merged))
        whenever(sources.export.wire("merged", lanes)).thenReturn(merged)
        whenever(push.refresh()).thenReturn(emptyMap())
        val output = SyncLegacyPublication.Output(mock(), push, mock()) { original, scope ->
            assertEquals(target.rootHash, original?.rootHash)
            assertEquals(lanes, scope)
        }
        SyncLegacyPublication(peer, sources, output).recover(lanes, target)
        verify(sources.merge).persist(argThat { source == "working" && this.target == target })
        verify(f.session).pushSnapshot(merged)
    }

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
        verify(f.remote, atLeastOnce()).applyPendingWithBusinessApplier(argThat { space == "space" })
    }

    @Test fun newSessionActivatesPersistedStagingBaseline(): Unit = runBlocking {
        val f = Fixture()
        f.legacy(ready = true)
        f.coordinator.run("space", f.session)
        verify(f.installer).activateAfterTail(argThat { accountId == 1 && pausedLanes.isEmpty() }, eq("bundle"))
        verify(f.auth, never()).findActiveGrant("space", "peer")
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
        val bundle = f.legacy(ready = false)
        whenever(f.installer.install(argThat { accountId == 1 }, eq(bundle), any()))
            .thenThrow(IllegalStateException("unfinished projection resumed"))
        val error = runCatching { f.coordinator.run("space", f.session) }.exceptionOrNull()
        assertEquals("unfinished projection resumed", error?.message)
        verify(f.installer).install(argThat { accountId == 1 && selectedLanes == setOf("CORE_META", "AUTH") }, eq(bundle), any())
        verify(f.session, never()).reportAppliedCoverage(any())
        whenever(f.installer.install(argThat { accountId == 1 }, eq(bundle), any()))
            .doSuspendableAnswer {
                // 真实安装提交会同时完成 journal 与绑定转换，只有后续尾部激活才进入 ACTIVE。
                f.legacy(ready = true)
                AndroidSnapshotInstallResult("bundle", "space", 0, listOf("CORE_META", "AUTH"))
            }
        f.coordinator.run("space", f.session)
        verify(f.installer).activateAfterTail(argThat { accountId == 1 && pausedLanes.isEmpty() }, eq("bundle"))
    }

    /** 原云端已移除后，当前唯一端点不能凭数量认领旧 STARTED 或 READY。 */
    @Test fun replacementCloudCannotClaimUnattributedLegacyInstall(): Unit = runBlocking {
        for (ready in listOf(false, true)) {
            val f = Fixture()
            f.legacy(ready, source = null)
            val endpoints = mock<SyncEndpointDao>()
            whenever(f.db.syncEndpointDao()).thenReturn(endpoints)
            val next = SyncEndpointEntity("cloud-b", "space", "https://b", createdAt = 2, updatedAt = 2)
            whenever(endpoints.listAll()).thenReturn(listOf(next))
            val failure = runCatching {
                f.coordinator.run("space", f.session, SyncSessionOptions(endpointId = next.endpointId))
            }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().startsWith("SNAPSHOT_JOB_CONFLICT"))
            verifyNoInteractions(f.installer, f.builder)
        }
    }

    /** 历史流式回执可凭原服务、同根清单恢复；作者与云服务是不同设备。 */
    @Test fun legacyStreamCanProveOriginalSourceWithoutEndpointCount(): Unit = runBlocking {
        val f = Fixture()
        f.legacy(ready = true, source = null)
        val manifest = SyncSnapshotStreamManifestWire(
            sourceSnapshotBundleId = "source", snapshotBundleId = "bundle", syncSpaceId = "space", snapshotClass = "WORKING",
            rootHash = "root", policyHash = "policy", capturedAt = 1, shardDescriptors = emptyList(),
            crossDbCutId = "cut", authorDeviceId = "writer",
        )
        val stage = SyncSnapshotStreamStageEntity("space", "bundle", "source", "peer", Json.encodeToString(manifest), "READY", 1, 1)
        whenever(f.genesis.findStreamStage("space", "bundle")).thenReturn(stage)
        f.coordinator.run("space", f.session, SyncSessionOptions(endpointId = "cloud-a"))
        verify(f.installer).activateAfterTail(argThat { accountId == 1 && pausedLanes.isEmpty() }, eq("bundle"))
    }

    /** 新会话即使重新取得相同云端身份，也不能使用已撤销作者的安装或激活回执。 */
    @Test fun revokedLegacyWriterCannotResumeOrActivate(): Unit = runBlocking {
        for (ready in listOf(false, true)) {
            val f = Fixture()
            f.legacy(ready)
            whenever(f.auth.findActiveGrant("space", "writer")).thenReturn(null)
            val failure = runCatching { f.coordinator.run("space", f.session) }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().startsWith("AUTH_REVOKED"))
            verifyNoInteractions(f.installer, f.builder)
        }
    }

    /** 远端暂停时在保全前拒绝；重装排队中本机暂停时，写事务钩子必须重新读取。 */
    @Test fun legacyInstallRechecksRemoteAndTransactionalLanePolicy(): Unit = runBlocking {
        val f = Fixture()
        val lanes = listOf("CORE_META", "AUTH", "CONFIG")
        val bundle = f.legacy(ready = false, lanes = lanes)
        val paused = SyncStateVectorResponse(policyByLane = mapOf("CONFIG" to "PAUSED"))
        whenever(f.session.getRemoteStateVector()).thenReturn(paused, SyncStateVectorResponse())
        val remoteError = runCatching { f.coordinator.run("space", f.session) }.exceptionOrNull()
        assertTrue(remoteError?.message.orEmpty().startsWith("LANE_POLICY_BLOCKED"))
        verifyNoInteractions(f.installer, f.builder)
        whenever(f.installer.install(argThat { accountId == 1 && selectedLanes == lanes.toSet() }, eq(bundle), any())).doSuspendableAnswer {
            whenever(f.localConfig.read("sync.lane-policy:space")).thenReturn("""{"CONFIG":"PAUSED"}""")
            SyncSnapshotInstallJournal.requireAdmission(bundle, lanes.toSet())
            error("changed policy accepted")
        }
        val localError = runCatching { f.coordinator.run("space", f.session) }.exceptionOrNull()
        assertTrue(localError?.message.orEmpty().startsWith("LANE_POLICY_BLOCKED"))
        verify(f.installer, never()).activateAfterTail(any(), any())
    }

    /** 通过正式注册表与会话恢复 ACTIVE + fence、尚无 STARTED 的冷启动断点。 */
    @Test fun registryResumesFenceBeforeMaintenanceAndFeedReconciliation(): Unit = runBlocking {
        val f = Fixture()
        f.lan()
        val endpoint = SyncEndpointEntity("lan:peer", "space", "https://peer", transport = "LAN", createdAt = 1, updatedAt = 1)
        val registry = f.registry(endpoint)
        var fenced = true
        val fence = SyncSnapshotSpaceOwner.InstallFence(1, "root", "AUTH,CORE_META", 1)
        whenever(f.snapshots.owners.installFence("space")).thenAnswer { if (fenced) fence else null }
        whenever(f.snapshots.pagedRecovery.resume(any())).thenAnswer {
            check(fenced)
            fenced = false
            AndroidSnapshotInstallResult("preview", "space", 0, listOf("AUTH", "CORE_META"))
        }
        whenever(f.localConfig.read("sync-maintenance:local:space")).thenAnswer {
            check(!fenced) { "maintenance read before recovery" }
            null
        }
        whenever(registry.feedScopedConfigReconciler.reconcile("space")).thenAnswer {
            check(!fenced) { "Feed lookup before recovery" }
            0
        }
        val summary = registry.syncAll()
        assertEquals(1, summary.succeeded)
        verify(registry.feedScopedConfigReconciler).reconcile("space")
        verify(f.installer).activateAfterTail(argThat { accountId == 1 && pausedLanes.isEmpty() }, eq("preview"))
    }

    /** 两轮手动同步先后卡在 LAN 准备和排队；关闭只结束 LAN，两轮仍须各自为 Cloud 完成准备。 */
    @Test fun stoppingLanDuringPreparationLeavesFollowingCloudRunnable(): Unit = runBlocking {
        val f = Fixture()
        val lan = SyncEndpointEntity("lan:peer", "space", "https://peer", transport = "LAN", createdAt = 1, updatedAt = 1)
        val cloud = SyncEndpointEntity("cloud", "space", "https://cloud", createdAt = 1, updatedAt = 1)
        val registry = f.registry(lan)
        registry.snapshotJobs = mock()
        val endpoints = f.db.syncEndpointDao()
        whenever(endpoints.listEnabled()).thenReturn(listOf(lan, cloud))
        whenever(endpoints.listAll()).thenReturn(listOf(lan, cloud))
        whenever(endpoints.findEnabled(cloud.endpointId)).thenReturn(cloud)
        val release = CompletableDeferred<Unit>()
        var preparations = 0
        var exited = false
        whenever(registry.feedScopedConfigReconciler.reconcile("space")).doSuspendableAnswer {
            if (++preparations == 1) {
                try { release.await() } finally { exited = true }
            }
            0
        }
        val first = async(start = CoroutineStart.UNDISPATCHED) { registry.syncAll() }
        val queued = async(start = CoroutineStart.UNDISPATCHED) { registry.syncAll() }
        try {
            assertEquals(1, preparations)
            registry.pauseLanSnapshots()
            assertTrue("LAN preparation still active after pause", exited)
        } finally {
            release.complete(Unit)
        }
        for (summary in listOf(first.await(), queued.await())) {
            assertEquals(listOf(lan.endpointId), summary.failedEndpointIds)
            assertEquals(1, summary.succeeded)
        }
        // 中断的准备不能缓存给 Cloud；等待者不能创建第二个 LAN 执行器。
        assertEquals(1 + listOf(first, queued).size, preparations)
        verify(endpoints, times(1)).findEnabled(lan.endpointId)
    }

    /** A 暂停 LAN 留有安装围栏；B 的云会话仍接收独立日志，围栏解除后按原设置补做 CONFIG 和正文。 */
    @Test fun otherAccountsPausedLanDoesNotBlockCloudLogSync(): Unit = runBlocking {
        val f = Fixture()
        val lan = SyncEndpointEntity("lan:paused", "space-a", "https://paused", transport = "LAN", createdAt = 1, updatedAt = 1)
        val cloud = SyncEndpointEntity("cloud-b", "space", "https://cloud", createdAt = 1, updatedAt = 1)
        val registry = f.registry(cloud, lan)
        val owners = f.snapshots.owners
        whenever(f.runtime.findBindingBySpace("space-a")).thenReturn(SyncLocalSpaceBindingEntity(
            2, "space-a", "ACTIVE", createdAt = 1, updatedAt = 1,
        ))
        whenever(owners.installFence("space-a")).thenReturn(SyncSnapshotSpaceOwner.InstallFence(2, "root-a", "CONFIG", 1))
        whenever(owners.hasOtherFence("space")).thenAnswer { owners.installFence("space-a") != null }
        val library = mapOf("LIBRARY" to mapOf("actor" to 1L))
        val offered = library + ("CONFIG" to mapOf("config-actor" to 1L))
        val received = SyncCoverageVector(received = library, retained = library)
        f.offer(f.envelope())
        whenever(f.session.getRemoteStateVector()).thenReturn(SyncStateVectorResponse(SyncCoverageVector(retained = offered)))
        whenever(f.remote.coverage("space")).thenReturn(SyncCoverageVector(), received)
        whenever(f.remote.ingest(any(), any())).thenReturn(SyncIngestResult(listOf("op"), emptyList(), emptyList(), received))
        whenever(f.inbox.admittedIds(listOf("op"))).thenReturn(listOf("op"))
        val partial = registry.syncAll()
        assertEquals(1, partial.attempted)
        assertEquals(1, partial.succeeded)
        assertTrue(partial.moreWork)
        verify(f.session).requestOperations(listOf(SyncRangeWire("actor", "LIBRARY", 1, 1)), null)
        verify(f.session).acknowledgeReceived(library, emptyList())
        verify(f.localConfig).read("sync-maintenance:local:space")
        verify(f.localConfig, never()).write(argThat { key == "sync.lane-policy:space" })
        verifyNoInteractions(f.externalConfig, registry.feedScopedConfigReconciler)
        verify(f.blobs, never()).listRetryableReferencedManifests(any(), any())
        whenever(owners.installFence("space-a")).thenReturn(null)
        whenever(f.session.getRemoteStateVector()).thenReturn(SyncStateVectorResponse(received))
        val resumed = registry.syncAll()
        assertEquals(1, resumed.succeeded)
        assertFalse(resumed.moreWork)
        verify(f.externalConfig).reconcile("space")
        verify(registry.feedScopedConfigReconciler).reconcile("space")
        verify(f.blobs).listRetryableReferencedManifests(eq("space"), any())
    }

    /** 复用真实准入、历史、协商和预检；在传输边界提供已协商的测试对端。 */
    private suspend fun Fixture.registry(endpoint: SyncEndpointEntity, pausedLan: SyncEndpointEntity? = null): AndroidSyncEndpointRegistry {
        val context = mock<Context>()
        val preferences = mock<SharedPreferences>()
        val endpoints = mock<SyncEndpointDao>()
        val history = mock<SyncRunHistoryDao>()
        val connections = mock<SyncOutboundConnections>()
        whenever(context.getSharedPreferences(any(), any())).thenReturn(preferences)
        whenever(preferences.getBoolean(any(), any())).thenReturn(pausedLan == null)
        whenever(db.syncEndpointDao()).thenReturn(endpoints)
        whenever(db.syncRunHistoryDao()).thenReturn(history)
        whenever(endpoints.listEnabled()).thenReturn(listOfNotNull(pausedLan, endpoint))
        whenever(endpoints.findEnabled(endpoint.endpointId)).thenReturn(endpoint)
        whenever(connections.run<AndroidSyncSessionRunResult>(any(), any(), any())).doSuspendableAnswer {
            it.getArgument<suspend (SyncEndpointSession) -> AndroidSyncSessionRunResult>(2).invoke(session)
        }
        return AndroidSyncEndpointRegistry(db, connections, context).also {
            it.coordinator = coordinator
            it.runHistoryRecovery = SyncRunHistoryRecovery(db)
            it.snapshotOwners = snapshots.owners
            it.feedScopedConfigReconciler = mock()
        }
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
        whenever(f.remote.applyPendingWithBusinessApplier(argThat { space == "space" })).thenAnswer {
            SyncApplyResult(emptyList(), if (installed) emptyList() else listOf(op.operationId), emptyList())
        }
        assertEquals("COMPLETE", f.coordinator.run("space", f.session).status)
        verify(f.paged).mergeLocal(any(), any())
        verify(f.installer).activateAfterTail(argThat { accountId == 1 && pausedLanes.isEmpty() }, eq("merged"))
        verify(f.installer, never()).activateAfterTail(argThat { accountId == 1 }, eq("core"))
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
        verify(f.installer).activateAfterTail(argThat { accountId == 1 && pausedLanes.isEmpty() }, eq("merged"))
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
        verify(f.installer).activateAfterTail(argThat { accountId == 1 && pausedLanes.isEmpty() }, eq("core"))
        val second = f.coordinator.run("space", f.session)
        assertEquals("COMPLETE", second.status)
        verify(f.installer).activateAfterTail(argThat { accountId == 1 && pausedLanes.isEmpty() }, eq("full"))
        verify(f.paged, never()).mergeLocal(any(), any())
    }

    /** CORE 已激活且同一完整视图正在传输：只有真实进展能让出本轮，不能谎报一次成功安装。 */
    @Test fun receivingFullAfterCoreActivationDoesNotRecapture(): Unit = runBlocking {
        val f = Fixture()
        f.lan()
        val target: SyncPagedSnapshotManifest = mock()
        whenever(f.paged.latest(any(), any())).thenReturn(target)
        whenever(f.paged.observe(any(), eq(1), eq(target))).thenReturn(
            SyncPagedSessionSnapshots.Observation(mergeRequired = true, arriving = true),
            SyncPagedSessionSnapshots.Observation(mergeRequired = false, staged = "full"),
        )
        assertEquals("MORE_WORK", f.coordinator.run("space", f.session).status)
        verify(f.installer, never()).activateAfterTail(any(), any())
        assertEquals("COMPLETE", f.coordinator.run("space", f.session).status)
        verify(f.installer).activateAfterTail(argThat { accountId == 1 && pausedLanes.isEmpty() }, eq("full"))
        verify(f.paged, never()).mergeLocal(any(), any())
    }

    /** 只见滞留的接收记录或仍缺依赖时不能无限让步。 */
    @Test fun stalledDeliveryStillMerges(): Unit = runBlocking {
        val f = Fixture()
        f.lan()
        val target: SyncPagedSnapshotManifest = mock()
        val merged: SyncPagedSnapshotManifest = mock()
        whenever(merged.snapshotBundleId).thenReturn("merged")
        whenever(f.paged.latest(any(), any())).thenReturn(target)
        whenever(f.paged.observe(any(), eq(1), eq(target))).thenReturn(
            SyncPagedSessionSnapshots.Observation(mergeRequired = true),
        )
        whenever(f.paged.mergeLocal(any(), any())).thenReturn(merged)
        whenever(f.paged.install(any(), any(), eq(merged))).thenReturn("merged")
        whenever(f.paged.push(any(), any())).thenReturn("merged")
        assertEquals("COMPLETE", f.coordinator.run("space", f.session).status)
        verify(f.paged).mergeLocal(any(), any())
        verify(f.installer).activateAfterTail(argThat { accountId == 1 && pausedLanes.isEmpty() }, eq("merged"))
    }

    /** 没有原 STAGING 记录、远端缺少目标时，本轮恢复产生的 preview 必须激活。 */
    @Test fun missingPagedTargetActivatesLocalPreview(): Unit = runBlocking {
        val f = Fixture()
        f.lan()
        val snapshot = SyncCoverageVector(snapshot = mapOf("LIBRARY" to mapOf("actor" to 1L)))
        whenever(f.session.getRemoteStateVector()).thenReturn(SyncStateVectorResponse(snapshot), SyncStateVectorResponse())
        whenever(f.paged.recover(any(), any())).thenReturn("local-preview")
        f.coordinator.run("space", f.session)
        verify(f.installer).activateAfterTail(argThat { accountId == 1 && pausedLanes.isEmpty() }, eq("local-preview"))
        verify(f.paged).release(any())
    }

    /** 旧 Cloud 全范围晋升失败必须保留原因，不压缩也不写每日机会。 */
    @Test fun cloudPromotionFailureLeavesMaintenanceDue(): Unit = runBlocking {
        val f = Fixture()
        f.owner()
        val caps = SyncPeerCapabilities(replicationLanes = listOf("CORE_META", "LIBRARY", "ARTICLE_STATE", "CONFIG", "AUTH"))
        whenever(f.session.negotiateProtocolAndCapabilities()).thenReturn(SyncSessionNegotiation("space", "local", "peer", caps))
        val failure = IllegalStateException("promotion failed")
        whenever(f.legacyPromotion.promote(any(), eq(SyncSnapshotClass.GC_BASELINE))).thenThrow(failure)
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
        whenever(f.auth.getAuthLedger("space")).thenReturn(history)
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
        verify(f.installer).activateAfterTail(argThat { accountId == 1 && pausedLanes.isEmpty() }, eq("rewind-preview"))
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
        val accepted = page.map { it.operationId }
        whenever(f.remote.ingest(eq(page), any())).thenReturn(SyncIngestResult(accepted, emptyList(), emptyList(), after))
        // 真实接收会在返回 ACK 前提交 Inbox；当前夹具的接收边界已被替换，需提供同一批的持久状态。
        whenever(f.inbox.admittedIds(accepted)).thenReturn(accepted)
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
        whenever(f.auth.isPairedMember("space", SyncConfirmedIdentity("peer", "key"))).thenReturn(false)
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
