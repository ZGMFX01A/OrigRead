package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** 凭据无法安全拆分时暂停配置导出，本机业务值和冻结 Outbox 原样保留。 */
object SyncConfigExport {
    /** 来源配置域；文章/工具内容仍按普通数据处理。 */
    internal val CONFIG_TYPES = setOf("feed", "json_rule", "website_rule", "rsshub_settings", "rsshub_subscription_source", "website_parse_preference", "filter_rule")
    /** 认证参数名固定且两端一致；从不删业务 query 后伪装同一来源。 */
    private val SECRET_KEYS = setOf("apikey", "apitoken", "accesskey", "accesstoken", "refreshtoken", "token", "password", "passwd", "secret", "clientsecret", "authorization", "cookie", "key", "code")
    /** 只检查产品协议承载 URL 的字段。 */
    private val URL_FIELDS = setOf("url", "endpoint", "sourceUrl", "originalInput", "preferredInstance", "automaticUrlPattern")
    /** JSON 规则允许输出的正式字段，不把未知扩展夹带到远端。 */
    private val JSON_RULE_FIELDS = setOf("id", "name", "version", "enabled", "hosts", "sourceKind", "endpoint", "itemsPath", "titlePath", "linkPath", "datePath", "authorPath", "descriptionPath", "contentPath", "imagePath", "idPath", "dateFormat", "maxItems")

    /** 发送原签名信封前核实历史配置。不能删掉字段后把不同载荷套在旧签名上。 */
    internal fun envelope(operation: SyncOperationEntity): SyncOperationEnvelope {
        checkSigned(operation.entityType, operation.operationType, operation.payloadJson)
        return SyncOperationWireCodec.toWire(operation)
    }

    /** 复核历史信封时，配置解析失败也不能在错误响应里回显原始地址。 */
    internal fun checkSigned(type: String, operation: String, payload: String) {
        if (type !in CONFIG_TYPES) return
        val value = try {
            Json.parseToJsonElement(payload)
        } catch (_: SerializationException) {
            // Kotlin 序列化错误可能包含输入片段，只向调用方暴露配置损坏的原因。
            error("CONFIG_INVALID: invalid configuration JSON")
        }
        checkOperation(type, operation, value)
    }

    /** FIELD_SET 的 value 属于 field 指定的业务键，不能只按 JSON 外层的 value 检查地址。 */
    internal fun checkOperation(type: String, operation: String, payload: JsonElement) {
        if (type !in CONFIG_TYPES) return
        walk(payload, type, "")
        if (operation != SyncMutationType.FIELD_SET.name) return
        val fields = payload as? JsonObject ?: error("CONFIG_INVALID: FIELD_SET must be an object")
        val name = fields["field"] as? JsonPrimitive
        check(name != null && name.isString && name.content.isNotBlank()) { "CONFIG_INVALID: FIELD_SET field is missing" }
        val value = fields["value"] ?: error("CONFIG_INVALID: FIELD_SET value is missing")
        walk(JsonObject(mapOf(name.content to value)), type, "")
    }

    /** 检查只发生在构建/导出边界，不能影响本机保存或修改历史签名材料。 */
    fun requireExportable(type: String, value: JsonElement) {
        if (type in CONFIG_TYPES) walk(value, type, "")
    }

    /** 错误只包含字段名，日志不输出完整含密钥地址。 */
    private fun walk(value: JsonElement, type: String, field: String) {
        when (value) {
            is JsonArray -> value.forEach { walk(it, type, field) }
            is JsonObject -> value.forEach { (key, child) ->
                checkField(key, child)
                if (type == "json_rule" && field == "rule" && key !in JSON_RULE_FIELDS) blocked(field)
                walk(child, type, key)
            }
            is JsonPrimitive -> if (value.isString && field in URL_FIELDS && value.content.isNotBlank()) checkUrl(value.content, field)
        }
    }

    /** 空值表示未绑定；拒绝非空凭据时只引用规范化的字段名。 */
    private fun checkField(key: String, value: JsonElement) {
        val name = normalize(key)
        if (name in SECRET_KEYS && value != JsonNull && value != JsonPrimitive("")) blocked(name)
    }

    /** 相对 endpoint 仅借固定基址识别 query，永不改写原始 URL。 */
    private fun checkUrl(value: String, field: String) {
        val parsed = value.toHttpUrlOrNull() ?: requireNotNull("https://sync-config.invalid/".toHttpUrlOrNull()?.resolve(value)) {
            "CONFIG_INVALID: invalid URL field $field"
        }
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) blocked(field)
        parsed.queryParameterNames.forEach { key ->
            if (normalize(key) in SECRET_KEYS && parsed.queryParameterValues(key).any { !it.isNullOrEmpty() }) blocked(field)
        }
    }

    private fun normalize(value: String): String = value.lowercase().replace("-", "").replace("_", "")
    private fun blocked(field: String): Nothing = error("CREDENTIAL_REQUIRED: $field 含本机认证信息，配置导出已暂停；请先在本机拆分凭据绑定")
}
