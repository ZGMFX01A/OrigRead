package me.ash.reader.llm.chat.data

import android.content.ContextWrapper
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.core.AndroidSyncRollbackWitnessStore
import me.ash.reader.infrastructure.sync.core.SyncActorAuthority
import me.ash.reader.infrastructure.sync.core.SyncCoverageEntity
import me.ash.reader.infrastructure.sync.core.SyncLaneWriterStateEntity
import me.ash.reader.infrastructure.sync.core.SyncReaderCutPrefix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 两个版本共用 Chat 源码，验证同一 actor 在两个真实 Room 库各自分配序号。 */
class LlmSyncActorContinuityTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    @get:Rule val files = TemporaryFolder(app.cacheDir)
    private val context = object : ContextWrapper(app) {
        override fun getNoBackupFilesDir(): File = files.root
    }

    /** 确认正常双库写入沿用原 actor，只有真实的单库回退才轮换。 */
    @Test fun keepsActorUntilOneWriterFallsBehind() = runBlocking {
        val reader = Room.inMemoryDatabaseBuilder(app, AndroidDatabase::class.java).build()
        val chat = Room.inMemoryDatabaseBuilder(app, LlmChatDatabase::class.java).build()
        try {
            val witness = AndroidSyncRollbackWitnessStore(context)
            val writers = setOf(reader.syncOutboxDao(), chat.syncOutboxDao())
            val authority = SyncActorAuthority(reader.syncRuntimeDao(), witness, writers)
            // 与正常业务写路径相同，Reader 事务内读取独立 Chat writer。
            suspend fun active() = reader.withTransaction { authority.resolve("space", System.currentTimeMillis()) }
            val actor = active()
            val now = actor.createdAt
            val library = SyncLaneWriterStateEntity("space", actor.actorIncarnationId, "LIBRARY", 1L, now)
            val history = library.copy(replicationLaneId = "AI_HISTORY")
            witness.reserveSequence(actor.actorIncarnationId, library.replicationLaneId, library.lastSequence)
            reader.syncOutboxDao().upsertWriterState(library)
            witness.reserveSequence(actor.actorIncarnationId, history.replicationLaneId, history.lastSequence)
            chat.syncOutboxDao().upsertWriterState(history)
            assertEquals(actor, active())

            // 模拟 Chat 已保留下一序号、Room 提交前进程退出。
            witness.reserveSequence(actor.actorIncarnationId, history.replicationLaneId, history.lastSequence + 1L)
            val rotated = active()
            assertNotEquals(actor.actorIncarnationId, rotated.actorIncarnationId)
            assertEquals(actor.deviceId, rotated.deviceId)
            assertEquals(rotated, active())
            assertEquals(
                listOf(SyncReaderCutPrefix(library.replicationLaneId, actor.actorIncarnationId, library.lastSequence)),
                reader.syncRuntimeDao().readerCutPrefixes("space"),
            )

            // 只有 Reader 回退时同样不能重用原 Dot。
            witness.reserveSequence(rotated.actorIncarnationId, library.replicationLaneId, 1L)
            assertNotEquals(rotated.actorIncarnationId, active().actorIncarnationId)
        } finally {
            chat.close()
            reader.close()
        }
    }

    /** 无本地 actor 的远端已应用前缀必须保留；仅收到、未应用的前缀不能抬高 cut。 */
    @Test fun readerCutKeepsRemoteAppliedOnly() = runBlocking {
        val reader = Room.inMemoryDatabaseBuilder(app, AndroidDatabase::class.java).build()
        try {
            val applied = SyncCoverageEntity(
                syncSpaceId = "space", replicationLaneId = "LIBRARY", actorIncarnationId = "peer",
                receivedPrefix = 5L, appliedPrefix = 2L, updatedAt = System.currentTimeMillis(),
            )
            val inbox = reader.syncInboxDao()
            inbox.upsertCoverage(applied)
            inbox.upsertCoverage(applied.copy(actorIncarnationId = "waiting", appliedPrefix = 0L))
            inbox.upsertCoverage(applied.copy(syncSpaceId = "other"))
            assertEquals(
                listOf(SyncReaderCutPrefix(applied.replicationLaneId, applied.actorIncarnationId, applied.appliedPrefix)),
                reader.syncRuntimeDao().readerCutPrefixes("space"),
            )
        } finally {
            reader.close()
        }
    }
}
