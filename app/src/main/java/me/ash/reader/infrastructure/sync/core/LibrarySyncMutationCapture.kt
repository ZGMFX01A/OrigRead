package me.ash.reader.infrastructure.sync.core

import android.content.Context
import androidx.room.withTransaction
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.filter.ArticleFilterRule
import me.ash.reader.infrastructure.json.JsonRule
import me.ash.reader.infrastructure.rsshub.RssHubSettings
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.website.WebsiteParsePreferenceUserSyncState
import me.ash.reader.infrastructure.website.WebsiteRule

private typealias ConfigDiff<V> = suspend (V, V) -> List<LocalMutation>

/** 业务写入入口只负责绑定、事务及提交后调度；未绑定账户仍直接调用原业务写入。 */
@Singleton
class LibrarySyncMutationCapture @Inject constructor(
    @ApplicationContext private val applicationContext: Context,
    private val database: AndroidDatabase,
    private val coordinator: SyncRuntimeCoordinator,
) {
    @Inject lateinit var journal: LocalMutationJournal
    @Inject lateinit var identities: LocalMutationIdentities
    @Inject lateinit var library: LocalLibraryMutations
    @Inject lateinit var config: LocalConfigMutations
    @Inject lateinit var feeds: LocalFeedConfigProjection
    @Inject lateinit var bodies: LocalArticleBodyMutations

    data class ArticleContent(val accountId: Int, val articleId: String, val content: String)
    data class ArticleField(val name: String, val value: Boolean, val changedArticleIds: suspend () -> List<String>)

    /** 导入调用保留整账户范围。 */
    suspend fun <T> captureLibraryMutation(accountId: Int, mutate: suspend () -> T): T =
        captureLibraryMutation(accountId, null, mutate)

    /** 来源、分组和文章的前后像、身份及 Outbox 共用业务写事务。 */
    suspend fun <T> captureLibraryMutation(accountId: Int, scope: SyncLibrarySelection?, mutate: suspend () -> T): T =
        capture(accountId, mutate) { context ->
            database.withTransaction {
                val result = library.edit(context, scope, mutate)
                journal.append(context, result.changes)
                result.value
            }
        }

    /** 只为实际改变阅读或收藏状态的文章分配 Dot；业务更新在原事务中最后执行。 */
    suspend fun <T> captureArticleField(accountId: Int, field: ArticleField, mutate: suspend () -> T): T =
        capture(accountId, mutate) { context ->
            database.withTransaction {
                val ids = field.changedArticleIds().toSet()
                val owners = identities.articles(context, ids)
                val fields = buildJsonObject { put(field.name, field.value) }
                val changes = ids.map { id ->
                    LocalMutation(owners.getValue(id).localKey(), SyncReplicationLane.ARTICLE_STATE, SyncMutationType.FIELD_SET, fields)
                }
                journal.append(context, changes)
                mutate()
            }
        }

    /** 暂停捕获时本机重新抓取仍须清除本代驱逐，只有可写空间才发布正文引用。 */
    suspend fun <T> captureArticleFullContent(input: ArticleContent, mutate: suspend () -> T): T {
        require(input.content.isNotBlank()) { "Article full content must not be blank" }
        return capture(input.accountId, { bodies.local(input, mutate) }) { context ->
            bodies.publish(context, input, mutate)
        }
    }

    /** 过滤规则逐字段同步；删除后不再依赖来源仍有物理行。 */
    suspend fun <T> captureFilterRulesMutation(accountId: Int, store: LocalConfigStore<List<ArticleFilterRule>>, mutate: () -> T): T =
        configuration(Edit(accountId, store), mutate) { space ->
            { before, after -> config.filters(space, before, after) }
        }

    /** 网站规则按用户规则 ID 整体替换。 */
    suspend fun <T> captureWebsiteRulesMutation(accountId: Int, store: LocalConfigStore<List<WebsiteRule>>, mutate: () -> T): T =
        atomic(Edit(accountId, store), Atomic(SyncEntityType.WEBSITE_RULE, LocalConfigValues::websites), mutate)

    /** JSON 规则与网站规则共用原子配置事务。 */
    suspend fun <T> captureJsonRulesMutation(accountId: Int, store: LocalConfigStore<List<JsonRule>>, mutate: () -> T): T =
        atomic(Edit(accountId, store), Atomic(SyncEntityType.JSON_RULE, LocalConfigValues::jsonRules), mutate)

    /** 仅同步实例配置，不捕获本机健康状态。 */
    suspend fun <T> captureRssHubSettingsMutation(accountId: Int, store: LocalConfigStore<RssHubSettings>, mutate: () -> T): T =
        atomic(Edit(accountId, store), Atomic(SyncEntityType.RSSHUB_SETTINGS, LocalConfigValues::settings), mutate)

    /** 网站偏好在用户值与自动规则之间保持原有边界。 */
    suspend fun <T> captureWebsiteParsePreferencesMutation(
        accountId: Int, store: LocalFeedConfigStore<WebsiteParsePreferenceUserSyncState>, mutate: () -> T,
    ): T = feedEdit(accountId, Source(store, SyncEntityType.WEBSITE_PARSE_PREFERENCE, LocalConfigValues::preference), mutate)

    /** RSSHub 同步原始来源，失败时由调用者恢复本机描述符。 */
    suspend fun <T> captureRssHubSubscriptionSourcesMutation(
        accountId: Int, store: LocalFeedConfigStore<String>, mutate: () -> T,
    ): T = feedEdit(accountId, Source(store, SyncEntityType.RSSHUB_SUBSCRIPTION_SOURCE, LocalConfigValues::source), mutate)

    private data class Edit<V>(val account: Int, val store: LocalConfigStore<V>)
    private data class Source<V>(val store: LocalFeedConfigStore<V>, val type: SyncEntityType, val encode: (V) -> JsonObject?)
    private data class Atomic<V>(val type: SyncEntityType, val encode: (V) -> ConfigValues)

    /** 单文档配置前后使用完全相同的共享字段编码。 */
    private suspend fun <V, T> atomic(edit: Edit<V>, model: Atomic<V>, mutate: () -> T): T =
        configuration(edit, mutate) { space ->
            { before, after -> config.changes(space, ConfigDelta(model.type, model.encode(before), model.encode(after))) }
        }

    /** 一份偏好文档只读两次；先固定本机 ID，再把差分转换为其所属逻辑身份。 */
    private suspend fun <V : Any, T> feedEdit(account: Int, source: Source<V>, mutate: () -> T): T {
        val ids = source.store.feedIds.filter(String::isNotBlank).toSortedSet()
        if (ids.isEmpty()) return mutate()
        return configuration(Edit(account, source.store.scoped(ids)), mutate) { space ->
            val parents = identities.feeds(space, ids)
            check(parents.keys == ids) { "Unmapped Feed in ${source.type.wireName}: ${ids - parents.keys}" }
            val scope = feeds.scope(space, parents)
            val diff: ConfigDiff<Map<String, V?>> = { before, after ->
                val delta = ConfigDelta(source.type, source.encodeValues(before), source.encodeValues(after))
                config.publish(space, feeds.edit(scope, delta))
            }
            diff
        }
    }

    /** 缺席不等于带空字符串的订阅来源。 */
    private fun <V : Any> Source<V>.encodeValues(values: Map<String, V?>): ConfigValues =
        values.mapNotNull { (id, state) -> state?.let(encode)?.let { id to it } }.toMap()

    /** 回滚先由 Room 完成，独立文件仍有变化才补偿，不重复执行原业务回调。 */
    private suspend fun <T, V> configuration(
        edit: Edit<V>, mutate: () -> T, prepare: suspend (String) -> ConfigDiff<V>,
    ): T = capture(edit.account, { mutate() }) { context ->
        var restore: (() -> Unit)? = null
        try {
            database.withTransaction {
                val changes = prepare(context.syncSpaceId)
                val before = edit.store.read()
                restore = { if (edit.store.read() != before) edit.store.replace(before) }
                val result = mutate()
                journal.append(context, changes(before, edit.store.read()))
                result
            }
        } catch (failure: Throwable) {
            // 事务回滚后仅补偿仍有变化的外部文件，保留失败和取消的原始原因。
            compensate(restore, failure)
            throw failure
        }
    }

    /** 补偿失败不能遮住触发回滚的业务异常。 */
    private fun compensate(restore: (() -> Unit)?, failure: Throwable) {
        try {
            restore?.invoke()
        } catch (error: Throwable) {
            // 恢复错误附加在原始失败上，一并交给调用方。
            if (error !== failure) failure.addSuppressed(error)
        }
    }

    /** 写者授权在回调开始前检查见证并换代；之后任何异常都原样传播，避免二次提交业务。 */
    private suspend fun <T> capture(accountId: Int, local: suspend () -> T, write: suspend (SyncWritableActorContext) -> T): T {
        val (value, captured) = coordinator.withLocalMutation(accountId) { context ->
            if (context == null) local() to false else write(context) to true
        }
        if (captured) SyncBackgroundScheduler.enqueueImmediate(applicationContext)
        return value
    }

    /** 本机驱逐不产生 Outbox 或墓碑，单独调用也和投影串行。 */
    suspend fun markArticleFullContentEvicted(
        accountId: Int, articleId: String, now: Long = System.currentTimeMillis(),
    ) = database.syncProjectionMutex.withLock {
        database.syncBlobDao().evictArticleBody(accountId, articleId, now)
    }

    /** 批量标记由单条语句固定当前绑定及全部代次。 */
    suspend fun markAllArticleFullContentEvicted(
        accountId: Int, now: Long = System.currentTimeMillis(),
    ) = database.syncProjectionMutex.withLock {
        database.syncBlobDao().evictArticleBodies(accountId, now)
    }

    /** 先提交驱逐意图再删文件，删除失败时标记保留，异常原样上抛。 */
    internal suspend fun evictArticleFullContent(
        accountId: Int, articleId: String, remove: suspend () -> Boolean,
    ): Boolean = database.syncProjectionMutex.withLock {
        database.syncBlobDao().evictArticleBody(accountId, articleId, System.currentTimeMillis())
        remove()
    }
}
