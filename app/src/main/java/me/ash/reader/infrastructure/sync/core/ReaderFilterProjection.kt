package me.ash.reader.infrastructure.sync.core

import java.util.UUID
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.filter.ArticleFilterRepository
import me.ash.reader.infrastructure.filter.ArticleFilterRule
import me.ash.reader.infrastructure.filter.ArticleFilterRuleType
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** 过滤规则按字段合并；显式清除订阅限制与本次未编辑订阅不是同一件事。 */
internal class ReaderFilterProjection(
    private val database: AndroidDatabase,
    private val rules: ArticleFilterRepository,
    private val identities: ReaderIdentityRows,
    private val registers: ReaderFieldRegisters,
) {
    /** 延续既有本机规则 ID 的确定性生成方式。 */
    suspend fun apply(operation: SyncOperationEntity, previous: SyncIdentityMappingEntity?) {
        val entity = ReaderEntityKey(operation)
        val localId = previous?.localId ?: UUID.nameUUIDFromBytes("filter:${entity.space}:${entity.id}".toByteArray()).toString()
        val changes = operation.readerFields()
        requireSupported(changes)
        val existing = rules.getAll().find { it.id == localId }
        val feed = existing?.feedId?.takeIf { "feedSyncId" in changes || "feedGeneration" in changes }?.let {
            database.syncIdentityMappingDao().findByLocalId(entity.space, "feed", it)
        }
        val patch = registers.merge(operation, changes) { field -> existing?.let { baseline(it, field, feed) } }
        identities.bind(entity, previous, localId)
        val resolved = if (existing == null && previous?.generation == entity.generation) {
            registers.complete(patch, FILTER_FIELDS)
        } else patch
        project(resolved, localId, existing)
    }

    /** 只回写被撤销字段；代次是父链接证据，不单独产生业务变更。 */
    suspend fun restore(patch: ReaderPatch, localId: String) {
        if ("feedGeneration" in patch.values) return
        requireSupported(patch.values)
        val existing = rules.getAll().find { it.id == localId }
            ?: throw SyncRebaseUnsafeException("REBASE_UNSAFE: missing FilterRule")
        project(patch, localId, existing)
    }

    /** 父引用过期时删除规则，不能让它错误地成为全局规则。 */
    private suspend fun project(patch: ReaderPatch, localId: String, previous: ArticleFilterRule?) {
        val feedId = when (patch.values["feedSyncId"]) {
            null -> previous?.feedId
            JsonNull -> null
            else -> resolveFeed(patch) ?: run {
                previous?.let(rules::delete)
                return
            }
        }
        val keyword = patch.text("keyword") ?: previous?.keyword ?: throw SyncApplyDeferredException("Missing filter rule keyword")
        val rule = ArticleFilterRule(
            id = localId, keyword = keyword, feedId = feedId,
            feedName = patch.nullable("feedName", previous?.feedName),
            type = patch.text("type")?.let(ArticleFilterRuleType::valueOf) ?: previous?.type ?: ArticleFilterRuleType.KEYWORD,
            enabled = patch.flag("enabled") ?: previous?.enabled ?: true,
        )
        rules.upsert(rule)
    }

    /** 只在规则依赖具体订阅时解析本机账号与别名。 */
    private suspend fun resolveFeed(patch: ReaderPatch): String? {
        val space = patch.entity.space
        return identities.feed(space, registers.parent(patch, "feed"), identities.account(space))?.feed?.id
    }

    /** 未绑定订阅时保存 JSON null；已绑定但没有映射的情况不能伪装成全局规则。 */
    private fun baseline(rule: ArticleFilterRule, field: String, parent: SyncIdentityMappingEntity?): JsonElement? = when (field) {
        "keyword" -> JsonPrimitive(rule.keyword)
        "feedName" -> JsonPrimitive(rule.feedName)
        "type" -> JsonPrimitive(rule.type.name)
        "enabled" -> JsonPrimitive(rule.enabled)
        "feedSyncId" -> if (rule.feedId == null) JsonNull else parent?.let { JsonPrimitive(it.syncId) }
        "feedGeneration" -> if (rule.feedId == null) JsonNull else parent?.let { JsonPrimitive(it.generation) }
        else -> error("Unknown filter field $field")
    }

    /** 陌生字段交由兼容客户端处理。 */
    private fun requireSupported(changes: Map<String, JsonElement>) {
        val generation = changes["feedGeneration"].readerGeneration("feedGeneration")
        val parent = changes["feedSyncId"]
        if (generation != null && (parent == null || parent == JsonNull)) {
            throw SyncApplyDeferredException("Filter rule feedGeneration requires feedSyncId")
        }
        val unknown = changes.keys.firstOrNull { it !in FILTER_FIELDS }
        if (unknown != null) throw SyncApplyDeferredException("Unsupported filter field $unknown")
    }

    private companion object {
        /** 过滤规则投影范围。 */
        val FILTER_FIELDS = setOf("keyword", "feedName", "type", "enabled", "feedSyncId", "feedGeneration")
    }
}
