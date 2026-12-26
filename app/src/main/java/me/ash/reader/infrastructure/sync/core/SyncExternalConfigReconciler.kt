package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.json.JsonRuleRepository
import me.ash.reader.infrastructure.rsshub.RssHubSettingsRepository
import me.ash.reader.infrastructure.rsshub.RssHubSubscriptionRepository
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.website.WebsiteParsePreferenceRepository
import me.ash.reader.infrastructure.website.WebsiteRuleRepository

/** Inbox 回放后对账。实际配置与字段寄存器在同一个投影屏障内比较，不能回放上一次绑定的旧值。 */
@Singleton
class SyncExternalConfigReconciler @Inject constructor(
    private val database: AndroidDatabase,
    private val coordinator: SyncRuntimeCoordinator,
    private val journal: LocalMutationJournal,
) {
    @Inject lateinit var websites: WebsiteRuleRepository
    @Inject lateinit var jsonRules: JsonRuleRepository
    @Inject lateinit var settings: RssHubSettingsRepository
    @Inject lateinit var preferences: WebsiteParsePreferenceRepository
    @Inject lateinit var sources: RssHubSubscriptionRepository
    @Inject lateinit var identities: LocalMutationIdentities
    @Inject lateinit var config: LocalConfigMutations
    @Inject lateinit var feeds: LocalFeedConfigProjection

    /** 一次会话只登记实际发布的变化，已调度的会话不另排后台任务。 */
    suspend fun reconcile(syncSpaceId: String): Int {
        val runtime = database.syncRuntimeDao()
        val binding = runtime.findBindingBySpace(syncSpaceId) ?: return 0
        if (binding.lifecycleState != SyncSpaceLifecycleState.ACTIVE.name) return 0
        if (runtime.findActiveActor(syncSpaceId) == null) return 0
        return coordinator.withLocalMutation(binding.localAccountId) { context ->
            if (context?.syncSpaceId != syncSpaceId || context.lifecycleState != SyncSpaceLifecycleState.ACTIVE) {
                return@withLocalMutation 0
            }
            // 仍持有投影屏障，但尚未占用 Reader 写连接，外部仓库可先完成自身事务。
            val snapshot = read(context.localAccountId)
            database.withTransaction {
                val changes = rules(syncSpaceId, snapshot) + feedSettings(syncSpaceId, snapshot)
                journal.append(context, changes)
                changes.size
            }
        }
    }

    private data class Snapshot(
        val rules: Map<SyncEntityType, ConfigValues>,
        val ids: Set<String>,
        val preferences: Map<String, JsonObject>,
        val sources: Map<String, JsonObject>,
    )

    /** 两种来源配置共用当前账户的轻量 ID；持投影锁只读一遍仓库，避免 Room 与文档监视器倒序。 */
    private suspend fun read(account: Int): Snapshot {
        val ids = database.syncInboxDao().accountFeedIds(account).toSet()
        val rules = mapOf(
            SyncEntityType.WEBSITE_RULE to LocalConfigValues.websites(websites.listSyncRules()),
            SyncEntityType.JSON_RULE to LocalConfigValues.jsonRules(jsonRules.listSyncRules()),
            SyncEntityType.RSSHUB_SETTINGS to LocalConfigValues.settings(settings.current()),
        )
        return Snapshot(
            rules = rules,
            ids = ids,
            preferences = preferences.listUserSyncStates(ids).mapValues { checkNotNull(LocalConfigValues.preference(it.value)) },
            sources = sources.listSyncSources(ids).mapValues { checkNotNull(LocalConfigValues.source(it.value)) },
        )
    }

    /** 规则和 RSSHub 开关按独立逻辑配置比较。 */
    private suspend fun rules(space: String, snapshot: Snapshot): List<LocalMutation> {
        return snapshot.rules.flatMap { (type, values) ->
            val before = feeds.active(space, type).entries.associate { (owner, value) ->
                owner.localId to LocalConfigValues.projectedRule(type, value)
            }
            config.changes(space, ConfigDelta(type, before, values))
        }
    }

    /** 在同一事务核对当前代次与别名寄存器，写入对应配置的差分。 */
    private suspend fun feedSettings(space: String, snapshot: Snapshot): List<LocalMutation> {
        val ids = snapshot.ids
        val parents = identities.feeds(space, ids)
        check(parents.keys == ids) { "Unmapped Feed during CONFIG reconciliation: ${ids - parents.keys}" }
        val scope = feeds.scope(space, parents)
        return config.publish(space, feeds.reconcile(scope, SyncEntityType.WEBSITE_PARSE_PREFERENCE, snapshot.preferences)) +
            config.publish(space, feeds.reconcile(scope, SyncEntityType.RSSHUB_SUBSCRIPTION_SOURCE, snapshot.sources))
    }
}
