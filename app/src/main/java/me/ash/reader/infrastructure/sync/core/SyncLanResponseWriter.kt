package me.ash.reader.infrastructure.sync.core

import java.util.UUID

/** 响应使用当前监听器身份签名。签名失败终止本次连接，禁止退回无签名响应。 */
internal class SyncLanResponseWriter(private val keys: SyncDeviceSigningKeyStore) {
    /** 统一生成长度与签名，Range 业务头不能再额外写一份 content-length。 */
    fun send(connection: LanConnection, response: LanHttpResponse) {
        val body = response.bodyBytes
        val timestamp = System.currentTimeMillis().toString()
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val digest = SyncHttpAuthCanonicalizer.sha256Hex(body)
        val material = "SYNC_LAN_RESPONSE\n${response.status}\n$timestamp\n$nonce\n$digest"
        val signature = keys.signBase64(connection.server.device, material.toByteArray())
        val headers = buildString {
            append("HTTP/1.1 ${response.status} ${REASONS[response.status].orEmpty()}\r\n")
            append("content-type: ${response.contentType}\r\ncontent-length: ${body.size}\r\n")
            append("${SyncHttpAuthCanonicalizer.HEADER_TIMESTAMP}: $timestamp\r\n")
            append("${SyncHttpAuthCanonicalizer.HEADER_NONCE}: $nonce\r\n")
            append("${SyncHttpAuthCanonicalizer.HEADER_SIGNATURE}: $signature\r\n")
            for ((key, value) in response.extraHeaders) append("$key: $value\r\n")
            append("connection: close\r\n\r\n")
        }
        val output = connection.socket.getOutputStream()
        output.write(headers.toByteArray())
        output.write(body)
        output.flush()
    }

    private companion object {
        /** 仅状态码承载语义，未知错误状态没有原因短语，不能一律输出 OK。 */
        val REASONS = mapOf(
            200 to "OK", 202 to "Accepted", 204 to "No Content", 206 to "Partial Content",
            400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found",
            409 to "Conflict", 413 to "Content Too Large", 416 to "Range Not Satisfiable",
            426 to "Upgrade Required", 500 to "Internal Server Error", 503 to "Service Unavailable",
            507 to "Insufficient Storage",
        )
    }
}
