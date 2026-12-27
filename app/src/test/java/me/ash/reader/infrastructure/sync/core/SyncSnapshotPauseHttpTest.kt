package me.ash.reader.infrastructure.sync.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 通过本机 HTTP 注入提交响应中断，验证发送方不会把同根后来者当作自己的回执。 */
class SyncSnapshotPauseHttpTest {
    /** 旧对端不支持代次保护；新对端的状态若对应另一次提交也不能发出取消。 */
    @Test fun unknownSubmissionCannotCancelTheCurrentGeneration() = runBlocking {
        for (guarded in listOf(true, false)) {
            MockWebServer().use { server ->
                val session = interrupted(server, guarded)
                server.enqueue(status("another-submission"))
                server.enqueue(MockResponse().setResponseCode(CONFLICT))
                val failure = runCatching { session.requestSnapshotPause() }.exceptionOrNull()
                assertTrue(failure?.message?.startsWith("SNAPSHOT_JOB_") == true)
                assertEquals(if (guarded) WITH_STATUS else WITHOUT_STATUS, server.requestCount)
            }
        }
    }

    /** 只有原提交标识匹配时才可从状态响应恢复自己的代次，且请求体必须同时带上根。 */
    @Test fun lostReceiptCanOnlyRecoverItsOwnSubmission() = runBlocking {
        MockWebServer().use { server ->
            val session = interrupted(server, true)
            server.takeRequest()
            val request = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            val submission = request.getValue("submissionId").jsonPrimitive.content
            server.enqueue(status(submission))
            server.enqueue(status(submission, "CANCELLING"))
            session.requestSnapshotPause()
            assertTrue(server.takeRequest().path!!.endsWith("/job-status"))
            val cancel = server.takeRequest()
            assertTrue(cancel.path!!.endsWith("/job-cancel"))
            assertEquals(Json.parseToJsonElement("""{"generation":2,"rootHash":"root"}"""),
                Json.parseToJsonElement(cancel.body.readUtf8()))
            // 执行器退出后已没有提交标识。第二个暂停方须直接复用原暂停结果。
            server.enqueue(MockResponse().setBody("""{"snapshotBundleId":"bundle","rootHash":"root",
                "generation":2,"state":"PAUSED","phase":"EXECUTOR_EXITED"}"""))
            session.requestSnapshotPause()
            assertEquals(WITH_STATUS + 1, server.requestCount)
        }
    }

    /** 截断受理回执，保留正式客户端的反序列化失败。 */
    private suspend fun interrupted(server: MockWebServer, guarded: Boolean): AndroidSyncHttpEndpointSession {
        server.start()
        val session = AndroidSyncHttpEndpointSession(OkHttpClient(), server.url("/").toString(), "space", "phone")
        server.enqueue(MockResponse().setBody("""{"syncSpaceId":"space","localDeviceId":"phone","remoteDeviceId":"pc",
            "capabilities":{"snapshotCommitJobsV1":true,"snapshotJobCancelV1":$guarded}}"""))
        server.enqueue(MockResponse().setBody("{"))
        session.negotiateProtocolAndCapabilities()
        val failure = runCatching { session.commitPagedSnapshot("bundle", "root") }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        return session
    }

    /** 同根第二代作业，是否属于原 POST 只能由受理时登记的标识确定。 */
    private fun status(id: String, state: String = "RUNNING") = MockResponse().setBody(
        """{"snapshotBundleId":"bundle","rootHash":"root","generation":2,"submissionId":"$id","state":"$state","phase":"ACCEPTED"}""",
    )

    private companion object {
        /** 旧实现误发取消时，让故障直接显现。 */
        const val CONFLICT = 409
        /** 协商和提交两次请求；只有支持保护的端点允许进一步查证归属。 */
        const val WITHOUT_STATUS = 2
        const val WITH_STATUS = WITHOUT_STATUS + 1
    }
}
