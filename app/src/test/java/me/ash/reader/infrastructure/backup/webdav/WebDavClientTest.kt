package me.ash.reader.infrastructure.backup.webdav

import java.io.File
import java.net.InetAddress
import java.security.KeyStore
import java.time.Instant
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WebDavClientTest {
    @get:Rule val temporary = TemporaryFolder()

    private val base = OkHttpClient()
    private val client = WebDavClient(base, allowInsecureHttpForTest = true)
    private val password = "pāss-secret"
    private val authorization = Credentials.basic("alice", password, Charsets.UTF_8)
    private val fileName = "backup + 中文.json"

    @Test
    fun productionRejectsCleartextAndUserInfo() {
        val production = WebDavClient(base)
        val cleartext = assertThrows(WebDavException::class.java) {
            production.normalizeDirectoryUrl("http://dav.example/backup")
        }
        assertEquals(WebDavErrorCategory.SECURITY_BLOCKED, cleartext.category)
        val userInfo = assertThrows(WebDavException::class.java) {
            production.normalizeDirectoryUrl("https://alice:p%40ss@dav.example/backup")
        }
        assertEquals(WebDavErrorCategory.INVALID_CONFIG, userInfo.category)
        assertFalse(userInfo.message.orEmpty().contains("p%40ss"))
        assertEquals("https://dav.example/backup/", production.normalizeDirectoryUrl(" https://dav.example/backup ").toString())
    }

    @Test
    fun sameOriginRedirectPreservesPropfindMethodBodyAndCredentials() = runTest {
        for (status in listOf(301, 308)) {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setResponseCode(status).setHeader("Location", "/canonical/"))
                server.enqueue(directory("/canonical/"))
                server.enqueue(MockResponse().setResponseCode(201))
                server.enqueue(MockResponse().setResponseCode(204))

                val result = client.testConnection(server.config())
                assertEquals(WebDavConnectionTestResult.ReadWriteOk(server.url("/canonical/").toString()), result)
                val original = server.request("PROPFIND", "/backup/")
                val redirected = server.request("PROPFIND", "/canonical/")
                assertEquals("0", redirected.getHeader("Depth"))
                assertEquals(authorization, redirected.getHeader("Authorization"))
                assertEquals(original.body.readUtf8(), redirected.body.readUtf8())
                val probe = server.nextRequest()
                assertEquals("PUT", probe.method)
                assertTrue(probe.path.orEmpty().matches(Regex("/canonical/\\.origread-probe-[0-9a-f]{12}\\.tmp")))
                assertEquals("2", probe.getHeader("Content-Length"))
                assertEquals("{}", probe.body.readUtf8())
                server.request("DELETE", probe.path!!)
            }
        }
    }

    @Test
    fun crossHostAndPortRedirectsNeverReachDestination() = runTest {
        MockWebServer().use { server ->
            MockWebServer().use { target ->
                val sameServerOtherHost = server.url("/leak").newBuilder().host("other.example").build()
                val differentPort = target.url("/leak").newBuilder().host(server.url("/").host).build()
                val loopbackClient = base.newBuilder().dns(Dns { listOf(InetAddress.getByName("127.0.0.1")) }).build()
                val guardedClient = WebDavClient(loopbackClient, allowInsecureHttpForTest = true)
                for (location in listOf(sameServerOtherHost, differentPort)) {
                    server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", location))
                    val error = webDavError { guardedClient.downloadSnapshot(server.config(), fileName) }
                    assertEquals(WebDavErrorCategory.SECURITY_BLOCKED, error.category)
                    assertEquals(authorization, server.nextRequest().getHeader("Authorization"))
                    assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
                    assertEquals(0, target.requestCount)
                }
            }
        }
    }

    @Test
    fun httpsDowngradeToSameHostAndPortIsBlocked() = runTest {
        val (tls, trust) = tls()
        MockWebServer().use { server ->
            server.useHttps(tls.socketFactory, false)
            val config = server.config()
            val downgrade = server.url("/leak").newBuilder().scheme("http").build()
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", downgrade))
            val production = WebDavClient(base.newBuilder().sslSocketFactory(tls.socketFactory, trust).build())

            val error = webDavError { production.downloadSnapshot(config, fileName) }
            assertEquals(WebDavErrorCategory.SECURITY_BLOCKED, error.category)
            assertEquals(authorization, server.nextRequest().getHeader("Authorization"))
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun redirectLimitAllowsAtMostThreeHops() = runTest {
        MockWebServer().use { server ->
            repeat(4) { index ->
                server.enqueue(MockResponse().setResponseCode(308).setHeader("Location", "/redirect-$index"))
            }
            val error = webDavError { client.downloadSnapshot(server.config(), fileName) }
            assertEquals(WebDavErrorCategory.PROTOCOL, error.category)
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun connectionTestDistinguishesReadWriteReadOnlyMissingFileAndAuth() = runTest {
        MockWebServer().use { server ->
            val config = server.config()
            val normalized = server.url("/backup/").toString()

            server.enqueue(directory())
            server.enqueue(MockResponse().setResponseCode(201))
            server.enqueue(MockResponse().setResponseCode(500))
            assertEquals(WebDavConnectionTestResult.ReadWriteOk(normalized), client.testConnection(config))

            for (status in listOf(403, 405)) {
                server.enqueue(directory())
                server.enqueue(MockResponse().setResponseCode(status))
                val readOnly = client.testConnection(config)
                assertTrue(readOnly is WebDavConnectionTestResult.ReadOnly)
                assertEquals(normalized, (readOnly as WebDavConnectionTestResult.ReadOnly).normalizedUrl)
            }

            server.enqueue(MockResponse().setResponseCode(404))
            assertEquals(WebDavConnectionTestResult.DirectoryNotFound(normalized), client.testConnection(config))

            server.enqueue(multiStatus(entry("/backup", "<resourcetype/>")))
            assertEquals(WebDavConnectionTestResult.NotADirectory(normalized), client.testConnection(config))

            server.enqueue(multiStatus(entry("/backup", "<getcontentlength>0</getcontentlength>")))
            val unknown = client.testConnection(config) as WebDavConnectionTestResult.Failed
            assertEquals(207, unknown.httpCode)
            assertEquals("WebDAV 目录响应缺少资源类型属性", unknown.detail)

            server.enqueue(MockResponse().setResponseCode(401))
            assertEquals(401, (client.testConnection(config) as WebDavConnectionTestResult.AuthFailed).httpCode)
            assertEquals(11, server.requestCount)
        }
    }

    @Test
    fun multiStatusWriteProbeDoesNotVerifyWriteAccess() = runTest {
        MockWebServer().use { server ->
            server.enqueue(directory())
            server.enqueue(multiStatus(""))
            server.enqueue(MockResponse().setResponseCode(204))

            val result = client.testConnection(server.config()) as WebDavConnectionTestResult.Failed
            assertEquals(207, result.httpCode)
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun mkcolVerifiesExistingDirectoryAndReportsMissingParent() = runTest {
        MockWebServer().use { server ->
            val config = server.config()
            server.enqueue(MockResponse().setResponseCode(201))
            assertEquals(server.url("/backup/"), client.createDirectory(config))
            server.request("MKCOL", "/backup/")

            server.enqueue(MockResponse().setResponseCode(405))
            server.enqueue(directory())
            assertEquals(server.url("/backup/"), client.createDirectory(config))
            server.request("MKCOL", "/backup/")
            assertEquals("0", server.request("PROPFIND", "/backup/").getHeader("Depth"))

            server.enqueue(MockResponse().setResponseCode(409))
            val error = webDavError { client.createDirectory(config) }
            assertEquals(409, error.httpCode)
            assertEquals("上级目录不存在，请先确认路径或先创建上级目录", error.message)
        }
    }

    @Test
    fun listingReturnsNewest200AndOnlyOldUploadTempsAreOrphans() = runTest {
        MockWebServer().use { server ->
            val time = Instant.parse("2026-12-05T00:00:00Z").toEpochMilli()
            val names = (0L..200L).map { offset ->
                WebDavSnapshotNaming.generateSnapshotFileName(time + offset * 1_000, WebDavBackupTrigger.AUTO, "abcd1234")
            }
            val oldTemp = ".origread-uploading-000000000000.tmp"
            val newTemp = ".origread-uploading-111111111111.tmp"
            val entries = entry("/backup/", "<resourcetype><collection/></resourcetype>") +
                names.joinToString("") { entry("/backup/$it") } +
                entry(oldTemp, "<resourcetype/><getlastmodified>2026-12-04T00:00:00Z</getlastmodified>") +
                entry(newTemp, "<resourcetype/><getlastmodified>2026-12-06T00:00:00Z</getlastmodified>") +
                entry(".origread-probe-000000000000.tmp", "<resourcetype/><getlastmodified>2026-12-04T00:00:00Z</getlastmodified>") +
                entry(".origread-uploading-222222222222.tmp", "<getlastmodified>2026-12-04T00:00:00Z</getlastmodified>")
            repeat(2) { server.enqueue(multiStatus(entries)) }

            val snapshots = client.listSnapshots(server.config(), "abcd1234")
            assertEquals(names.asReversed().take(200), snapshots.map { it.fileName })
            assertTrue(snapshots.all { it.isCurrentInstallation })
            assertEquals("1", server.request("PROPFIND", "/backup/").getHeader("Depth"))
            assertEquals(listOf(oldTemp), client.listOrphanTempFiles(server.config(), time))
        }
    }

    @Test
    fun uploadPublishesWithFixedLengthAndNonOverwritingMove() = runTest {
        MockWebServer().use { server ->
            val bytes = """{"名称":"中文"}""".toByteArray()
            server.enqueue(MockResponse().setResponseCode(201))
            server.enqueue(MockResponse().setResponseCode(201))

            assertFalse(client.uploadSnapshot(server.config(), fileName, bytes).usedFallbackDirectPut)

            val put = server.nextRequest()
            assertUploadPut(put, bytes)
            assertTrue(put.path.orEmpty().matches(Regex("/backup/\\.origread-uploading-[0-9a-f]{12}\\.tmp")))
            val move = server.request("MOVE", put.path!!)
            assertEquals("F", move.getHeader("Overwrite"))
            assertEquals(server.url("/backup/").newBuilder().addPathSegment(fileName).build().toString(), move.getHeader("Destination"))
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun failedPutAndNonFallbackMoveBothCleanTemporaryFile() = runTest {
        MockWebServer().use { server ->
            for (failMove in listOf(false, true)) {
                if (failMove) server.enqueue(MockResponse().setResponseCode(201))
                server.enqueue(MockResponse().setResponseCode(if (failMove) 412 else 403))
                server.enqueue(MockResponse().setResponseCode(404))

                val error = webDavError { client.uploadSnapshot(server.config(), fileName, byteArrayOf(1)) }
                assertEquals(if (failMove) 412 else 403, error.httpCode)
                val put = server.nextRequest()
                assertEquals("PUT", put.method)
                if (failMove) server.request("MOVE", put.path!!)
                server.request("DELETE", put.path!!)
            }
        }
    }

    @Test
    fun unsupportedMoveCleansTemporaryFileBeforeFallbackPut() = runTest {
        MockWebServer().use { server ->
            val bytes = "{}".toByteArray()
            for (status in listOf(405, 501, 502)) {
                listOf(201, status, 204, 201).forEach { server.enqueue(MockResponse().setResponseCode(it)) }

                assertTrue(client.uploadSnapshot(server.config(), fileName, bytes).usedFallbackDirectPut)

                val put = server.nextRequest()
                assertUploadPut(put, bytes)
                server.request("MOVE", put.path!!)
                server.request("DELETE", put.path!!)
                val finalUrl = server.url("/backup/").newBuilder().addPathSegment(fileName).build()
                val fallback = server.request("PUT", finalUrl.encodedPath)
                assertUploadPut(fallback, bytes)
                assertEquals("*", fallback.getHeader("If-None-Match"))
            }
        }
    }

    @Test
    fun cancelledUploadStillCleansTemporaryFileWithoutPublishing() = runTest {
        MockWebServer().use { server ->
            val config = server.config()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.enqueue(MockResponse().setResponseCode(204))
            val upload = async(start = CoroutineStart.UNDISPATCHED) {
                client.uploadSnapshot(config, fileName, byteArrayOf(1))
            }
            val put = withContext(Dispatchers.IO) { server.nextRequest() }
            assertEquals("PUT", put.method)
            upload.cancelAndJoin()
            server.request("DELETE", put.path!!)
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun chunkedBodiesAreBoundedWhileStreaming() = runTest {
        MockWebServer().use { server ->
            for ((limitMiB, download) in listOf(10 to true, 4 to false)) {
                val bytes = ByteArray(limitMiB * 1024 * 1024 + 1)
                server.enqueue(MockResponse().setResponseCode(if (download) 200 else 207).setChunkedBody(Buffer().write(bytes), 8_192))
                val error = webDavError {
                    if (download) client.downloadSnapshot(server.config(), fileName)
                    else client.listSnapshots(server.config(), "abcd1234")
                }
                assertEquals(WebDavErrorCategory.PAYLOAD_TOO_LARGE, error.category)
                assertFalse(error.isRetryable)
                assertEquals(if (download) "GET" else "PROPFIND", server.nextRequest().method)
            }
        }
    }

    @Test
    fun downloadsEncodeOnePathSegmentAndDeletesAreIdempotent() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"值":1}"""))
            assertEquals("""{"值":1}""", client.downloadSnapshot(server.config(), fileName))
            val encodedPath = server.url("/backup/").newBuilder().addPathSegment(fileName).build().encodedPath
            server.request("GET", encodedPath)
            for (code in listOf(200, 204, 404)) {
                server.enqueue(MockResponse().setResponseCode(code))
                client.deleteFile(server.config(), fileName)
                server.request("DELETE", encodedPath)
            }
            val error = webDavError { client.deleteFile(server.config(), "../foreign.json") }
            assertEquals(WebDavErrorCategory.INVALID_CONFIG, error.category)
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun errorMessagesNeverUseServerBody() = runTest {
        MockWebServer().use { server ->
            val samples = listOf(
                Triple(403, "text/html", "<script>leak</script>"),
                Triple(500, "text/plain", "<!DOCTYPE html><HTML>leak</HTML>"),
                Triple(500, "text/plain", "failed for alice"),
                Triple(500, "text/plain", "token not-for-display"),
                Triple(500, "text/plain", "failed for $password"),
                Triple(500, "text/plain", authorization.substringAfter("Basic ")),
                Triple(500, "text/plain", "server busy " + "x".repeat(5_000)),
            )
            for ((status, type, body) in samples) {
                server.enqueue(MockResponse().setResponseCode(status).setHeader("Content-Type", type).setBody(body))
                val error = webDavError { client.downloadSnapshot(server.config(), fileName) }
                assertEquals(if (status == 403) "WebDAV 权限不足（HTTP 403）" else "WebDAV 服务端错误（HTTP 500）", error.message)
            }
        }
    }

    @Test
    fun deleteNeverFollowsEvenSameOriginRedirects() = runTest {
        MockWebServer().use { server ->
            for (status in listOf(300, 301, 302, 303, 304, 307, 308, 399)) {
                server.enqueue(MockResponse().setResponseCode(status).setHeader("Location", "/backup/another.json"))
                val error = webDavError { client.deleteFile(server.config(), fileName) }
                assertEquals(WebDavErrorCategory.SECURITY_BLOCKED, error.category)
                assertEquals(status, error.httpCode)
                assertEquals("已拦截 WebDAV 删除请求的重定向", error.message)
                assertEquals("DELETE", server.nextRequest().method)
            }
            assertEquals(8, server.requestCount)
        }
    }

    @Test
    fun redirectedPutSetsCanonicalMoveDestinationAndMoveRedirectFallsBackWithoutReplaying() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/canonical/upload.tmp"))
            server.enqueue(MockResponse().setResponseCode(201))
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/must-not-move"))
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(201))

            assertTrue(client.uploadSnapshot(server.config(), "backup.json", "{}".toByteArray()).usedFallbackDirectPut)
            assertEquals("PUT", server.nextRequest().method)
            server.request("PUT", "/canonical/upload.tmp")
            val move = server.request("MOVE", "/canonical/upload.tmp")
            assertEquals(server.url("/canonical/backup.json").toString(), move.getHeader("Destination"))
            server.request("DELETE", "/canonical/upload.tmp")
            assertEquals("*", server.request("PUT", "/canonical/backup.json").getHeader("If-None-Match"))
        }
    }

    @Test
    fun oversizedUploadIsRejectedWithoutNetworkRequests() = runTest {
        MockWebServer().use { server ->
            val error = webDavError {
                client.uploadSnapshot(server.config(), fileName, ByteArray(10 * 1024 * 1024 + 1))
            }
            assertEquals(WebDavErrorCategory.PAYLOAD_TOO_LARGE, error.category)
            assertNull(error.httpCode)
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun retryabilityMatchesHttpAndNetworkCategories() = runTest {
        MockWebServer().use { server ->
            val expected = mapOf(
                401 to WebDavErrorCategory.AUTH,
                403 to WebDavErrorCategory.AUTH,
                404 to WebDavErrorCategory.NOT_FOUND,
                413 to WebDavErrorCategory.PAYLOAD_TOO_LARGE,
                429 to WebDavErrorCategory.RATE_LIMITED,
                500 to WebDavErrorCategory.SERVER_ERROR,
                503 to WebDavErrorCategory.SERVER_ERROR,
            )
            for ((status, category) in expected) {
                server.enqueue(MockResponse().setResponseCode(status))
                val error = webDavError { client.downloadSnapshot(server.config(), fileName) }
                assertEquals(status, error.httpCode)
                assertEquals(category, error.category)
                assertEquals(status in listOf(429, 500, 503), error.isRetryable)
            }
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            val withoutRetry = WebDavClient(base.newBuilder().retryOnConnectionFailure(false).build(), true)
            val network = webDavError { withoutRetry.downloadSnapshot(server.config(), fileName) }
            assertEquals(WebDavErrorCategory.NETWORK, network.category)
            assertNull(network.httpCode)
            assertTrue(network.isRetryable)
        }
    }

    private fun assertUploadPut(request: RecordedRequest, bytes: ByteArray) {
        assertEquals("PUT", request.method)
        assertEquals(bytes.size.toString(), request.getHeader("Content-Length"))
        assertNull(request.getHeader("Transfer-Encoding"))
        assertArrayEquals(bytes, request.body.readByteArray())
    }

    private suspend fun webDavError(block: suspend () -> Unit): WebDavException {
        try {
            block()
        } catch (error: WebDavException) {
            return error
        }
        throw AssertionError("Expected WebDavException")
    }

    private fun MockWebServer.config() = WebDavConnectionConfig(url("/backup").toString(), "alice", password)

    private fun MockWebServer.nextRequest(): RecordedRequest =
        requireNotNull(takeRequest(2, TimeUnit.SECONDS)) { "MockWebServer did not receive a request" }

    private fun MockWebServer.request(method: String, path: String) = nextRequest().also {
        assertEquals(method, it.method)
        assertEquals(path, it.path)
    }

    private fun directory(path: String = "/backup/") =
        multiStatus(entry(path, "<resourcetype><collection/></resourcetype>"))

    private fun multiStatus(entries: String) =
        MockResponse().setResponseCode(207).setBody("""<multistatus xmlns="DAV:">$entries</multistatus>""")

    private fun entry(href: String, properties: String = "<resourcetype/>") =
        """<response><href>$href</href><propstat><prop>$properties</prop><status>HTTP/1.1 200 OK</status></propstat></response>"""

    private fun tls(): Pair<SSLContext, X509TrustManager> {
        val file = File(temporary.root, "dav-server.p12")
        val executable = if (File.separatorChar == '\\') "keytool.exe" else "keytool"
        val process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/$executable").path,
            "-genkeypair", "-alias", "dav", "-keyalg", "RSA", "-storetype", "PKCS12",
            "-keystore", file.path, "-storepass", "dav-test-only", "-dname", "CN=localhost",
            "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-validity", "2",
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(output, 0, process.waitFor())
        val store = KeyStore.getInstance("PKCS12")
        file.inputStream().use { store.load(it, "dav-test-only".toCharArray()) }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(store, "dav-test-only".toCharArray())
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        trust.init(store)
        val tls = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, trust.trustManagers, null) }
        return tls to trust.trustManagers.filterIsInstance<X509TrustManager>().single()
    }
}
