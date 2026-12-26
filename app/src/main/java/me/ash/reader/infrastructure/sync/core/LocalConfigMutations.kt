package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.filter.ArticleFilterRule
import me.ash.reader.infrastructure.json.JsonRule
import me.ash.reader.infrastructure.rsshub.RssHubSettings
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity
import me.ash.reader.infrastructure.website.WebsiteParsePreferenceUserSyncState
import me.ash.reader.infrastructure.website.WebsiteRule

/** 文件型配置在 Room 回滚之后按前像恢复；数据库型配置自动回滚，不重复调用写入口。 */
data class LocalConfigStore<V>(val read: () -> V, val replace: (V) -> Unit)
data class LocalFeedConfigStore<V>(
    val feedIds: Set<String>,
    val read: () -> Map<String, V?>,
    val replace: (Map<String, V?>) -> Unit,
) {
    /** 保留显式空值供失败恢复；批量读取不能漏掉修改前没有配置的来源。 */
    internal fun scoped(ids: Set<String>) = LocalConfigStore(
        read = { val values = read(); ids.associateWith(values::get) }, replace = replace,
    )
}

internal typealias ConfigValues = Map<String, JsonElement>
internal data class ConfigDelta(val type: SyncEntityType, val before: ConfigValues, val after: ConfigValues)
internal data class ConfigEdits(
    val type: SyncEntityType, val changed: ConfigValues, val removed: Set<String>, val created: Set<String>,
)

/** 原子配置使用产品持久层的共享字段；默认字段与空值必须按同一规则参与对账。 */
internal object LocalConfigValues {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    fun websites(rules: List<WebsiteRule>): ConfigValues = rules.associate { it.id to json.encodeToJsonElement(it) }
    fun jsonRules(rules: List<JsonRule>): ConfigValues = rules.associate { it.id to json.encodeToJsonElement(it) }
    fun settings(value: RssHubSettings): ConfigValues = mapOf("rsshub-settings" to json.encodeToJsonElement(value))

    /** 回放允许省略规则默认值；按与产品仓库相同的类型重新编码，避免无编辑时回声。 */
    fun projectedRule(type: SyncEntityType, value: JsonElement): JsonElement = when (type) {
        SyncEntityType.WEBSITE_RULE -> json.encodeToJsonElement(json.decodeFromJsonElement(WebsiteRule.serializer(), value))
        SyncEntityType.JSON_RULE -> json.encodeToJsonElement(json.decodeFromJsonElement(JsonRule.serializer(), value))
        SyncEntityType.RSSHUB_SETTINGS -> value
        else -> error("Unexpected atomic CONFIG type: $type")
    }

    /** 只编码用户选择，自动探测历史及 RSSHub 本机实例健康信息不可同步。 */
    fun preference(state: WebsiteParsePreferenceUserSyncState): JsonObject? =
        state.takeUnless { it.isDefault() }?.let {
            buildJsonObject {
                put("dynamicRenderingEnabled", it.dynamicRenderingEnabled)
                put("preferredRuleId", JsonPrimitive(it.preferredRuleId))
                put("preferredRuleName", JsonPrimitive(it.preferredRuleName))
            }
        }

    fun source(url: String): JsonObject? =
        url.trim().takeIf { it.isNotEmpty() }?.let { buildJsonObject { put("sourceUrl", it) } }

    /** 按正式投影还原稀疏偏好。显式缺席和产品层的默认偏好都不构成新修改。 */
    fun projected(type: SyncEntityType, value: JsonObject): JsonObject? {
        if (value["__syncAbsent"]?.jsonPrimitive?.boolean == true) return null
        if (type == SyncEntityType.RSSHUB_SUBSCRIPTION_SOURCE) {
            return requireNotNull(source(requireNotNull(value.getValue("sourceUrl").jsonPrimitive.contentOrNull)))
        }
        return preference(WebsiteParsePreferenceUserSyncState(
            dynamicRenderingEnabled = value["dynamicRenderingEnabled"]?.jsonPrimitive?.boolean ?: false,
            preferredRuleId = value["preferredRuleId"]?.jsonPrimitive?.contentOrNull,
            preferredRuleName = value["preferredRuleName"]?.jsonPrimitive?.contentOrNull,
        ))
    }

    /** 物理行和逻辑父 ID 分开处理，比较用业务值，提交时再写入该身份的原始父引用。 */
    fun attached(parent: SyncIdentityMappingEntity, value: JsonObject): JsonObject = buildJsonObject {
        put("feedSyncId", parent.syncId)
        put("feedGeneration", parent.generation)
        value.forEach { (name, field) -> put(name, field) }
    }
}

/** 真实编辑与崩溃后对账共同生成 CONFIG 变更；规则使用独立身份，其他配置沿用确定性 ID。 */
class LocalConfigMutations @Inject constructor(private val identities: LocalMutationIdentities) {
    /** 仅为确实变化的实体查映射和墓碑；重新创建时才允许更新代次。 */
    internal suspend fun changes(space: String, delta: ConfigDelta): List<LocalMutation> {
        val (type, before, after) = delta
        val changed = after.filter { (id, value) -> before[id] != value }
        val removed = before.keys - after.keys
        return publish(space, ConfigEdits(type, changed, removed, changed.keys - before.keys))
    }

    /** 编辑和删除共享一次身份查询，未变化的规则不参与写入。 */
    internal suspend fun publish(space: String, edits: ConfigEdits): List<LocalMutation> {
        val (type, changed, removed, created) = edits
        if (changed.isEmpty() && removed.isEmpty()) return emptyList()
        val filter = type == SyncEntityType.FILTER_RULE
        val input = LocalMutationIdentities.Input(type = type, localIds = changed.keys + removed,
            revived = created, deterministic = !filter)
        val owners = identities.resolve(space, input).rows
        return changed.map { (id, value) ->
            val fields = if (filter) value.jsonObject else buildJsonObject { put(ReaderProjectionFields.atomic(type.wireName), value) }
            LocalMutation(owners.getValue(id).localKey(), SyncReplicationLane.CONFIG, SyncMutationType.UPSERT, fields)
        } + removed.map { LocalMutation(owners.getValue(it).localKey(), SyncReplicationLane.CONFIG, SyncMutationType.GLOBAL_DELETE) }
    }

    /** 只在新增或编辑规则时解析来源；删除旧规则不要求被删除的 Feed 仍有业务行。 */
    internal suspend fun filters(space: String, before: List<ArticleFilterRule>, after: List<ArticleFilterRule>): List<LocalMutation> {
        val previous = before.associateBy { it.id }
        val changed = after.filter { it != previous[it.id] }
        val feeds = identities.feeds(space, changed.mapNotNull { it.feedId }.toSet())
        val removed = previous.keys - after.map { it.id }.toSet()
        val updated = changed.associate { rule ->
            val feed = rule.feedId?.let { checkNotNull(feeds[it]) { "Filter rule ${rule.id} references an unmapped Feed" } }
            rule.id to buildJsonObject {
                put("keyword", rule.keyword)
                put("feedSyncId", JsonPrimitive(feed?.syncId))
                put("feedGeneration", JsonPrimitive(feed?.generation))
                put("feedName", JsonPrimitive(rule.feedName))
                put("type", rule.type.name)
                put("enabled", rule.enabled)
            }
        }
        return publish(space, ConfigEdits(SyncEntityType.FILTER_RULE, updated, removed, updated.keys - previous.keys))
    }
}
