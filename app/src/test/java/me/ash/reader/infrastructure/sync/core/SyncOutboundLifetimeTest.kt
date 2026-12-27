package me.ash.reader.infrastructure.sync.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import me.ash.reader.infrastructure.db.AndroidDatabase
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

class SyncOutboundLifetimeTest {
    private val endpoint = SyncEndpointEntity(
        endpointId = "lan:peer", syncSpaceId = "space", transport = "LAN",
        baseUrl = "https://peer", createdAt = 1, updatedAt = 1,
    )
    private var enabled = true
    private val lan = SyncLanSessions { enabled }
    private val queued = SyncOutboundTarget(endpoint, lan.ticket())
    private val admission = SyncOutboundAdmission()
    private val dao: SyncRunHistoryDao = mock()
    private val rows = mutableListOf<SyncRunHistoryEntity>()

    /** 固定目标后的手动请求须执行下一轮，定时扫描只等待真实结果。 */
    @Test fun timerSharesButExplicitRequestObservesLateWrites(): Unit = runBlocking {
        val release = CompletableDeferred<Unit>()
        val firstResult = mock<AndroidSyncSessionRunResult>()
        val nextResult = mock<AndroidSyncSessionRunResult>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            admission.run(queued, false) { publish ->
                publish(queued)
                withSyncRelease({ release.await() }) { firstResult }
            }
        }
        val timer = async(start = CoroutineStart.UNDISPATCHED) {
            admission.run(queued, true) { error("duplicate timer") }
        }
        var lateWrite = false
        val manual = async(start = CoroutineStart.UNDISPATCHED) {
            admission.run(queued, false) {
                check(lateWrite)
                nextResult
            }
        }
        val waiting = !manual.isCompleted && !timer.isCompleted
        val other = async(start = CoroutineStart.UNDISPATCHED) {
            admission.run(queued.copy(endpoint = endpoint.copy(endpointId = "other")), false) { nextResult }
        }
        val independent = other.isCompleted
        lateWrite = true
        release.complete(Unit)
        assertTrue(waiting)
        assertTrue(independent)
        assertSame(firstResult, first.await())
        assertSame(firstResult, timer.await())
        assertSame(nextResult, manual.await())
    }

    /** 取消排队者不会触碰运行者，取消运行者仍须留下终态并释放下一轮。 */
    @Test fun cancellationPersistsTerminalHistoryBeforeReadmission(): Unit = runBlocking {
        whenever(dao.upsert(any())).doSuspendableAnswer {
            currentCoroutineContext().ensureActive()
            rows += it.getArgument<SyncRunHistoryEntity>(0)
        }
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            admission.run(queued, false) { publish ->
                publish(queued)
                SyncRunJournal(dao, endpoint).record { awaitCancellation() }
            }
        }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            admission.run(queued, false) { error("cancelled waiter entered") }
        }
        waiting.cancelAndJoin()
        assertTrue(first.isActive)
        val timer = async(start = CoroutineStart.UNDISPATCHED) {
            admission.run(queued, true) {
                check(rows.last().stage == "CANCELLED")
                null
            }
        }
        first.cancelAndJoin()
        assertNull(timer.await())
        assertEquals(listOf("RUNNING", "FAILED"), rows.map { it.status })
        assertEquals(rows.first().runId, rows.last().runId)
    }

    /** 排队时是旧地址，实际执行已切换地址；只有新配置扫描可以合用本轮结果。 */
    @Test fun sharingFollowsAdmittedConfiguration(): Unit = runBlocking {
        val updated = queued.copy(endpoint = endpoint.copy(baseUrl = "https://other"))
        val result = mock<AndroidSyncSessionRunResult>()
        val release = CompletableDeferred<Unit>()
        val owner = async(start = CoroutineStart.UNDISPATCHED) {
            admission.run(queued, false) { publish ->
                publish(updated)
                release.await()
                result
            }
        }
        val old = async(start = CoroutineStart.UNDISPATCHED) { admission.run(queued, true) { null } }
        val current = async(start = CoroutineStart.UNDISPATCHED) {
            admission.run(updated, true) { error("duplicate execution") }
        }
        release.complete(Unit)
        assertSame(result, owner.await())
        assertSame(result, current.await())
        assertNull(old.await())
    }

    /** 列表生成后才停用的端点不能触发空间维护、身份查询或建连。 */
    @Test fun disabledEndpointStopsBeforePreparation(): Unit = runBlocking {
        val database = mock<AndroidDatabase>()
        val context = mock<Context>()
        val preferences = mock<SharedPreferences>()
        val endpoints = mock<SyncEndpointDao>()
        val runtime = mock<SyncRuntimeDao>()
        val connections = mock<SyncOutboundConnections>()
        val coordinator = mock<AndroidSyncSessionCoordinator>()
        stubEmptySyncSql(database)
        whenever(context.getSharedPreferences(any(), any())).thenReturn(preferences)
        whenever(preferences.getBoolean(any(), any())).thenReturn(true)
        whenever(database.syncEndpointDao()).thenReturn(endpoints)
        whenever(database.syncRuntimeDao()).thenReturn(runtime)
        whenever(database.syncRunHistoryDao()).thenReturn(dao)
        whenever(endpoints.listEnabled()).thenReturn(listOf(endpoint))
        whenever(endpoints.findEnabled(endpoint.endpointId)).thenReturn(null)
        val registry = AndroidSyncEndpointRegistry(database, connections, context)
        registry.coordinator = coordinator
        registry.runHistoryRecovery = SyncRunHistoryRecovery(database)
        val summary = registry.syncAll()
        assertEquals(listOf(endpoint.endpointId), summary.failedEndpointIds)
        verifyNoInteractions(runtime, coordinator, connections)
    }

    /** TLS 返回前用户关闭又重开，旧轮次仍不得进入协议。 */
    @Test fun pauseDuringHandshakeRejectsLateRegistration(): Unit = runBlocking {
        val peer = mock<SyncLanPeerConnector>()
        val client = OkHttpClient()
        val connections = SyncOutboundConnections(client, mock(), peer)
        whenever(peer.connect<Unit>(any(), any(), any())).doSuspendableAnswer {
            enabled = false
            assertTrue(lan.pause().sessions.isEmpty())
            enabled = true
            it.getArgument<suspend (OkHttpClient, SyncConfirmedIdentity) -> Unit>(2)(client, SyncConfirmedIdentity("peer", "key"))
        }
        val failure = runCatching {
            connections.run(queued, "device") { fail("protocol entered after LAN pause") }
        }.exceptionOrNull()
        assertEquals("LAN sync was stopped", failure?.message)
        assertTrue(lan.pause().sessions.isEmpty())
    }

    /** 关闭捕获完整的已登记集合，解除登记不会改变关停方已取得的快照。 */
    @Test fun pauseOwnsAStableSnapshotAndClosesAdmission() {
        val ticket = checkNotNull(queued.lan)
        val session = mock<AndroidSyncHttpEndpointSession>()
        ticket.register(session)
        enabled = false
        val snapshot = lan.pause()
        ticket.remove(session)
        assertEquals(listOf(session), snapshot.sessions)
        assertNull(lan.ticket())
        assertTrue(runCatching { ticket.checkCurrent() }.exceptionOrNull() is IllegalStateException)
        assertTrue(lan.pause().sessions.isEmpty())
    }

    /** 传输进度内直接关停不能等待自己，也不能把旧代取消传播到重新打开的票据。 */
    @Test fun stoppingFromLanTaskDoesNotWaitForItself(): Unit = runBlocking {
        val original = checkNotNull(queued.lan)
        val stopped = original.run {
            withSyncRelease({ lan.pause().stopAndJoin() }) { "finished" }
        }
        assertNull(stopped)
        currentCoroutineContext().ensureActive()
        assertNull(original.run { error("old LAN ticket admitted") })
        assertTrue(checkNotNull(lan.ticket()).run { true } == true)
    }

    /** 成功历史必须晚于关闭资源，续跑与授权稳定同在时优先呈现续跑。 */
    @Test fun terminalHistoryFollowsReleaseAndPreservesMoreWork(): Unit = runBlocking {
        whenever(dao.upsert(any())).doSuspendableAnswer { rows += it.getArgument<SyncRunHistoryEntity>(0) }
        val result = AndroidSyncSessionRunResult(
            pushedOperationIds = listOf("op"), pulledOperationIds = emptyList(),
            appliedOperationIds = emptyList(), deferredOperationIds = emptyList(),
            rejectedOperationIds = emptyList(), remotePolicyByLane = emptyMap(),
            remoteCapabilities = SyncPeerCapabilities(), status = "MORE_WORK",
            maintenanceStatus = "AUTH_STABILITY_PENDING",
        )
        val recorded = SyncRunJournal(dao, endpoint).record {
            withSyncRelease({ assertEquals("RUNNING", rows.last().status) }) { result }
        }
        assertSame(result, recorded)
        assertEquals("SUCCEEDED", rows.last().status)
        assertEquals("MORE_WORK", rows.last().stage)
        assertEquals(1, rows.last().pushedOperations)
        assertEquals("peer", rows.last().remoteDeviceId)
    }

    /** 连接离线留下真实失败行，后续批次仍可汇总其他端点。 */
    @Test fun offlinePeerProducesFailedHistory(): Unit = runBlocking {
        whenever(dao.upsert(any())).doSuspendableAnswer { rows += it.getArgument<SyncRunHistoryEntity>(0) }
        val journal = SyncRunJournal(dao, endpoint)
        val result = journal.record {
            journal.connecting()
            // 多地址重连失败时 OkHttp 可携带各线路错误，仍属于普通端点失败。
            throw IllegalStateException("offline").also { it.addSuppressed(IllegalStateException("route")) }
        }
        assertNull(result)
        assertEquals("FAILED", rows.last().status)
        assertEquals("CONNECTING", rows.last().stage)
        assertEquals("offline", rows.last().errorMessage)
    }

    /** 回调失败终止当前轮并保留最近成功写入的进度。 */
    @Test fun observerFailureReachesCallerAndHistory(): Unit = runBlocking {
        whenever(dao.upsert(any())).doSuspendableAnswer { rows += it.getArgument<SyncRunHistoryEntity>(0) }
        val journal = SyncRunJournal(dao, endpoint)
        val observer = IllegalStateException("listener failed")
        val failure = runCatching {
            journal.record {
                journal.report(SyncSessionProgress("SYNCING_BLOBS", blobBytesSent = 8)) { throw observer }
                error("continued after callback")
            }
        }.exceptionOrNull()
        assertSame(observer, failure?.cause)
        assertEquals("FAILED", rows.last().status)
        assertEquals("SYNC_PROGRESS_CALLBACK", rows.last().errorCode)
        assertEquals(8L, rows.last().blobBytesSent)
    }

    /** 传输已成功但 TLS 关闭失败时不可发布成功。 */
    @Test fun closeFailurePreventsSuccessfulHistory(): Unit = runBlocking {
        whenever(dao.upsert(any())).doSuspendableAnswer { rows += it.getArgument<SyncRunHistoryEntity>(0) }
        val tls = IllegalStateException("tls close")
        val failure = runCatching {
            SyncRunJournal(dao, endpoint).record {
                withSyncRelease({ throw tls }) { mock<AndroidSyncSessionRunResult>() }
            }
        }.exceptionOrNull()
        assertRecoveredFailure(tls, failure?.cause)
        assertEquals("FAILED", rows.last().status)
        assertEquals("SYNC_RELEASE", rows.last().errorCode)
    }

    /** 历史被拒写时不能以端点失败摘要代替写入错误。 */
    @Test fun failedTerminalWritePreservesOriginalAndHistoryFailure(): Unit = runBlocking {
        val connection = IllegalStateException("offline")
        val write = IllegalStateException("database unavailable")
        whenever(dao.upsert(any())).doSuspendableAnswer {
            if (it.getArgument<SyncRunHistoryEntity>(0).status == "FAILED") throw write
        }
        val failure = runCatching {
            SyncRunJournal(dao, endpoint).record { throw connection }
        }.exceptionOrNull()
        assertSame(connection, failure)
        assertRecoveredFailure(write, connection.suppressed.single())
    }

    /** 两层关闭均失败时保留原始取消原因和全部回收错误。 */
    @Test fun sessionFailureStillReleasesPinnedTransport(): Unit = runBlocking {
        val cancelled = CancellationException("stopped")
        val session = IllegalStateException("session")
        val tls = IllegalStateException("tls")
        val failure = runCatching {
            withSyncRelease({ throw tls }) {
                withSyncRelease({ throw session }) { throw cancelled }
            }
        }.exceptionOrNull()
        assertSame(cancelled, failure)
        val suppressed = cancelled.suppressed
        assertEquals(2, suppressed.size)
        assertRecoveredFailure(session, suppressed[0])
        assertRecoveredFailure(tls, suppressed[1])
    }

    /** 协程恢复栈帧时可能复制异常；外层类型和消息不变，根因仍须是注入的原始实例。 */
    private fun assertRecoveredFailure(expected: Throwable, actual: Throwable?) {
        assertEquals(expected.javaClass, actual?.javaClass)
        assertEquals(expected.message, actual?.message)
        assertSame(expected, generateSequence(actual) { it.cause }.last())
    }
}
