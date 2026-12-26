package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.filter.ArticleFilterRepository
import me.ash.reader.infrastructure.filter.ArticleFilterRule
import me.ash.reader.infrastructure.filter.ArticleFilterRuleType
import me.ash.reader.infrastructure.json.JsonRule
import me.ash.reader.infrastructure.json.JsonRuleRepository
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.website.WebsiteRule
import me.ash.reader.infrastructure.website.WebsiteRuleRepository

/** 过滤、网站及 JSON 规则使用整表替换；过滤规则的本地 ID 独立于远端同步键。 */
class SyncLegacyRuleStore @Inject constructor(
    internal val filters: ArticleFilterRepository,
    private val websites: WebsiteRuleRepository,
    private val jsonRules: JsonRuleRepository,
) {
    private val json = legacySnapshotJson

    /** 即使列表为空也要替换原有规则，不能将空集合解释为未同步。 */
    internal suspend fun restore(rows: Map<SyncEntityType, List<LegacyConfigRecord>>, parents: LegacyConfigParents) {
        filters.replaceRules(rows[SyncEntityType.FILTER_RULE].orEmpty().map { filter(it, parents) })
        websites.replaceSyncRules(rows[SyncEntityType.WEBSITE_RULE].orEmpty().map { row ->
            val rule = rule<WebsiteRule>(row)
            row.bind(parents.identities, rule.id)
            rule
        })
        jsonRules.replaceSyncRules(rows[SyncEntityType.JSON_RULE].orEmpty().map { row ->
            val rule = rule<JsonRule>(row)
            row.bind(parents.identities, rule.id)
            rule
        })
    }

    /** 原子规则不允许拆开恢复子字段，解码错误指向原配置身份。 */
    private inline fun <reified T> rule(row: LegacyConfigRecord): T {
        val payload = row.fields["rule"] ?: throw SnapshotCorruptedError("CONFIG ${row.type.wireName} has no rule field")
        return runCatching { json.decodeFromJsonElement<T>(payload) }.getOrElse {
            throw SnapshotCorruptedError("CONFIG ${row.type.wireName}/${row.id} payload is invalid: ${it.message}")
        }
    }

    /** 过滤规则允许无父绑定，但不能只有代次没有父 ID。 */
    private suspend fun filter(row: LegacyConfigRecord, parents: LegacyConfigParents): ArticleFilterRule {
        val key = LegacyInstallIdentities.Key(row.type, row.id)
        val mapping = parents.identities.bind(key, row.generation) { LegacyInstallIdentities.Local() }
        val fields = row.fields
        val parent = fields.stringValue("feedSyncId")
        val generation = fields.longValue("feedGeneration")
        if (parent == null && generation != null) {
            throw SnapshotCorruptedError("CONFIG filter rule ${row.id} has feedGeneration without feedSyncId")
        }
        val feed = parent?.let { parents.require(it, generation, "CONFIG filter rule ${row.id}") }
        val type = runCatching {
            ArticleFilterRuleType.valueOf(fields.stringValue("type") ?: ArticleFilterRuleType.KEYWORD.name)
        }.getOrElse { throw SnapshotCorruptedError("CONFIG filter rule has invalid type") }
        return ArticleFilterRule(
            id = mapping.localId,
            keyword = fields.stringValue("keyword") ?: throw SnapshotCorruptedError("CONFIG filter rule ${row.id} has no keyword"),
            feedId = feed, feedName = fields.stringValue("feedName"), type = type,
            enabled = fields["enabled"]?.jsonPrimitive?.booleanOrNull ?: true,
        )
    }

    /** 胶囊保留原规则排序与显式 null，以本机 Feed 映射写出父键和代次。 */
    internal fun capture(index: LegacyRecoveryIdentities): List<JsonObject> = buildList {
        filters.getAll().sortedBy { it.id }.forEach { rule ->
            val feed = rule.feedId?.let { index.requireFeed(it) }
            add(index.config(SyncEntityType.FILTER_RULE, rule.id, buildJsonObject {
                put("keyword", rule.keyword)
                put("feedSyncId", feed?.syncId)
                put("feedGeneration", feed?.generation)
                put("feedName", rule.feedName)
                put("type", rule.type.name)
                put("enabled", rule.enabled)
            }))
        }
        websites.listSyncRules().sortedBy(WebsiteRule::id).forEach { rule ->
            add(index.config(SyncEntityType.WEBSITE_RULE, rule.id, buildJsonObject { put("rule", json.encodeToJsonElement(rule)) }))
        }
        jsonRules.listSyncRules().sortedBy(JsonRule::id).forEach { rule ->
            add(index.config(SyncEntityType.JSON_RULE, rule.id, buildJsonObject { put("rule", json.encodeToJsonElement(rule)) }))
        }
    }
}
