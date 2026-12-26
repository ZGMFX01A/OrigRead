package me.ash.reader.infrastructure.rsshub

import android.content.Context
import android.content.SharedPreferences
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.db.SyncConfigPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import me.ash.reader.infrastructure.backup.webdav.ConfigurationChangeNotifier
import org.json.JSONObject

data class RssHubSubscriptionDescriptor(
    val originalInput: String,
    val routePath: String? = null,
    val preferredInstance: String? = null,
    val lastResolvedInstance: String? = null,
    val lastResolvedUrl: String? = null,
)

/**
 * 保存 RSSHub 订阅的 logical route 与当前物理实例。
 * Feed.url 仍保存本轮实际抓取地址；routePath 才是跨实例稳定的订阅身份。
 */
@Singleton
class RssHubSubscriptionRepository private constructor(
    private val settingsRepository: RssHubSettingsRepository,
    private val preferences: SharedPreferences,
) {
    /** 描述与来源输入同库提交，外部偏好文件不再是同步真源。 */
    @Inject constructor(@ApplicationContext context: Context, settings: RssHubSettingsRepository, database: AndroidDatabase) : this(settings,
        SyncConfigPreferences(SyncConfigPreferences.Options(database,
            context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE), PREFERENCES_NAME,
            { it.startsWith(KEY_PREFIX) || it.startsWith(DESCRIPTOR_PREFIX) })))

    constructor(context: Context, settings: RssHubSettingsRepository) : this(settings,
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE))

    fun record(feedId: String, sourceUrl: String) {
        val normalized = sourceUrl.trim()
        if (feedId.isBlank() || normalized.isBlank()) return
        record(feedId, RssHubSubscriptionDescriptor(originalInput = normalized))
    }

    fun record(feedId: String, descriptor: RssHubSubscriptionDescriptor) {
        if (writeDescriptor(feedId, descriptor)) ConfigurationChangeNotifier.notifyChanged("rsshub_subscription")
    }

    /** 文章同步期间更换解析实例，不视为用户编辑。 */
    internal fun recordResolvedSubscription(feedId: String, descriptor: RssHubSubscriptionDescriptor) {
        writeDescriptor(feedId, descriptor)
    }

    private fun writeDescriptor(feedId: String, descriptor: RssHubSubscriptionDescriptor): Boolean {
        val originalInput = descriptor.originalInput.trim()
        if (feedId.isBlank() || originalInput.isBlank()) return false
        val normalized = descriptor.copy(originalInput = originalInput)
        check(preferences.edit()
            .putString(KEY_PREFIX + feedId, originalInput)
            .putString(DESCRIPTOR_PREFIX + feedId, encode(normalized))
            .commit()) {
            "Failed to persist RSSHub subscription descriptor"
        }
        return true
    }

    /** 抓取和去重需要路由解析；快照只同步原始输入，不依赖本机当前可用实例。 */
    fun descriptor(feedId: String): RssHubSubscriptionDescriptor? =
        stored(feedId) { preferences.getString(it, null) }?.let(::withExplicitRoute)

    /** 仅没有描述的旧版备份读取来源键；描述损坏必须显式暴露，不能悄悄替换成陈旧地址。 */
    private fun stored(feedId: String, read: (String) -> String?): RssHubSubscriptionDescriptor? {
        val encoded = read(DESCRIPTOR_PREFIX + feedId)
        if (encoded != null) return decode(encoded)
        val original = read(KEY_PREFIX + feedId)?.takeIf(String::isNotBlank) ?: return null
        return RssHubSubscriptionDescriptor(originalInput = original)
    }

    // Older backups and remote CONFIG carry only originalInput. Reconstruct explicit routes
    // before recovery and duplicate detection, including the binding for key/code routes.
    private fun withExplicitRoute(descriptor: RssHubSubscriptionDescriptor): RssHubSubscriptionDescriptor {
        if (descriptor.routePath != null) return descriptor
        val route = RssHubInputParser.parseExplicit(
            descriptor.originalInput,
            settingsRepository.current().instances.map { it.url },
        ) ?: return descriptor
        return descriptor.copy(
            routePath = route.routePath,
            preferredInstance = descriptor.preferredInstance ?: route.preferredInstance,
        )
    }

    fun sourceUrl(feedId: String): String? =
        descriptor(feedId)?.originalInput

    /** 批量清理只读一次命名空间；没有任何存储项时不写入也不触发通知。 */
    internal fun removeFeeds(feedIds: Set<String>) {
        val stored = preferences.all.keys
        val keys = feedIds.flatMap { listOf(KEY_PREFIX + it, DESCRIPTOR_PREFIX + it) }.filter { it in stored }
        if (keys.isEmpty()) return
        val edit = preferences.edit()
        keys.forEach { edit.remove(it) }
        check(edit.commit()) { "Failed to remove RSSHub subscription sources" }
        ConfigurationChangeNotifier.notifyChanged("rsshub_subscription")
    }

    fun remove(feedId: String) {
        if (!preferences.contains(KEY_PREFIX + feedId) && !preferences.contains(DESCRIPTOR_PREFIX + feedId)) return
        check(preferences.edit()
            .remove(KEY_PREFIX + feedId)
            .remove(DESCRIPTOR_PREFIX + feedId)
            .commit()) {
            "Failed to remove RSSHub subscription source"
        }
        ConfigurationChangeNotifier.notifyChanged("rsshub_subscription")
    }

    /** Remote Sync materialization path. null means this Feed has no RSSHub provenance. */
    fun replaceSyncSource(feedId: String, sourceUrl: String?) {
        val normalized = sourceUrl?.trim().orEmpty()
        if (normalized.isBlank()) {
            remove(feedId)
        } else if (this.sourceUrl(feedId) != normalized) {
            record(feedId, normalized)
        }
    }

    /** 一次读取配置命名空间，按指定账户的 Feed 顺序导出，避免为每个普通订阅执行两次 SQL。 */
    fun listSyncSources(feedIds: Set<String>): Map<String, String> {
        if (feedIds.isEmpty()) return emptyMap()
        val values = preferences.all
        return buildMap {
            for (feed in feedIds) {
                val descriptor = stored(feed) { values[it] as String? }
                if (descriptor != null) put(feed, descriptor.originalInput)
            }
        }
    }

    /** 导出指定账户订阅所对应的原始页面 URL。 */
    fun exportMappings(feedIds: Set<String>): Map<String, String> = listSyncSources(feedIds)

    fun exportDescriptors(feedIds: Set<String>): Map<String, RssHubSubscriptionDescriptor> =
        feedIds.mapNotNull { feedId -> descriptor(feedId)?.let { feedId to it } }.toMap()

    fun findFeedIdsByRoute(routePath: String): List<String> {
        val normalized = RssHubInputParser.normalizeRoutePath(routePath) ?: return emptyList()
        return preferences.all.asSequence()
            .mapNotNull { (key, value) ->
                if (value !is String) null
                else when {
                    key.startsWith(DESCRIPTOR_PREFIX) -> key.removePrefix(DESCRIPTOR_PREFIX)
                    key.startsWith(KEY_PREFIX) -> key.removePrefix(KEY_PREFIX)
                    else -> null
                }
            }
            .distinct()
            .filter { descriptor(it)?.routePath == normalized }
            .toList()
    }

    /** 按订阅恢复阶段生成的新旧 ID 映射写回 RSSHub 原始页面地址。 */
    fun restoreMappings(mappings: Map<String, String>, feedIdMap: Map<String, String>) {
        mappings.forEach { (oldFeedId, sourceUrl) ->
            feedIdMap[oldFeedId]?.let { newFeedId -> record(newFeedId, sourceUrl) }
        }
    }

    fun restoreDescriptors(
        mappings: Map<String, RssHubSubscriptionDescriptor>,
        feedIdMap: Map<String, String>,
    ) {
        mappings.forEach { (oldFeedId, descriptor) ->
            feedIdMap[oldFeedId]?.let { newFeedId -> record(newFeedId, descriptor) }
        }
    }

    private fun encode(value: RssHubSubscriptionDescriptor): String =
        JSONObject()
            .put("originalInput", value.originalInput)
            .put("routePath", value.routePath)
            .put("preferredInstance", value.preferredInstance)
            .put("lastResolvedInstance", value.lastResolvedInstance)
            .put("lastResolvedUrl", value.lastResolvedUrl)
            .toString()

    /** 解析持久描述时保留旧版可选字段；必填来源缺失由 JSON 解析器明确报错。 */
    private fun decode(value: String): RssHubSubscriptionDescriptor {
        val json = JSONObject(value)
        return RssHubSubscriptionDescriptor(
            originalInput = json.getString("originalInput"),
            routePath = json.optNullableString("routePath"),
            preferredInstance = json.optNullableString("preferredInstance"),
            lastResolvedInstance = json.optNullableString("lastResolvedInstance"),
            lastResolvedUrl = json.optNullableString("lastResolvedUrl"),
        )
    }

    private fun JSONObject.optNullableString(key: String): String? =
        opt(key)
            ?.takeUnless { it == JSONObject.NULL }
            ?.toString()
            ?.takeIf(String::isNotBlank)

    private companion object {
        /** 旧偏好与主库配置迁移共用的命名空间。 */
        const val PREFERENCES_NAME = "rsshub_subscriptions"
        /** 历史版本仅保存原始订阅 URL。 */
        const val KEY_PREFIX = "source_url_"
        /** 当前版本额外记录解析路径和实例绑定。 */
        const val DESCRIPTOR_PREFIX = "descriptor_"
    }
}
