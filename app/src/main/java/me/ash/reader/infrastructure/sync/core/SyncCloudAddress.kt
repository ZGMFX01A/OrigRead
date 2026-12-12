package me.ash.reader.infrastructure.sync.core

import java.net.URI

/** 云端只接受可信 HTTPS；本机明文仅限回环隧道，不将密钥发往明文局域网。 */
object SyncCloudAddress {
    /** UI 允许省略 HTTPS 前缀，存储和连接必须使用同一套校验。 */
    fun normalize(input: String): String {
        val value = input.trim().trimEnd('/')
        val address = if ("://" in value) value else "https://$value"
        val uri = URI.create(address)
        require(!uri.host.isNullOrBlank() && uri.userInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
            "请输入不带凭据、参数或片段的服务器地址"
        }
        val tunnel = uri.scheme == "http" && uri.host in setOf("127.0.0.1", "[::1]", "localhost")
        require(uri.scheme == "https" || tunnel) { "云同步需要 HTTPS，只有本机隧道允许 HTTP" }
        return address
    }
}
