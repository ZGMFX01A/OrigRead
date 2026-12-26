package me.ash.reader.infrastructure.sync.core

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** 使用独立 Room 和真实签名。只在本用例的内存库注入 SQLite 故障，不碰用户的 Reader 数据。 */
class SyncInboxCommitDeviceTest {
    private val space = UUID.randomUUID().toString()
    private val actor = "remote-actor"
    private val lane = SyncReplicationLane.LIBRARY.wireName
    private val author = "commit-test"
    private val keys = SyncDeviceSigningKeyStore()

    /** 前缀写入失败时既不能返回成功回执，也不能留下孤立操作、actor 归属或 Inbox。 */
    @Test fun coverageFailureRollsBackEverything(): Unit = fixture { db, receiver, grant ->
        val operation = envelope(grant, 1L)
        val sql = db.openHelper.writableDatabase
        sql.execSQL("""CREATE TRIGGER refuse_coverage BEFORE INSERT ON sync_coverage
            BEGIN SELECT RAISE(ABORT,'refuse_coverage'); END""")
        try {
            receiver.ingest(listOf(operation), NOW)
            error("前缀失败被包装成正常的批次回执")
        } catch (failure: SQLiteConstraintException) {
            // 必须能从调用方观察到真实存储故障，其他约束不属于此故障注入。
            if (!failure.message.orEmpty().contains("refuse_coverage")) throw failure
        }
        assertNull(db.syncOperationDao().findById(operation.operationId))
        assertNull(db.syncInboxDao().findState(operation.operationId))
        assertNull(db.syncInboxDao().findCoverage(space, lane, actor))
        assertEquals(false, db.syncOperationDao().hasActorAuthor(space, actor, author))
        sql.execSQL("DROP TRIGGER refuse_coverage")
        val committed = receiver.ingest(listOf(operation), NOW)
        assertEquals(listOf(operation.operationId), committed.acceptedOperationIds)
        assertEquals(1L, committed.coverage.received[lane]?.get(actor))
    }

    /** 先收第二条，再并发补洞和重放。对同一 Dot 只能有一次接受，前缀不能回退。 */
    @Test fun concurrentDeliveryDoesNotLoseTheContiguousPrefix(): Unit = fixture { db, receiver, grant ->
        val first = envelope(grant, 1L)
        val second = envelope(grant, 2L)
        assertNull(receiver.ingest(listOf(second), NOW).coverage.received[lane]?.get(actor))
        val reports = coroutineScope {
            listOf(first, first, second).map { async(Dispatchers.IO) { receiver.ingest(listOf(it), NOW) } }.awaitAll()
        }
        assertEquals(listOf(first.operationId), reports.flatMap { it.acceptedOperationIds })
        assertEquals(setOf(first.operationId, second.operationId), reports.flatMap { it.duplicateOperationIds }.toSet())
        assertEquals(emptyList<SyncRejectedOperation>(), reports.flatMap { it.rejected })
        val progress = checkNotNull(db.syncInboxDao().findCoverage(space, lane, actor))
        assertEquals(2L, progress.receivedPrefix)
        assertEquals(2L, progress.retainedPrefix)
        assertEquals(0L, progress.appliedPrefix)
    }

    /** 无效签名不能隔离 actor；两份真实签名冲突时，隔离必须在拒绝回执返回之前落库。 */
    @Test fun onlyAuthenticatedConflictIsolatesActor(): Unit = fixture { db, receiver, grant ->
        val first = envelope(grant, 1L)
        val other = envelope(grant, 1L, "another")
        receiver.ingest(listOf(first), NOW)
        val forged = other.copy(authorSignature = first.authorSignature)
        assertEquals("AUTH_FAILED", receiver.ingest(listOf(forged), NOW).rejected.single().code)
        assertNull(db.syncIntegrityDao().isolation(space, actor))
        assertEquals("DOT_COLLISION", receiver.ingest(listOf(other), NOW).rejected.single().code)
        assertNotNull(db.syncIntegrityDao().isolation(space, actor))
        assertEquals(first.signingDigest, db.syncOperationDao().findById(first.operationId)?.signingDigest)
    }

    /** 账本以实际 SPACE_ROOT 签名；每个场景使用不同同步空间。 */
    private fun fixture(test: suspend (AndroidDatabase, SyncInboxReceiver, String) -> Unit) =
        runBlocking(Dispatchers.IO) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val db = Room.inMemoryDatabaseBuilder(context, AndroidDatabase::class.java).build()
            val pages = SyncPagedSnapshotStore(context)
            try {
                val payload = buildJsonObject { put("ownerPublicKeySpkiBase64", keys.publicKeySpkiBase64(author)) }
                val root = SyncAuthWireCodec.sign(SyncAuthProtocolObject(
                    authObjectId = "pending", syncSpaceId = space, authEpoch = 0L, authSequence = 0L,
                    objectType = SyncAuthObjectType.SPACE_ROOT, authorDeviceId = author, ownerDeviceId = author,
                    payloadJson = payload.toString(), payloadHash = "pending", signingDigest = "pending", authorSignature = "pending",
                ), keys)
                db.syncAuthLedgerDao().upsertAll(listOf(SyncAuthLedgerEntity(
                    authObjectId = root.authObjectId, syncSpaceId = space, authEpoch = root.authEpoch,
                    authObjectJson = SyncAuthWireCodec.encode(root), updatedAt = NOW,
                )))
                val authority = SyncOperationAuthority(db, SyncValidatedAuthObjects(), keys)
                test(db, SyncInboxReceiver(db, SyncVerifiedOperationDecoder(keys, pages), authority), root.authObjectId)
            } finally {
                db.close()
                pages.database.close()
            }
        }

    /** 同一 Dot 修改实体身份后重新计算承诺，覆盖真实签名冲突而不是格式错误。 */
    private fun envelope(grant: String, sequence: Long, id: String = "group"): SyncOperationEnvelope {
        val payload = """{"fields":{"name":"group"}}"""
        val operation = SyncOperationEntity(
            operationId = SyncOperationCanonicalizer.operationId(space, actor, lane, sequence), syncSpaceId = space,
            authorDeviceId = author, actorIncarnationId = actor, replicationLaneId = lane, sequence = sequence,
            logicalClock = sequence, causalContextJson = "{}", dependencyDotsJson = "[]", entityType = "group",
            entitySyncId = id, entityGeneration = 0, operationType = "UPSERT", payloadSchemaVersion = 1,
            payloadJson = payload, schemaVersion = 1, authGrantId = grant, authEpoch = 0L, createdWallClock = NOW,
            payloadHash = SyncOperationCanonicalizer.sha256Hex(payload), signingDigest = "pending",
            buildStatus = SyncOperationBuildStatus.SIGNED.name, createdAt = NOW, updatedAt = NOW,
        )
        return SyncOperationWireCodec.toWire(operation.copy(
            signingDigest = SyncOperationCanonicalizer.signingDigest(operation),
            authorSignature = keys.signBase64(author, SyncOperationCanonicalizer.signingMaterial(operation).toByteArray()),
        ))
    }

    private companion object {
        /** 固定测试时钟，重放同一操作时只允许改变接收时间。 */
        const val NOW = 1_000L
    }
}
