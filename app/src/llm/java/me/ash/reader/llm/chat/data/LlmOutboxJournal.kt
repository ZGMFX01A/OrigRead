package me.ash.reader.llm.chat.data

import androidx.room.withTransaction
import javax.inject.Inject
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.core.SyncAppliedFrontierEntity
import me.ash.reader.infrastructure.sync.core.SyncMutationType
import me.ash.reader.infrastructure.sync.core.SyncOutboxAllocator
import me.ash.reader.infrastructure.sync.core.SyncOutboxDraft
import me.ash.reader.infrastructure.sync.core.SyncReplicationLane
import me.ash.reader.infrastructure.sync.core.SyncWritableActorContext
import me.ash.reader.infrastructure.sync.identity.SyncCanonicalIdentity
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** Chat 持有 AI_HISTORY 的映射、写者和 Outbox；三者与业务修改由同一数据库提交。 */
class LlmOutboxJournal @Inject constructor(
    private val chat: LlmChatDatabase,
    private val reader: AndroidDatabase,
    private val allocator: SyncOutboxAllocator,
) {
    /** 调用方已持有投影屏障。先读取 Reader，不允许持有 Chat 写锁再进入 Reader。 */
    suspend fun <T> commit(
        context: SyncWritableActorContext,
        drafts: List<LlmSyncMutationDraft>,
        mutate: suspend () -> T,
    ): T {
        if (drafts.isEmpty()) return mutate()
        val space = context.syncSpaceId
        val frontiers = reader.syncInboxDao().listCoverage(space).map {
            SyncAppliedFrontierEntity(space, it.replicationLaneId, it.actorIncarnationId, it.appliedPrefix, it.updatedAt)
        }
        val deletions = committedDeletions(space, drafts)
        return chat.withTransaction {
            for (draft in drafts) {
                val row = mapping(space, draft)
                val owner = if (draft.mutationType == SyncMutationType.RELATION_SET) {
                    reattach(row, deletions[row.entityType to row.syncId])
                } else row
                // 关系重新附加会读取同事务内刚写入的删除，不能将映射解析移到整批之前。
                val payload = SyncOutboxDraft(
                    entityType = owner.entityType, entitySyncId = owner.syncId, entityGeneration = owner.generation,
                    mutationType = draft.mutationType, payloadJson = draft.payloadJson,
                )
                val entry = SyncOutboxAllocator.Entry(SyncReplicationLane.AI_HISTORY, payload)
                allocator.allocate(chat.syncOutboxDao(), context, SyncOutboxAllocator.Batch(listOf(entry), frontiers))
            }
            mutate()
        }
    }

    /** 只追踪已有映射的关系。Reader 提交可能落后于 Chat 删除，也可能已回收本机草稿。 */
    private suspend fun committedDeletions(
        space: String,
        drafts: List<LlmSyncMutationDraft>,
    ): Map<Pair<String, String>, Long> {
        val existing = drafts.filter { it.mutationType == SyncMutationType.RELATION_SET }.mapNotNull {
            chat.syncIdentityMappingDao().findByLocalId(space, it.entityType.wireName, it.localId)
        }
        val deleted = mutableMapOf<Pair<String, String>, Long>()
        for ((type, rows) in existing.groupBy { it.entityType }) {
            for (batch in rows.map { it.syncId }.distinct().chunked(RELATION_BATCH)) {
                val journal = chat.syncIdentitySourceDao().journalDeletions(space, type, batch)
                    .associate { it.entitySyncId to it.generation }
                for (id in batch) {
                    val marker = reader.syncInboxDao().findTombstone(space, type, id)
                    deleted[type to id] = listOfNotNull(marker?.entityGeneration, journal[id]).maxOrNull() ?: continue
                }
            }
        }
        return deleted
    }

    /** 离线删除可能仍在 Chat，尚未生成 Reader 日志；同一代只在第一次重新附加时提升。 */
    private suspend fun reattach(row: SyncIdentityMappingEntity, remote: Long?): SyncIdentityMappingEntity {
        val local = chat.syncIdentitySourceDao().lastLocalDeletion(row.syncSpaceId, row.entityType, row.syncId)
        val deleted = listOfNotNull(local, remote).maxOrNull() ?: return row
        if (row.generation > deleted) return row
        val revived = row.copy(generation = deleted + 1L, updatedAt = System.currentTimeMillis())
        chat.syncIdentityMappingDao().update(revived)
        return revived
    }

    /** 复用本地到同步身份的稳定映射；关系重建只改变代次、不重分配 ID。 */
    private suspend fun mapping(space: String, draft: LlmSyncMutationDraft): SyncIdentityMappingEntity {
        val dao = chat.syncIdentityMappingDao()
        val type = draft.entityType.wireName
        dao.findByLocalId(space, type, draft.localId)?.let { return it }
        val now = System.currentTimeMillis()
        val row = SyncIdentityMappingEntity(
            syncSpaceId = space, entityType = type, localId = draft.localId,
            syncId = SyncCanonicalIdentity.adoptUuidOrNull(draft.localId) ?: SyncCanonicalIdentity.newSyncId(),
            createdAt = now, updatedAt = now,
        )
        dao.insert(row)
        return row
    }

    private companion object {
        /** Android SQLite 最低支持 999 个绑定参数，除关系 ID 外还需绑定空间和类型。 */
        const val RELATION_BATCH = 997
    }
}
