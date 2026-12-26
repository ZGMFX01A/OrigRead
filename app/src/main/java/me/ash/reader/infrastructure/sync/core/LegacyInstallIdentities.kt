package me.ash.reader.infrastructure.sync.core

import java.util.UUID
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** Reader 事务内按类型一次取回映射；新增或复活的代次立即供父依赖和字段校验使用。 */
internal class LegacyInstallIdentities(
    private val database: AndroidDatabase,
    private val scope: LegacyInstallScope,
    private val aliases: LegacyReaderAliases? = null,
) {
    private val mappings = mutableMapOf<String, MutableMap<String, SyncIdentityMappingEntity>>()

    /** 缓存只活在当前事务；别名投影之后的配置读取需要重新创建索引。 */
    private suspend fun index(type: String): MutableMap<String, SyncIdentityMappingEntity> =
        mappings.getOrPut(type) {
            database.syncIdentityMappingDao().findByType(scope.space, type).associateByTo(linkedMapOf()) { it.syncId }
        }

    suspend fun find(type: String, id: String) = index(type)[id]
    suspend fun all(type: SyncEntityType): Collection<SyncIdentityMappingEntity> = index(type.wireName).values

    private var older: String? = null
    // 只由实际存活记录填充；generationSummary 同时包含墓碑，本身不是复活证明。
    private val live = mutableMapOf<Pair<String, String>, Long>()

    /** 本机已见的新代可以由同包的真实活体证明，不能因同时保留的旧代删除记录而阻断重入。 */
    suspend fun validateDeletion(row: SyncTombstoneEntity) {
        val mapping = find(row.entityType, row.entitySyncId) ?: return
        val deletion = SyncProjectionDeletion(
            space = row.syncSpaceId, type = row.entityType, id = row.entitySyncId, generation = row.entityGeneration,
            liveGeneration = live[row.entityType to row.entitySyncId],
        )
        if (!deletion.covers(mapping.generation)) throw SyncLocalRecoverySnapshotRequiredException(
            "LOCAL_RECOVERY_REQUIRED: Snapshot tombstone ${row.entityType}/${row.entitySyncId} " +
                "generation ${row.entityGeneration} is behind local generation ${mapping.generation}",
        )
    }

    /** 全包证据完整后才允许发出恢复信号，不能让靠前的低代实体掩盖后续域缺失的签名。 */
    fun requireCurrentGenerations() {
        older?.let { throw SyncLocalRecoverySnapshotRequiredException(it) }
    }

    /** 在 STARTED 之前完整预检 Reader 和配置代次，不能等到配置替换后才发现需要逆向恢复。 */
    suspend fun validate(lane: LegacySnapshotLane) {
        when (lane.lane) {
            SyncReplicationLane.LIBRARY.wireName -> {
                lane.library.groups.forEach { requireCurrent("group", it.syncId, lane.generation("group", it.syncId)) }
                lane.library.feeds.forEach { requireCurrent("feed", it.syncId, lane.generation("feed", it.syncId)) }
            }
            SyncReplicationLane.ARTICLE_STATE.wireName -> lane.articles.articles.forEach {
                requireCurrent("article", it.syncId, lane.generation("article", it.syncId))
            }
            SyncReplicationLane.CONFIG.wireName -> lane.entities.map(::LegacyConfigRecord).forEach {
                requireCurrent(it.type.wireName, it.id, it.generation)
            }
        }
    }

    /** 旧包不具有覆盖更高代次本机状态的权限。 */
    private suspend fun requireCurrent(type: String, id: String, generation: Long) {
        live[type to id] = generation
        val existing = find(type, id) ?: return
        if (generation < existing.generation) {
            older = "LOCAL_RECOVERY_REQUIRED: Snapshot $type/$id generation $generation is behind local generation ${existing.generation}"
        }
    }

    /** 旧引用未声明父代次时只允许初始代的别名关系。 */
    fun related(type: String, id: String, generation: Long?): List<String> =
        aliases?.members(ReaderEntityKey(scope.space, type, id, generation ?: 0L)).orEmpty()

    /** 只有本机缺少直接映射时才借用同代别名行，不能把别名边退化成 URL 匹配。 */
    suspend fun member(type: String, id: String, generation: Long): SyncIdentityMappingEntity? {
        val rows = index(type)
        val key = ReaderEntityKey(scope.space, type, id, generation)
        return rows[id] ?: aliases?.members(key)?.firstNotNullOfOrNull { other ->
            rows[other]?.takeIf { it.generation == generation }
        }
    }

    /** 已存在身份不能回退；新身份的本地 ID 只从本机匹配结果或本机生成器取得。 */
    suspend fun bind(key: Key, generation: Long, create: () -> Local): SyncIdentityMappingEntity {
        val rows = index(key.type.wireName)
        val previous = member(key.type.wireName, key.id, generation)
        if (previous != null && previous.syncId != key.id) return previous
        val result = when {
            previous == null -> insert(key, generation, create())
            generation < previous.generation -> throw SyncLocalRecoverySnapshotRequiredException(
                "LOCAL_RECOVERY_REQUIRED: Snapshot ${key.type.wireName}/${key.id} generation $generation " +
                    "is behind local generation ${previous.generation}",
            )
            generation == previous.generation -> previous
            else -> previous.copy(generation = generation, updatedAt = scope.now)
                .also { database.syncIdentityMappingDao().update(it) }
        }
        rows[key.id] = result
        return result
    }

    /** 墓碑与存活实体使用同一事务索引，后续旧代见证不能冲掉较新的代次。 */
    suspend fun advance(mapping: SyncIdentityMappingEntity, generation: Long) {
        if (generation <= mapping.generation) return
        val next = mapping.copy(generation = generation, updatedAt = scope.now)
        database.syncIdentityMappingDao().update(next)
        index(mapping.entityType)[mapping.syncId] = next
    }

    /** 使用 ABORT 的单条插入保留原唯一键冲突语义，不能以 IGNORE 跳过重复身份。 */
    private suspend fun insert(key: Key, generation: Long, local: Local): SyncIdentityMappingEntity {
        val mapping = SyncIdentityMappingEntity(
            syncSpaceId = scope.space, entityType = key.type.wireName, localId = local.id,
            syncId = key.id, canonicalKey = local.canonicalKey, generation = generation,
            createdAt = scope.now, updatedAt = scope.now,
        )
        database.syncIdentityMappingDao().insert(mapping)
        return mapping
    }

    data class Key(val type: SyncEntityType, val id: String)
    data class Local(val id: String = UUID.randomUUID().toString(), val canonicalKey: String? = null)
}

/** 父实体复活后不能凭旧版省略的代次跨代关联。 */
internal fun SyncIdentityMappingEntity.requireSnapshotGeneration(expected: Long?, child: String) {
    if (expected == null && generation > 0L) {
        throw SnapshotCorruptedError("$child omits ${entityType}Generation for revived $entityType $syncId")
    }
    if (expected != null && generation != expected) {
        throw SnapshotCorruptedError("$child references $entityType $syncId generation $expected, but mapping is generation $generation")
    }
}
