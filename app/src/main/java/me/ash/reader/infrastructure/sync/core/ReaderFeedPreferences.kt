package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.rsshub.RssHubSubscriptionRepository
import me.ash.reader.infrastructure.website.WebsiteParsePreferenceRepository
import me.ash.reader.infrastructure.website.WebsiteParsePreferenceUserSyncState

/** 解析偏好和 RSSHub 来源使用相同的父身份、代次和显式缺席语义。 */
internal class ReaderFeedPreferences(
    private val identities: ReaderIdentityRows,
    private val preferences: WebsiteParsePreferenceRepository,
    private val subscriptions: RssHubSubscriptionRepository,
) {
    /** 通过原订阅映射获取业务旧值；不存在与空偏好对象必须能区分。 */
    suspend fun baseline(config: ReaderAtomicConfig): JsonObject? {
        val id = config.currentId() ?: return null
        val feed = identities.direct(ReaderEntityKey(config.entity.space, "feed", id, 0L)) ?: return null
        return buildJsonObject {
            put("feedSyncId", feed.syncId)
            put("feedGeneration", feed.generation)
            if (config.field() == "preference") {
                val state = preferences.getUserSyncState(feed.localId)
                if (state == null) put("__syncAbsent", true) else {
                    put("dynamicRenderingEnabled", state.dynamicRenderingEnabled)
                    put("preferredRuleId", JsonPrimitive(state.preferredRuleId))
                    put("preferredRuleName", JsonPrimitive(state.preferredRuleName))
                }
            } else {
                val source = subscriptions.sourceUrl(feed.localId)
                if (source == null) put("__syncAbsent", true) else put("sourceUrl", source)
            }
        }
    }

    /** 只有同一父代次才能写本机订阅。被删除或已复活的父引用不得污染新订阅。 */
    suspend fun project(config: ReaderAtomicConfig, value: JsonElement) {
        val payload = value.jsonObject
        val id = payload["feedSyncId"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
            ?: throw SyncApplyDeferredException("CONFIG payload has no feedSyncId")
        val generation = payload["feedGeneration"].readerGeneration("feedGeneration")
        config.requireIdentity(id)
        val space = config.entity.space
        val row = identities.feed(space, ReaderParent(id, generation), identities.account(space)) ?: return
        identities.bind(config.entity, config.previous, id)
        val state = payload.takeUnless { it["__syncAbsent"]?.jsonPrimitive?.boolean == true }
        write(row.feed.id, config.field(), state)
    }

    /** 删除旧配置只清理它绑定的订阅。 */
    suspend fun delete(config: ReaderAtomicConfig) {
        val id = config.previous?.localId ?: return
        val feed = identities.direct(ReaderEntityKey(config.entity.space, "feed", id, 0L)) ?: return
        write(feed.localId, config.field(), null)
    }

    /** 应用、撤销与删除最终都使用产品仓库的同一个写入口。 */
    private fun write(localId: String, field: String, state: JsonObject?) {
        if (field == "preference") {
            preferences.applyUserSyncState(localId, state?.let {
                WebsiteParsePreferenceUserSyncState(
                    dynamicRenderingEnabled = it["dynamicRenderingEnabled"]?.jsonPrimitive?.boolean ?: false,
                    preferredRuleId = it["preferredRuleId"]?.jsonPrimitive?.contentOrNull,
                    preferredRuleName = it["preferredRuleName"]?.jsonPrimitive?.contentOrNull,
                )
            })
        } else {
            val source = state?.let {
                it["sourceUrl"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotBlank)
                    ?: throw SyncApplyDeferredException("RSSHub subscription source payload has no sourceUrl")
            }
            subscriptions.replaceSyncSource(localId, source)
        }
    }
}
