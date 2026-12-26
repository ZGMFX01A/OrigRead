package me.ash.reader.infrastructure.sync.core

import android.database.sqlite.SQLiteException
import android.util.Log
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/** 已知的对端请求错误与业务拒绝，携带真正的 HTTP 状态，不吞掉存储异常。 */
internal class LanRejection(val status: Int, val code: String, reason: String) : IllegalStateException(reason)

/** 单个 Socket 的准入生命周期。先检查头部，再允许分配正文；所有读、写和业务错误都会释放设备名额。 */
class SyncLanRequests @Inject constructor(
    private val auth: SyncLanRequestAuth,
    private val bootstrap: SyncLanBootstrap,
    private val spaces: SyncLanSpaceRoutes,
) {
    internal fun register(space: String, device: String, key: SyncPeerKey) = auth.register(space, device, key)

    /** 获取名额和登记票据发生在同一 IO 线程，读取中断仍可准确释放。 */
    internal fun process(connection: LanConnection, send: (LanHttpResponse) -> Unit) {
        var admitted: LanAdmission? = null
        try {
            val response = respond {
                val request = SyncHttpRequestReader.read(connection.socket.getInputStream()) { head ->
                    if (!bootstrap.covers(head, connection.tls)) admitted = runBlocking { auth.admit(head) }
                }
                val ticket = admitted
                runBlocking {
                    if (ticket == null) bootstrap.handle(connection, request)
                    else spaces.handle(auth.complete(request, ticket))
                }
            }
            send(response)
        } finally {
            admitted?.let(auth::release)
        }
    }

    /** 仅在路由边界翻译协议拒绝；本地故障保留原堆栈，避免把 SQL 和路径暴露给对端。 */
    private fun respond(route: () -> LanHttpResponse): LanHttpResponse = try {
        route()
    } catch (failure: CancellationException) {
        // 停机或作业取消直接结束，不返回业务失败。
        throw failure
    } catch (failure: LanRejection) {
        // 设备重放或分块冲突等已具备确切响应码。
        lanJson(failure.status, LanHttpError(failure.code, failure.message.orEmpty()))
    } catch (failure: Exception) {
        // 连接、数据库和其他内部故障不能当作远端请求错误。
        if (failure is SQLiteException || failure is IOException) internalError(failure) else protocolError(failure)
    }

    /** 与现有领域错误约定保持一致；未知执行故障不能伪装为 HTTP 400。 */
    private fun protocolError(error: Exception): LanHttpResponse {
        val message = error.message ?: return internalError(error)
        val code = message.substringBefore(':')
        val status = when (code) {
            "OVERLOADED" -> 503
            "AUTH_FAILED", "AUTH_REVOKED", "AUTH_FORBIDDEN", "INVALID_SIGNATURE", "REQUEST_EXPIRED" -> 403
            "UPGRADE_REQUIRED" -> 426
            "SYNC_VERSION_MISMATCH", "BLOB_STAGE_CONFLICT", "SNAPSHOT_JOB_CONFLICT" -> 409
            "UNKNOWN_ROUTE" -> 404
            else -> if (error is IllegalArgumentException || code.matches(PROTOCOL_CODE)) 400 else return internalError(error)
        }
        val label = if (code.matches(PROTOCOL_CODE)) code else "INVALID_REQUEST"
        return lanJson(status, LanHttpError(label, message))
    }

    /** 协议层不把内部错误降级成成功或空内容。 */
    private fun internalError(error: Exception): LanHttpResponse {
        Log.e("SyncLan", "局域网请求处理失败", error)
        return lanJson(500, LanHttpError("INTERNAL_ERROR", "Local sync operation failed"))
    }

    private companion object {
        /** 领域错误以全大写英文、数字及下划线的错误码开头。 */
        val PROTOCOL_CODE = Regex("[A-Z][A-Z_0-9]*")
    }
}
