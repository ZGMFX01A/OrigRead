package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonPrimitive

/** 普通投影、撤销及快照核销共用业务字段边界；只接受当前产品能够实际写入的规范字段。 */
internal object ReaderProjectionFields {
    /** 正文 Blob 通过单独的持有者投影处理，不在元数据白名单内。 */
    private val ARTICLE_FIELDS = setOf("feedSyncId", "feedGeneration", "title", "url", "author", "publishedAt",
        "description", "contentHtml", "imageUrl", "isUnread", "isStarred", "isReadLater")

    /** Feed 可投影的协议字段，旧版名称在载荷边界归一。 */
    private val FEED_FIELDS = setOf("name", "url", "icon", "sourceType", "isNotification", "isFullContent", "isBrowser",
        "groupSyncId", "groupGeneration")

    /** 过滤规则投影范围。 */
    val FILTER_FIELDS = setOf("keyword", "feedName", "type", "enabled", "feedSyncId", "feedGeneration")

    /** 分组只有名称可同步，不能把未知字段写成一次成功的改名。 */
    fun group(changes: Map<String, JsonElement>) {
        require(changes.keys == setOf("name")) { "Group payload requires only the name field" }
        require(changes.getValue("name").jsonPrimitive.isString) { "Group name must be a string" }
    }

    /** 不支持的字段或孤立代次不能写成已成功应用。 */
    fun feed(changes: Map<String, JsonElement>) {
        val unknown = changes.keys.firstOrNull { it !in FEED_FIELDS }
        if (unknown != null) throw SyncApplyDeferredException("Feed field projection unavailable: $unknown")
        if ("groupGeneration" in changes && "groupSyncId" !in changes) {
            throw SyncApplyDeferredException("Feed groupGeneration requires groupSyncId")
        }
        changes["icon"].feedIcon(null)
    }

    /** 未支持的变更必须保留待办，不得只更新版本寄存器。 */
    fun article(changes: Map<String, JsonElement>) {
        val unknown = changes.keys.firstOrNull { it !in ARTICLE_FIELDS }
        if (unknown != null) throw SyncApplyDeferredException("Article field projection unavailable: $unknown")
        if ("feedGeneration" in changes && "feedSyncId" !in changes) {
            throw SyncApplyDeferredException("Article feedGeneration requires feedSyncId")
        }
    }

    /** 陌生字段交由兼容客户端处理。 */
    fun filter(changes: Map<String, JsonElement>) {
        val generation = changes["feedGeneration"].readerGeneration("feedGeneration")
        val parent = changes["feedSyncId"]
        if (generation != null && (parent == null || parent == JsonNull)) {
            throw SyncApplyDeferredException("Filter rule feedGeneration requires feedSyncId")
        }
        val unknown = changes.keys.firstOrNull { it !in FILTER_FIELDS }
        if (unknown != null) throw SyncApplyDeferredException("Unsupported filter field $unknown")
    }

    /** 每个原子对象只裁决一个寄存器。 */
    fun atomic(type: String): String = when (type) {
        "website_rule", "json_rule" -> "rule"
        "rsshub_settings" -> "settings"
        "website_parse_preference" -> "preference"
        "rsshub_subscription_source" -> "source"
        else -> throw SyncApplyDeferredException("Unknown CONFIG type $type")
    }
}
