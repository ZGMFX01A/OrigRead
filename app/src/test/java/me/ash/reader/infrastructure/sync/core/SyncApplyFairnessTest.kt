package me.ash.reader.infrastructure.sync.core

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import me.ash.reader.infrastructure.db.AndroidDatabase
import org.junit.Test
import org.mockito.kotlin.*

class SyncApplyFairnessTest {
    @Test fun aFullPageOfSequenceGapsDoesNotHideAnotherActor(): Unit = runBlocking {
        val db: AndroidDatabase = mock()
        val inbox: SyncInboxDao = mock()
        val operations: SyncOperationDao = mock()
        whenever(db.syncProjectionMutex).thenReturn(Mutex())
        stubEmptySyncSql(db)
        whenever(db.syncIntegrityDao()).thenReturn(mock())
        whenever(db.syncInboxDao()).thenReturn(inbox)
        whenever(db.syncOperationDao()).thenReturn(operations)
        val rows = listOf(
            SyncInboxPosition(operationId = "a2", actorIncarnationId = "a", replicationLaneId = "LIBRARY", sequence = 2),
            SyncInboxPosition(operationId = "a3", actorIncarnationId = "a", replicationLaneId = "LIBRARY", sequence = 3),
            SyncInboxPosition(operationId = "z1", actorIncarnationId = "z", replicationLaneId = "LIBRARY", sequence = 1),
        )
        // 第一页全有缺口，验证投影器确实继续请求下一页；键集条件由真实 Room 测试覆盖。
        whenever(inbox.listPendingPage(any())).thenReturn(rows.take(2), rows.drop(2), emptyList())
        whenever(inbox.unfinishedRollbacks("space")).thenReturn(emptyList())
        SyncRemoteApplyCoordinator(db, mock(), mock()).applyPending(SyncProjectionRequest(space = "space", limit = 2), SyncRemoteApplyHandler {})
        // z1 reaches validation even though the preceding actor cannot make progress.
        verify(operations).findById("z1")
    }
}
