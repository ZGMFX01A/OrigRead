package me.ash.reader.llm.chat.data

import androidx.room.withTransaction
import javax.inject.Inject
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.core.SyncCoverage
import me.ash.reader.infrastructure.sync.core.SyncReaderCutPrefix
import me.ash.reader.infrastructure.sync.core.SyncReplicationLane
import me.ash.reader.infrastructure.sync.core.SyncStablePrefix
import me.ash.reader.infrastructure.sync.core.SyncTombstoneEntity
import me.ash.reader.infrastructure.sync.core.SyncVersionToken

/** 旧版 Chat 删除未必生成 Reader 墓碑。回收 Outbox 前，先让唯一剩余的删除证据独立持久化。 */
class LlmStableOutbox @Inject constructor(
    private val chat: LlmChatDatabase,
    private val reader: AndroidDatabase,
) {
    private data class Cut(val space: String, val actor: String, val prefix: Long)
    private data class Deletion(val sequence: Long, val marker: SyncTombstoneEntity)

    /** 稳定 GC 已持有投影屏障。任意一步失败都保留未完成的 Chat 草稿，下一轮按同一代次幂等恢复。 */
    suspend fun compact(space: String, coverage: SyncCoverage) {
        val lane = SyncReplicationLane.AI_HISTORY.wireName
        val cuts = coverage[lane] ?: return
        for ((actor, prefix) in cuts) preserve(Cut(space, actor, prefix))
        chat.withTransaction {
            for ((actor, prefix) in cuts) {
                val stable = SyncStablePrefix(space, SyncReaderCutPrefix(lane, actor, prefix))
                stable.deleteBuiltOutbox(chat.openHelper.writableDatabase)
            }
        }
    }

    /** 主库已回收的日志不能再作为外键来源；只保留稳定的原 Dot token。 */
    private suspend fun preserve(cut: Cut) {
        var after = 0L
        while (true) {
            val batch = read(cut, after)
            if (batch.isEmpty()) return
            reader.withTransaction {
                for (deletion in batch) reader.syncInboxDao().upsertTombstone(deletion.marker)
            }
            after = batch.last().sequence
        }
    }

    /** 沿 Chat 现有 actor/lane 唯一索引续读，永不加载 payload 或因果向量。 */
    private fun read(cut: Cut, after: Long): List<Deletion> {
        val lane = SyncReplicationLane.AI_HISTORY.wireName
        val sql = """SELECT sequence,entityType,entitySyncId,entityGeneration,createdAt FROM sync_outbox
            WHERE syncSpaceId=? AND actorIncarnationId=? AND replicationLaneId=? AND sequence>? AND sequence<=?
              AND status='BUILT' AND mutationType='GLOBAL_DELETE'
            ORDER BY sequence LIMIT ?"""
        val args = arrayOf(cut.space, cut.actor, lane, after, cut.prefix, DELETION_PAGE)
        return chat.openHelper.readableDatabase.query(sql, args).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val sequence = cursor.getLong(0)
                    add(Deletion(sequence, SyncTombstoneEntity(
                        syncSpaceId = cut.space, entityType = cursor.getString(1), entitySyncId = cursor.getString(2),
                        entityGeneration = cursor.getLong(3), updatedAt = cursor.getLong(4),
                        versionToken = SyncVersionToken.operation(cut.actor, lane, sequence),
                    )))
                }
            }
        }
    }

    private companion object {
        /** 限制单次 Reader 提交的历史墓碑条数，不截断稳定回收范围。 */
        const val DELETION_PAGE = 256
    }
}
