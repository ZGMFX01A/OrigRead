package me.ash.reader.infrastructure.sync.core

import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/** 使用真实安装密钥签名；只隔离持久配对和设备查询，实际头部、正文和重放链完整执行。 */
class SyncLanAdmissionTest {
    private val keys = SyncDeviceSigningKeyStore()
    private val identity = SyncConfirmedIdentity("peer", keys.publicKeySpkiBase64("peer"))
    private val ledger = mock<AndroidSyncAuthLedgerService>()
    private val remote = mock<SyncRemoteApplyCoordinator>()
    private val auth = SyncLanRequestAuth(keys, ledger, remote)

    /** 签名覆盖查询字符串及未进行 UTF-8 转换的字节。 */
    private fun request(): SyncHttpRequest {
        val body = byteArrayOf(0, -1, 1)
        val timestamp = System.currentTimeMillis().toString()
        val nonce = UUID.randomUUID().toString()
        val target = "/v1/spaces/space/operations?page=1"
        val digest = SyncHttpAuthCanonicalizer.sha256Hex(body)
        val material = SyncHttpAuthCanonicalizer.canonicalSigningMaterial(
            method = "POST", path = target, timestamp = timestamp, nonce = nonce, bodySha256 = digest,
        )
        val headers = mapOf(
            SYNC_COMPATIBILITY_HEADER to SYNC_COMPATIBILITY_VERSION.toString(),
            SyncHttpAuthCanonicalizer.HEADER_DEVICE_ID to identity.deviceId,
            SyncHttpAuthCanonicalizer.HEADER_TIMESTAMP to timestamp,
            SyncHttpAuthCanonicalizer.HEADER_NONCE to nonce,
            "x-sync-body-sha256" to digest,
            SyncHttpAuthCanonicalizer.HEADER_SIGNATURE to keys.signBase64(identity.deviceId, material.toByteArray()),
        )
        return SyncHttpRequest(method = "POST", target = target, headers = headers, bodyBytes = body)
    }

    /** 读完头部后正文替换、授权变更或同一请求重放均不能进入业务路由。 */
    @Test fun bodyAndAuthorizationStayBoundToSignedHeader(): Unit = runBlocking {
        whenever(remote.trustedPeer("space", "peer")).thenReturn(SyncPeerKey(identity.publicKeySpkiBase64))
        whenever(ledger.isPairedMember("space", identity)).thenReturn(true)
        val request = request()
        val ticket = auth.admit(request.copy(bodyBytes = byteArrayOf()))
        try {
            val bad = runCatching { auth.complete(request.copy(bodyBytes = byteArrayOf(1)), ticket) }.exceptionOrNull()
            assertEquals("INVALID_SIGNATURE", (bad as LanRejection).code)
            whenever(ledger.isPairedMember("space", identity)).thenReturn(false)
            val revoked = runCatching { auth.complete(request, ticket) }.exceptionOrNull()
            assertEquals("AUTH_REVOKED", revoked?.message)
            whenever(ledger.isPairedMember("space", identity)).thenReturn(true)
            assertEquals("peer", auth.complete(request, ticket).peer)
            val replay = runCatching { auth.complete(request, ticket) }.exceptionOrNull()
            assertEquals("REPLAY_DETECTED", (replay as LanRejection).code)
        } finally {
            auth.release(ticket)
        }
    }

    /** 只有明确的空列表表示没有新增对象；错误载荷不可被报告为授权同步成功。 */
    @Test fun brokenAuthPayloadCannotSucceedAsEmpty() {
        assertTrue(decodeLanAuthBatch("[]").isEmpty())
        assertTrue(decodeLanAuthBatch("""{"objects":[]}""").isEmpty())
        for (invalid in listOf("{}", "{", """{"objects":[{}]}""", """{"objects":[],"objects":[]}""")) {
            assertThrows(IllegalArgumentException::class.java) { decodeLanAuthBatch(invalid) }
        }
    }
}
