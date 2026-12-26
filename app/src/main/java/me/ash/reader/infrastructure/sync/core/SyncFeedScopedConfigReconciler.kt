package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import javax.inject.Singleton
import me.ash.reader.infrastructure.filter.ArticleFilterRule
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.filter.ArticleFilterRepository
import me.ash.reader.infrastructure.rsshub.RssHubSubscriptionRepository
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.website.WebsiteParsePreferenceRepository

/** 修复删除 Feed 已提交而配置清理尚未完成的窗口。生产仓库均使用 Reader 事务。 */
@Singleton
class SyncFeedScopedConfigReconciler @Inject constructor(
    private val database: AndroidDatabase,
    private val coordinator: SyncRuntimeCoordinator,
    private val journal: LocalMutationJournal,
) {
    @Inject lateinit var filters: ArticleFilterRepository
    @Inject lateinit var preferences: WebsiteParsePreferenceRepository
    @Inject lateinit var sources: RssHubSubscriptionRepository
    @Inject lateinit var config: LocalConfigMutations
    @Inject lateinit var identities: LocalMutationIdentities
    @Inject lateinit var feeds: LocalFeedConfigProjection

    /** 在同一屏障复核账户与墓碑；清理期间复活的 Feed 不得沿用上一轮 ID 清单。 */
    suspend fun reconcile(syncSpaceId: String): Int {
        val runtime = database.syncRuntimeDao()
        val binding = runtime.findBindingBySpace(syncSpaceId) ?: return 0
        if (binding.lifecycleState != SyncSpaceLifecycleState.ACTIVE.name) return 0
        if (runtime.findActiveActor(syncSpaceId) == null) return 0
        return coordinator.withLocalMutation(binding.localAccountId) { context ->
            if (context?.syncSpaceId != syncSpaceId || context.lifecycleState != SyncSpaceLifecycleState.ACTIVE) {
                return@withLocalMutation 0
            }
            val ids = database.syncInboxDao().deletedFeedIds(syncSpaceId).toSet()
            if (ids.isEmpty()) return@withLocalMutation 0
            val snapshot = read(ids)
            database.withTransaction {
                journal.append(context, cleanup(syncSpaceId, snapshot))
                ids.size
            }
        }
    }

    private data class Cleanup(
        val ids: Set<String>, val rules: List<ArticleFilterRule>, val prefs: ConfigValues, val urls: ConfigValues,
    )

    /** 读配置前像时只持投影锁，不能让外部仓库等待已经被当前对账占用的写连接。 */
    private fun read(ids: Set<String>): Cleanup {
        val before = filters.getAll()
        val prefs = preferences.listUserSyncStates(ids).mapValues { checkNotNull(LocalConfigValues.preference(it.value)) }
        val urls = sources.listSyncSources(ids).mapValues { checkNotNull(LocalConfigValues.source(it.value)) }
        return Cleanup(ids, before, prefs, urls)
    }

    /** 生产仓库与 Outbox 在同一写事务里提交，自动识别结果只做本机清理。 */
    private suspend fun cleanup(space: String, snapshot: Cleanup): List<LocalMutation> {
        val (ids, before, prefs, urls) = snapshot
        filters.deleteByFeeds(ids)
        preferences.deleteFeeds(ids)
        sources.removeFeeds(ids)
        val changes = config.filters(space, before, filters.getAll())
        val parents = identities.feeds(space, prefs.keys + urls.keys)
        val scope = feeds.scope(space, parents)
        val preference = ConfigDelta(SyncEntityType.WEBSITE_PARSE_PREFERENCE, prefs, emptyMap())
        val source = ConfigDelta(SyncEntityType.RSSHUB_SUBSCRIPTION_SOURCE, urls, emptyMap())
        return changes + config.publish(space, feeds.edit(scope, preference)) + config.publish(space, feeds.edit(scope, source))
    }
}
