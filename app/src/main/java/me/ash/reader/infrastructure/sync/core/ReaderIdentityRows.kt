package me.ash.reader.infrastructure.sync.core

import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** 只处理 Reader 身份与父引用。延迟缺失依赖，已删除或过期的父代次不允许重新挂接。 */
internal class ReaderIdentityRows(
    private val database: AndroidDatabase,
    private val aliases: AndroidSyncAliasResolver,
) {
    data class FeedRow(val mapping: SyncIdentityMappingEntity, val feed: Feed)
    data class Target(val account: Int, val mapping: SyncIdentityMappingEntity?)

    /** 删除由别名组件统一检查依赖、级联清理；旧代次不能再写入复活后的业务行。 */
    suspend fun target(operation: SyncOperationEntity): Target? {
        val entity = ReaderEntityKey(operation)
        val account = account(entity.space)
        if (operation.operationType == SyncMutationType.GLOBAL_DELETE.name) {
            aliases.applyGlobalDelete(operation)
            return null
        }
        if (deleted(entity)) return null
        val mapping = aliases.resolveMapping(entity.space, entity.type, entity.id, entity.generation)
        if (mapping != null) return Target(account, mapping)
        val existing = direct(entity)
        if (existing != null && existing.generation > entity.generation) return null
        if (existing == null) return Target(account, null)
        if (entity.type == SyncEntityType.GROUP.wireName) {
            return Target(account, restoreGroupMappingGeneration(database, GroupGenerationRestore(operation, account)))
        }
        if (operation.operationType != SyncMutationType.UPSERT.name) throw SyncApplyDeferredException("Missing ${entity.type} generation")
        return Target(account, bind(entity, existing, existing.localId))
    }

    /** 撤销只更新仍属于同一代次的业务行，过期字段不影响已复活实体。 */
    suspend fun restore(entity: ReaderEntityKey): Target? {
        val mapping = aliases.resolveMapping(entity.space, entity.type, entity.id, entity.generation)
        if (mapping == null && direct(entity)?.let { it.generation > entity.generation } == true) return null
        if (deleted(entity)) return null
        if (mapping == null) throw SyncRebaseUnsafeException("REBASE_UNSAFE: missing ${entity.type} identity")
        return Target(account(entity.space), mapping)
    }

    suspend fun account(space: String): Int = database.syncRuntimeDao().findBindingBySpace(space)?.localAccountId
        ?: throw SyncApplyDeferredException("Missing local Space binding")

    suspend fun direct(entity: ReaderEntityKey) =
        database.syncIdentityMappingDao().findBySyncId(entity.space, entity.type, entity.id)

    suspend fun deleted(entity: ReaderEntityKey): Boolean =
        database.syncInboxDao().findTombstone(entity.space, entity.type, entity.id)
            ?.let { it.entityGeneration >= entity.generation } == true

    /** 配置与复活的业务实体沿用本机主键，不改变首次建立的候选身份。 */
    suspend fun bind(entity: ReaderEntityKey, previous: SyncIdentityMappingEntity?, localId: String): SyncIdentityMappingEntity {
        if (previous == null) return insert(entity, localId)
        check(previous.localId == localId) { "${entity.type} mapping localId mismatch" }
        if (previous.generation == entity.generation) return previous
        check(previous.generation < entity.generation) { "Cannot bind an older generation" }
        val updated = previous.copy(generation = entity.generation, updatedAt = System.currentTimeMillis())
        database.syncIdentityMappingDao().update(updated)
        return updated
    }

    /** 创建业务行时只登记最终投影值的候选键；后续普通编辑不重算。 */
    suspend fun insert(entity: ReaderEntityKey, localId: String, canonicalKey: String? = null): SyncIdentityMappingEntity {
        val now = System.currentTimeMillis()
        val mapping = SyncIdentityMappingEntity(entity.space, entity.type, localId, entity.id,
            canonicalKey = canonicalKey, generation = entity.generation, createdAt = now, updatedAt = now)
        database.syncIdentityMappingDao().insert(mapping)
        return mapping
    }

    /** 一个父引用仅查询一次 Feed 行，文章可直接使用同一映射的 canonicalKey。 */
    suspend fun feed(space: String, ref: ReaderParent, account: Int): FeedRow? {
        val entity = ReaderEntityKey(space, "feed", ref.id, ref.generation ?: 0L)
        val mapping = parent(entity, ref) ?: return null
        val feed = database.feedDao().queryById(mapping.localId) ?: return missing(entity)
        check(feed.accountId == account) { "Feed belongs to another account" }
        return FeedRow(mapping, feed)
    }

    /** 订阅关系的分组也必须在当前账号内。 */
    suspend fun group(space: String, ref: ReaderParent, account: Int): String? {
        val entity = ReaderEntityKey(space, "group", ref.id, ref.generation ?: 0L)
        val mapping = parent(entity, ref) ?: return null
        val group = database.groupDao().queryById(mapping.localId) ?: return missing(entity)
        check(group.accountId == account) { "Group belongs to another account" }
        return group.id
    }

    /** 旧协议只认零代直接映射；显式代次可由同代别名满足。 */
    private suspend fun parent(entity: ReaderEntityKey, ref: ReaderParent): SyncIdentityMappingEntity? {
        val mapping = if (ref.generation == null) direct(entity) else {
            aliases.resolveMapping(entity.space, entity.type, entity.id, entity.generation) ?: direct(entity)
        }
        if (mapping == null || mapping.generation < entity.generation) return missing(entity)
        return mapping.takeIf { it.generation == entity.generation }
    }

    /** 只有墓碑能把缺行解释为已消费的过期引用。 */
    private suspend fun missing(entity: ReaderEntityKey): Nothing? {
        if (deleted(entity)) return null
        throw SyncMissingParentException("Waiting for ${entity.type} ${entity.id} generation ${entity.generation}",
            SyncPagedEntityDependencies.Parent(entity.type, entity.id, entity.generation))
    }
}
