package me.ash.reader.infrastructure.sync.core

import java.security.PublicKey
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class AndroidSyncLanTlsIdentity(
    val deviceId: String,
    val publicKeySpkiBase64: String,
    val certificateDerBase64: String,
)

data class AndroidSyncPinnedLanClient(
    val baseUrl: String,
    val client: OkHttpClient,
    val identity: AndroidSyncLanTlsIdentity,
) : AutoCloseable {
    override fun close() {
        client.connectionPool.evictAll()
    }
}

/**
 * Obtains the peer's public TLS certificate through the signed, public identity challenge, then
 * creates a per-peer OkHttp client which verifies the exact paired device key on every handshake.
 * The bootstrap carries only identity metadata and is the sole cleartext LAN request.
 */
object SyncLanTlsTransport {
    /** 引导端口上限需为相邻的 TLS 监听预留一个有效端口。 */
    private const val MAX_BOOTSTRAP_PORT = 65_534
    /** 明文挑战仅含设备身份、签名及证书，不接收业务规模的响应。 */
    private const val MAX_CHALLENGE_BYTES = 64 * 1024
    /** HTTP 失败仅显示有界的对端诊断。 */
    private const val ERROR_PREVIEW_CHARS = 300
    /** 挑战应答必须在现有两分钟窗口内，防止复用过期身份。 */
    private const val CHALLENGE_WINDOW_MS = 120_000L
    /** 限制引导响应中解码后的单张设备证书大小。 */
    private const val MAX_CERTIFICATE_BYTES = 16 * 1024
    /** 证书声明扩展用途时必须允许 TLS 服务器认证。 */
    private const val SERVER_AUTH_OID = "1.3.6.1.5.5.7.3.1"
    private val json = Json { ignoreUnknownKeys = true }

    /** 初次发现时没有预置身份；已有的设备 ID 和公钥约束分别生效。 */
    class PeerPin(val deviceId: String? = null, val publicKeySpkiBase64: String? = null)

    /** 先验证挑战应答，再核对签名公钥和自签证书，最后为该设备建立独立连接池。 */
    suspend fun connect(
        baseClient: OkHttpClient,
        secureBaseUrl: String,
        pin: PeerPin = PeerPin(),
    ): AndroidSyncPinnedLanClient = withContext(Dispatchers.IO) {
        val normalized = secureBaseUrl.trimEnd('/')
        val bootstrapUrl = bootstrapUrl(normalized)
        val nonce = java.util.UUID.randomUUID().toString()
        val challenge = fetchChallenge(baseClient, bootstrapUrl, nonce)
        val deviceId = challenge["deviceId"]?.jsonPrimitive?.content
            ?: error("LAN identity challenge has no deviceId")
        val responseNonce = challenge["nonce"]?.jsonPrimitive?.content
            ?: error("LAN identity challenge has no nonce")
        val timestamp = challenge["timestamp"]?.jsonPrimitive?.content?.toLongOrNull()
            ?: error("LAN identity challenge has an invalid timestamp")
        val signature = challenge["signature"]?.jsonPrimitive?.content
            ?: error("LAN identity challenge has no signature")
        val publicKeySpkiBase64 = challenge["publicKeySpkiBase64"]?.jsonPrimitive?.content
            ?: error("LAN identity challenge has no device key")
        val certificateDerBase64 = challenge["tlsCertificateDerBase64"]?.jsonPrimitive?.content
            ?: error("LAN identity challenge has no TLS certificate")

        require(responseNonce == nonce) { "LAN identity challenge nonce does not match this request" }
        require(kotlin.math.abs(System.currentTimeMillis() - timestamp) <= CHALLENGE_WINDOW_MS) {
            "LAN identity challenge timestamp is outside the allowed window"
        }
        if (pin.deviceId != null) require(deviceId == pin.deviceId) {
            "LAN endpoint answered with a different device identity"
        }
        if (pin.publicKeySpkiBase64 != null) require(publicKeySpkiBase64 == pin.publicKeySpkiBase64) {
            "LAN endpoint public key changed; pair this device again before syncing"
        }

        // 先验证挑战签名，不能仅凭明文响应中的证书建立信任。
        val publicKey = SyncPairing.decodePublicKeySpki(publicKeySpkiBase64)
        val challengePayload = SyncPairing.authChallengePayload(deviceId, nonce, timestamp)
        require(SyncPairing.verifySignature(publicKey, challengePayload, signature)) {
            "LAN identity challenge signature is invalid"
        }

        verifyCertificate(certificateDerBase64, publicKey)
        AndroidSyncPinnedLanClient(
            baseUrl = normalized,
            client = pinnedClient(baseClient, publicKey),
            identity = AndroidSyncLanTlsIdentity(deviceId, publicKeySpkiBase64, certificateDerBase64),
        )
    }

    /** LAN 引导固定使用 TLS 端口的前一端口，不沿用业务路径和查询参数。 */
    private fun bootstrapUrl(normalized: String): HttpUrl {
        val secureUrl = Request.Builder().url("$normalized/").build().url
        require(secureUrl.isHttps) { "LAN peer endpoint must use HTTPS" }
        val bootstrapPort = secureUrl.port - 1
        require(bootstrapPort in 1..MAX_BOOTSTRAP_PORT) { "LAN TLS endpoint must use the adjacent bootstrap port" }
        return secureUrl.newBuilder()
            .scheme("http")
            .port(bootstrapPort)
            .encodedPath("/v1/auth/challenge")
            .query(null)
            .build()
    }

    /** 只向引导端口发送 nonce；取消与响应关闭由同一 HTTP 调用负责。 */
    private suspend fun fetchChallenge(baseClient: OkHttpClient, bootstrapUrl: HttpUrl, nonce: String): JsonObject {
        val challengeBody = """{"nonce":"$nonce"}"""
            .toRequestBody("application/json; charset=utf-8".toMediaType())
        val bootstrapRequest = Request.Builder()
            .url(bootstrapUrl)
            .post(challengeBody)
            .header("accept", "application/json")
            .build()

        val responseBody = baseClient.consumeSyncResponse(bootstrapRequest) { response ->
            val bytes = response.body?.bytes() ?: ByteArray(0)
            require(bytes.size <= MAX_CHALLENGE_BYTES) { "LAN identity challenge response exceeds the size limit" }
            check(response.isSuccessful) {
                "LAN identity challenge failed: HTTP ${response.code} ${bytes.toString(Charsets.UTF_8).take(ERROR_PREVIEW_CHARS)}"
            }
            bytes.toString(Charsets.UTF_8)
        }
        return json.parseToJsonElement(responseBody).jsonObject
    }

    /** 有效、自签且公钥与挑战签名一致的证书才可作为该设备的 TLS 身份。 */
    private fun verifyCertificate(certificateDerBase64: String, publicKey: PublicKey) {
        val certificateBytes = Base64.getDecoder().decode(certificateDerBase64)
        require(certificateBytes.isNotEmpty() && certificateBytes.size <= MAX_CERTIFICATE_BYTES) {
            "LAN TLS certificate is empty or exceeds the size limit"
        }
        val certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(certificateBytes.inputStream()) as X509Certificate
        certificate.checkValidity()
        require(certificate.subjectX500Principal == certificate.issuerX500Principal) {
            "LAN TLS certificate is not self-issued"
        }
        certificate.verify(certificate.publicKey)
        require(certificate.publicKey.encoded.contentEquals(publicKey.encoded)) {
            "LAN TLS certificate key does not match the signed device identity"
        }
    }

    /** 禁用跨设备连接复用，并在握手和主机名校验中固定同一个公钥。 */
    private fun pinnedClient(baseClient: OkHttpClient, publicKey: PublicKey): OkHttpClient {
        val trustManager = PinnedPeerTrustManager(publicKey.encoded)
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(trustManager), null)
        val hostnameVerifier = HostnameVerifier { _, session ->
            session.peerCertificates.firstOrNull()?.let { it is X509Certificate && peerCertificateMatches(it, publicKey.encoded) } == true
        }
        return baseClient.newBuilder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier(hostnameVerifier)
            .connectionPool(ConnectionPool())
            .protocols(listOf(Protocol.HTTP_1_1))
            .build()
    }

    private fun peerCertificateMatches(certificate: X509Certificate, expectedSpki: ByteArray): Boolean =
        runCatching {
            certificate.checkValidity()
            certificate.subjectX500Principal == certificate.issuerX500Principal &&
                certificate.publicKey.encoded.contentEquals(expectedSpki) &&
                certificate.verify(certificate.publicKey).let { true }
        }.getOrDefault(false)

    private class PinnedPeerTrustManager(private val expectedSpki: ByteArray) : X509TrustManager {
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
            if (chain.size != 1 || !peerCertificateMatches(chain[0], expectedSpki)) {
                throw CertificateException("LAN TLS peer certificate does not match the paired device identity")
            }
            val usages = chain[0].extendedKeyUsage
            if (usages != null && SERVER_AUTH_OID !in usages) {
                throw CertificateException("LAN TLS certificate is not valid for server authentication")
            }
            val keyUsage = chain[0].keyUsage
            if (keyUsage != null && (keyUsage.isEmpty() || !keyUsage[0])) {
                throw CertificateException("LAN TLS certificate does not allow digital signatures")
            }
            if (authType.isBlank()) throw CertificateException("TLS peer did not negotiate a certificate authentication algorithm")
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
            throw CertificateException("LAN listener does not accept TLS client certificates")
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
