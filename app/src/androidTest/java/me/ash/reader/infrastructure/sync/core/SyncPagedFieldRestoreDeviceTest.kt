package me.ash.reader.infrastructure.sync.core

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 用真实分页索引和 Room 检查跨读写批次的来源归属与回滚。 */
class SyncPagedFieldRestoreDeviceTest {
    private val space = UUID.randomUUID().toString()
    private val bundle = "fields:$space"
    private val lane = "ARTICLE_STATE"
    private val contextJson = """{"schemaVersion":1,"lanes":[]}"""

    /** 最后一个候选与胜者同批失败后，重入只能提交尾批，且要重查首批胜者的真实来源。 */
    @Test fun resumeWithEarlierWinner(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AndroidDatabase::class.java).build()
        val store = SyncPagedSnapshotStore(context)
        try {
            val operations = (FIRST..LAST).map { operation(it) }
            prepare(db, store, operations)
            val index = SyncSnapshotFieldIndex(store, SyncPagedFieldResolver(store))
            val restore = SyncPagedFieldRestore(db, index).apply { batches = SyncSnapshotReaderBatches(db) }
            failWinner(db, restore)
            restore.restore(SyncPagedFieldRestore.Options(manifest(), lane, RESUMED))
            val candidates = db.syncInboxDao().listFieldCandidates(space)
            assertEquals(operations.size, candidates.size)
            val expected = operations.associate { token(it) to if (it.syncSpaceId == space) it.operationId else null }
            assertEquals(expected, candidates.associate { it.versionToken to it.sourceOperationId })
            assertEquals(1, candidates.count { it.updatedAt == RESUMED })
            val winner = db.syncInboxDao().listFieldVersions(space).single()
            assertEquals(operations.first().operationId, winner.sourceOperationId)
            assertEquals(contextJson, winner.causalContextJson)
            assertEquals(operations.first().logicalClock, winner.logicalClock)
        } finally {
            db.close()
            store.discardCapture(bundle)
            store.database.close()
        }
    }

    /** 日志和字段分别进入各自真实数据库，安装时只按 Dot 关联两者。 */
    private suspend fun prepare(db: AndroidDatabase, store: SyncPagedSnapshotStore, operations: List<SyncOperationEntity>) {
        store.beginCapture(SyncPagedSnapshotStore.Capture(bundle, space, INITIAL))
        db.withTransaction {
            for (op in operations) db.syncOperationDao().insertOperationRowIgnore(op)
        }
        store.database.beginTransaction()
        try {
            for (op in operations) store.writeRecord(bundle, lane, field(op))
            store.database.setTransactionSuccessful()
        } finally {
            store.database.endTransaction()
        }
    }

    /** 触发器只在本用例独占的内存库中拒绝胜者写入，不能留下尾批候选或推进游标。 */
    private suspend fun failWinner(db: AndroidDatabase, restore: SyncPagedFieldRestore) {
        val sql = db.openHelper.writableDatabase
        sql.execSQL("""CREATE TRIGGER reject_winner BEFORE INSERT ON sync_field_version
            BEGIN SELECT RAISE(ABORT,'reject_winner'); END""")
        try {
            restore.restore(SyncPagedFieldRestore.Options(manifest(), lane, INITIAL))
            error("胜者写入未触发预期约束")
        } catch (failure: SQLiteConstraintException) {
            // 只接受用例触发器的预期失败，其他约束冲突必须保留原异常。
            if (!failure.message.orEmpty().contains("reject_winner")) throw failure
        }
        assertEquals(BATCH, db.syncInboxDao().listFieldCandidates(space).size)
        assertTrue(db.syncInboxDao().listFieldVersions(space).isEmpty())
        sql.execSQL("DROP TRIGGER reject_winner")
    }

    /** 固定宽度的 actor 令首个 token 排在最前；末项在其它空间有同 Dot 的日志。 */
    private fun operation(index: Int) = SyncOperationEntity(
        operationId = "op-$index", syncSpaceId = if (index == LAST) "other" else space,
        authorDeviceId = "author-$index", actorIncarnationId = "actor-$index", replicationLaneId = lane,
        sequence = 1L, logicalClock = LAST - index + 1L, causalContextJson = contextJson,
        dependencyDotsJson = "[]", entityType = "article", entitySyncId = "entry", entityGeneration = 1L,
        operationType = "UPSERT", payloadSchemaVersion = 1, payloadJson = "{}", schemaVersion = 1,
        createdWallClock = INITIAL, payloadHash = "payload-$index", signingDigest = "digest-$index",
        buildStatus = "SIGNED", createdAt = INITIAL, updatedAt = INITIAL,
    )

    /** 多个并发操作只写一个字段，让胜者裁决延迟到最后一批。 */
    private fun field(op: SyncOperationEntity): SyncSnapshotRecord {
        val value = buildJsonObject {
            put("entityType", op.entityType); put("entitySyncId", op.entitySyncId)
            put("entityGeneration", op.entityGeneration); put("fieldId", "isUnread")
            put("valueJson", "false"); put("versionToken", token(op))
            put("logicalClock", op.logicalClock); put("causalContextJson", op.causalContextJson)
        }
        return SyncSnapshotRecord("FIELD_VERSION", SyncSnapshotRecordCodec.key("FIELD_VERSION", value), value)
    }

    private fun token(op: SyncOperationEntity) = SyncVersionToken.operation(op.actorIncarnationId, lane, op.sequence)

    private fun manifest() = SyncPagedSnapshotManifest(
        formatVersion = 1, snapshotBundleId = bundle, sourceSnapshotBundleId = bundle, syncSpaceId = space,
        snapshotClass = "FULL", genesisBaselineId = "genesis", crossDbCutId = "cut", policyHash = "policy",
        capturedAt = INITIAL, lanes = emptyList(), coverage = emptyMap(), requiredCoreShardIds = emptyList(),
        authStabilityCheckpoint = null, coverageCommitment = null, authorDeviceId = "author",
        rootHash = "root", authorSignature = "signature",
    )

    private companion object {
        /** 同字段跨过 249 个 Dot 查询窗口以及 256 项写入批次。 */
        const val FIRST = 1000
        const val BATCH = 256
        const val LAST = FIRST + BATCH
        /** 两个时间戳区分已提交批次与重入写入，检测游标是否回退。 */
        const val INITIAL = 1L
        const val RESUMED = 2L
    }
}
