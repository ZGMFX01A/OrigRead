package me.ash.reader.infrastructure.sync.core

import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SyncCloudAddressTest {
    /** 非回环 HTTP 必须绑定实际发送的 UTF-8 正文，包括反代子路径下的签名根。 */
    @Test fun httpSetupMatchesV1() {
        val root = signedRoot()
        val token = UUID.randomUUID().toString()
        val request = syncSetupRequest("http://10.0.2.2/reader", root, token)
        assertEquals("PUT", request.method)
        assertEquals("/reader/v1/spaces/space/members/device", request.url.encodedPath)
        val bytes = Buffer().also { request.body!!.writeTo(it) }.readByteArray()
        assertEquals("""{"root":${SyncAuthWireCodec.encode(root)}}""", bytes.decodeToString())
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token.toByteArray(), mac.algorithm))
        val expected = mac.doFinal("origread-sync-v1:setup\n".toByteArray() + bytes)
        assertEquals("OrigRead-Setup " + Base64.getEncoder().encodeToString(expected), request.header("Authorization"))
    }

    /** HTTPS、IPv4/IPv6 回环和本机隧道保持已有 Bearer 约定。 */
    @Test fun secureOrLoopbackSetupUsesBearer() {
        val root = signedRoot()
        val token = UUID.randomUUID().toString()
        for (url in listOf("https://nas.example", "http://127.0.0.1:8787", "http://[::1]", "http://localhost")) {
            assertEquals("Bearer $token", syncSetupRequest(url, root, token).header("Authorization"))
        }
    }

    /** 用真实签名器生成含多字节载荷的根，验证请求没有重写签名。 */
    private fun signedRoot() = SyncAuthWireCodec.sign(
        SyncAuthProtocolObject(
            syncSpaceId = "space", authorDeviceId = "device", ownerDeviceId = "device", authEpoch = 0,
            objectType = SyncAuthObjectType.SPACE_ROOT, payloadJson = """{"spaceName":"阅读"}""",
            authObjectId = "", payloadHash = "", signingDigest = "", authorSignature = "",
        ),
        SyncDeviceSigningKeyStore(),
    )

    /** NAS、IPv6 与公网域名允许显式选择 HTTP，省略协议时仍使用 HTTPS。 */
    @Test fun keepsSelectedTransport() {
        assertEquals("http://192.168.1.10:18787", SyncCloudAddress.normalize(" http://192.168.1.10:18787/ "))
        assertEquals("http://[2001:db8::1]:8787", SyncCloudAddress.normalize("HTTP://[2001:db8::1]:8787"))
        assertEquals("http://sync.example.org", SyncCloudAddress.normalize("http://sync.example.org"))
        assertEquals("https://nas.local:8443", SyncCloudAddress.normalize("nas.local:8443"))
    }

    /** 只接受服务器地址，不在端点列表或诊断记录中保存 URL 凭据。 */
    @Test fun rejectsInvalidEndpoint() {
        for (value in listOf("http://", "ftp://nas", "http://a:b@nas", "http://nas/?a=1", "https://nas/#section")) {
            assertThrows(IllegalArgumentException::class.java) { SyncCloudAddress.normalize(value) }
        }
    }
}
