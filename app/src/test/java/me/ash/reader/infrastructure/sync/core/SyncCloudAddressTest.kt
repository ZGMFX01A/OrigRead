package me.ash.reader.infrastructure.sync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SyncCloudAddressTest {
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
