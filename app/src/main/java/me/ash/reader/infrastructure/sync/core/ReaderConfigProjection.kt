package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.JsonElement
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.filter.ArticleFilterRepository
import me.ash.reader.infrastructure.json.JsonRule
import me.ash.reader.infrastructure.website.WebsiteRule

/** CONFIG 共用身份、删除见证和基线边界；各业务仓库负责自己对象的读写。 */
internal class ReaderConfigProjection(
    private val database: AndroidDatabase,
    private val identities: ReaderIdentityRows,
    private val registers: ReaderFieldRegisters,
    private val filterRules: ArticleFilterRepository,
    private val websites: ReaderRuleSet<WebsiteRule>,
    private val jsonRules: ReaderRuleSet<JsonRule>,
    private val rss: ReaderRssSettings,
    private val preferences: ReaderFeedPreferences,
) {
    private val filters = ReaderFilterProjection(database, filterRules, identities, registers)

    /** 过期操作不改当前业务行；重复删除只补做清理，不覆盖已有墓碑。 */
    suspend fun apply(operation: SyncOperationEntity) {
        val entity = ReaderEntityKey(operation)
        val previous = identities.direct(entity)
        if (previous != null && previous.generation > entity.generation) return
        val config = ReaderAtomicConfig(entity, previous, identities)
        val deleted = identities.deleted(entity)
        if (operation.operationType == SyncMutationType.GLOBAL_DELETE.name) {
            delete(config)
            if (!deleted) tombstone(operation)
            return
        }
        if (deleted) return
        if (entity.type == "filter_rule") return filters.apply(operation, previous)
        val changes = operation.readerFields()
        val field = config.field()
        val value = changes[field] ?: throw SyncApplyDeferredException("${entity.type} requires $field")
        atomic(config) { baseline ->
            val patch = registers.merge(operation, mapOf(field to value)) { baseline() }
            patch.values.getValue(field)
        }
    }

    /** 撤销复用原子配置的解码、身份校验和仓库替换，不再维护第二套写入分支。 */
    suspend fun restore(patch: ReaderPatch, target: ReaderIdentityRows.Target) {
        val mapping = checkNotNull(target.mapping)
        if (patch.entity.type == "filter_rule") return filters.restore(patch, mapping.localId)
        val config = ReaderAtomicConfig(patch.entity, mapping, identities)
        atomic(config) {
            patch.values[config.field()] ?: throw SyncRebaseUnsafeException("REBASE_UNSAFE: unsupported CONFIG field")
        }
    }

    /** 回滚基线按需读取，规则列表始终只加载当前类型的一份。 */
    private suspend fun atomic(config: ReaderAtomicConfig, resolve: suspend (suspend () -> JsonElement?) -> JsonElement) {
        when (config.entity.type) {
            "website_rule" -> {
                val snapshot = websites.snapshot()
                val winner = resolve { config.currentId()?.let(snapshot::baseline) }
                snapshot.project(winner, config::bind)
            }
            "json_rule" -> {
                val snapshot = jsonRules.snapshot()
                val winner = resolve { config.currentId()?.let(snapshot::baseline) }
                snapshot.project(winner, config::bind)
            }
            "rsshub_settings" -> {
                val winner = resolve { config.currentId()?.let { rss.baseline() } }
                config.bind(RSS_SETTINGS_KEY)
                rss.project(winner)
            }
            else -> preferences.project(config, resolve { preferences.baseline(config) })
        }
    }

    /** 按实体执行清理，设置总开关是单例，不能通过整条删除清空。 */
    private suspend fun delete(config: ReaderAtomicConfig) {
        if (config.entity.type == "rsshub_settings") throw SyncApplyDeferredException("RSSHub settings cannot be globally deleted")
        val localId = config.previous?.localId ?: return
        when (config.entity.type) {
            "filter_rule" -> filterRules.getAll().find { it.id == localId }?.let(filterRules::delete)
            "website_rule" -> websites.snapshot().delete(localId)
            "json_rule" -> jsonRules.snapshot().delete(localId)
            else -> preferences.delete(config)
        }
    }

    /** 未建立映射时也记录真实删除见证，以阻止旧 UPSERT 复活。 */
    private suspend fun tombstone(operation: SyncOperationEntity) {
        val token = SyncVersionToken.operation(operation.actorIncarnationId, operation.replicationLaneId, operation.sequence)
        database.syncInboxDao().upsertTombstone(SyncTombstoneEntity(operation.syncSpaceId, operation.entityType,
            operation.entitySyncId, operation.entityGeneration, token, operation.operationId, System.currentTimeMillis()))
    }

    private companion object {
        /** 单例设置沿用已发布的同步身份。 */
        const val RSS_SETTINGS_KEY = "rsshub-settings"
    }
}
