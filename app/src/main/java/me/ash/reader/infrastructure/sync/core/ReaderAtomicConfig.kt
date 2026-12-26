package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.ash.reader.infrastructure.rsshub.RssHubInstance
import me.ash.reader.infrastructure.rsshub.RssHubSettings
import me.ash.reader.infrastructure.rsshub.RssHubSettingsRepository
import me.ash.reader.infrastructure.sync.identity.SyncCanonicalIdentity
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** 两种用户规则都是原子对象，保持原有仓库序列化和替换语义。 */
internal class ReaderRuleSet<T>(
    private val serializer: KSerializer<T>,
    private val id: (T) -> String,
    private val read: () -> List<T>,
    private val replace: (List<T>) -> Int,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** 仓库快照只读一次，既供首次覆盖前取旧值，也供最终替换。 */
    fun snapshot() = Snapshot(read())

    inner class Snapshot(private val rules: List<T>) {
        fun baseline(localId: String): JsonElement? =
            rules.find { id(it) == localId }?.let { json.encodeToJsonElement(serializer, it) }

        /** 使用胜者的真实规则 ID 确认映射，不能把其他规则写到当前身份。 */
        suspend fun project(value: JsonElement, bind: suspend (String) -> Unit) {
            val rule = try {
                json.decodeFromJsonElement(serializer, value)
            } catch (invalid: IllegalArgumentException) {
                // 规则版本不兼容时保留待处理操作，不把错误内容写入配置。
                throw SyncApplyDeferredException("Invalid CONFIG rule payload: ${invalid.message}")
            }
            val localId = id(rule)
            bind(localId)
            replace(rules.filterNot { id(it) == localId } + rule)
        }

        fun delete(localId: String) = replace(rules.filterNot { id(it) == localId })
    }
}

/** RSSHub 的实例集合是单个原子设置，旧版缺失项仍按原协议默认值解释。 */
internal class ReaderRssSettings(private val repository: RssHubSettingsRepository) {
    private val json = Json { encodeDefaults = true }

    fun baseline(): JsonElement = json.encodeToJsonElement(repository.current())

    /** 不接受错误类型来代替原有开关，只有缺键才使用既有默认。 */
    fun project(value: JsonElement) {
        val root = value.jsonObject
        val enabled = root["enabled"]?.jsonPrimitive?.boolean ?: true
        val instances = root["instances"]?.jsonArray?.map { instance(it.jsonObject) }.orEmpty()
        repository.replaceSyncSettings(RssHubSettings(enabled, instances))
    }

    /** wire 中旧实例缺少 builtIn 时默认为非内置，与本机新实例的默认值不同。 */
    private fun instance(item: JsonObject) = RssHubInstance(
        id = requireNotNull(item.getValue("id").jsonPrimitive.contentOrNull),
        url = requireNotNull(item.getValue("url").jsonPrimitive.contentOrNull),
        location = item["location"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        maintainer = item["maintainer"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        enabled = item["enabled"]?.jsonPrimitive?.boolean ?: true,
        builtIn = item["builtIn"]?.jsonPrimitive?.boolean ?: false,
    )
}

/** 原子配置只允许写本身的固定字段，撤销重放同样核对该身份。 */
internal class ReaderAtomicConfig(
    val entity: ReaderEntityKey,
    val previous: SyncIdentityMappingEntity?,
    private val identities: ReaderIdentityRows,
) {
    /** 配置 localId 是规则 ID、固定设置键或父 Feed 的 syncId。 */
    suspend fun bind(localId: String) {
        requireIdentity(localId)
        identities.bind(entity, previous, localId)
    }

    /** 即使父引用已过期，配置也必须确实指向签名所述实体。 */
    fun requireIdentity(localId: String) {
        val type = checkNotNull(SyncEntityType.fromWireName(entity.type))
        check(entity.id == SyncCanonicalIdentity.configRuleSyncId(type, localId)) { "CONFIG identity mismatch: ${entity.type}" }
        check(previous == null || previous.localId == localId) { "CONFIG mapping localId mismatch: ${entity.type}" }
    }

    /** 复活的配置没有当前代次的旧值，不能借上一代建立回滚基线。 */
    fun currentId(): String? = previous?.takeIf { it.generation == entity.generation }?.localId

    /** 每个原子对象只裁决一个寄存器。 */
    fun field(): String = when (entity.type) {
        "website_rule", "json_rule" -> "rule"
        "rsshub_settings" -> "settings"
        "website_parse_preference" -> "preference"
        "rsshub_subscription_source" -> "source"
        else -> throw SyncApplyDeferredException("Unknown CONFIG type ${entity.type}")
    }
}
