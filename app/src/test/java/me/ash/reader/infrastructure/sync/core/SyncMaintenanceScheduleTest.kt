package me.ash.reader.infrastructure.sync.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.db.LocalConfigStateDao
import me.ash.reader.infrastructure.db.LocalConfigStateEntity
import me.ash.reader.infrastructure.sync.core.SyncMaintenanceSchedule.Outcome
import me.ash.reader.infrastructure.sync.core.SyncMaintenanceSchedule.Window
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.*

class SyncMaintenanceScheduleTest {
    private val database: AndroidDatabase = mock()
    private val dao: LocalConfigStateDao = mock()
    private val schedule = SyncMaintenanceSchedule(database)
    private val online = Window("space", 123L)

    init {
        whenever(database.localConfigStateDao()).thenReturn(dao)
    }

    /** 附件补查只属于完整的空间 ID；不能用冒号切分空间，也不能放行未知配置。 */
    @Test fun joinAttachmentProgressOnlyBelongsToItsExactSpace() {
        val key = "sync-join-attachments:a:b"
        assertTrue(SyncMaintenanceSchedule.protectedBy(key, "a:b"))
        assertFalse(SyncMaintenanceSchedule.protectedBy(key, "a"))
        assertFalse(SyncMaintenanceSchedule.protectedBy(key, "b"))
        assertTrue(SyncMaintenanceSchedule.protectedBy("user:$key", "other"))
    }

    /** 同空间只有一个维护者；第二位等待者要读取前一个执行者提交的成功时间。 */
    @Test fun waitingPeerObservesCompletionAndSkips(): Unit = runBlocking {
        val finish = CompletableDeferred<Unit>()
        whenever(dao.read(online.key)).thenReturn(null, online.now.toString())
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            schedule.run(online) { finish.await(); Outcome.COMPLETED }
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            schedule.run(online) { error("duplicate daily maintenance") }
        }
        assertFalse(second.isCompleted)
        verify(dao, never()).write(any())
        finish.complete(Unit)
        assertEquals(Outcome.COMPLETED, first.await())
        assertEquals(Outcome.SKIPPED, second.await())
        verify(dao).write(LocalConfigStateEntity("sync-maintenance:space", "123"))
    }

    /** 取消和异常均不能消费机会；离线键和在线键保持独立。 */
    @Test fun failedOrCancelledRunDoesNotSpendOpportunity(): Unit = runBlocking {
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            schedule.run(online) { awaitCancellation() }
        }
        cancelled.cancelAndJoin()
        val expected = IllegalStateException("publish failed")
        assertSame(expected, runCatching { schedule.run(online) { throw expected } }.exceptionOrNull())
        verify(dao, never()).write(any())
        schedule.run(online.copy(local = true)) { Outcome.COMPLETED }
        schedule.run(online) { Outcome.COMPLETED }
        verify(dao).write(LocalConfigStateEntity("sync-maintenance:local:space", "123"))
        verify(dao).write(LocalConfigStateEntity("sync-maintenance:space", "123"))
    }
}
