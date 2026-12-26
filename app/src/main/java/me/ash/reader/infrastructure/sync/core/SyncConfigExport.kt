package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.ash.reader.infrastructure.rsshub.RssHubInputParser
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** 捕获方据此识别无法从原始冻结配置继续导出的错误，不依赖消息文本或误判其他存储失败。 */
internal sealed interface SyncConfigExportFailure {
    /** 既有签名配置损坏或仍含本机凭据，保留原有状态异常语义。 */
    class Refused(message: String) : IllegalStateException(message), SyncConfigExportFailure

    /** 无法解析的地址仍按参数错误报告，不回显输入地址。 */
    class InvalidUrl(field: String) : IllegalArgumentException("CONFIG_INVALID: invalid URL field $field"), SyncConfigExportFailure
}

/** 凭据无法安全拆分时暂停配置导出，本机业务值和冻结 Outbox 原样保留。 */
object SyncConfigExport {
    /** 来源配置域；文章/工具内容仍按普通数据处理。 */
    internal val CONFIG_TYPES = setOf("feed", "json_rule", "website_rule", "rsshub_settings", "rsshub_subscription_source", "website_parse_preference", "filter_rule")
    /** 历史快照的来源配置只出现在这两个域，不扫描正文和 AI 记录。 */
    internal val CONFIG_LANES: Set<String> = CONFIG_TYPES.map(SyncSnapshotRecordLane::entityLane).toSet()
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
        checkOperation(type, operation, parse(payload))
    }

    /** 旧库既可能内嵌签名来源，也可能通过来源池还原完整操作。检查原载荷而非它证明的单个字段。 */
    internal fun checkSource(source: JsonObject) {
        checkSigned(source.getValue("entityType").jsonPrimitive.content,
            source.getValue("operationType").jsonPrimitive.content, source.getValue("payloadJson").jsonPrimitive.content)
    }

    /** 分页旧值、回滚前值和当前值共用同一字段格式；来源可能另含已不再投影的配置。 */
    internal fun checkVersion(value: JsonObject) {
        checkCandidate(value.getValue("entityType").jsonPrimitive.content,
            value.getValue("fieldId").jsonPrimitive.content, value.getValue("valueJson").jsonPrimitive.content)
        value["sourceOperation"]?.takeUnless { it == JsonNull }?.let { checkSource(it.jsonObject) }
    }

    /** valueJson 单独存储时已经失去外层字段名，必须按原键还原才能识别 URL 和规则。 */
    internal fun checkCandidate(type: String, field: String, valueJson: String) {
        if (type !in CONFIG_TYPES) return
        requireExportable(type, JsonObject(mapOf(field to parse(valueJson))))
    }

    /** 解析配置时不能将序列化器附带的 URL 或凭据片段传入同步日志。 */
    internal fun parse(raw: String): JsonElement = try {
        Json.parseToJsonElement(raw)
    } catch (_: SerializationException) {
        // 历史配置损坏时中止导出，不回显输入，也不尝试改写原始签名材料。
        throw SyncConfigExportFailure.Refused("CONFIG_INVALID: invalid configuration JSON")
    }

    /** FIELD_SET 的 value 属于 field 指定的业务键，不能只按 JSON 外层的 value 检查地址。 */
    internal fun checkOperation(type: String, operation: String, payload: JsonElement) {
        if (type !in CONFIG_TYPES) return
        walk(payload, type, "")
        if (operation != SyncMutationType.FIELD_SET.name) return
        val fields = payload as? JsonObject ?: throw SyncConfigExportFailure.Refused("CONFIG_INVALID: FIELD_SET must be an object")
        val name = fields["field"] as? JsonPrimitive
        if (name == null || !name.isString || name.content.isBlank()) {
            throw SyncConfigExportFailure.Refused("CONFIG_INVALID: FIELD_SET field is missing")
        }
        val value = fields["value"] ?: throw SyncConfigExportFailure.Refused("CONFIG_INVALID: FIELD_SET value is missing")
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

    /** 逻辑路由与相对 endpoint 仅借固定基址识别 query，绝不替换签名中的原始 URL。 */
    private fun checkUrl(value: String, field: String) {
        val trimmed = value.trim()
        val address = if (trimmed.startsWith("rsshub://", ignoreCase = true)) logicalRoute(trimmed, field) else value
        val parsed = address.toHttpUrlOrNull() ?: "https://sync-config.invalid/".toHttpUrlOrNull()?.resolve(address)
            ?: throw SyncConfigExportFailure.InvalidUrl(field)
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) blocked(field)
        parsed.queryParameterNames.forEach { key ->
            if (normalize(key) in SECRET_KEYS && parsed.queryParameterValues(key).any { !it.isNullOrEmpty() }) blocked(field)
        }
    }

    /** 产品解析器会把 host 转成首个路径段，须在此之前识别原始 authority 中的用户信息。 */
    private fun logicalRoute(value: String, field: String): String {
        val authority = value.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
        if ('@' in authority) blocked(field)
        return RssHubInputParser.parseExplicit(value)?.routePath ?: throw SyncConfigExportFailure.InvalidUrl(field)
    }

    private fun normalize(value: String): String = value.lowercase().replace("-", "").replace("_", "")
    /** 同步错误只标出被拒绝的字段，凭据和业务地址都保留在本机。 */
    private fun blocked(field: String): Nothing =
        throw SyncConfigExportFailure.Refused("CREDENTIAL_REQUIRED: $field 含本机认证信息，配置导出已暂停；请先在本机拆分凭据绑定")
}
