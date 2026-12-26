package me.ash.reader.infrastructure.sync.identity

data class SyncIdentitySeed(
    val localId: String,
    val canonicalKey: String? = null,
    val preferredSyncId: String? = null,
)

data class SyncCanonicalKeyConflict(
    val entityType: SyncEntityType,
    val localId: String,
    val storedCanonicalKey: String,
    val candidateCanonicalKey: String,
)

data class SyncIdentityTypeBackfillResult(
    val entityType: SyncEntityType,
    val scanned: Int,
    val created: Int,
    val canonicalKeysFilled: Int,
    val conflicts: List<SyncCanonicalKeyConflict>,
)

data class GenesisIdentityBackfillReport(
    val syncSpaceId: String,
    val results: List<SyncIdentityTypeBackfillResult>,
) {
    val scanned: Int get() = results.sumOf { it.scanned }
    val created: Int get() = results.sumOf { it.created }
    val canonicalKeysFilled: Int get() = results.sumOf { it.canonicalKeysFilled }
    val conflicts: List<SyncCanonicalKeyConflict> get() = results.flatMap { it.conflicts }
}

/** 一个库内同一空间的身份回填。调用方拥有事务；本操作只修复映射，不生成日志或改变绑定状态。 */
class SyncIdentityBackfillSupport(
    private val dao: SyncIdentityMappingDao,
    private val space: String,
    private val now: Long,
) {
    /** 后续关系必须使用真正落库的端点 ID，不能按临时种子推算。 */
    data class Batch(val report: SyncIdentityTypeBackfillResult, val rows: Map<String, SyncIdentityMappingEntity>)

    /** 同一类型只读取一次旧映射。业务拥有者根据原始身份生成候选，不用逐行查库。 */
    suspend fun fill(type: SyncEntityType, seeds: (Map<String, SyncIdentityMappingEntity>) -> List<SyncIdentitySeed>): Batch {
        val previous = mappings(type)
        val input = seeds(previous).distinctBy(SyncIdentitySeed::localId)
        val inserts = mutableListOf<SyncIdentityMappingEntity>()
        val updates = mutableListOf<SyncIdentityMappingEntity>()
        val conflicts = mutableListOf<SyncCanonicalKeyConflict>()
        for (seed in input) {
            require(seed.localId.isNotBlank()) { "${type.wireName} localId must not be blank" }
            val stored = previous[seed.localId]
            val key = seed.canonicalKey
            when {
                stored == null -> inserts.add(create(type, seed))
                key == null || stored.canonicalKey == key -> continue
                stored.canonicalKey == null -> updates.add(stored.copy(canonicalKey = key, updatedAt = now))
                else -> conflicts.add(SyncCanonicalKeyConflict(
                    entityType = type, localId = seed.localId, storedCanonicalKey = stored.canonicalKey, candidateCanonicalKey = key,
                ))
            }
        }
        val saved = if (inserts.isEmpty() && updates.isEmpty()) previous else save(type, inserts, updates)
        val missing = input.filterNot { it.localId in saved }
        check(missing.isEmpty()) {
            "Identity backfill left unmapped ${type.wireName} rows: ${missing.take(ERROR_EXAMPLES).map { it.localId }}"
        }
        val report = SyncIdentityTypeBackfillResult(
            entityType = type, scanned = input.size, created = inserts.size, canonicalKeysFilled = updates.size, conflicts = conflicts,
        )
        return Batch(report, saved)
    }

    /** INSERT IGNORE 可能撞到另一个本地实体的同步 ID，必须校验最终落库结果。 */
    private suspend fun save(type: SyncEntityType, inserts: List<SyncIdentityMappingEntity>, updates: List<SyncIdentityMappingEntity>)
        : Map<String, SyncIdentityMappingEntity> {
        if (inserts.isNotEmpty()) dao.insertAllIgnore(inserts)
        if (updates.isNotEmpty()) dao.updateAll(updates)
        return mappings(type)
    }

    /** 同一事务内为关系查找建立一次本地键索引。 */
    private suspend fun mappings(type: SyncEntityType) =
        dao.findByType(space, type.wireName).associateBy(SyncIdentityMappingEntity::localId)

    /** 首个身份使用既有确定性规则或持久随机 ID，不能使用业务主键代替。 */
    private fun create(type: SyncEntityType, seed: SyncIdentitySeed) = SyncIdentityMappingEntity(
        syncSpaceId = space, entityType = type.wireName, localId = seed.localId,
        syncId = seed.preferredSyncId ?: SyncCanonicalIdentity.newSyncId(),
        canonicalKey = seed.canonicalKey, generation = 0, createdAt = now, updatedAt = now,
    )

    companion object {
        /** 限定错误中展示的缺失主键样例数，不截断检查。 */
        private const val ERROR_EXAMPLES = 3

        /** 仅主库创建空间；同一 ID 的重复回填沿用首次创建时间。 */
        suspend fun ensureSpace(
            dao: SyncSpaceDao,
            syncSpaceId: String,
            now: Long,
        ): SyncSpaceEntity {
            require(syncSpaceId.isNotBlank()) { "syncSpaceId must not be blank" }
            dao.findById(syncSpaceId)?.let { return it }
            dao.insertIgnore(
                SyncSpaceEntity(
                    syncSpaceId = syncSpaceId,
                    createdAt = now,
                    updatedAt = now,
                )
            )
            return checkNotNull(dao.findById(syncSpaceId)) { "Failed to persist SyncSpace $syncSpaceId" }
        }
    }
}
