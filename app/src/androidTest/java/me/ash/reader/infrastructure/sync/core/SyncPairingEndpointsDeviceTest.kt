package me.ash.reader.infrastructure.sync.core

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import me.ash.reader.domain.model.account.Account
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.infrastructure.android.AndroidApp
import me.ash.reader.infrastructure.db.AndroidDatabase
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 使用独立 Room 文件验证同一远端在两个空间的端点、游标、重开和撤销边界。 */
class SyncPairingEndpointsDeviceTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AndroidApp
    private val device = "peer:1"
    private val legacy = "lan:$device"
    private val second = SyncLanEndpointKey("reader:二", device)
    private val lane = SyncReplicationLane.LIBRARY.wireName

    /** 关闭重开后仍能识别旧键，非零授权代次和原空间的进度均不丢失。 */
    @Test fun reopeningAndRevokingOnlyAffectsOneSpace(): Unit = runBlocking(Dispatchers.IO) {
        val name = "pairing-${UUID.randomUUID()}.db"
        try {
            val first = Room.databaseBuilder(app, AndroidDatabase::class.java, name).build()
            try {
                saveBoth(first)
            } finally {
                first.close()
            }
            val db = Room.databaseBuilder(app, AndroidDatabase::class.java, name).build()
            try {
                val endpoints = db.syncEndpointDao()
                val isolated = endpoints.listAll().single { second.matches(it) }
                assertEquals(device, isolated.pairedDeviceId())
                assertEquals(3L, db.syncTrustedDeviceDao().find("reader:二", device)?.authEpoch)
                assertEquals("reader", endpoints.findEnabled(legacy)?.syncSpaceId)
                assertEquals("cut", db.syncPeerCursorDao().findCursor(legacy)?.cursorJson)
                db.withTransaction { second.disable(endpoints, 4L) }
                assertTrue(endpoints.findEnabled(isolated.endpointId) == null)
                assertTrue(endpoints.findEnabled(legacy) != null)
                assertEquals("cut", db.syncPeerCursorDao().findCursor(legacy)?.cursorJson)
            } finally {
                db.close()
            }
        } finally {
            app.deleteDatabase(name)
        }
    }

    /** 设置读取、编辑和删除都以账户绑定为空间边界，旧端点 ID 不能改写另一空间。 */
    @Test fun settingsOperationsStayWithinTheBoundSpace(): Unit = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(app, AndroidDatabase::class.java).build()
        try {
            db.syncRuntimeDao().upsertBinding(binding(1, "space-a"))
            db.syncRuntimeDao().upsertBinding(binding(2, "space-b"))
            db.syncEndpointDao().upsert(endpoint("endpoint-a", "space-a"))
            db.syncEndpointDao().upsert(endpoint("endpoint-b", "space-b"))
            db.syncPeerCursorDao().saveCursor(SyncPeerCursorEntity("endpoint-a", "space-a", "cursor-a", 3L))
            val registry = registry(db)

            val original = AndroidSyncSettingsScope(1, "space-a", 1L)
            val other = AndroidSyncSettingsScope(2, "space-b", 2L)
            val endpoints = registry.observeCloudEndpoints(1, "space-a")
            assertEquals(listOf("endpoint-a"), endpoints.first().map { it.endpointId })
            assertTrue(registry.observeCloudEndpoints(2, "space-a").first().isEmpty())
            var rejected = false
            try {
                registry.saveForAccount(
                    AndroidSyncEndpointConfig(
                        endpointId = "endpoint-a",
                        syncSpaceId = "space-b",
                        baseUrl = "https://other.example",
                    ),
                    2,
                )
            } catch (error: IllegalStateException) {
                // 只接受真正的空间归属冲突，数据库错误不能冒充成功拦截。
                assertEquals("Sync endpoint belongs to another space", error.message)
                rejected = true
            }
            assertTrue(rejected)
            assertFalse(registry.removeForAccount("endpoint-a", other))
            db.syncRuntimeDao().upsertBinding(binding(1, "space-c"))
            assertTrue(endpoints.first().isEmpty())
            assertFalse(registry.removeForAccount("endpoint-a", original))
            db.syncEndpointDao().upsert(endpoint("endpoint-c", "space-c"))
            assertFalse(registry.removeForAccount("endpoint-c", original))
            db.syncRuntimeDao().upsertBinding(binding(1, "space-a"))
            assertEquals("https://space-a.example", db.syncEndpointDao().listAll().single { it.endpointId == "endpoint-a" }.baseUrl)
            assertEquals("cursor-a", db.syncPeerCursorDao().findCursor("endpoint-a")?.cursorJson)
            assertTrue(registry.removeForAccount("endpoint-a", original))
            assertTrue(endpoints.first().isEmpty())
            assertTrue(db.syncPeerCursorDao().findCursor("endpoint-a") == null)
            assertEquals(setOf("endpoint-b", "endpoint-c"), registry.list().map { it.endpointId }.toSet())
        } finally {
            db.close()
        }
    }

    /** 两个空间信任同一台设备，旧账户和旧代次的撤销、遗忘均不得落到新授权。 */
    @Test fun trustChangesAreBoundToTheDisplayedDevice(): Unit = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(app, AndroidDatabase::class.java).build()
        try {
            saveBoth(db)
            val accounts = app.accountService
            val accountId = accounts.getCurrentAccountId()
            val generation = accounts.committedSelection.value.generation
            val otherId = accountId + 1
            db.syncRuntimeDao().upsertBinding(binding(accountId, "reader"))
            db.syncRuntimeDao().upsertBinding(binding(otherId, "reader:二"))
            val keys = SyncDeviceSigningKeyStore()
            val ledger = ledger(db, keys)
            installOwnerLedger(db, keys, ledger)
            val trust = SyncSettingsTrust(db, accounts, registry(db))
            val devices = db.syncTrustedDeviceDao()
            val other = requireNotNull(devices.find("reader:二", device))
            val first = other.copy(id = "reader:$device", syncSpaceId = "reader", authEpoch = 0L,
                staticPublicKey = keys.publicKeySpkiBase64(device))
            devices.upsert(first)
            val scope = AndroidSyncSettingsScope(accountId, "reader", generation)
            val target = SyncSettingsDevice(scope, first)
            val wrongAccount = SyncSettingsDevice(AndroidSyncSettingsScope(otherId, "reader:二", generation), other)
            val previous = target.copy(scope = scope.copy(selectionGeneration = generation - 1L))
            expectStaleSelection { trust.revoke(wrongAccount, ledger) }
            expectStaleSelection { trust.revoke(previous, ledger) }
            assertEquals(first, devices.find("reader", device))
            trust.revoke(target, ledger)
            val revoked = requireNotNull(devices.find("reader", device))
            assertEquals("REVOKED", revoked.trustState)
            val revoke = ledger.getAuthLedger("reader").objects.last()
            assertEquals(SyncAuthObjectType.MEMBER_REVOKE, revoke.objectType)
            assertEquals(2L, revoke.authSequence)
            assertEquals(emptyMap<String, Map<String, Long>>(), revoke.revokeCutoffByActorLane)
            assertTrue(db.syncPeerCursorDao().findCursor(legacy) == null)
            expectStaleSelection { trust.forget(previous.copy(device = revoked)) }
            expectStaleSelection { trust.forget(wrongAccount) }
            assertEquals(revoked, devices.find("reader", device))
            trust.forget(target.copy(device = revoked))
            assertTrue(devices.find("reader", device) == null)
            assertEquals(other, devices.find("reader:二", device))
            assertTrue(db.syncEndpointDao().listAll().single().let { second.matches(it) && it.enabled })
        } finally {
            db.close()
        }
    }

    /** 收件事务成功后在 ACK 之前中断，离线撤销必须先补签原切点，不能顺带确认本机日志。 */
    @Test fun revokeBeforeAckSignsOnlyTheDurableCut(): Unit = revocationCase {
        val received = receive("member", 1L)
        assertEquals("PENDING", db.syncInboxDao().findState(received))
        db.syncOperationDao().insertIgnore(operation("local", 1L, OWNER))
        val before = history()
        val expected = mapOf(lane to mapOf("member" to 1L))
        assertEquals(expected, retained())
        revoke()
        val appended = history().drop(before.size)
        val proof = appended.first()
        assertEquals(listOf(2L, 3L), appended.map { it.authSequence })
        assertEquals(SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT, proof.objectType)
        assertEquals(expected, SyncGrantHistory.acceptedPrefix(proof, SyncValidatedAuthObjects()))
        assertEquals(SyncAuthObjectType.MEMBER_REVOKE, appended.last().objectType)
        assertEquals(expected, appended.last().revokeCutoffByActorLane)
        assertTrue(appended.all { SyncAuthWireCodec.verify(it, keys.publicKeySpkiBase64(OWNER), keys) })
        val operation = checkNotNull(db.syncOperationDao().findById(received))
        val authorization = authority.history("reader").decide(operation)
        assertEquals(null, authorization.rejection)
        assertEquals(proof.authObjectId, authorization.checkpoint)
        assertEquals("REVOKED", authority.trusted("reader", device)?.status)
    }

    /** 页面在等待投影锁时退出，不能在锁释放后再签发撤销。 */
    @Test fun cancellingWhileWaitingForProjectionSkipsRevocation(): Unit = revocationCase {
        val before = history()
        coroutineScope {
            val page = db.syncProjectionMutex.withLock {
                launch(start = CoroutineStart.UNDISPATCHED) { revoke() }.also { it.cancel() }
            }
            page.join()
            assertTrue(page.isCancelled)
        }
        assertEquals(before, history())
        assertEquals("TRUSTED", db.syncTrustedDeviceDao().find("reader", device)?.trustState)
        assertEquals("ACTIVE", authority.trusted("reader", device)?.status)
    }

    /** 真实 Room 已提交、缓存仍 ACTIVE 时取消页面；投影锁内必须完成发布，页面本身不得继续刷新。 */
    @Test fun cancellationAfterCommitStillPublishesRevocation(): Unit = revocationCase {
        receive("member", 1L)
        cancelPageAfterCommit()
        assertEquals(SyncAuthObjectType.MEMBER_REVOKE, history().last().objectType)
        assertEquals("REVOKED", authority.trusted("reader", device)?.status)
        assertFalse(db.syncProjectionMutex.isLocked)
    }

    /** 只接管页面的恢复时机，事务和查询照常交由 Room 执行，不靠延时猜测提交时刻。 */
    private suspend fun RevocationCase.cancelPageAfterCommit() = coroutineScope {
        val resumes = Channel<Runnable>(Channel.UNLIMITED)
        val dispatcher = Executor { resumes.trySend(it).getOrThrow() }.asCoroutineDispatcher()
        var refreshed = false
        val page = launch(dispatcher, start = CoroutineStart.UNDISPATCHED) {
            revoke()
            refreshed = true
        }
        page.invokeOnCompletion { resumes.close() }
        var cacheAtCancel: String? = null
        for (resume in resumes) {
            if (page.isActive && db.syncTrustedDeviceDao().find("reader", device)?.trustState == "REVOKED") {
                cacheAtCancel = authority.trusted("reader", device)?.status
                page.cancel()
            }
            resume.run()
        }
        assertEquals("ACTIVE", cacheAtCancel)
        assertTrue(page.isCancelled)
        assertFalse(refreshed)
    }

    /** 在删除端点时注入真实 SQLite 故障，证明、撤销、收件晋升、名册和游标都必须回滚。 */
    @Test fun endpointFailureRollsBackOfflineRevocation(): Unit = revocationCase {
        val received = receive("member", 1L)
        val inbox = db.syncInboxDao()
        assertEquals(1, inbox.markApplied(received, NOW))
        val original = inbox.find(received)
        val before = history()
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER fail_revoke BEFORE DELETE ON sync_endpoint
            BEGIN SELECT RAISE(ABORT, 'revoke_endpoint_failure'); END""")
        val failure = runCatching { revoke() }.exceptionOrNull()
        assertTrue(failure is SQLiteConstraintException && failure.message.orEmpty().contains("revoke_endpoint_failure"))
        assertEquals(before, history())
        assertEquals(original, inbox.find(received))
        assertEquals(target.device, db.syncTrustedDeviceDao().find("reader", device))
        assertEquals("ACTIVE", authority.trusted("reader", device)?.status)
        assertEquals("reader", db.syncEndpointDao().findEnabled(legacy)?.syncSpaceId)
        assertEquals("cut", db.syncPeerCursorDao().findCursor(legacy)?.cursorJson)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_revoke")
        revoke()
        val proof = history().single { it.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT }
        assertEquals(proof.authObjectId, inbox.find(received)?.stabilizedByAuthObjectId)
    }

    /** 真实保留仍为零；签名 10 只允许目标 actor 接续 11，不能跨过缺失的 12 到达 13。 */
    @Test fun revokeExtendsOnlyBoundCheckpointAcrossActualInbox(): Unit = revocationCase {
        val previous = mapOf("member" to BASELINE, "owner-tail" to BASELINE, "unbound" to BASELINE)
        appendProof(previous)
        baseline("member")
        baseline("owner-tail")
        receive("member", TAIL)
        receive("member", TAIL + 2L)
        receive("owner-tail", TAIL, OWNER)
        receive("local", 1L, OWNER)
        db.syncOperationDao().insertIgnore(operation("local", 2L, OWNER))
        val held = mapOf(lane to mapOf("local" to 1L))
        assertEquals(held, retained())
        revoke()
        val signed = history()
        val cut = mapOf("member" to TAIL, "local" to 1L)
        assertEquals(mapOf(lane to cut), signed.last().revokeCutoffByActorLane)
        val proof = signed.last { it.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT }
        assertEquals(mapOf(lane to (previous + cut)), SyncGrantHistory.acceptedPrefix(proof, SyncValidatedAuthObjects()))
        assertEquals(held, retained())
    }

    /** 既有证明覆盖全部合法切点时只写撤销；拒绝、隔离、缺收件或单独的快照都不能扩张授权。 */
    @Test fun rejectedIsolatedOrMissingInboxDoesNotAdvanceProof(): Unit = revocationCase {
        val previous = listOf("gap", "isolated", "rejected", "log-only", "bound").associateWith { BASELINE }
        appendProof(previous)
        for (actor in previous.keys + "snapshot-only") baseline(actor)
        receive("gap", TAIL + 1L)
        receive("snapshot-only", TAIL)
        val rejected = receive("rejected", TAIL)
        assertEquals(1, db.syncInboxDao().markRejected(rejected, "AUTH_REVOKED", null, NOW))
        receive("isolated", TAIL)
        db.syncIntegrityDao().isolate(SyncActorIsolationEntity("reader", "isolated", lane, TAIL, "a", "b", NOW))
        db.syncOperationDao().insertIgnore(operation("log-only", TAIL))
        db.syncOperationDao().insertActorAuthorIgnore(SyncActorAuthorEntity("reader", "bound", device))
        val before = history()
        revoke()
        val only = history().drop(before.size).single()
        assertEquals(SyncAuthObjectType.MEMBER_REVOKE, only.objectType)
        assertEquals(before.last().authSequence + 1L, only.authSequence)
        assertEquals(mapOf(lane to previous), only.revokeCutoffByActorLane)
        assertTrue(retained().isEmpty())
    }

    /** 同一设备 ID 不能用另一套可独立验签的密钥接管 OWNER。原交接和恢复证明均为真实签名。 */
    @Test fun ownerChangeCannotSubstitutePreviouslyGrantedKey(): Unit = revocationCase {
        val before = history()
        val root = before.first()
        val nextEpoch = root.authEpoch + 1L
        val substitute = "replacement-owner"
        val recovery = SyncAuthWireCodec.ownerRecoverySigningMaterial(
            SyncAuthWireCodec.OwnerTransition("reader", nextEpoch, device), emptyMap(),
        )
        val acceptance = recovery.replaceFirst("ORIGREAD_OWNER_RECOVERY_PROOF_V1", "ORIGREAD_OWNER_TRANSFER_ACCEPTANCE_V1")
        val payload = buildJsonObject {
            put("publicKeySpkiBase64", keys.publicKeySpkiBase64(substitute))
            put("ownerAcceptanceSignature", keys.signBase64(substitute, acceptance.toByteArray()))
            put("recoveryProof", keys.signBase64(root.authorDeviceId, recovery.toByteArray()))
        }
        for (type in listOf(SyncAuthObjectType.OWNER_TRANSFER, SyncAuthObjectType.OWNER_RECOVERY)) {
            val request = root.copy(
                authEpoch = nextEpoch, objectType = type, ownerDeviceId = device,
                targetDeviceId = device, payloadJson = payload.toString(),
            )
            val signed = SyncAuthWireCodec.sign(request, keys)
            val failure = runCatching { ledger.appendAuthObjects("reader", listOf(signed)) }.exceptionOrNull()
            assertEquals("AUTH_FAILED: owner transition target key is not confirmed", failure?.message)
            assertEquals(before, history())
        }
    }

    /** 同批撤销后收到不连续的签名，整批应回滚，持久信任和 LAN 内存投影都不得提前失效。 */
    @Test fun brokenTailRollsBackRevocationAndTrust(): Unit = revocationCase {
        val before = history()
        val grant = before.last()
        val revoke = SyncAuthWireCodec.sign(grant.copy(
            authSequence = grant.authSequence + 1L, objectType = SyncAuthObjectType.MEMBER_REVOKE,
            revokeCutoffByActorLane = emptyMap(), payloadJson = """{"targetDeviceId":"$device"}""",
        ), keys)
        val gap = SyncAuthWireCodec.sign(grant.copy(authSequence = revoke.authSequence + 2L), keys)
        val failure = runCatching { ledger.appendAuthObjects("reader", listOf(revoke, gap)) }.exceptionOrNull()
        assertEquals("AUTH sequence must advance contiguously", failure?.message)
        assertEquals(before, history())
        assertEquals("TRUSTED", db.syncTrustedDeviceDao().find("reader", device)?.trustState)
        assertEquals("ACTIVE", authority.trusted("reader", device)?.status)
        assertEquals(grant.authObjectId, ledger.findActiveGrant("reader", device)?.authGrantId)
    }

    /** 已知作者即使还没有本机收件进度，接收与签发撤销也必须遵守同一签名下限。 */
    @Test fun boundActorWithoutLocalProgressKeepsSignedFloor(): Unit = revocationCase {
        val previous = mapOf("bound" to BASELINE)
        appendProof(previous)
        db.syncOperationDao().insertActorAuthorIgnore(SyncActorAuthorEntity("reader", "bound", device))
        val before = history()
        val draft = before.first().copy(
            authSequence = before.last().authSequence + 1L, objectType = SyncAuthObjectType.MEMBER_REVOKE,
            targetDeviceId = device, revokeCutoffByActorLane = emptyMap(), payloadJson = """{"targetDeviceId":"$device"}""",
        )
        val invalid = SyncAuthWireCodec.sign(draft, keys)
        val failure = runCatching { ledger.appendAuthObjects("reader", listOf(invalid)) }.exceptionOrNull()
        assertEquals("AUTH cutoff cannot cross an AuthStabilityCheckpoint", failure?.message)
        assertEquals(before, history())
        revoke()
        assertEquals(mapOf(lane to previous), history().drop(before.size).single().revokeCutoffByActorLane)
    }

    /** 常规签发也不能借助快照或被隔离的日志，把后续撤销下限扩大。 */
    @Test fun normalCheckpointExtendsOnlyNonIsolatedSignedFloor(): Unit = revocationCase {
        val previous = mapOf("member" to BASELINE, "isolated" to BASELINE)
        appendProof(previous)
        for (actor in previous.keys + "snapshot-only") {
            baseline(actor)
            receive(actor, TAIL)
        }
        db.syncIntegrityDao().isolate(SyncActorIsolationEntity("reader", "isolated", lane, TAIL, "a", "b", NOW))
        val proof = checkNotNull(ledger.issueStabilityCheckpoint("reader"))
        val expected = mapOf(lane to mapOf("member" to TAIL, "isolated" to BASELINE))
        assertEquals(expected, SyncGrantHistory.acceptedPrefix(proof, SyncValidatedAuthObjects()))
        assertTrue(retained().isEmpty())
    }

    /** OWNER 真实签名不能让字符串数字变成跨端有效的检查点。 */
    @Test fun invalidSignedCheckpointDoesNotPromoteInbox(): Unit = revocationCase {
        val received = receive("member", 1L)
        assertEquals(1, db.syncInboxDao().markApplied(received, NOW))
        val before = history()
        val draft = before.first().copy(
            authSequence = before.last().authSequence + 1L, objectType = SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT,
            payloadJson = """{"acceptedPrefixByActorLane":{"$lane":{"member":"1"}}}""",
        )
        val invalid = SyncAuthWireCodec.sign(draft, keys)
        val failure = runCatching { ledger.appendAuthObjects("reader", listOf(invalid)) }.exceptionOrNull()
        assertEquals("AUTH_FAILED: invalid checkpoint prefix for $lane/member", failure?.message)
        assertEquals(before, history())
        assertEquals("PROVISIONAL_AUTHORIZED", db.syncInboxDao().findAuthorizationState(received))
    }

    /** Cloud 即使需要续做分页入组，也不能被同空间已停用的配对记录中断。 */
    @Test fun disablingLanKeepsCloudGenesisPreparationRunning(): Unit = runBlocking(Dispatchers.IO) {
        for (source in SyncGenesisExecution.Source.entries) checkCloudPreparation(source)
    }

    /** 用正式 Genesis 执行器和控制库，在写入会话之后、准备文件期间精确插入关闭操作。 */
    private suspend fun checkCloudPreparation(source: SyncGenesisExecution.Source) {
        val db = Room.inMemoryDatabaseBuilder(app, AndroidDatabase::class.java).build()
        val account = db.accountDao().insert(Account(name = "cloud", type = AccountType.Local)).toInt()
        val actors = SyncActorAuthority(db.syncRuntimeDao(), AndroidSyncRollbackWitnessStore(app), setOf(db.syncOutboxDao()))
        val runtime = SyncRuntimeCoordinator(db, actors)
        val space = runtime.prepareSpace(account).syncSpaceId
        try {
            val owner = SyncSnapshotSpaceOwner(app)
            val registry = registry(db).also {
                it.snapshotOwners = owner
                it.snapshotJobs = SyncSnapshotJobs(app).also { jobs -> jobs.spaceOwners = owner }
            }
            db.syncEndpointDao().upsert(endpoint("cloud", space))
            db.syncEndpointDao().upsert(endpoint(legacy, space).copy(transport = "LAN", enabled = false))
            val execution = SyncGenesisExecution(db, runtime, ledger(db, SyncDeviceSigningKeyStore())).also { it.owners = owner }
            val checkpoint = CancellationException("test reached end of preparation")
            val options = SyncGenesisExecution.Options(accountId = account, space = space, source = source, prepare = {
                val before = checkNotNull(owner.current(space))
                assertEquals("RUNNING", before.state)
                assertEquals(source.phase, before.phase)
                registry.pauseLanSnapshots()
                assertEquals(before, owner.current(space))
                // 只验证准备阶段，在创建任何业务快照前主动结束本次测试。
                throw checkpoint
            }) { error("unexpected snapshot build") }
            val observed = runCatching { execution.run(options) { error("unexpected recovery") } }.exceptionOrNull()
            assertEquals(checkpoint, observed)
        } finally {
            db.close()
            SyncSnapshotJobsDatabase(app).use { it.writableDatabase.delete("snapshot_space_owner", "space=?", arrayOf(space)) }
        }
    }

    /** 入站提交可以先于本机持久端点存在；停 LAN 返回时单独受理的执行器必须已经退出。 */
    @Test fun disablingLanStopsInboundSubmissionWithoutEndpoint(): Unit = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(app, AndroidDatabase::class.java).build()
        val space = UUID.randomUUID().toString()
        val owner = SyncSnapshotSpaceOwner(app)
        val jobs = SyncSnapshotJobs(app).also { it.spaceOwners = owner }
        val registry = registry(db).also { it.snapshotOwners = owner; it.snapshotJobs = jobs }
        val input = SyncSnapshotJobInput(space, device, inboundManifest(space))
        val release = CompletableDeferred<Unit>()
        try {
            val accepted = jobs.submit(input) { release.await() }
            registry.pauseLanSnapshots()
            val terminal = jobs.status(space, device, input.manifest.snapshotBundleId)
            assertEquals(accepted.generation, terminal.generation)
            assertEquals("PAUSED", terminal.state)
            assertEquals("EXECUTOR_EXITED", terminal.phase)
        } finally {
            release.complete(Unit)
            jobs.awaitCommit(input)
            db.close()
            SyncSnapshotJobsDatabase(app).use {
                it.writableDatabase.delete("snapshot_job", "space=?", arrayOf(space))
                it.writableDatabase.delete("snapshot_space_owner", "space=?", arrayOf(space))
            }
        }
    }

    /** 旧连接已进入处理线程，恰在非可中断的受理锁前停下；关停不能提前越过它扫描作业。 */
    @Test fun listenerDrainsLateSubmissionBeforePause(): Unit = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(app, AndroidDatabase::class.java).build()
        val space = UUID.randomUUID().toString()
        val jobs = SyncSnapshotJobs(app).also { it.spaceOwners = SyncSnapshotSpaceOwner(app) }
        val registry = registry(db).also { it.snapshotJobs = jobs }
        val input = SyncSnapshotJobInput(space, device, inboundManifest(space))
        val release = CompletableDeferred<Unit>()
        try {
            val drained = delayedSubmission { jobs.submit(input) { release.await() } }
            registry.pauseLanSnapshots()
            assertTrue("listener closed before the old request submitted", drained)
            assertEquals("PAUSED", jobs.status(space, device, input.manifest.snapshotBundleId).state)
        } finally {
            release.complete(Unit)
            jobs.awaitCommit(input)
            db.close()
            SyncSnapshotJobsDatabase(app).use {
                it.writableDatabase.delete("snapshot_job", "space=?", arrayOf(space))
                it.writableDatabase.delete("snapshot_space_owner", "space=?", arrayOf(space))
            }
        }
    }

    /** 关停中断到达后才开放受理锁，记录旧请求提交与关闭返回的实际顺序。 */
    private fun delayedSubmission(submit: () -> Unit): Boolean {
        val gate = ReentrantLock()
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val submitted = CompletableFuture<Unit>()
        val closed = CompletableFuture<Boolean>()
        val pool = SyncLanConnectionPool { _, _ ->
            entered.countDown()
            try { CountDownLatch(1).await() } catch (stop: InterruptedException) {
                // 关停打断普通等待后，复现已通过认证的请求继续进入不可中断受理区。
                interrupted.countDown()
                runCatching { gate.withLock(submit) }.fold(submitted::complete, submitted::completeExceptionally)
            }
        }
        ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            pool.listen(server, tls = false)
            Socket(server.inetAddress, server.localPort).use {
                gate.withLock {
                    entered.await()
                    server.close()
                    thread {
                        runCatching { pool.close(); submitted.isDone }.fold(closed::complete, closed::completeExceptionally)
                    }
                    interrupted.await()
                }
                submitted.get()
                return closed.get()
            }
        }
    }

    /** 只提交控制库需要的作业身份，安装动作等待关停，不发布业务根。 */
    private fun inboundManifest(space: String) = SyncPagedSnapshotManifest(
        formatVersion = PAGED_SNAPSHOT_FORMAT, snapshotBundleId = "bundle:$space", sourceSnapshotBundleId = "source:$space",
        syncSpaceId = space, snapshotClass = "WORKING", genesisBaselineId = "genesis", crossDbCutId = "cut",
        policyHash = "policy", capturedAt = NOW, lanes = listOf(SyncSnapshotLanePages("AUTH", "{}", emptyList(), 0L)),
        coverage = emptyMap(), requiredCoreShardIds = emptyList(), authStabilityCheckpoint = null,
        coverageCommitment = null, authorDeviceId = device, rootHash = "root:$space", authorSignature = "signature",
    )

    /** 首次领取捕获后尚未写入绑定就暂停或失败，重开控制库必须按原会话进入捕获。 */
    @Test fun preparingBindingRecoversClaimBeforeSessionWasWritten(): Unit = runBlocking(Dispatchers.IO) {
        resumeInterruptedCapture(CancellationException("paused before binding"), active = false)
        resumeInterruptedCapture(IllegalStateException("root creation failed"), active = true)
    }

    /** 在真实控制库领取作业，再让 Genesis 执行到写完会话后的文件准备边界。 */
    private suspend fun resumeInterruptedCapture(interruption: Exception, active: Boolean) {
        val db = Room.inMemoryDatabaseBuilder(app, AndroidDatabase::class.java).build()
        try {
            val account = db.accountDao().insert(Account(name = "settings", type = AccountType.Local)).toInt()
            val actors = SyncActorAuthority(db.syncRuntimeDao(), AndroidSyncRollbackWitnessStore(app), setOf(db.syncOutboxDao()))
            val runtime = SyncRuntimeCoordinator(db, actors)
            val space = runtime.prepareSpace(account).syncSpaceId
            if (active) runtime.markActive(account)
            val session = UUID.randomUUID().toString()
            val input = SyncSnapshotSpaceOwner.Input(space, "capture:$session", "CAPTURE")
            val owner = SyncSnapshotSpaceOwner(app)
            val stopped = runCatching { owner.run(input) { throw interruption } }.exceptionOrNull()
            assertEquals(interruption, stopped)
            val before = requireNotNull(db.syncRuntimeDao().findBinding(account))
            assertEquals(if (active) "ACTIVE" else "PREPARING", before.lifecycleState)
            assertEquals(null, before.genesisSessionId)

            val execution = SyncGenesisExecution(db, runtime, ledger(db, SyncDeviceSigningKeyStore()))
            execution.owners = SyncSnapshotSpaceOwner(app)
            val afterBinding = CancellationException("paused after binding")
            val options = SyncGenesisExecution.Options(account, space, prepare = { throw afterBinding }) {
                error("File preparation must stop before snapshot construction")
            }
            // Cloud 接管暂停空间时必须先恢复分页捕获，不能拿原会话去创建旧单包。
            val requested = if (active) options.copy(source = SyncGenesisExecution.Source.LIVE,
                prepare = { error("Interrupted job must keep its original format") }) else options
            val resumed = runCatching {
                execution.run(requested) { kind ->
                    assertEquals(SyncGenesisExecution.Source.FROZEN, kind)
                    options
                }
            }.exceptionOrNull()
            assertEquals(afterBinding, resumed)
            assertEquals(session, db.syncRuntimeDao().findBinding(account)?.genesisSessionId)
            assertEquals(space, db.syncGenesisDao().findSession(session)?.syncSpaceId)
            assertEquals(input.identity, execution.owners.current(space)?.identity)
        } finally {
            db.close()
        }
    }

    /** 快照验签后原作者被撤销，OWNER 不能再把该作者带来的外部前缀签为稳定历史。 */
    @Test fun revokedSnapshotAuthorCannotAcquireRecoveryAcceptance() = revocationCase {
        val source = device
        val acceptance = SyncSnapshotAcceptance("recovery", mapOf(lane to mapOf("author" to 1L))) {
            check(db.inTransaction())
            check(ledger.findActiveGrant("reader", source) != null) { "AUTH_REVOKED" }
        }
        assertTrue(ledger.findActiveGrant("reader", source) != null)
        revoke()
        val before = history()
        val error = runCatching { ledger.issueStabilityCheckpoint("reader", NOW, acceptance) }.exceptionOrNull()
        assertEquals("AUTH_REVOKED", error?.message)
        assertEquals(before, history())
    }

    /** 真实 Room 账本及签名，所有授权投影均使用当前测试的内存数据库。 */
    private fun ledger(
        db: AndroidDatabase,
        keys: SyncDeviceSigningKeyStore,
        authority: SyncOperationAuthority = SyncOperationAuthority(db, SyncValidatedAuthObjects(), keys),
    ): AndroidSyncAuthLedgerService {
        val graph = EntryPointAccessors.fromApplication(app, ReaderBodyTestGraph::class.java)
        val remote = SyncRemoteApplyCoordinator(db, authority, graph.applier())
        return AndroidSyncAuthLedgerService(db, keys, SyncAuthLedgerStore(db, remote, SyncValidatedAuthObjects()))
    }

    /** 建立首次授权和待撤销的对端成员。 */
    private suspend fun installOwnerLedger(db: AndroidDatabase, keys: SyncDeviceSigningKeyStore, ledger: AndroidSyncAuthLedgerService) {
        db.syncRuntimeDao().replaceDeviceIdentity(
            SyncDeviceIdentityEntity(deviceId = OWNER, witnessId = "test", createdAt = 1L, updatedAt = 1L),
        )
        val root = ledger.ensureLocalSpaceRoot("reader")
        val grant = root.copy(
            objectType = SyncAuthObjectType.MEMBER_GRANT, authSequence = 1L, targetDeviceId = device,
            payloadJson = """{"targetDeviceId":"$device","publicKeySpkiBase64":"${keys.publicKeySpkiBase64(device)}"}""",
        )
        ledger.appendAuthObjects("reader", listOf(SyncAuthWireCodec.sign(grant, keys)))
    }

    /** 每次用独立 Room、同一账户的绑定和真实信任投影执行设置页撤销。 */
    private fun revocationCase(test: suspend RevocationCase.() -> Unit) = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(app, AndroidDatabase::class.java).build()
        try {
            installActorAuthorTrigger(db.openHelper.writableDatabase)
            db.openHelper.writableDatabase.execSQL(SYNC_REJECTION_REWIND_TRIGGER)
            saveBoth(db)
            val accounts = app.accountService
            val scope = AndroidSyncSettingsScope(accounts.getCurrentAccountId(), "reader", accounts.committedSelection.value.generation)
            db.syncRuntimeDao().upsertBinding(binding(scope.localAccountId, "reader"))
            val keys = SyncDeviceSigningKeyStore()
            val peer = checkNotNull(db.syncTrustedDeviceDao().find("reader:二", device)).copy(
                id = "reader:$device", syncSpaceId = "reader", authEpoch = 0L, staticPublicKey = keys.publicKeySpkiBase64(device),
            )
            db.syncTrustedDeviceDao().upsert(peer)
            val fixture = RevocationCase(db, keys, SyncSettingsDevice(scope, peer))
            installOwnerLedger(db, keys, fixture.ledger)
            fixture.test()
        } finally {
            db.close()
        }
    }

    /** 收件、签发和缓存共用一个授权服务，不能用第二份缓存掩盖未提交撤销提前发布。 */
    private inner class RevocationCase(
        val db: AndroidDatabase,
        val keys: SyncDeviceSigningKeyStore,
        val target: SyncSettingsDevice,
    ) {
        val authority = SyncOperationAuthority(db, SyncValidatedAuthObjects(), keys)
        val ledger = this@SyncPairingEndpointsDeviceTest.ledger(db, keys, authority)
        private val pages = EntryPointAccessors.fromApplication(app, ReaderBodyTestGraph::class.java).pages()
        private val receiver = SyncInboxReceiver(db, SyncVerifiedOperationDecoder(keys, pages), authority)

        suspend fun history() = ledger.getAuthLedger("reader").objects
        suspend fun retained() = db.syncInboxDao().listCoverage("reader").toCoverageVector().retained
        suspend fun revoke() = SyncSettingsTrust(db, app.accountService, registry(db)).revoke(target, ledger)

        /** 安装快照只写逻辑基线，不留下任何真实持有的前缀。 */
        suspend fun baseline(actor: String) {
            db.syncInboxDao().upsertCoverage(SyncCoverageEntity(
                syncSpaceId = "reader", replicationLaneId = lane, actorIncarnationId = actor,
                receivedPrefix = BASELINE, appliedPrefix = BASELINE, snapshotPrefix = BASELINE, updatedAt = NOW,
            ))
        }

        /** 模拟恢复前就已签发的检查点，使用正式账本验签提交。 */
        suspend fun appendProof(actors: Map<String, Long>) {
            val before = history()
            val payload = buildJsonObject { put("acceptedPrefixByActorLane", Json.encodeToJsonElement(mapOf(lane to actors))) }
            val draft = before.first().copy(
                authSequence = before.last().authSequence + 1L, objectType = SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT,
                payloadJson = payload.toString(),
            )
            ledger.appendAuthObjects("reader", listOf(SyncAuthWireCodec.sign(draft, keys)))
        }

        /** 收件事务结束即停，刻意不触发 ACK 和常规证明。 */
        suspend fun receive(actor: String, sequence: Long, author: String = device): String {
            val wire = SyncOperationWireCodec.toWire(operation(actor, sequence, author))
            val result = receiver.ingest(listOf(wire), NOW)
            assertEquals(listOf(wire.operationId), result.acceptedOperationIds)
            return wire.operationId
        }

        /** 使用当前实际授权、对应设备的密钥和规范化承诺生成日志。 */
        suspend fun operation(actor: String, sequence: Long, author: String = device): SyncOperationEntity {
            val grant = checkNotNull(ledger.findActiveGrant("reader", author))
            val payload = """{"fields":{"name":"group"}}"""
            val draft = SyncOperationEntity(
                operationId = SyncOperationCanonicalizer.operationId("reader", SyncOperationDot(actor, lane, sequence)), syncSpaceId = "reader",
                authorDeviceId = author, actorIncarnationId = actor, replicationLaneId = lane, sequence = sequence,
                logicalClock = sequence, causalContextJson = "{}", dependencyDotsJson = "[]", entityType = "group",
                entitySyncId = actor, entityGeneration = 0L, operationType = "UPSERT", payloadSchemaVersion = 1,
                payloadJson = payload, schemaVersion = 1, authGrantId = grant.authGrantId, authEpoch = grant.authEpoch,
                createdWallClock = NOW, payloadHash = SyncOperationCanonicalizer.sha256Hex(payload), signingDigest = "pending",
                buildStatus = SyncOperationBuildStatus.SIGNED.name, createdAt = NOW, updatedAt = NOW,
            )
            return draft.copy(
                signingDigest = SyncOperationCanonicalizer.signingDigest(draft),
                authorSignature = keys.signBase64(author, SyncOperationCanonicalizer.signingMaterial(draft).toByteArray()),
            )
        }
    }

    /** 只接受账户代次或绑定校验的明确拒绝，不能让后续签名异常冒充拦截成功。 */
    private suspend fun expectStaleSelection(action: suspend () -> Unit) {
        val failure = runCatching { action() }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals("Sync account or binding changed", failure?.message)
    }

    /** 使用实际注册表与持久化映射，两次按历史习惯传入相同 LAN 键。 */
    private suspend fun saveBoth(db: AndroidDatabase) {
        val registry = registry(db)
        val config = AndroidSyncEndpointConfig(
            endpointId = legacy, syncSpaceId = "reader", transport = "LAN", baseUrl = "https://127.0.0.1:8788",
        )
        registry.save(config, 1L)
        db.syncPeerCursorDao().saveCursor(SyncPeerCursorEntity(
            endpointId = legacy, syncSpaceId = "reader", cursorJson = "cut", updatedAt = 2L,
        ))
        val session = ActivePairingSession(
            sessionId = "pairing", localAccountId = 2, syncSpaceId = "reader:二", role = "RESPONDER",
            remoteDeviceId = device, remoteDisplayName = "Desktop", remotePlatform = "DESKTOP",
            remoteStaticPublicKey = "peer-key", remoteFingerprint = "peer", localFingerprint = "local",
            sasCode = "AAAA-BBBB-CCCC", status = "CONFIRMED", localConfirmed = true, remoteConfirmed = true,
            expiresAt = System.currentTimeMillis(),
        )
        db.syncTrustedDeviceDao().upsert(PairingCommit(3L, 3L).trustedDevice(session))
        registry.save(config.copy(syncSpaceId = session.syncSpaceId, baseUrl = "https://127.0.0.1:9798"), 3L)
    }

    /** 使用真实 LAN 依赖创建绑定到测试数据库的端点注册表。 */
    private fun registry(db: AndroidDatabase): AndroidSyncEndpointRegistry {
        val monitor = checkNotNull(app.syncManager.networkMonitor)
        val connector = SyncLanPeerConnector(db, monitor)
        val connections = SyncOutboundConnections(OkHttpClient(), SyncDeviceSigningKeyStore(), connector)
        return AndroidSyncEndpointRegistry(db, connections, app)
    }

    private fun binding(accountId: Int, space: String) = SyncLocalSpaceBindingEntity(
        localAccountId = accountId,
        syncSpaceId = space,
        lifecycleState = "ACTIVE",
        createdAt = 1L,
        updatedAt = 1L,
    )

    private fun endpoint(id: String, space: String) = SyncEndpointEntity(
        endpointId = id,
        syncSpaceId = space,
        baseUrl = "https://$space.example",
        createdAt = 1L,
        updatedAt = 1L,
    )

    private companion object {
        /** 测试空间的实际签发设备。 */
        const val OWNER = "settings-owner"
        /** 固定日志和收件时钟，以便比较事务前后的完整记录。 */
        const val NOW = 1_000L
        /** 仅由快照安装的逻辑前缀。 */
        const val BASELINE = 10L
        /** 基线后第一条真实日志。 */
        const val TAIL = BASELINE + 1L
    }
}
