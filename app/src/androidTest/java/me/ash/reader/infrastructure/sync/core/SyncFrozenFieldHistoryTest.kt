package me.ash.reader.infrastructure.sync.core

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonPrimitive
import me.ash.reader.infrastructure.db.AndroidDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 使用实际 Room schema，验证固定副本字段在多页候选和超大列上的读取结果。 */
class SyncFrozenFieldHistoryTest {
    private val entity = SyncGenesisProjectionEntity("article", "entry", CURRENT, "{}")
    private val history = SyncFrozenFieldHistory(SyncSnapshotSqlRows())

    /** 一页之后仍须按原复合键顺序读取，不保留旧代和未应用操作，不丢失已压缩候选。 */
    @Test fun candidatePagesRetainStableHistory(): Unit = runBlocking {
        withReader { db ->
            val dao = db.syncInboxDao()
            val expected = (1..HISTORY_SIZE).map { field(it) }
            db.withTransaction {
                for (row in expected) dao.upsertFieldCandidate(SyncFieldCandidateEntity(row))
                dao.upsertFieldCandidate(SyncFieldCandidateEntity(field(0).copy(entityGeneration = OLD)))
                val pending = field(HISTORY_SIZE + 1).copy(sourceOperationId = "pending")
                dao.upsertFieldCandidate(SyncFieldCandidateEntity(pending))
                dao.insertIgnore(SyncInboxOperationEntity(
                    operationId = "pending", syncSpaceId = SPACE, actorIncarnationId = "writer",
                    replicationLaneId = "ARTICLE_STATE", sequence = HISTORY_SIZE + 1L,
                    state = "PENDING", operationJson = "{}", receivedAt = 1L,
                ))
            }
            val actual = mutableListOf<String>()
            history.candidates(scope(db)) { actual.add(it.getValue("versionToken").jsonPrimitive.content) }
            assertEquals(expected.sortedWith(compareBy({ it.fieldId }, { it.versionToken })).map { it.versionToken }, actual)
        }
    }

    /** 超过 CursorWindow 的值与证据仍走同一 UTF-8 流，空时钟不能变成零。 */
    @Test fun hugeFieldsAndRollbackUseExactBytes(): Unit = runBlocking {
        withReader { db ->
            val dao = db.syncInboxDao()
            val large = "同步\u0000📖".repeat(REPETITIONS)
            val row = field(1).copy(valueJson = large, causalContextJson = large, logicalClock = null)
            val old = field(0).copy(entityGeneration = OLD)
            dao.upsertFieldVersionRow(old)
            dao.upsertFieldVersionRow(row)
            dao.upsertRollbackBaseline(SyncFieldRollbackBaselineEntity(
                syncSpaceId = SPACE, entityType = entity.entityType, entitySyncId = entity.entitySyncId,
                entityGeneration = CURRENT, fieldId = row.fieldId, valueJson = large,
            ))
            val fixed = history.snapshot(scope(db), setOf(old.fieldId, row.fieldId))
            assertNull(fixed.current(old.fieldId))
            val current = checkNotNull(fixed.current(row.fieldId))
            assertEquals(large, current.getValue("valueJson").jsonPrimitive.content)
            assertEquals(large, current.getValue("causalContextJson").jsonPrimitive.content)
            assertEquals(JsonNull, current.getValue("logicalClock"))
            assertEquals(large, checkNotNull(fixed.takePrior(row.fieldId)).getValue("valueJson").jsonPrimitive.content)
            assertNull(fixed.takePrior(row.fieldId))
        }
    }

    /** 超长键不能在页内提前展开为每个历史版本一份；取消后也不再消费下一条大记录。 */
    @Test fun longRepeatedKeysRespectCancellation(): Unit = runBlocking {
        withReader { db ->
            val key = "标题".repeat(LONG_FIELD_CHARS)
            val sample = field(1).copy(fieldId = key)
            db.withTransaction {
                repeat(LONG_FIELD_VERSIONS) { index ->
                    val candidate = sample.copy(versionToken = "history-$index")
                    db.syncInboxDao().upsertFieldCandidate(SyncFieldCandidateEntity(candidate))
                }
            }
            var seen = 0
            val job = launch {
                SyncSnapshotCancellation.run {
                    history.candidates(scope(db)) {
                        assertEquals(key, it.getValue("fieldId").jsonPrimitive.content)
                        seen++
                        this@launch.cancel()
                    }
                }
            }
            job.join()
            assertEquals(1, seen)
            val tokens = mutableListOf<String>()
            history.candidates(scope(db)) {
                assertEquals(key, it.getValue("fieldId").jsonPrimitive.content)
                tokens.add(it.getValue("versionToken").jsonPrimitive.content)
            }
            assertEquals((0 until LONG_FIELD_VERSIONS).map { "history-$it" }.sorted(), tokens)
        }
    }

    /** Room 连接由用例独占，即使断言或查询失败也要归还。 */
    private suspend fun withReader(test: suspend (AndroidDatabase) -> Unit) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(app, AndroidDatabase::class.java).build()
        try {
            test(db)
        } finally {
            db.close()
        }
    }

    /** 每组用独立数据库，不能跨 cut 复用字段。 */
    private fun scope(db: AndroidDatabase) = SyncFrozenFieldHistory.Scope(db.openHelper.writableDatabase, SPACE, entity)

    /** 交错写入两个字段，确保跨页顺序依赖字段和 token 而非 rowid。 */
    private fun field(index: Int) = SyncFieldVersionEntity(
        syncSpaceId = SPACE, entityType = entity.entityType, entitySyncId = entity.entitySyncId,
        fieldId = if (index % FIELD_COUNT == 0) "title" else "description", entityGeneration = CURRENT,
        versionToken = "version-$index", valueJson = index.toString(), updatedAt = 1L,
    )

    companion object {
        /** 隔离的固定来源、前后两代身份。 */
        private const val SPACE = "frozen"
        private const val OLD = 1L
        private const val CURRENT = 2L
        /** 超过两页，并覆盖两个不同的字段键。 */
        private const val HISTORY_SIZE = 517
        private const val FIELD_COUNT = 2
        /** 总长超过两 MiB，字符会跨 SQLite BLOB 分块边界。 */
        private const val REPETITIONS = 220_000
        /** 同一个大于 64 KiB 的字段跨数个 UTF-8 块，在多个历史版本中共享。 */
        private const val LONG_FIELD_CHARS = 16_384
        private const val LONG_FIELD_VERSIONS = 16
    }
}
