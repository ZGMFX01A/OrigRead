package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 已认证的 LAN 字节路由；同一物理目录的配额、预约和分块修改串行化，下载只读已发布文件。 */
@Singleton
class SyncLanBlobRoutes @Inject constructor(
    private val store: SyncLocalBlobStore,
    private val staging: SyncLanBlobStaging,
    private val chunks: SyncLanBlobChunks,
) {
    private val uploads = Mutex()

    /** 只有正式引用可发起下载；预约和状态也必须在已认证空间内核对归属。 */
    internal suspend fun handle(target: LanBlobTarget, action: String?, request: SyncHttpRequest): LanHttpResponse {
        if (!LAN_BLOB_HASH.matches(target.hash)) return lanJson(400, LanHttpError("INVALID_HASH", "Invalid Blob hash"))
        return when (request.method to action) {
            "GET" to null -> fetch(target, request.headers["range"])
            "GET" to "status" -> uploads.withLock { lanJson(200, chunks.status(target)) }
            "POST" to "reserve" -> uploads.withLock { reserve(target, request.body) }
            "PUT" to null -> uploads.withLock { push(target, request) }
            else -> LanHttpResponse(404, "application/json", "{}")
        }
    }

    /** 预约仅是具名的上传权限，不是正式引用或持久回执。 */
    private suspend fun reserve(target: LanBlobTarget, body: String): LanHttpResponse {
        val value = lanWire.decodeFromString<SyncBlobUploadReservationWire>(body)
        staging.reserve(target, value, System.currentTimeMillis())
        return LanHttpResponse(204, "", "")
    }

    /** 中间分块没有持久交付语义；最终 ACK 同时带有本机存储代次。 */
    private suspend fun push(target: LanBlobTarget, request: SyncHttpRequest): LanHttpResponse {
        val ack = chunks.push(target, LanBlobChunk.parse(request)) ?: return LanHttpResponse(204, "", "")
        return lanJson(200, ack)
    }

    /** 首块强制复核整件摘要，后续块仍按本机文件版本验证，不能错把消失的文件当作空正文。 */
    private suspend fun fetch(target: LanBlobTarget, range: String?): LanHttpResponse {
        val total = staging.authorize(target, upload = false)
        val hash = target.hash
        val file = store.getBlobFile(hash) ?: return missing()
        val selection = selectRange(range, total) ?: return unsatisfied(total)
        if (file.length() != total || !store.verifyFile(hash, file, selection.first == 0L)) {
            return lanJson(409, LanHttpError("BLOB_CORRUPTED", "Blob does not match the authorized manifest"))
        }
        val length = selection.last - selection.first + 1L
        val bytes = store.readVerifiedRange(hash, selection.first, length) ?: return missing()
        check(bytes.size.toLong() == length) { "Blob length changed during a range read" }
        val partial = !range.isNullOrBlank()
        val headers = buildMap {
            put("x-sync-offset", selection.first.toString())
            put("x-sync-total-bytes", total.toString())
            put("accept-ranges", "bytes")
            if (partial) put("content-range", "bytes ${selection.first}-${selection.last}/$total")
        }
        return LanHttpResponse(
            status = if (partial) 206 else 200, contentType = "application/octet-stream",
            bodyBytes = bytes, extraHeaders = headers,
        )
    }

    /** 支持单个显式起点及开放尾端，不把非法尾端当作省略。零字节对象只能整件返回。 */
    private fun selectRange(range: String?, total: Long): LongRange? {
        if (range.isNullOrBlank()) return 0L until total
        val (_, start, end) = BYTE_RANGE.matchEntire(range)?.groupValues ?: return null
        val first = start.toLongOrNull() ?: return null
        val last = if (end.isEmpty()) total - 1 else end.toLongOrNull() ?: return null
        if (first >= total || last < first) return null
        return first..minOf(last, total - 1)
    }

    private fun unsatisfied(total: Long) = LanHttpResponse(
        status = 416, contentType = "application/json",
        bodyBytes = """{"error":"RANGE_NOT_SATISFIABLE"}""".toByteArray(),
        extraHeaders = mapOf("content-range" to "bytes */$total"),
    )

    private fun missing() = LanHttpResponse(404, "application/json", """{"error":"NOT_FOUND"}""")

    private companion object {
        /** 单段 HTTP Range，末尾留空表示读取至文件结束。 */
        val BYTE_RANGE = Regex("""bytes=([0-9]+)-([0-9]*)""")
    }
}
