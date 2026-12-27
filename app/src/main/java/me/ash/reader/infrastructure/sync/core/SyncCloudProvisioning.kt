package me.ash.reader.infrastructure.sync.core

import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** v1 初始化证明的域分隔符，包括末尾换行，与服务端 setupProof 一致。 */
private const val SETUP_DOMAIN = "origread-sync-v1:setup\n"

/** 只允许原目标接收凭据；初始化被拒时不能继续保存为可用端点。 */
internal suspend fun OkHttpClient.provisionSyncServer(url: String, root: SyncAuthProtocolObject, token: String) {
    val request = syncSetupRequest(url, root, token)
    newBuilder().followRedirects(false).retryOnConnectionFailure(false).build().consumeSyncResponse(request) { response ->
        check(response.isSuccessful) { "服务器初始化失败（HTTP ${response.code}），请核对地址和服务器初始化令牌" }
    }
}

/** 使用已签名的公开根；非回环 HTTP 仅传递绑定本次原始正文的 HMAC，不能发送明文令牌。 */
internal fun syncSetupRequest(url: String, root: SyncAuthProtocolObject, token: String): Request {
    val endpoint = url.toHttpUrl()
    val path = endpoint.newBuilder().addPathSegments("v1/spaces").addPathSegment(root.syncSpaceId)
        .addPathSegment("members").addPathSegment(root.ownerDeviceId).build()
    val body = """{"root":${SyncAuthWireCodec.encode(root)}}""".toByteArray()
    val authorization = if (endpoint.isHttps || endpoint.host in setOf("localhost", "127.0.0.1", "::1")) {
        "Bearer $token"
    } else {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token.toByteArray(), mac.algorithm))
        mac.update(SETUP_DOMAIN.toByteArray())
        "OrigRead-Setup " + Base64.getEncoder().encodeToString(mac.doFinal(body))
    }
    return Request.Builder().url(path).header("Authorization", authorization)
        .put(body.toRequestBody("application/json".toMediaType())).build()
}
