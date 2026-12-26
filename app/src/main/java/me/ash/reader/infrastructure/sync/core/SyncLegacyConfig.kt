package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncCanonicalIdentity
import me.ash.reader.infrastructure.sync.identity.SyncEntityType

/** 单包配置的六类稳定身份；恢复胶囊与安装使用完全相同的集合。 */
internal val legacyConfigTypes = listOf(
    SyncEntityType.FILTER_RULE, SyncEntityType.WEBSITE_RULE, SyncEntityType.JSON_RULE,
    SyncEntityType.RSSHUB_SETTINGS, SyncEntityType.WEBSITE_PARSE_PREFERENCE, SyncEntityType.RSSHUB_SUBSCRIPTION_SOURCE,
).associateBy { it.wireName }

/** CONFIG 记录先统一检查类型、身份、代次，再按产品仓库拆分。 */
internal class LegacyConfigRecord(row: JsonObject) {
    val id = row.stringValue("entitySyncId")?.takeIf(String::isNotBlank)
        ?: throw SnapshotCorruptedError("CONFIG Snapshot entity has no entitySyncId")
    private val name = row.stringValue("entityType")?.takeIf(String::isNotBlank)
        ?: throw SnapshotCorruptedError("CONFIG Snapshot entity has no entityType")
    val type = legacyConfigTypes[name]
        ?: throw SyncRebaseUnsafeException("REBASE_UNSAFE: unsupported CONFIG Snapshot entity type $name")
    val generation = row.longValue("generation") ?: 0L
    val fields = row["fields"] as? JsonObject
        ?: throw SnapshotCorruptedError("CONFIG Snapshot entity $name/$id has no fields")

    init {
        if (generation < 0L) throw SnapshotCorruptedError("CONFIG Snapshot entity $name/$id has invalid generation")
    }

    /** 固定产品 ID 需要同时匹配规范同步键和历史本机映射。 */
    suspend fun bind(identities: LegacyInstallIdentities, local: String) {
        if (id != SyncCanonicalIdentity.configRuleSyncId(type, local)) {
            throw SnapshotCorruptedError("CONFIG Snapshot identity mismatch for $name/$local")
        }
        val mapping = identities.bind(LegacyInstallIdentities.Key(type, id), generation) { LegacyInstallIdentities.Local(local) }
        if (mapping.localId != local) throw SnapshotCorruptedError("CONFIG Snapshot mapping localId mismatch for $name")
    }
}

/** 同一 CONFIG 分片的存活实体、别名投影及原始候选必须共同参与产品配置还原。 */
internal class LegacyConfigInput(
    val lane: LegacySnapshotLane,
    val aliases: LegacyReaderAliases,
    val candidates: List<SyncFieldVersionEntity>,
)

/** 别名与墓碑处理完毕后再批读 Feed，从而按实际存活的本机行挂载用户配置。 */
internal class LegacyConfigParents(
    val identities: LegacyInstallIdentities,
    private val localIds: Set<String>,
    candidates: List<SyncFieldVersionEntity>,
) {
    private val registers = candidates.groupBy { Triple(it.entityType, it.entitySyncId, it.entityGeneration) }

    /** 配置代次独立于父代次，按配置实体自己的代次选取全部真实候选。 */
    fun candidates(row: LegacyConfigRecord, field: String): List<SyncFieldVersionEntity> =
        registers[Triple(row.type.wireName, row.id, row.generation)].orEmpty().filter { it.fieldId == field }

    /** 同父组件、同父代次的原子配置共同决定业务值。 */
    fun component(id: String, generation: Long): Pair<String, Long> =
        (identities.related("feed", id, generation).firstOrNull() ?: id) to generation

    /** 映射和产品行缺一不可；不能把关联失败的过滤规则变成全局规则。 */
    suspend fun require(id: String, generation: Long?, label: String): String {
        val mapping = identities.member(SyncEntityType.FEED.wireName, id, generation ?: 0L)
            ?: throw SnapshotDependencyMissingError("$label is waiting for feed $id")
        mapping.requireSnapshotGeneration(generation, label)
        if (mapping.localId !in localIds) throw SnapshotDependencyMissingError("$label is waiting for materialized feed $id")
        return mapping.localId
    }

    /** 配置键保存 Feed 同步 ID；被删除的 Feed 无需清空网站偏好，但仍要移除 RSSHub 来源。 */
    suspend fun obsolete(type: SyncEntityType, incoming: Set<String>, installed: Set<String>): Set<String> {
        return identities.all(type).filter { it.localId !in incoming }.mapNotNull {
            identities.find(SyncEntityType.FEED.wireName, it.localId)?.localId
        }.filter { it !in installed && (type != SyncEntityType.WEBSITE_PARSE_PREFERENCE || it in localIds) }.toSet()
    }
}

/** 主事务中替换配置；恢复胶囊按相同的产品仓库和本机映射捕获原始配置。 */
class SyncLegacyConfig @Inject constructor(
    private val database: AndroidDatabase,
    private val rules: SyncLegacyRuleStore,
    private val subscriptions: SyncLegacyFeedStore,
) {
    /** 已删除或等代次被覆盖的实体不能再次写回。每个产品类型内部沿用同步 ID 顺序。 */
    internal suspend fun restore(scope: LegacyInstallScope, input: LegacyConfigInput) {
        val deleted = database.syncInboxDao().listTombstones(scope.space).associateBy { it.entityType to it.entitySyncId }
        val active = input.lane.entities.map(::LegacyConfigRecord).filter { row ->
            val tombstone = deleted[row.type.wireName to row.id]
            tombstone == null || tombstone.entityGeneration < row.generation
        }.sortedBy { it.id }.groupBy { it.type }
        val parents = LegacyConfigParents(
            LegacyInstallIdentities(database, scope, input.aliases),
            database.feedDao().queryAll(scope.account).mapTo(mutableSetOf()) { it.id },
            input.candidates,
        )
        rules.restore(active, parents)
        subscriptions.restore(active, parents)
    }

    /** 使用旧胶囊的实体顺序、显式空值与字段键；外部规则备份仍与通用配置并存。 */
    internal fun capture(index: LegacyRecoveryIdentities): String {
        val records = rules.capture(index) + subscriptions.capture(index)
        return SyncOperationCanonicalizer.canonicalJson(buildJsonObject {
            put("schemaVersion", 1)
            put("entities", JsonArray(records))
        }.toString())
    }

    internal fun exportRules() = SyncOperationCanonicalizer.canonicalJson(rules.filters.exportRules())

    /** 删除订阅时一并清理三个仓库；别名路径沿用只移除同步来源的产品行为。 */
    internal fun removeFeed(id: String, alias: Boolean) {
        rules.filters.deleteByFeed(id)
        subscriptions.preferences.delete(id)
        if (alias) subscriptions.sources.replaceSyncSource(id, null) else subscriptions.sources.remove(id)
    }

    /** 删除配置本身不应连带删除 Feed。 */
    internal fun removeSetting(type: String, localFeedId: String) {
        when (type) {
            SyncEntityType.WEBSITE_PARSE_PREFERENCE.wireName -> subscriptions.preferences.applyUserSyncState(localFeedId, null)
            SyncEntityType.RSSHUB_SUBSCRIPTION_SOURCE.wireName -> subscriptions.sources.replaceSyncSource(localFeedId, null)
        }
    }
}
