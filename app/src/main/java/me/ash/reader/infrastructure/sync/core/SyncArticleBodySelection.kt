package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonPrimitive
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** 按需恢复与延迟投影共同使用当前代次、别名组件和完整候选；调用者持有投影屏障。 */
class SyncArticleBodySelection @Inject constructor(
    private val liveDatabase: AndroidDatabase,
    private val aliases: AndroidSyncAliasResolver,
    private val eviction: SyncLocalEvictionService,
) {
    // 冻结转换只能使用同一个 cut 的映射、墓碑和引用。
    private val database get() = SyncFrozenSourceContext.database(liveDatabase)

    @Inject lateinit var fields: SyncFieldStateRows
    @Inject lateinit var resolver: SyncPagedFieldResolver

    /** 只从所请求账户的当前映射出发，不把相同 hash 当作跨空间读取许可。 */
    suspend fun activeHash(accountId: Int, articleId: String): String? {
        val space = database.syncRuntimeDao().findBinding(accountId)?.syncSpaceId ?: return null
        val mapping = database.syncIdentityMappingDao().findByLocalId(space, SyncEntityType.ARTICLE.wireName, articleId)
            ?: return null
        return selected(mapping)
    }

    /** 投影输入可能是过期的快照引用；仅返回仍由当前胜者拥有的本地主键。 */
    internal suspend fun currentArticle(owner: SyncBlobReferenceEntity): String? {
        val mapping = aliases.resolveMapping(owner.syncSpaceId, owner.ownerEntityType, owner.ownerEntitySyncId,
            owner.ownerEntityGeneration) ?: return null
        return currentArticle(mapping, owner.ownerEntitySyncId, owner.hash)
    }

    /** 增量已登记自身引用，仍须服从实际映射的驱逐及整个别名组件的字段胜者。 */
    internal suspend fun currentArticle(mapping: SyncIdentityMappingEntity, owner: String, hash: String): String? {
        if (mapping.syncId != owner && !allowed(mapping, owner)) return null
        return mapping.localId.takeIf { selected(mapping, hash) == hash }
    }

    /** 有寄存器时必须按真实胜者选中引用；旧版仅记录引用时只允许唯一内容。 */
    private suspend fun selected(mapping: SyncIdentityMappingEntity, referenced: String? = null): String? {
        if (!allowed(mapping, mapping.syncId)) return null
        val members = aliases.componentMembers(mapping.syncSpaceId, mapping.entityType, mapping.syncId, mapping.generation)
        val value = winner(mapping, members)?.let { if (it.entityGeneration == mapping.generation) it.valueJson else JsonNull.toString() }
        // 逐哈希投影已从真实引用表读取本条记录，独立身份有胜者时不再重复查询拥有者列表。
        if (referenced != null && members.size == 1 && value != null) {
            return referenced.takeIf { Json.parseToJsonElement(value) == kotlinx.serialization.json.JsonPrimitive(it) }
        }
        val hashes = linkedSetOf<String>()
        for (id in members) {
            if (id != mapping.syncId && !allowed(mapping, id)) continue
            val refs = database.syncBlobDao().listReferencesForOwner(mapping.syncSpaceId, SyncReplicationLane.ARTICLE_STATE.wireName,
                mapping.entityType, id, mapping.generation)
            refs.filter { it.referenceKind == SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND }.mapTo(hashes) { it.hash }
        }
        if (hashes.isEmpty()) return null
        return selectedHash(hashes, value)
    }

    /** 对没有字段寄存器的历史数据只接受唯一真实引用，不按列表顺序猜测。 */
    private fun selectedHash(hashes: Set<String>, value: String?): String? {
        if (value == null) return hashes.single()
        val hash = Json.parseToJsonElement(value)
        if (hash == JsonNull) return null
        return hash.jsonPrimitive.content.takeIf { it in hashes }
    }

    /** 同代墓碑和主动驱逐均优先于远端内容；驱逐不删除同步关系。 */
    private suspend fun allowed(mapping: SyncIdentityMappingEntity, id: String): Boolean {
        val tombstone = database.syncInboxDao().findTombstone(mapping.syncSpaceId, mapping.entityType, id)
        if (tombstone != null && tombstone.entityGeneration >= mapping.generation) return false
        if (database !== liveDatabase) {
            return !database.syncAliasDao().isLocallyEvicted(mapping.syncSpaceId, mapping.entityType, id,
                mapping.generation, SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND)
        }
        return !eviction.isEvicted(mapping.syncSpaceId, mapping.entityType, id, mapping.generation, SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND)
    }

    /** 同哈希重新抓取只补齐真实胜者的引用；不得把 B 的正文挪到物理行 A 并覆盖 A 的旧引用。 */
    internal suspend fun publishedOwner(mapping: SyncIdentityMappingEntity, hash: String): ReaderEntityKey? {
        val members = aliases.componentMembers(mapping.syncSpaceId, mapping.entityType, mapping.syncId, mapping.generation)
        val selected = winner(mapping, members) ?: return null
        if (selected.entityGeneration != mapping.generation) return null
        if (Json.parseToJsonElement(selected.valueJson) != kotlinx.serialization.json.JsonPrimitive(hash)) return null
        return ReaderEntityKey(selected)
    }

    /** 独立身份直接查当前寄存器；共享业务行按与分页安装相同的因果规则裁决。 */
    private fun winner(mapping: SyncIdentityMappingEntity, members: Set<String>): SyncFieldVersionEntity? {
        val field = SyncFieldStateRows.Field(mapping.syncSpaceId, mapping.entityType, mapping.syncId, SYNC_ARTICLE_FULL_CONTENT_FIELD)
        if (members.size == 1) return fields.find(field)
        val candidates = {
            members.asSequence().flatMap { id ->
                fields.candidates(SyncFieldStateRows.Candidates(field.copy(entitySyncId = id), mapping.generation))
            }
        }
        if (candidates().none()) return null
        val winner = resolver.resolveRecords(SYNC_ARTICLE_FULL_CONTENT_FIELD, candidates)
        return fields.selected(winner)
    }
}
