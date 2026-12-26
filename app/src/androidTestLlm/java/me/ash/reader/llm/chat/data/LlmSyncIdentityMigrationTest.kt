package me.ash.reader.llm.chat.data

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ash.reader.infrastructure.sync.core.SyncRawSnapshotCopy
import me.ash.reader.infrastructure.sync.core.SyncRawSnapshotFreeze
import me.ash.reader.infrastructure.sync.core.SyncSourceCopyProgress
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import me.ash.reader.infrastructure.sync.core.MIGRATION_CHAT_17_18
import me.ash.reader.infrastructure.sync.core.MIGRATION_CHAT_18_19
import me.ash.reader.infrastructure.sync.core.MIGRATION_CHAT_19_20

/** R10 SYNC-0 Chat 独立库身份映射迁移回归。 */
@RunWith(AndroidJUnit4::class)
class LlmSyncIdentityMigrationTest {
    @get:Rule
    val helper =
        MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(),
            LlmChatDatabase::class.java,
        )

    @Test
    fun migration16To17_preservesChatRowsAndAddsEmptyIdentityMapping() {
        helper.createDatabase(TEST_DATABASE_NAME, 16).apply {
            execSQL(
                """
                INSERT INTO llm_conversations (id, title, created_at, updated_at)
                VALUES ('conversation-1', 'Sync identity migration', 1, 1)
                """.trimIndent()
            )
            close()
        }

        helper.runMigrationsAndValidate(
            TEST_DATABASE_NAME,
            17,
            true,
            MIGRATION_16_17,
        ).apply {
            query("SELECT title FROM llm_conversations WHERE id = 'conversation-1'").use { cursor ->
                check(cursor.moveToFirst())
                assertEquals("Sync identity migration", cursor.getString(0))
            }
            query("SELECT COUNT(*) FROM sync_identity_mapping").use { cursor ->
                check(cursor.moveToFirst())
                assertEquals(0, cursor.getInt(0))
            }

            execSQL(
                """
                INSERT INTO sync_identity_mapping (
                    syncSpaceId, entityType, localId, syncId, canonicalKey,
                    generation, createdAt, updatedAt
                ) VALUES
                    ('space-1', 'conversation', 'conversation-1', 'sync-conversation-1', NULL, 0, 1, 1)
                """.trimIndent()
            )
            query("SELECT syncId FROM sync_identity_mapping WHERE localId = 'conversation-1'").use { cursor ->
                check(cursor.moveToFirst())
                assertEquals("sync-conversation-1", cursor.getString(0))
            }
            close()
        }
    }

    @Test
    fun migration17To18_addsAiHistoryLaneAndOutboxFoundation() {
        helper.createDatabase(TEST_DATABASE_NAME, 17).apply {
            execSQL(
                """
                INSERT INTO llm_conversations (id, title, created_at, updated_at)
                VALUES ('conversation-runtime', 'Runtime migration', 1, 1)
                """.trimIndent()
            )
            close()
        }

        helper.runMigrationsAndValidate(
            TEST_DATABASE_NAME,
            18,
            true,
            MIGRATION_CHAT_17_18,
        ).apply {
            query("SELECT title FROM llm_conversations WHERE id = 'conversation-runtime'").use { cursor ->
                check(cursor.moveToFirst())
                assertEquals("Runtime migration", cursor.getString(0))
            }
            listOf("sync_lane_writer_state", "sync_applied_frontier", "sync_outbox").forEach { table ->
                query("SELECT COUNT(*) FROM `$table`").use { cursor ->
                    check(cursor.moveToFirst())
                    assertEquals("Expected empty $table after migration", 0, cursor.getInt(0))
                }
            }
            close()
        }
    }

    @Test
    fun migration18To19_addsGenesisInclusionMarkerToChatOutbox() {
        helper.createDatabase(TEST_DATABASE_NAME, 18).apply {
            execSQL(
                """
                INSERT INTO sync_outbox (
                    outboxId, syncSpaceId, actorIncarnationId, replicationLaneId, sequence,
                    entityType, entitySyncId, entityGeneration, mutationType, payloadSchemaVersion,
                    payloadJson, causalContextJson, observedEntityVersionJson, status, createdAt, updatedAt
                ) VALUES ('pending-chat', 'space', 'actor', 'AI_HISTORY', 9,
                    'conversation', 'conversation-sync', 0, 'UPSERT', 1,
                    '{"title":"pending"}', '{}', NULL, 'PENDING_BUILD', 100, 100)
                """.trimIndent()
            )
            close()
        }

        helper.runMigrationsAndValidate(
            TEST_DATABASE_NAME,
            19,
            true,
            MIGRATION_CHAT_18_19,
        ).apply {
            query("SELECT sequence, payloadJson, status, genesisIncludedAt FROM sync_outbox WHERE outboxId = 'pending-chat'").use { cursor ->
                check(cursor.moveToFirst())
                assertEquals(9L, cursor.getLong(0))
                assertEquals("{\"title\":\"pending\"}", cursor.getString(1))
                assertEquals("PENDING_BUILD", cursor.getString(2))
                check(cursor.isNull(3)) { "Existing pending mutation must not be marked included in Genesis" }
            }
            query("PRAGMA table_info(`sync_outbox`)").use { cursor ->
                var found = false
                while (cursor.moveToNext()) {
                    if (cursor.getString(cursor.getColumnIndexOrThrow("name")) == "genesisIncludedAt") {
                        found = true
                        break
                    }
                }
                check(found) { "Chat sync_outbox must persist Genesis inclusion" }
            }
            close()
        }
    }

    /** 仓库没有导出 v20。用真实 v19 和正式迁移产生中间版本，关库后从 v20 独立升级。 */
    private fun createChatWithFrozenCut() {
        helper.createDatabase(TEST_DATABASE_NAME, MIGRATION_CHAT_19_20.startVersion).apply {
            execSQL("INSERT INTO llm_conversations (id,title,created_at,updated_at) VALUES ('chat','已有会话',1,1)")
            close()
        }
        val callback = object : SupportSQLiteOpenHelper.Callback(MIGRATION_CHAT_19_20.endVersion) {
            // 必须在上一步创建的真实旧库上升级，不能用空库替代。
            override fun onCreate(db: SupportSQLiteDatabase) = error("Missing v19 Chat database")

            /** SQLite 负责事务和版本切换，迁移本身复用正式 Chat 库注册的实现。 */
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                assertEquals(MIGRATION_CHAT_19_20.startVersion, oldVersion)
                assertEquals(MIGRATION_CHAT_19_20.endVersion, newVersion)
                MIGRATION_CHAT_19_20.migrate(db)
            }
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val config = SupportSQLiteOpenHelper.Configuration.builder(context).name(TEST_DATABASE_NAME).callback(callback).build()
        val db = FrameworkSQLiteOpenHelperFactory().create(config)
        try {
            db.writableDatabase.execSQL("""INSERT INTO sync_projection_genesis_cut
                (syncSpaceId,crossDbCutId,replicationLaneId,actorIncarnationId,sequence,capturedAt)
                VALUES ('space','cut','AI_HISTORY','actor',9,100)""")
        } finally {
            db.close()
        }
    }

    /** 验证既有聊天、跨库固定前缀与新建回执表在同一个升级库中可用。 */
    @Test
    fun migration20To21_preservesChatAndAddsDurableApplyReceipts() {
        createChatWithFrozenCut()
        helper.runMigrationsAndValidate(TEST_DATABASE_NAME, MIGRATION_CHAT_20_21.endVersion, true, MIGRATION_CHAT_20_21).apply {
            query("SELECT title FROM llm_conversations WHERE id='chat'").use {
                check(it.moveToFirst())
                assertEquals("已有会话", it.getString(0))
            }
            query("SELECT sequence FROM sync_projection_genesis_cut WHERE crossDbCutId='cut'").use {
                check(it.moveToFirst())
                assertEquals(9L, it.getLong(0))
            }
            execSQL("""INSERT INTO llm_sync_apply_journal
                (operationId,syncSpaceId,entityType,entitySyncId,entityGeneration,operationJson,materialized)
                VALUES('operation','space','message','message',0,'{}',1)""")
            query("SELECT operationJson,materialized FROM llm_sync_apply_journal WHERE operationId='operation'").use {
                check(it.moveToFirst())
                assertEquals("{}", it.getString(0))
                assertEquals(1, it.getInt(1))
            }
            close()
        }
    }

    @Test
    fun migration21To22_preservesReceiptsAndAddsRetryableReaderCleanup() {
        helper.createDatabase(TEST_DATABASE_NAME, 21).apply {
            execSQL("INSERT INTO llm_sync_apply_journal VALUES('operation','space','message','message',0,'{}',1)")
            close()
        }
        helper.runMigrationsAndValidate(TEST_DATABASE_NAME, 22, true, MIGRATION_CHAT_21_22).apply {
            query("SELECT operationJson,materialized,readerBlobCleanupJson FROM llm_sync_apply_journal WHERE operationId='operation'").use {
                check(it.moveToFirst())
                assertEquals("{}", it.getString(0))
                assertEquals(1, it.getInt(1))
                assertEquals("[]", it.getString(2))
            }
            close()
        }
    }

    /** 新增正文义务不应改变已落 Chat 但尚待 Reader 清理的回执。 */
    @Test
    fun migration22To23_keepsOutstandingReaderCleanup() {
        val cleanup = """["pending-reference"]"""
        helper.createDatabase(TEST_DATABASE_NAME, MIGRATION_CHAT_22_23.startVersion).apply {
            execSQL("""INSERT INTO llm_sync_apply_journal
                (operationId,syncSpaceId,entityType,entitySyncId,entityGeneration,operationJson,materialized,readerBlobCleanupJson)
                VALUES ('operation','space','message','message',0,'{}',1,?)""", arrayOf(cleanup))
            close()
        }
        helper.runMigrationsAndValidate(TEST_DATABASE_NAME, MIGRATION_CHAT_22_23.endVersion, true, MIGRATION_CHAT_22_23).apply {
            query("SELECT readerBlobCleanupJson FROM llm_sync_apply_journal WHERE operationId='operation'").use {
                check(it.moveToFirst())
                assertEquals(cleanup, it.getString(0))
            }
            query("SELECT COUNT(*) FROM llm_snapshot_body_obligation").use {
                check(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }
            close()
        }
    }

    /** Reader 建立 cut 后若在首次磁盘预约处中断，Chat 还没有建立冻结表。 */
    @Test fun interruptedBeforeFirstChatFreezeCanRetireAndRestart(): Unit = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cut = UUID.randomUUID().toString()
        val db = Room.inMemoryDatabaseBuilder(context, LlmChatDatabase::class.java).build()
        try {
            val genesis = LlmFrozenGenesis(context, db)
            genesis.retire(cut)
            assertTrue(!genesis.ready(cut))
            genesis.freeze(cut)
            assertTrue(genesis.ready(cut))
            genesis.retire(cut)
            assertTrue(!genesis.ready(cut))
        } finally {
            db.close()
        }
    }

    /** 在两份真实 v23 库中完成冻结和首批复制，升级后只能接续同一份原始输入。 */
    @Test fun migration23To24_resumesOriginalChatCut(): Unit = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cut = UUID.randomUUID().toString()
        val live = "chat-source-$cut.db"
        val copy = LlmFrozenGenesis.databaseName(cut)
        try {
            freezeOldChat(live, cut)
            val copied = interruptOldCopy(live, copy, cut)
            val db = Room.databaseBuilder(context, LlmChatDatabase::class.java, live)
                .addMigrations(MIGRATION_CHAT_23_24).build()
            try {
                val genesis = LlmFrozenGenesis(context, db)
                // 默认版本检查依旧拒绝；只有声明为纯索引迁移的 Chat 能恢复。
                val failure = runCatching { SyncRawSnapshotFreeze.complete(db, cut) }.exceptionOrNull()
                assertTrue(failure?.message.orEmpty().startsWith("SNAPSHOT_RAW_SCHEMA_CHANGED"))
                assertTrue(genesis.ready(cut))
                genesis.freeze(cut)
                val sql = db.openHelper.writableDatabase
                sql.execSQL("UPDATE llm_sync_apply_journal SET materialized=0")
                verifyResumedCopy(genesis, cut, copied)
                genesis.retire(cut)
                assertTrue(!genesis.ready(cut))
            } finally {
                db.close()
            }
        } finally {
            context.deleteDatabase(copy)
            context.deleteDatabase(live)
        }
    }

    /** 用正式冻结入口生成旧版 staging 和完整表清单，不手工抬高或改写 cut 的版本。 */
    private fun freezeOldChat(live: String, cut: String) {
        helper.createDatabase(live, MIGRATION_CHAT_23_24.startVersion).use { db ->
            db.beginTransaction()
            try {
                seedJournal(db)
                SyncRawSnapshotFreeze.captureLocked(db, cut, null)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    private class CopyInterrupted : RuntimeException()

    /** 第一笔复制数据及进度已提交后中断，既有副本在原位置等待真实 Room 升级。 */
    private fun interruptOldCopy(live: String, copy: String, cut: String): Long {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val version = MIGRATION_CHAT_23_24.startVersion
        return helper.createDatabase(copy, version).use { target ->
            target.execSQL("ATTACH DATABASE ? AS raw_source", arrayOf(context.getDatabasePath(live).path))
            val table = "llm_sync_apply_journal"
            val ddl = target.query("SELECT sql FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table)).use {
                check(it.moveToFirst())
                it.getString(0)
            }
            var copied = 0L
            val progress = SyncSourceCopyProgress(beforeBatch = {}, committed = { _, bytes ->
                if (bytes > 0) {
                    copied = bytes
                    throw CopyInterrupted()
                }
            })
            try {
                SyncRawSnapshotCopy.table(target, SyncRawSnapshotCopy.Input(
                    cut = cut, version = version, table = table, ddl = ddl, progress = progress, sourceName = "chat",
                ))
                error("旧版复制未在首批提交后中断")
            } catch (_: CopyInterrupted) {
                // 仅接受提交后回调的中断，SQL 或回执故障不能当成预期成功。
                check(copied > 0L)
                copied
            }
        }
    }

    /** 开始即看到原断点，且后续不得回零重拷；全部行必须仍是冻结前的值。 */
    private fun verifyResumedCopy(genesis: LlmFrozenGenesis, cut: String, copied: Long) {
        val bytes = mutableListOf<Long>()
        val progress = SyncSourceCopyProgress(beforeBatch = {}, committed = { _, total -> bytes.add(total) })
        val frozen = genesis.open(cut, progress)
        try {
            assertEquals(copied, bytes.first())
            assertTrue(bytes.zipWithNext().all { (a, b) -> a <= b })
            assertTrue(bytes.last() > copied)
            val target = frozen.openHelper.writableDatabase
            target.query("SELECT COUNT(*),SUM(materialized) FROM llm_sync_apply_journal").use {
                check(it.moveToFirst())
                assertEquals(JOURNAL_SIZE + 1, it.getInt(0))
                assertEquals(JOURNAL_SIZE, it.getInt(1))
            }
        } finally {
            frozen.close()
        }
    }

    /** 同一批旧记录原地迁移。除了校验数据，还必须验证实际的删除查证已按空间和身份定位。 */
    @Test fun migration23To24_indexesJournalWithoutChangingReceipts() {
        val before = helper.createDatabase(TEST_DATABASE_NAME, MIGRATION_CHAT_23_24.startVersion).use { db ->
            seedJournal(db)
            measureDeletions(db)
        }
        helper.runMigrationsAndValidate(TEST_DATABASE_NAME, MIGRATION_CHAT_23_24.endVersion, true, MIGRATION_CHAT_23_24).use { db ->
            val after = measureDeletions(db)
            assertTrue(before.plan, before.plan.contains("SCAN"))
            assertTrue(after.plan, after.plan.contains("SEARCH") && after.plan.contains(CHAT_JOURNAL_ENTITY_INDEX))
            db.query("SELECT COUNT(*),SUM(materialized) FROM llm_sync_apply_journal").use {
                check(it.moveToFirst())
                assertEquals(JOURNAL_SIZE + 1, it.getInt(0))
                assertEquals(JOURNAL_SIZE, it.getInt(1))
            }
            db.query("SELECT operationJson,readerBlobCleanupJson FROM llm_sync_apply_journal WHERE operationId='pending'").use {
                check(it.moveToFirst())
                assertEquals("{}", it.getString(0))
                assertEquals("""["pending-reference"]""", it.getString(1))
            }
            android.util.Log.i("SyncJournalPlan", "lookups=$JOURNAL_SIZE before=$before after=$after")
        }
    }

    /** 同代重复身份表示不同操作，并保留一条尚未完成 Reader 清理的历史回执。 */
    private fun seedJournal(db: SupportSQLiteDatabase) {
        db.execSQL("""WITH RECURSIVE ids(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM ids WHERE i<?)
            INSERT INTO llm_sync_apply_journal SELECT 'delete:'||i,'space','conversation_article','ref:'||i,
            1,'{"operationType":"GLOBAL_DELETE"}',1,'[]' FROM ids""", arrayOf(JOURNAL_SIZE))
        db.execSQL("""INSERT INTO llm_sync_apply_journal VALUES(
            'pending','space','conversation_article','ref:1',1,'{}',0,'["pending-reference"]')""")
    }

    private data class JournalRead(val plan: String, val elapsedMs: Long)

    /** 使用与单个关系入站相同的查询形状；耗时只作记录，不作为易受设备负载影响的断言。 */
    private fun measureDeletions(db: SupportSQLiteDatabase): JournalRead {
        val plan = db.query("EXPLAIN QUERY PLAN $DELETION_QUERY", arrayOf("ref:1")).use {
            check(it.moveToFirst())
            it.getString(it.getColumnIndexOrThrow("detail"))
        }
        val start = android.os.SystemClock.elapsedRealtime()
        db.compileStatement(DELETION_QUERY).use { query ->
            for (id in 1..JOURNAL_SIZE) {
                query.bindString(1, "ref:$id")
                assertEquals(1L, query.simpleQueryForLong())
            }
        }
        return JournalRead(plan, android.os.SystemClock.elapsedRealtime() - start)
    }

    private companion object {
        /** 两次使用完全相同数量的历史关系，另有一条同代非删除回执。 */
        const val JOURNAL_SIZE = 4096
        /** 对应 LlmSyncIdentitySourceDao.journalDeletions 的单实体入站路径。 */
        const val DELETION_QUERY = """SELECT MAX(entityGeneration) FROM llm_sync_apply_journal
            WHERE syncSpaceId='space' AND entityType='conversation_article' AND entitySyncId IN (?)
            AND (operationId LIKE 'snapshot-delete:%' OR instr(operationJson, '"operationType":"GLOBAL_DELETE"')>0)
            GROUP BY entitySyncId"""
        /** 只用于单个迁移测试，禁止打开应用正在使用的聊天库。 */
        const val TEST_DATABASE_NAME = "origread-chat-sync-identity-migration-test"
    }
}
