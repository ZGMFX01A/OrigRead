package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.rsshub.RssHubInstance
import me.ash.reader.infrastructure.rsshub.RssHubSettings
import me.ash.reader.infrastructure.rsshub.RssHubSettingsRepository
import me.ash.reader.infrastructure.rsshub.RssHubSubscriptionRepository
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.website.WebsiteParsePreferenceRepository
import me.ash.reader.infrastructure.website.WebsiteParsePreferenceUserSyncState

/** RSSHub 全局设置和按 Feed 挂载的两类配置；缺席项按产品语义清除。 */
class SyncLegacyFeedStore @Inject constructor(
    private val settings: RssHubSettingsRepository,
    internal val sources: RssHubSubscriptionRepository,
    internal val preferences: WebsiteParsePreferenceRepository,
) {
    /** 全局设置必须唯一。两类按 Feed 的配置独立检查重复与缺席。 */
    internal suspend fun restore(rows: Map<SyncEntityType, List<LegacyConfigRecord>>, parents: LegacyConfigParents) {
        val global = rows[SyncEntityType.RSSHUB_SETTINGS]?.singleOrNull()
            ?: throw SnapshotCorruptedError("CONFIG Snapshot must contain exactly one RSSHub settings entity")
        global.bind(parents.identities, "rsshub-settings")
        val value = global.fields["settings"]?.jsonObject
            ?: throw SnapshotCorruptedError("CONFIG RSSHub settings has no settings field")
        settings.replaceSyncSettings(decodeRssHubSettings(value))
        restoreFeeds(rows[SyncEntityType.WEBSITE_PARSE_PREFERENCE].orEmpty(), SyncEntityType.WEBSITE_PARSE_PREFERENCE, parents)
        restoreFeeds(rows[SyncEntityType.RSSHUB_SUBSCRIPTION_SOURCE].orEmpty(), SyncEntityType.RSSHUB_SUBSCRIPTION_SOURCE, parents)
    }

    private data class Setting(val row: LegacyConfigRecord, val parent: String, val value: JsonObject)
    private data class Slot(val key: Pair<String, Long>, val local: String, val setting: Setting)

    /** 分别保留逻辑配置身份，再按父组件投影。另一旧别名缺席时，不能清掉本次已经写入的同一本机行。 */
    private suspend fun restoreFeeds(rows: List<LegacyConfigRecord>, type: SyncEntityType, parents: LegacyConfigParents) {
        val field = if (type == SyncEntityType.WEBSITE_PARSE_PREFERENCE) "preference" else "source"
        val slots = rows.map { slot(it, field, parents) }
        val incoming = slots.mapTo(mutableSetOf()) { it.setting.parent }
        if (incoming.size != slots.size) throw SnapshotCorruptedError("CONFIG Snapshot contains duplicate ${type.wireName}")
        val installed = slots.mapTo(mutableSetOf()) { it.local }
        for (group in slots.groupBy { it.key }.values) {
            val winner = winner(group, field, parents)
            group.map { it.local }.distinct().forEach { local -> apply(type, local, winner) }
        }
        for (id in parents.obsolete(type, incoming, installed)) apply(type, id, null)
    }

    /** 只有确认父代次并解析真实本地行后，才允许该配置参加组件裁决。 */
    private suspend fun slot(row: LegacyConfigRecord, field: String, parents: LegacyConfigParents): Slot {
        val value = row.fields[field]?.jsonObject
            ?: throw SnapshotCorruptedError("CONFIG ${row.type.wireName} has no $field field")
        val id = value.stringValue("feedSyncId")?.takeIf(String::isNotBlank)
            ?: throw SnapshotCorruptedError("CONFIG ${row.type.wireName} has no feedSyncId")
        val generation = value.longValue("feedGeneration")
        row.bind(parents.identities, id)
        val local = parents.require(id, generation, "CONFIG ${row.type.wireName} ${row.id}")
        return Slot(parents.component(id, generation ?: 0L), local, Setting(row, id, value))
    }

    /** 历史单记录可只有实体值；多身份共享时必须有实际候选，不以排序选胜者。 */
    private fun winner(group: List<Slot>, field: String, parents: LegacyConfigParents): JsonObject {
        val candidates = group.flatMap { parents.candidates(it.setting.row, field) }
        if (candidates.isEmpty()) return group.singleOrNull()?.setting?.value
            ?: throw SnapshotCorruptedError("CONFIG Feed alias group lacks field candidates")
        val winner = legacyFieldWinner(candidates)
        val value = legacySnapshotJson.parseToJsonElement(winner.valueJson).jsonObject
        val parent = value.stringValue("feedSyncId")
        val generation = value.longValue("feedGeneration") ?: 0L
        check(generation == group.first().key.second && group.any { it.setting.parent == parent }) {
            "SNAPSHOT_CORRUPTED: CONFIG winner references another Feed generation"
        }
        return value
    }

    /** 显式缺席候选和缺失的真实本地配置都按产品语义清除。 */
    private fun apply(type: SyncEntityType, local: String, value: JsonObject?) {
        val active = value?.takeUnless { it.booleanValue("__syncAbsent") == true }
        if (type == SyncEntityType.WEBSITE_PARSE_PREFERENCE) {
            preferences.applyUserSyncState(local, active?.let(::preferenceState))
        } else sources.replaceSyncSource(local, active?.let(::sourceUrl))
    }

    /** 用户只同步渲染选择，不携带本机解析状态。 */
    private fun preferenceState(value: JsonObject) = WebsiteParsePreferenceUserSyncState(
        dynamicRenderingEnabled = value["dynamicRenderingEnabled"]?.jsonPrimitive?.booleanOrNull ?: false,
        preferredRuleId = value.stringValue("preferredRuleId"),
        preferredRuleName = value.stringValue("preferredRuleName"),
    )

    /** 空来源不能冒充有效订阅地址。 */
    private fun sourceUrl(value: JsonObject) = value["sourceUrl"]?.jsonPrimitive?.content?.trim()?.takeIf(String::isNotBlank)
        ?: throw SnapshotCorruptedError("CONFIG RSSHub subscription source has no sourceUrl")

    /** 保持旧 RSSHub 格式对可选地域、维护者及开关的默认值。 */
    private fun decodeRssHubSettings(root: JsonObject): RssHubSettings {
        val enabled = root["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
        val instances =
            root["instances"]?.jsonArray?.map { value ->
                val item = value.jsonObject
                RssHubInstance(
                    id = item.getValue("id").jsonPrimitive.content,
                    url = item.getValue("url").jsonPrimitive.content,
                    location = item["location"]?.jsonPrimitive?.content.orEmpty(),
                    maintainer = item["maintainer"]?.jsonPrimitive?.content.orEmpty(),
                    enabled = item["enabled"]?.jsonPrimitive?.booleanOrNull ?: true,
                    builtIn = item["builtIn"]?.jsonPrimitive?.booleanOrNull ?: false,
                )
            }.orEmpty()
        return RssHubSettings(enabled = enabled, instances = instances)
    }

    /** 备份时按 Feed 同步键排序，不将本机 ID 写入跨端配置。 */
    internal fun capture(index: LegacyRecoveryIdentities): List<JsonObject> = buildList {
        add(index.config(SyncEntityType.RSSHUB_SETTINGS, "rsshub-settings", buildJsonObject {
            put("settings", legacySnapshotJson.encodeToJsonElement(settings.current()))
        }))
        val ids = index.feeds.keys
        preferences.listUserSyncStates(ids).entries.sortedBy { index.requireFeed(it.key).syncId }.forEach { (id, state) ->
            val feed = index.requireFeed(id)
            val value = buildJsonObject {
                put("feedSyncId", feed.syncId)
                put("feedGeneration", feed.generation)
                put("dynamicRenderingEnabled", state.dynamicRenderingEnabled)
                put("preferredRuleId", state.preferredRuleId)
                put("preferredRuleName", state.preferredRuleName)
            }
            add(index.config(SyncEntityType.WEBSITE_PARSE_PREFERENCE, feed.syncId, buildJsonObject { put("preference", value) }))
        }
        sources.listSyncSources(ids).entries.sortedBy { index.requireFeed(it.key).syncId }.forEach { (id, url) ->
            val feed = index.requireFeed(id)
            val value = buildJsonObject {
                put("feedSyncId", feed.syncId)
                put("feedGeneration", feed.generation)
                put("sourceUrl", url)
            }
            add(index.config(SyncEntityType.RSSHUB_SUBSCRIPTION_SOURCE, feed.syncId, buildJsonObject { put("source", value) }))
        }
    }
}
