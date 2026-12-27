package me.ash.reader.infrastructure.sync.core

import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.android.AndroidApp
import me.ash.reader.infrastructure.android.MainActivity
import me.ash.reader.infrastructure.db.AndroidDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 专用空白 AVD 运行，使用真实分组、签名、分页晋升、持久 AUTH 和本地离线压缩。 */
class SyncStableGcDeviceTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AndroidApp
    private val graph by lazy { EntryPointAccessors.fromApplication(app, SyncDeviceTestGraph::class.java) }
    private val database get() = AndroidDatabase.getInstance(app)

    /** 验证晋升之后签发新 checkpoint，会使旧根失去压缩资格，重新发布后可幂等完成。 */
    @Test fun staleCheckpointKeepsLogsAndCurrentBaselineCompactsOnce() {
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.IO) {
                app.accountService.currentAccountFlow.first { it != null }
                val account = app.accountService.getCurrentAccountId()
                check(database.syncRuntimeDao().findBinding(account) == null) { "需要未绑定的隔离测试账户" }
                val space = app.syncManager.activateGenesis().syncSpaceId
                val first = publish(space, "First")
                val second = publish(space, "Second")
                val stable = operationIds(space)
                assertTrue(stable.isNotEmpty())
                expectRejected(first, "checkpoint")
                rejectCorruptedSignature(second)

                // 同一 actor 在冻结后又写入，成功压缩也只能删除 cut 以内的操作。
                addGroup(space, "Tail")
                val tail = operationIds(space) - stable
                assertTrue(tail.isNotEmpty())
                val result = graph.gc().compact(second.snapshotBundleId)
                assertEquals(second.authStabilityCheckpoint, result.checkpointId)
                assertEquals(stable.size, result.compactedOperations)
                assertEquals(tail, operationIds(space))
                assertEquals(0, graph.gc().compact(second.snapshotBundleId).compactedOperations)
                assertEquals(second, graph.exporter().manifest(SyncPagedSnapshotExport.Scope(second.snapshotBundleId)))
                for ((lane, actors) in second.coverage) {
                    for ((actor, prefix) in actors) checkCoverage(SyncReaderCutPrefix(lane, actor, prefix), space)
                }
                transferOwner(second)
                expectRejected(second, "OWNER")
            }
        }
    }

    /** 按原始 ID 比较，而不是只对比去重后仍然存在的 actor。 */
    private suspend fun operationIds(space: String) =
        database.syncOperationDao().listAllForRecovery(space).map { it.operationId }.toSet()

    /** 失败必须给出确切原因，且不能部分提交同一 actor 的早期操作。 */
    private suspend fun expectRejected(manifest: SyncPagedSnapshotManifest, reason: String) {
        val before = operationIds(manifest.syncSpaceId)
        val error = runCatching { graph.gc().compact(manifest.snapshotBundleId) }.exceptionOrNull()
        assertTrue(error.toString(), error is IllegalStateException && error.message.orEmpty().contains(reason))
        assertEquals(before, operationIds(manifest.syncSpaceId))
    }

    /** 证明在快照之后签发，修改其签名不改变对象 ID；不能据此删除日志。 */
    private suspend fun rejectCorruptedSignature(manifest: SyncPagedSnapshotManifest) {
        val dao = database.syncAuthLedgerDao()
        val original = checkNotNull(dao.find(manifest.syncSpaceId, checkNotNull(manifest.authStabilityCheckpoint)))
        val value = SyncAuthWireCodec.decode(original.authObjectJson).copy(authorSignature = "AAAA")
        dao.upsertAll(listOf(original.copy(authObjectJson = SyncAuthWireCodec.encode(value))))
        try {
            expectRejected(manifest, "signature")
        } finally {
            dao.upsertAll(listOf(original))
        }
    }

    /** 真实签发新 OWNER 的 acceptance，旧设备仍在账本中但已无 GC 权限。 */
    private suspend fun transferOwner(manifest: SyncPagedSnapshotManifest) {
        val keys = graph.keys()
        val space = manifest.syncSpaceId
        val next = "gc-next-owner"
        val epoch = graph.ledger().getAuthLedger(space).authEpoch + 1L
        // AUTH cut 的规范形式省略零前缀与空域，快照本身仍须列出全部已选 lane。
        val cut = manifest.coverage.mapValues { (_, actors) -> actors.filterValues { it > 0L } }
            .filterValues { it.isNotEmpty() }
        val acceptance = SyncAuthWireCodec.ownerRecoverySigningMaterial(
            SyncAuthWireCodec.OwnerTransition(space, epoch, next), cut,
        )
            .replace("ORIGREAD_OWNER_RECOVERY_PROOF_V1", "ORIGREAD_OWNER_TRANSFER_ACCEPTANCE_V1")
        val payload = buildJsonObject {
            put("publicKeySpkiBase64", keys.publicKeySpkiBase64(next))
            put("ownerAcceptanceSignature", keys.signBase64(next, acceptance.toByteArray()))
        }
        val transfer = SyncAuthProtocolObject(
            authObjectId = "pending", syncSpaceId = space, authEpoch = epoch,
            objectType = SyncAuthObjectType.OWNER_TRANSFER, authorDeviceId = manifest.authorDeviceId,
            ownerDeviceId = next, targetDeviceId = next, previousEpochFinalAcceptedPrefixByActorLane = cut,
            payloadJson = payload.toString(), payloadHash = "pending", signingDigest = "pending", authorSignature = "pending",
        )
        graph.ledger().appendAuthObjects(space, listOf(SyncAuthWireCodec.sign(transfer, keys)))
    }

    /** 使用与上线相同的业务入口分配 Dot，不直接造日志。 */
    private suspend fun addGroup(space: String, group: String) {
        app.localRssService.addGroup(null, group)
        graph.operationBuilder().buildPending(space)
        graph.signer().signPending(space)
    }

    /** 先提交并签发操作，再冻结真实业务，模拟晋升清单落盘后、首个页面复制前进程中断。 */
    private suspend fun publish(space: String, group: String): SyncPagedSnapshotManifest {
        addGroup(space, group)
        val cut = app.syncManager.activateGenesis()
        val checkpoint = checkNotNull(graph.ledger().issueStabilityCheckpoint(space))
        val working = graph.exporter().manifest(SyncPagedSnapshotExport.Scope(cut.snapshotBundleId))
        val promotion = SyncPagedSnapshotPromotion.Options(
            source = working,
            snapshotClass = SyncSnapshotClass.GC_BASELINE.name,
            checkpointId = checkpoint.authObjectId,
            now = System.currentTimeMillis(),
        )
        val id = graph.promotion().variantId(working, promotion.snapshotClass)
        val unsigned = working.copy(snapshotBundleId = id, snapshotClass = promotion.snapshotClass,
            authStabilityCheckpoint = promotion.checkpointId, rootHash = "", authorSignature = "")
        val rooted = unsigned.copy(rootHash = SyncPagedSnapshotWire.rootHash(unsigned))
        val staged = rooted.copy(authorSignature = graph.keys().signBase64(rooted.authorDeviceId,
            SyncPagedSnapshotWire.signingMaterial(rooted).toByteArray()))
        graph.pages().beginReceive(staged, promotion.now)
        val result = graph.promotion().promote(promotion)
        assertEquals(staged, result)
        return result
    }

    /** GC 不得遗忘处理前缀，也不能删除超过证明范围的日志。 */
    private suspend fun checkCoverage(prefix: SyncReaderCutPrefix, space: String) {
        if (prefix.sequence == 0L) return
        val row = database.syncInboxDao().findCoverage(space, prefix.lane, prefix.actor)
        assertNotNull(row)
        checkNotNull(row)
        assertTrue(row.stableGcPrefix >= prefix.sequence)
        assertTrue(row.processedPrefix >= prefix.sequence)
    }
}
