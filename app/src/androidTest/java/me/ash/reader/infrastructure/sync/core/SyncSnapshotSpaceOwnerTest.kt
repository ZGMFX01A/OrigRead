package me.ash.reader.infrastructure.sync.core

import androidx.room.Room
import me.ash.reader.infrastructure.db.AndroidDatabase
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 固定并发交错：本机维护未结束时，远端安装应排队而不是永久失败。 */
class SyncSnapshotSpaceOwnerTest {
    /** 观察不能越过先到的安装，也不应自行占用一代持久作业。 */
    @Test fun observationWaitsForPublishedInstall() = runBlocking {
        val owner = SyncSnapshotSpaceOwner(InstrumentationRegistry.getInstrumentation().targetContext)
        val space = UUID.randomUUID().toString()
        val publish = CompletableDeferred<Unit>()
        var journal = "core"
        val install = async(start = CoroutineStart.UNDISPATCHED) {
            owner.run(SyncSnapshotSpaceOwner.Input(space, "install", "VERIFY_AND_INSTALL")) {
                publish.await()
                journal = "full"
            }
        }
        val observation = async(start = CoroutineStart.UNDISPATCHED) { owner.afterPending(space) { journal } }
        assertFalse(observation.isCompleted)
        publish.complete(Unit)
        install.await()
        assertEquals("full", observation.await())
    }

    @Test fun serializeCaptureAndRemoteInstall() = runBlocking {
        val owner = SyncSnapshotSpaceOwner(InstrumentationRegistry.getInstrumentation().targetContext)
        val space = UUID.randomUUID().toString()
        val capture = SyncSnapshotSpaceOwner.Input(space, "capture", "CAPTURE")
        val install = SyncSnapshotSpaceOwner.Input(space, "install", "VERIFY_AND_INSTALL")
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val active = async(start = CoroutineStart.UNDISPATCHED) {
            owner.run(capture) {
                events.add("capture")
                release.await()
                owner.run(capture) { events.add("nested") }
            }
        }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            owner.run(install) { events.add("cancelled") }
        }
        cancelled.cancelAndJoin()
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            owner.run(install) { events.add("install") }
        }
        assertFalse(next.isCompleted)
        owner.run(install.copy(space = UUID.randomUUID().toString())) { events.add("independent") }
        release.complete(Unit)
        active.await()
        next.await()
        assertEquals(listOf("capture", "independent", "nested", "install"), events)
    }

    /** STARTED journal 尚未写入时，持久 fence 仍绑定原 root，并阻止另一 capture 覆盖 owner。 */
    @Test fun fenceWithoutStartedJournalKeepsOriginalOwner() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = SyncSnapshotSpaceOwner(context)
        val space = UUID.randomUUID().toString()
        val manifest = manifest(space)
        val install = SyncSnapshotSpaceOwner.Input(space, "install:${manifest.rootHash}:AUTH,CORE_META", "INSTALL")
        val stopped = runCatching {
            owner.run(install) {
                owner.fence(ACCOUNT_ID, manifest)
                throw CancellationException("stop after fence")
            }
        }.exceptionOrNull()
        assertTrue(stopped is CancellationException)
        assertEquals(manifest.rootHash, owner.installFence(space)?.rootHash)

        val restarted = SyncSnapshotSpaceOwner(context)
        assertEquals(install.identity, restarted.current(space)?.identity)
        val replacement = runCatching {
            restarted.run(SyncSnapshotSpaceOwner.Input(space, "capture:new-root", "CAPTURE")) { error("capture ran") }
        }.exceptionOrNull()
        assertTrue(replacement?.message.orEmpty().startsWith("SNAPSHOT_JOB_CONFLICT"))

        val oldGeneration = checkNotNull(restarted.installFence(space)).generation
        restarted.run(install) {
            assertEquals(oldGeneration + 1L, restarted.installFence(space)?.generation)
            val refused = runCatching { restarted.fence(ACCOUNT_ID + 1, manifest) }.exceptionOrNull()
            assertTrue(refused?.message.orEmpty().startsWith("SNAPSHOT_JOB_CONFLICT"))
            restarted.fence(ACCOUNT_ID, manifest)
            restarted.releaseFence(manifest)
        }
        assertEquals(null, restarted.installFence(space))
    }

    /** 验证真实页库的接收预算、暂停输入和保留期；测试事务回滚所有临时页面。 */
    @Test fun consumedDownloadsAndPausedMergeInputsHaveDifferentLifetimes() = withPageStore { store, space ->
        val roots = List(MORE_THAN_PEER_LIMIT) { index ->
            val root = published(store, space, index.toLong() + NOW)
            store.lifecycle.reserve(root, space, NOW)
            store.lifecycle.finishDownload(root.snapshotBundleId)
            assertFalse(store.lifecycle.hasUnreleasedWork(root.snapshotBundleId))
            root.snapshotBundleId
        }
        val job = "merge:$space"
        val original = roots.take(MERGE_INPUTS).toSet()
        store.lifecycle.protectInputs(job, original)
        val changed = runCatching { store.lifecycle.protectInputs(job, setOf(roots.last())) }.exceptionOrNull()
        assertTrue(changed?.message.orEmpty().startsWith("SNAPSHOT_JOB_CONFLICT"))
        assertEquals(0, store.lifecycle.collect(space, roots.size.toLong(), emptySet()))
        val protected = setOf(roots.last())
        assertEquals(roots.size - original.size - protected.size, store.lifecycle.collect(space, Long.MAX_VALUE, protected))
        for (bundle in original) assertEquals("VERIFIED", store.find(bundle)?.state)
        store.lifecycle.completed(job)
        assertEquals(original.size, store.lifecycle.collect(space, Long.MAX_VALUE, protected))
        for (bundle in original) assertEquals(null, store.find(bundle))
        assertTrue(store.hasVerifiedPage(store.verifiedInput(space, roots.last()), "CORE_META", 0))
    }

    /** 旧安装的知识应跨过真实页面回收，不能靠永久持有每一代正文来保留旧 ID。 */
    @Test fun replacedInstallationPreservesOnlyObservedIds() = withPageStore { store, space ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val reader = Room.inMemoryDatabaseBuilder(context, AndroidDatabase::class.java).build()
        try {
            runBlocking {
                val dao = reader.syncGenesisDao()
                val first = installedTarget(published(store, space, NOW))
                val next = installedTarget(published(store, space, NOW + 1L))
                dao.upsertBundle(first.bundle)
                first.start(reader, store, SyncCoverageVector())
                first.record(reader)
                // READY 仅提交主库回执。与正式安装器一样，释放该代预算后旧根才可进入 GC。
                assertTrue(store.lifecycle.hasUnreleasedWork(first.bundle.snapshotBundleId))
                store.lifecycle.completed(first.bundle.snapshotBundleId)
                assertFalse(store.lifecycle.hasUnreleasedWork(first.bundle.snapshotBundleId))
                dao.upsertBundle(next.bundle)
                next.start(reader, store, SyncCoverageVector())
                val protected = dao.protectedRoots(space, SyncGenesisObservations.ARCHIVE).toSet()
                assertEquals(setOf(next.bundle.snapshotBundleId), protected)
                assertEquals(1, store.lifecycle.collect(space, Long.MAX_VALUE, protected))
                assertEquals(null, store.find(first.bundle.snapshotBundleId))
                // 最新一份仍处于 STARTED，只有刚被回收的旧根能提供观察。
                val observed = SyncGenesisObservations.read(dao, space) { store }
                assertEquals(mapOf("CORE_META" to listOf(space)), observed)
            }
        } finally {
            reader.close()
        }
    }

    /** 对照页库已发布的根构造 Reader 的安装目录。 */
    private fun installedTarget(manifest: SyncPagedSnapshotManifest): SyncSnapshotInstallJournal.Target {
        val bundle = SyncSnapshotBundleEntity(
            snapshotBundleId = manifest.snapshotBundleId, syncSpaceId = manifest.syncSpaceId,
            snapshotClass = manifest.snapshotClass, schemaVersion = manifest.formatVersion, snapshotEpoch = NOW,
            crossDbCutId = manifest.crossDbCutId, replicationPolicyHash = manifest.policyHash, requiredCoreShardIdsJson = "[]",
            shardDescriptorsJson = "[]", rootHash = manifest.rootHash, createdByDeviceId = manifest.authorDeviceId,
            createdAt = manifest.capturedAt,
        )
        return SyncSnapshotInstallJournal.Target(bundle, manifest.lanes.map { it.replicationLaneId }.toSet(), manifest.capturedAt)
    }

    /** 断线不手工结清下载；下一份签名头取代旧头，只有实际的暂停输入继续占用原预约。 */
    @Test fun seventeenInterruptedHeadsDoNotExhaustPeerSlots() = withPageStore { store, space ->
        val paused = published(store, space, NOW)
        store.lifecycle.reserve(paused, paused.authorDeviceId, NOW)
        store.lifecycle.protectInputs("merge:$space", setOf(paused.snapshotBundleId))
        var previous: String? = null
        repeat(MORE_THAN_PEER_LIMIT) { index ->
            val id = "interrupted:$space:$index"
            val unsigned = paused.copy(snapshotBundleId = id)
            val current = unsigned.copy(rootHash = SyncPagedSnapshotWire.rootHash(unsigned))
            store.lifecycle.supersedeDownloads(current, emptySet())
            previous?.let { assertFalse(store.lifecycle.hasUnreleasedWork(it)) }
            store.beginReceive(current, NOW)
            store.lifecycle.reserve(current, current.authorDeviceId, NOW)
            // 已经写下一页，随后连接断开；没有 READY 和安装回执。
            val bytes = store.readPage(paused.snapshotBundleId, "CORE_META", 0)
            store.writePage(SyncSnapshotPageWrite(id, "CORE_META", 0, bytes))
            previous = id
        }
        assertTrue(store.lifecycle.hasUnreleasedWork(paused.snapshotBundleId))
        assertTrue(store.lifecycle.hasUnreleasedWork(checkNotNull(previous)))
    }

    /** 已验签根的后继在保留期内丢了一页，旧索引回执不能授权回收唯一完整根。 */
    @Test fun staleVerifiedSuccessorCannotRetireOldPages() = withPageStore { store, space ->
        val older = published(store, space, NOW)
        val newer = published(store, space, NOW + 1L)
        store.lifecycle.completed(older.snapshotBundleId)
        store.lifecycle.completed(newer.snapshotBundleId)
        store.database.delete("sync_paged_snapshot_page", "snapshot_bundle_id=? AND replication_lane_id=?",
            arrayOf(newer.snapshotBundleId, "CORE_META"))
        assertEquals(0, store.lifecycle.collect(space, Long.MAX_VALUE, emptySet()))
        assertTrue(store.hasVerifiedPage(older, "CORE_META", 0))
    }

    /** 原子代次检查同时防止等待期间新安装被替换，以及迟到的取消误伤新执行器。 */
    @Test fun staleSelectionAndCancelCannotTouchNewGeneration() = runBlocking {
        val owner = SyncSnapshotSpaceOwner(InstrumentationRegistry.getInstrumentation().targetContext)
        val space = UUID.randomUUID().toString()
        val old = SyncSnapshotSpaceOwner.Input(space, "install:old:AUTH", "INSTALL")
        owner.run(old) { Unit }
        val selected = checkNotNull(owner.current(space))
        owner.run(old.copy(identity = "install:new:AUTH")) {
            assertFalse(owner.markCancelling(space, selected.generation))
            assertEquals("RUNNING", owner.current(space)?.state)
        }
        val failure = runCatching { owner.run(old.copy(expected = selected)) { error("stale install executed") } }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().startsWith("SNAPSHOT_JOB_CONFLICT"))
        assertEquals("install:new:AUTH", owner.current(space)?.identity)
    }

    /** 已安装的重复 MANIFEST 不再消耗 staging 名额，变更传输来源仍须拒绝。 */
    @Test fun readyReplayRetainsReceiptWithoutReservingAgain() = withPageStore { store, space ->
        val journal = SyncPagedSnapshotJournal(store)
        val manifest = published(store, space, NOW)
        val input = SyncPagedSnapshotJournal.Receive(manifest, space, NOW)
        val stage = journal.begin(input)
        store.lifecycle.finishDownload(stage.bundleId)
        assertTrue(store.lifecycle.hasUnreleasedWork(stage.bundleId))
        store.lifecycle.completed(stage.bundleId)
        journal.save(stage.copy(state = "READY"))
        assertEquals("READY", journal.begin(input).state)
        assertFalse(store.lifecycle.hasUnreleasedWork(stage.bundleId))
        val rejected = runCatching { journal.begin(input.copy(peer = "other")) }.exceptionOrNull()
        assertTrue(rejected?.message.orEmpty().startsWith("SNAPSHOT_CONFLICT"))
    }

    /** 模拟 fence 后进程中断，恢复必须同时完成空间 owner、原接收 journal 和 jobs=v1 回执。 */
    @Test fun pausedInboundJobFinishesOriginalCommit() = withPageStore { store, space ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = SyncSnapshotSpaceOwner(context)
        val jobs = SyncSnapshotJobs(context).also { it.spaceOwners = owner }
        val manifest = published(store, space, NOW)
        val id = manifest.snapshotBundleId
        val journal = SyncPagedSnapshotJournal(store)
        val stage = journal.begin(SyncPagedSnapshotJournal.Receive(manifest, space, NOW)).copy(state = "COMMITTING")
        journal.save(stage)
        val scope = "AUTH,CORE_META"
        val input = SyncSnapshotSpaceOwner.Input(space, "install:${manifest.rootHash}:$scope", "VERIFY_AND_INSTALL")
        runBlocking {
            val stopped = runCatching {
                owner.run(input) {
                    owner.fence(ACCOUNT_ID, manifest)
                    throw CancellationException("stop after fence")
                }
            }.exceptionOrNull()
            assertTrue(stopped is CancellationException)
            SyncSnapshotJobsDatabase(context).use { control ->
                control.writableDatabase.execSQL(
                    "INSERT INTO snapshot_job VALUES(?,?,?,?,?,?,?,'PAUSED','PROCESS_RESTARTED',NULL,?)",
                    arrayOf(space, space, id, manifest.rootHash, scope, SyncSnapshotJobs.PIPELINE_VERSION, 1L, NOW),
                )
                try {
                    jobs.resume(SyncSnapshotJobInput(space, space, manifest), checkNotNull(owner.current(space))) {
                        owner.fence(ACCOUNT_ID, manifest)
                        owner.releaseFence(manifest)
                        journal.save(stage.copy(state = "READY"))
                    }
                    assertEquals("COMPLETED", owner.current(space)?.state)
                    assertEquals("COMPLETED", jobs.status(space, space, id).state)
                    assertEquals("READY", journal.find(id)?.state)
                } finally {
                    control.writableDatabase.delete("snapshot_job", "space=?", arrayOf(space))
                }
            }
        }
    }

    /** 两个发送者向同一空间投递，后登记的设备不能吃掉先到设备的合并让步信号。 */
    @Test fun independentPeerArrivalsShareOneSpace() = withPageStore { store, space ->
        val journal = SyncPagedSnapshotJournal(store)
        val pending = listOf("A", "B").map { peer ->
            val source = manifest(space).copy(snapshotBundleId = "work:$peer:$space", authorDeviceId = peer)
            val variant = source.copy(snapshotBundleId = "gc:$peer:$space", snapshotClass = "GC_BASELINE")
            journal.begin(SyncPagedSnapshotJournal.Receive(variant, peer, NOW))
            checkNotNull(journal.promotion(source, variant.snapshotBundleId))
        }
        for (input in pending) {
            assertTrue(journal.advanced(input, input))
            assertFalse(journal.advanced(input, input))
        }
    }

    /** 受理后立即取消，包括首次 IO 调度前的窗口。重提同一任务必须真正执行并提交终态。 */
    @Test fun cancelAtAdmissionReleasesExecutor() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val space = UUID.randomUUID().toString()
        val owner = SyncSnapshotSpaceOwner(context)
        val jobs = SyncSnapshotJobs(context).also { it.spaceOwners = owner }
        val input = SyncSnapshotJobInput(space, space, manifest(space))
        val id = input.manifest.snapshotBundleId
        SyncSnapshotJobsDatabase(context).use { control ->
            try {
                val first = jobs.submit(input) { kotlinx.coroutines.awaitCancellation() }
                jobs.cancel(SyncPagedSnapshotJournal.Source(space, id, space),
                    SyncSnapshotJobIdentity(first.rootHash, first.generation))
                jobs.awaitCommit(input)
                assertEquals("PAUSED", jobs.status(space, space, id).state)
                val resumed = jobs.submit(input) { }
                jobs.awaitCommit(input)
                assertTrue(resumed.generation > first.generation)
                assertEquals("COMPLETED", jobs.status(space, space, id).state)
            } finally {
                control.writableDatabase.delete("snapshot_job", "space=?", arrayOf(space))
                control.writableDatabase.delete("snapshot_space_owner", "space=?", arrayOf(space))
            }
        }
    }

    /** 首次受理仍支持旧端暂停；同一根重新受理后，旧代、错根及无代次请求均不能通知新执行器。 */
    @Test fun lateCancellationCannotStopReclaimedJob() = withPageStore { store, space ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val jobs = SyncSnapshotJobs(context).also { it.spaceOwners = SyncSnapshotSpaceOwner(context) }
        val input = SyncSnapshotJobInput(space, space, manifest(space))
        val bundle = input.manifest.snapshotBundleId
        val reader = Room.inMemoryDatabaseBuilder(context, AndroidDatabase::class.java).build()
        val routes = SyncPagedSnapshotRoutes(reader, store, SyncPagedSnapshotExport(reader, store, SyncDeviceSigningKeyStore()))
            .also { it.jobs = jobs }
        val release = CompletableDeferred<Unit>()
        val segments = listOf("v1", "spaces", space, "snapshots", bundle, "pages", "job-cancel")
        val cancel = SyncPagedSnapshotRoutes.Request(space, space, "POST", segments, null, "{}")
        runBlocking {
            try {
                val first = jobs.submit(input) { release.await() }
                routes.handle(cancel)
                jobs.awaitCommit(input)
                assertEquals("PAUSED", jobs.status(space, space, bundle).state)
                val submitted = input.copy(submissionId = UUID.randomUUID().toString())
                val next = jobs.submit(submitted) { release.await() }
                val repeated = jobs.submit(input) { error("duplicate executor") }
                assertEquals(submitted.submissionId, repeated.submissionId)
                assertEquals(next.generation, repeated.generation)
                val stale = """{"generation":${first.generation},"rootHash":"${first.rootHash}"}"""
                val wrongRoot = """{"generation":${next.generation},"rootHash":"other"}"""
                for (body in listOf(stale, wrongRoot, "{}")) {
                    val error = runCatching { routes.handle(cancel.copy(body = body)) }.exceptionOrNull()
                    assertTrue("未拒绝过期取消：$body", error?.message?.startsWith("SNAPSHOT_JOB_CONFLICT") == true)
                    assertEquals(next, jobs.status(space, space, bundle))
                }
                val current = cancel.copy(body = """{"generation":${next.generation},"rootHash":"${next.rootHash}"}""")
                routes.handle(current)
                jobs.awaitCommit(input)
                routes.handle(current)
                assertEquals("PAUSED", jobs.status(space, space, bundle).state)
            } finally {
                release.complete(Unit)
                jobs.awaitCommit(input)
                reader.close()
                SyncSnapshotJobsDatabase(context).use { control ->
                    control.writableDatabase.delete("snapshot_job", "space=?", arrayOf(space))
                    control.writableDatabase.delete("snapshot_space_owner", "space=?", arrayOf(space))
                }
            }
        }
    }

    /** 在真实专用 SQLite 上按隔离空间写入，不改动 Reader 或保留测试数据。 */
    private fun withPageStore(check: (SyncPagedSnapshotStore, String) -> Unit) {
        val store = SyncPagedSnapshotStore(InstrumentationRegistry.getInstrumentation().targetContext)
        store.database.beginTransaction()
        try {
            check(store, UUID.randomUUID().toString())
        } finally {
            store.database.endTransaction()
            store.database.close()
        }
    }

    /** 由正式页写入器生成相同 Genesis、不同固定根的真实索引和字节页。 */
    private fun published(store: SyncPagedSnapshotStore, space: String, now: Long): SyncPagedSnapshotManifest {
        val id = "bundle:$space:$now"
        store.beginCapture(SyncPagedSnapshotStore.Capture(id, space, now))
        val writer = SyncSnapshotPageWriter(SyncSnapshotPageWriter.Options(id, store))
        writer.append("CORE_META", "GENESIS", buildJsonObject { put("genesisBaselineId", space) })
        val lanes = writer.finish(mapOf("CORE_META" to "{}", "AUTH" to "{}"))
        val unsigned = manifest(space).copy(snapshotBundleId = id, lanes = lanes, capturedAt = now)
        val rooted = unsigned.copy(rootHash = SyncPagedSnapshotWire.rootHash(unsigned))
        store.publish(rooted, now)
        return rooted
    }

    /** 验证控制库的固定身份，域顺序刻意与 owner 文本不同。 */
    private fun manifest(space: String) = SyncPagedSnapshotManifest(
        formatVersion = PAGED_SNAPSHOT_FORMAT, snapshotBundleId = "bundle:$space", sourceSnapshotBundleId = "source:$space",
        syncSpaceId = space, snapshotClass = "WORKING", genesisBaselineId = "genesis", crossDbCutId = "cut",
        policyHash = "policy", capturedAt = NOW, lanes = listOf(
            SyncSnapshotLanePages("CORE_META", "{}", emptyList(), EMPTY_RECORDS),
            SyncSnapshotLanePages("AUTH", "{}", emptyList(), EMPTY_RECORDS),
        ), coverage = emptyMap(), requiredCoreShardIds = emptyList(), authStabilityCheckpoint = null,
        coverageCommitment = null, authorDeviceId = "author", rootHash = "root:$space", authorSignature = "signature",
    )

    private companion object {
        /** 测试账户与快照时间只用于验证 fence 身份，不访问用户库。 */
        const val ACCOUNT_ID = 1
        /** 首份测试根的逻辑时间。 */
        const val NOW = 1L
        /** 空域没有业务记录。 */
        const val EMPTY_RECORDS = 0L
        /** 比每个设备同时允许的暂存名额多一份。 */
        const val MORE_THAN_PEER_LIMIT = 17
        /** 固定输入包含本机与目标两份清单。 */
        const val MERGE_INPUTS = 2
    }
}
