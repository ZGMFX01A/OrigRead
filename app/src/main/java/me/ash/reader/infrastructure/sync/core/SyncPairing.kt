package me.ash.reader.infrastructure.sync.core

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class SyncHandshakeHello(
    val protocolVersion: Int = SYNC_PROTOCOL_VERSION,
    val syncSpaceId: String,
    val deviceId: String,
    val ephemeralPublicKey: String,
    val nonce: String,
)

data class SyncHandshakeTranscript(
    val initiator: SyncHandshakeHello,
    val responder: SyncHandshakeHello,
    val staticIdentityKeys: List<String>,
)

@Serializable
private data class SyncHandshakeTranscriptWire(
    val initiator: SyncHandshakeHello,
    val responder: SyncHandshakeHello,
    val staticIdentityKeys: List<String>,
)

@Serializable
data class PairingStartRequest(
    val protocolVersion: Int = SYNC_PROTOCOL_VERSION,
    val syncSpaceId: String,
    val initiatorDeviceId: String,
    val initiatorDisplayName: String,
    val initiatorPlatform: String,
    val initiatorEphemeralPublicKey: String,
    val initiatorStaticPublicKey: String,
    val initiatorPort: Int = 0,
    val mode: String = "MATCH_OR_JOIN",
    val nonce: String,
    val timestamp: Long,
    val signature: String,
)

@Serializable
data class PairingStartResponse(
    val sessionId: String,
    val protocolVersion: Int = SYNC_PROTOCOL_VERSION,
    val syncSpaceId: String,
    val responderDeviceId: String,
    val responderDisplayName: String,
    val responderPlatform: String,
    val responderEphemeralPublicKey: String,
    val responderStaticPublicKey: String,
    val responderPort: Int = 0,
    val nonce: String,
    val timestamp: Long,
    val sasCode: String,
    val initiatorFingerprint: String,
    val responderFingerprint: String,
    val expiresAt: Long,
    val signature: String,
)

@Serializable
data class PairingConfirmRequest(
    val sessionId: String,
    val syncSpaceId: String,
    val deviceId: String,
    val sasCode: String,
    val confirmed: Boolean,
    val timestamp: Long,
    val signature: String,
)

@Serializable
data class PairingConfirmResponse(
    val sessionId: String,
    val status: String, // "CONFIRMED", "WAITING_PEER", "REJECTED", "EXPIRED"
    val message: String? = null,
    val signature: String? = null,
    val timestamp: Long = 0L,
)

@Serializable
data class PairingCancelRequest(
    val sessionId: String,
    val reason: String = "USER_CANCELLED",
    val deviceId: String = "",
    val timestamp: Long = 0L,
    val signature: String = "",
)

/**
 * 修复 B28：对外公开暴露的安全配对状态 DTO，杜绝私钥与会话密钥泄露
 */
@Serializable
data class PublicPairingStatusDto(
    val sessionId: String,
    val syncSpaceId: String,
    val role: String, // "INITIATOR" or "RESPONDER"
    val status: String, // "PENDING_SAS", "CONFIRMED", "WAITING_PEER", "REJECTED", "EXPIRED"
    val peerDeviceId: String = "",
    val peerDisplayName: String = "",
    val peerPlatform: String = "",
    val sas: String = "",
    val sasCode: String = "", // 修复 C03：兼容别名
    val initiatorFingerprint: String = "",
    val responderFingerprint: String = "",
    val expiresAt: Long = 0L,
    val isLocalConfirmed: Boolean = false,
    val isPeerConfirmed: Boolean = false,
    val targetHost: String? = null,
    val targetPort: Int? = null,
) {
    /** 统一获取 SAS 验证码，兼容 sas 和 sasCode 字段 */
    val displaySas: String get() = if (sas.isNotEmpty()) sas else sasCode
}

/** Discovery never authorizes a peer; users confirm this transcript-derived SAS/fingerprint first. */
object SyncPairing {
    /** 统一跨端 HKDF 会话密钥派生 info 常量 (修复 B29) */
    const val PAIRING_HKDF_INFO_SESSION_KEY = "OrigRead-Sync-Pairing-Session-Key-v1"

    private const val EC_ALGORITHM = "EC"
    private const val P256_CURVE = "secp256r1"
    private const val SIGNATURE_ALGORITHM = "SHA256withECDSA"

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    fun generateEphemeralKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance(EC_ALGORITHM)
        kpg.initialize(ECGenParameterSpec(P256_CURVE))
        return kpg.generateKeyPair()
    }

    fun encodePublicKeySpki(publicKey: PublicKey): String =
        encodeBase64(publicKey.encoded)

    fun decodePublicKeySpki(base64: String): PublicKey {
        val bytes = decodeBase64(base64)
        val spec = X509EncodedKeySpec(bytes)
        return KeyFactory.getInstance(EC_ALGORITHM).generatePublic(spec)
    }

    fun signData(privateKey: PrivateKey, data: ByteArray): String {
        val signer = Signature.getInstance(SIGNATURE_ALGORITHM)
        signer.initSign(privateKey)
        signer.update(data)
        return encodeBase64(signer.sign())
    }

    /** 无法解码的对端签名视为验签失败；密钥和算法初始化错误直接暴露。 */
    fun verifySignature(publicKey: PublicKey, data: ByteArray, signatureBase64: String): Boolean =
        try {
            val verifier = Signature.getInstance(SIGNATURE_ALGORITHM)
            verifier.initVerify(publicKey)
            verifier.update(data)
            verifier.verify(decodeBase64(signatureBase64))
        } catch (_: java.security.SignatureException) {
            // 对端发送的不是有效 ECDSA 签名。
            false
        } catch (_: IllegalArgumentException) {
            // 对端签名无法按 Base64 解码。
            false
        }

    /** 仅编码握手签名约定的字段，保持端口和旧版协商模式的顺序。 */
    fun pairingStartInitiatorPayload(request: PairingStartRequest): ByteArray = with(request) {
        "$syncSpaceId:$initiatorDeviceId:$initiatorEphemeralPublicKey:$nonce:$timestamp:$initiatorPort:$mode"
            .toByteArray(Charsets.UTF_8)
    }

    /** 目标空间与监听端口由应答方共同签名。 */
    fun pairingStartResponderPayload(response: PairingStartResponse): ByteArray = with(response) {
        "$sessionId:$syncSpaceId:$responderDeviceId:$responderEphemeralPublicKey:$nonce:$sasCode:$responderPort"
            .toByteArray(Charsets.UTF_8)
    }

    /** 验签使用对方原始 SAS，不得用本地值覆盖后再计算。 */
    fun pairingConfirmPayload(request: PairingConfirmRequest): ByteArray = with(request) {
        "$sessionId:$syncSpaceId:$deviceId:$sasCode:$confirmed:$timestamp".toByteArray(Charsets.UTF_8)
    }

    /** 初次确认与重放回执采用相同的签名材料。 */
    fun pairingConfirmResponsePayload(
        sessionId: String,
        status: String,
        timestamp: Long,
    ): ByteArray =
        "$sessionId:$status:$timestamp".toByteArray(Charsets.UTF_8)

    /** 取消原因受签名保护。 */
    fun pairingCancelPayload(request: PairingCancelRequest): ByteArray = with(request) {
        "$sessionId:$deviceId:$reason:$timestamp".toByteArray(Charsets.UTF_8)
    }

    /**
     * 修复 C02：公钥挑战认证签名负载
     */
    fun authChallengePayload(
        deviceId: String,
        nonce: String,
        timestamp: Long,
    ): ByteArray =
        "CHALLENGE_RESPONSE:$deviceId:$nonce:$timestamp".toByteArray(Charsets.UTF_8)

    /**
     * 修复 C01：AES-256-GCM 报文体加密
     */
    fun encryptAesGcm(key: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        val iv = ByteArray(12)
        java.security.SecureRandom().nextBytes(iv)
        val spec = javax.crypto.spec.GCMParameterSpec(128, iv)
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), spec)
        val ciphertext = cipher.doFinal(plaintext)
        return iv + ciphertext
    }

    /**
     * 修复 C01：AES-256-GCM 报文体解密
     */
    fun decryptAesGcm(key: ByteArray, encrypted: ByteArray): ByteArray {
        if (encrypted.size < 12) throw IllegalArgumentException("Encrypted payload too short")
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        val iv = encrypted.copyOfRange(0, 12)
        val ciphertext = encrypted.copyOfRange(12, encrypted.size)
        val spec = javax.crypto.spec.GCMParameterSpec(128, iv)
        cipher.init(javax.crypto.Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), spec)
        return cipher.doFinal(ciphertext)
    }

    fun computeSharedSecret(privateKey: PrivateKey, peerPublicKey: PublicKey): ByteArray {
        val ka = javax.crypto.KeyAgreement.getInstance("ECDH")
        ka.init(privateKey)
        ka.doPhase(peerPublicKey, true)
        return ka.generateSecret()
    }

    /** 配对协议只派生一个 SHA-256 输出块的会话密钥。 */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        val prkKey = javax.crypto.spec.SecretKeySpec(if (salt.isNotEmpty()) salt else ByteArray(mac.macLength), "HmacSHA256")
        mac.init(prkKey)
        val prk = mac.doFinal(ikm)

        val macExpand = javax.crypto.Mac.getInstance("HmacSHA256")
        macExpand.init(javax.crypto.spec.SecretKeySpec(prk, "HmacSHA256"))
        macExpand.update(info)
        macExpand.update(1.toByte())
        return macExpand.doFinal()
    }

    /**
     * 格式化安全合规的局域网同步 URL。
     * 符合 RFC 3986 与 RFC 6874：IPv6 地址自动包裹方括号并对 scope id 进行 %25 转义。
     */
    fun formatSyncUrl(host: String, port: Int, path: String = ""): String {
        val cleanHost = host.trim()
        val formattedHost = if (cleanHost.contains(':') && !cleanHost.startsWith('[')) {
            val escaped = cleanHost.replace("%", "%25")
            "[$escaped]"
        } else {
            cleanHost
        }
        val cleanPath = if (path.startsWith('/') || path.isEmpty()) path else "/$path"
        return "https://$formattedHost:$port$cleanPath"
    }

    /** Returns the HTTPS business URL paired with the user-visible/mDNS bootstrap port. */
    fun formatLanTlsUrl(host: String, bootstrapPort: Int, path: String = ""): String {
        require(bootstrapPort in 1..65_534) { "LAN bootstrap port must be between 1 and 65534" }
        return formatSyncUrl(host, bootstrapPort + 1, path)
    }

    fun transcriptHash(transcript: SyncHandshakeTranscript): String {
        val canonical =
            json.encodeToString(
                SyncHandshakeTranscriptWire(
                    transcript.initiator,
                    transcript.responder,
                    transcript.staticIdentityKeys.sorted(),
                ),
            )
        return sha256Hex("ORIGREAD_SYNC_HANDSHAKE_V1\n$canonical")
    }

    fun sasCode(transcript: SyncHandshakeTranscript): String {
        val digest = transcriptHash(transcript)
        return "${digest.substring(0, 4)}-${digest.substring(4, 8)}-${digest.substring(8, 12)}".uppercase()
    }

    fun deviceFingerprint(staticIdentityKeySpkiBase64: String): String =
        sha256Hex(decodeBase64(staticIdentityKeySpkiBase64))
            .chunked(4)
            .take(8)
            .joinToString(":")
            .uppercase()

    fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }

    fun sha256Hex(value: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value)
            .joinToString("") { byte -> "%02x".format(byte) }

    internal fun encodeBase64(bytes: ByteArray): String = java.util.Base64.getEncoder().encodeToString(bytes)

    /** 对齐 Android Base64.DEFAULT 对既有带换行密钥的兼容行为。 */
    internal fun decodeBase64(base64: String): ByteArray =
        java.util.Base64.getDecoder().decode(base64.filterNot(Char::isWhitespace))
}
