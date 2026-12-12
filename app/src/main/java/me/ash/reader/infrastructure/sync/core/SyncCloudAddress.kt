package me.ash.reader.infrastructure.sync.core

import java.net.URI

/** 自建服务器支持显式 HTTP；省略协议时使用 HTTPS，连接失败不自动降低协议。 */
object SyncCloudAddress {
    /** UI 允许省略 HTTPS 前缀，存储和连接必须使用同一套校验。 */
    fun normalize(input: String): String {
        val value = input.trim()
        val address = if ("://" in value) value else "https://$value"
        val uri = URI.create(address)
        require(!uri.host.isNullOrBlank() && uri.userInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
            "请输入不带凭据、参数或片段的服务器地址"
        }
        require(uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) { "服务器地址需要 HTTP 或 HTTPS" }
        return uri.scheme.lowercase() + "://" + address.substringAfter("://").trimEnd('/')
    }
}
