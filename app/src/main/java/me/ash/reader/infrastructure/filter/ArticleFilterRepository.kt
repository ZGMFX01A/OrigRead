package me.ash.reader.infrastructure.filter

import me.ash.reader.infrastructure.backup.webdav.ConfigurationChangeNotifier
import me.ash.reader.infrastructure.security.SafeRegexGuard
import me.ash.reader.infrastructure.storage.AtomicJsonFileStore
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Collections
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val ARTICLE_FILTER_HISTORY_LIMIT = 200

@Serializable
enum class ArticleFilterRuleType {
    KEYWORD,
    REGEX,
}

/** 单条文章标题过滤规则。feedId 为空时对全部来源生效。 */
@Serializable
data class ArticleFilterRule(
    val id: String = UUID.randomUUID().toString(),
    val keyword: String,
    val feedId: String? = null,
    val feedName: String? = null,
    val type: ArticleFilterRuleType = ArticleFilterRuleType.KEYWORD,
    val enabled: Boolean = true,
)

@Serializable
data class ArticleFilterStats(
    val totalFiltered: Long = 0,
    val lastFilteredAt: Long? = null,
    val lastMatchedRule: String? = null,
)

/** 仅用于查看过滤结果的轻量记录，不保存正文、图片或原始响应。 */
@Serializable
data class FilteredArticleRecord(
    val articleId: String,
    val feedId: String,
    val sourceName: String,
    val title: String,
    val matchedRule: String,
    val filteredAt: Long,
)

@Serializable
private data class ArticleFilterRuleBundle(
    val schemaVersion: Int = 1,
    val rules: List<ArticleFilterRule> = emptyList(),
    val stats: ArticleFilterStats = ArticleFilterStats(),
)

@Serializable
private data class ArticleFilterHistoryBundle(
    val schemaVersion: Int = 1,
    val entries: List<FilteredArticleRecord> = emptyList(),
)

/** 使用独立 JSON 文件保存文章过滤规则与轻量统计，不引入数据库迁移。 */
@Singleton
class ArticleFilterRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val ruleFile
        get() = context.filesDir.resolve("article-filter-rules.json")

    private val historyFile
        get() = context.filesDir.resolve("article-filter-history.json")

    /** 规则读取频率远高于写入频率；启动时加载一次，后续读操作只访问内存。 */
    @Volatile
    private var cachedBundle = load()

    @Volatile
    private var cachedCompiledRules = ArticleFilterMatcher.compile(cachedBundle.rules)

    @Volatile
    private var cachedHistory = loadHistory()

    /**
     * 当前过滤规则快照。
     *
     * 时间线通过该 Flow 感知新增、启停、删除和恢复规则，并重建 PagingSource；
     * 过滤统计变化不会触发时间线刷新，避免同步抓取时产生无意义的 UI 抖动。
     */
    private val mutableRulesFlow = MutableStateFlow(cachedBundle.rules)
    val rulesFlow: StateFlow<List<ArticleFilterRule>> = mutableRulesFlow.asStateFlow()

    @Synchronized
    fun getAll(): List<ArticleFilterRule> = cachedBundle.rules

    @Synchronized
    internal fun getCompiledRules(): List<CompiledFilterRule> = cachedCompiledRules

    @Synchronized
    fun getByFeed(feedId: String): List<ArticleFilterRule> =
        cachedBundle.rules.filter { it.feedId == feedId }

    @Synchronized
    fun getStats(): ArticleFilterStats = cachedBundle.stats

    @Synchronized
    fun getFilteredArticles(): List<FilteredArticleRecord> = cachedHistory.entries

    /** 新增规则；普通关键词按忽略大小写去重，正则按原表达式去重。 */
    @Synchronized
    fun add(
        keyword: String,
        feedId: String? = null,
        feedName: String? = null,
        type: ArticleFilterRuleType = ArticleFilterRuleType.KEYWORD,
    ) {
        validatePattern(keyword, type)
        val bundle = cachedBundle.copy(
            rules = normalize(
                cachedBundle.rules +
                    ArticleFilterRule(
                        keyword = keyword,
                        feedId = feedId,
                        feedName = feedName,
                        type = type,
                    )
            )
        )
        update(bundle)
    }

    @Synchronized
    fun setEnabled(rule: ArticleFilterRule, enabled: Boolean) {
        update(
            cachedBundle.copy(
                rules = cachedBundle.rules.map {
                    if (it.id == rule.id) it.copy(enabled = enabled) else it
                }
            )
        )
    }

    @Synchronized
    fun delete(rule: ArticleFilterRule) {
        update(cachedBundle.copy(rules = cachedBundle.rules.filterNot { it.id == rule.id }))
    }

    @Synchronized
    fun recordFilteredArticles(records: List<FilteredArticleRecord>) {
        if (records.isEmpty()) return
        update(
            cachedBundle.copy(
                stats = cachedBundle.stats.copy(
                    totalFiltered = cachedBundle.stats.totalFiltered + records.size,
                    lastFilteredAt = records.maxOf { it.filteredAt },
                    lastMatchedRule = records.last().matchedRule,
                )
            )
        )
        val merged =
            (records.asReversed() + cachedHistory.entries)
                .distinctBy { it.feedId to it.articleId }
                .sortedByDescending { it.filteredAt }
                .take(ARTICLE_FILTER_HISTORY_LIMIT)
        val history = ArticleFilterHistoryBundle(entries = merged)
        writeHistory(history)
        cachedHistory = history
    }

    @Synchronized
    fun deleteByFeed(feedId: String) {
        update(cachedBundle.copy(rules = cachedBundle.rules.filterNot { it.feedId == feedId }))
    }

    @Synchronized
    fun exportRules(): String = json.encodeToString(cachedBundle)

    /** 导入时校验版本、表达式与重复项，保留本机已有过滤统计。 */
    @Synchronized
    fun importRules(content: String): Int {
        val incoming = json.decodeFromString<ArticleFilterRuleBundle>(content)
        require(incoming.schemaVersion == 1) { "Unsupported filter rule version: ${incoming.schemaVersion}" }
        incoming.rules.forEach { validatePattern(it.keyword, it.type) }
        val merged = normalize(cachedBundle.rules + incoming.rules)
        update(cachedBundle.copy(rules = merged))
        return incoming.rules.size
    }

    /** 仅校验完整配置备份中的过滤规则。 */
    @Synchronized
    fun validateBackup(content: String) {
        val incoming = json.decodeFromString<ArticleFilterRuleBundle>(content)
        require(incoming.schemaVersion == 1) {
            "Unsupported filter rule version: ${incoming.schemaVersion}"
        }
        incoming.rules.forEach { validatePattern(it.keyword, it.type) }
    }

    /**
     * 恢复完整备份中的过滤规则和统计，并把旧设备的 feedId 映射到当前账户实际 feedId。
     */
    @Synchronized
    fun restoreBackup(content: String, feedIdMap: Map<String, String>): Int {
        val incoming = json.decodeFromString<ArticleFilterRuleBundle>(content)
        require(incoming.schemaVersion == 1) {
            "Unsupported filter rule version: ${incoming.schemaVersion}"
        }
        incoming.rules.forEach { validatePattern(it.keyword, it.type) }
        val restoredRules =
            incoming.rules.mapNotNull { rule ->
                if (rule.feedId == null) {
                    rule
                } else {
                    feedIdMap[rule.feedId]?.let { mappedId -> rule.copy(feedId = mappedId) }
                }
            }
        update(incoming.copy(rules = normalize(restoredRules)))
        return restoredRules.size
    }

    @Synchronized
    private fun validatePattern(keyword: String, type: ArticleFilterRuleType) {
        require(keyword.isNotBlank()) { "Filter pattern cannot be empty" }
        if (type == ArticleFilterRuleType.REGEX) SafeRegexGuard.validate(keyword)
    }

    @Synchronized
    private fun normalize(rules: List<ArticleFilterRule>): List<ArticleFilterRule> =
        rules
            .mapNotNull { rule ->
                val keyword = rule.keyword.trim()
                if (keyword.isEmpty()) null else rule.copy(keyword = keyword)
            }
            .distinctBy { rule ->
                val pattern = if (rule.type == ArticleFilterRuleType.KEYWORD) rule.keyword.lowercase() else rule.keyword
                Triple(rule.feedId, rule.type, pattern)
            }

    @Synchronized
    private fun update(bundle: ArticleFilterRuleBundle) {
        val snapshot = bundle.copy(rules = immutableRules(bundle.rules))
        val rulesChanged = cachedBundle.rules != snapshot.rules
        write(snapshot)
        cachedBundle = snapshot
        cachedCompiledRules = ArticleFilterMatcher.compile(snapshot.rules)
        if (rulesChanged) {
            mutableRulesFlow.value = snapshot.rules
            ConfigurationChangeNotifier.notifyChanged("article_filter_rules")
        }
    }

    @Synchronized
    private fun write(bundle: ArticleFilterRuleBundle) {
        AtomicJsonFileStore.writeAtomicText(ruleFile, json.encodeToString(bundle))
    }

    @Synchronized
    private fun writeHistory(bundle: ArticleFilterHistoryBundle) {
        AtomicJsonFileStore.writeAtomicText(historyFile, json.encodeToString(bundle))
    }

    /** 兼容旧版规则；损坏文件保留现场并阻止后续空配置覆盖。 */
    @Synchronized
    private fun load(): ArticleFilterRuleBundle {
        if (!ruleFile.exists()) return ArticleFilterRuleBundle()
        try {
            val bundle = json.decodeFromString<ArticleFilterRuleBundle>(ruleFile.readText())
            require(bundle.schemaVersion == 1) { "Unsupported filter rule version" }
            bundle.rules.forEach { validatePattern(it.keyword, it.type) }
            return bundle.copy(rules = immutableRules(bundle.rules))
        } catch (cause: Exception) {
            AtomicJsonFileStore.preserveCorruptAndThrow(ruleFile, "文章过滤规则", cause)
        }
    }

    @Synchronized
    private fun loadHistory(): ArticleFilterHistoryBundle {
        if (!historyFile.exists()) return ArticleFilterHistoryBundle()
        try {
            val bundle = json.decodeFromString<ArticleFilterHistoryBundle>(historyFile.readText())
            require(bundle.schemaVersion == 1) { "Unsupported filter history version" }
            return bundle.copy(entries = bundle.entries.take(ARTICLE_FILTER_HISTORY_LIMIT))
        } catch (cause: Exception) {
            AtomicJsonFileStore.preserveCorruptAndThrow(historyFile, "文章过滤历史", cause)
        }
    }

    @Synchronized
    private fun immutableRules(rules: List<ArticleFilterRule>): List<ArticleFilterRule> =
        Collections.unmodifiableList(rules.toList())
}
