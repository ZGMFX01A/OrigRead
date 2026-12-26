package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 响应签名覆盖原始字节。只有这里负责将 JSON 转为传输字节，禁止二次编码或 toString 降级。 */
internal data class LanHttpResponse(
    val status: Int,
    val contentType: String,
    val bodyBytes: ByteArray,
    val extraHeaders: Map<String, String> = emptyMap(),
) {
    constructor(status: Int, contentType: String, body: String) : this(status, contentType, body.toByteArray(Charsets.UTF_8))
}

@Serializable
internal data class LanHttpError(val error: String, val message: String)

/** 沿用两端现有线格式，始终发送约定的默认字段和显式 null。 */
internal val lanWire = Json { encodeDefaults = true; ignoreUnknownKeys = true; explicitNulls = true }

/** 用调用点的实际协议类型选择序列化器。 */
internal inline fun <reified T> lanJson(status: Int, value: T): LanHttpResponse =
    LanHttpResponse(status, "application/json; charset=utf-8", lanWire.encodeToString(value))
