package me.ash.reader.infrastructure.sync.core

import me.ash.reader.infrastructure.db.AndroidDatabase

/** 在撤销写事务内读取证据。快照、LAN 可转发上界和本机尚未确认的签名都不构成撤销切点。 */
internal class SyncRevocationCut(
    private val database: AndroidDatabase,
    private val space: String,
    private val device: String,
) {
    /** 保留所有作者的真实 retained；只有目标设备绑定的 actor 能从已有签名证明接续实收日志。 */
    fun resolve(retained: SyncCoverage, previous: SyncCoverage): SyncCoverage {
        if (previous.isEmpty()) return retained
        val bound = boundActors()
        val cut = retained.mapValues { it.value.toMutableMap() }.toMutableMap()
        for ((lane, actors) in previous) {
            for ((actor, stable) in actors) {
                if (actor !in bound) continue
                val floor = maxOf(stable, retained[lane]?.get(actor) ?: 0L)
                val end = acceptedTail(SyncReaderCutPrefix(lane, actor, floor))
                cut.getOrPut(lane) { mutableMapOf() }[actor] = end
            }
        }
        return cut
    }

    /** 验收对端撤销时，签名下限不依赖当前是否还存在本地 coverage 行。只对低于下限的项查归属。 */
    suspend fun requireStable(cut: SyncCoverage, previous: SyncCoverage) {
        for ((lane, actors) in previous) {
            for ((actor, stable) in actors) {
                if ((cut[lane]?.get(actor) ?: 0L) >= stable) continue
                check(!database.syncOperationDao().hasActorAuthor(space, actor, device)) {
                    "AUTH cutoff cannot cross an AuthStabilityCheckpoint"
                }
            }
        }
    }

    /** 压缩清除日志后归属仍然有效，不能按设备 ID 文本前缀猜测作者。 */
    private fun boundActors(): Set<String> {
        val actors = mutableSetOf<String>()
        database.openHelper.writableDatabase.query(
            "SELECT actorIncarnationId FROM sync_actor_author WHERE syncSpaceId=? AND authorDeviceId=?",
            arrayOf(space, device),
        ).use { rows ->
            while (rows.moveToNext()) actors.add(rows.getString(0))
        }
        return actors
    }

    /** 只读已验签入库且 Dot 相同的收件序号；遇缺件、拒绝或隔离立即停止，不回写持有进度。 */
    private fun acceptedTail(prefix: SyncReaderCutPrefix): Long {
        var end = prefix.sequence
        database.openHelper.writableDatabase.query(
            """SELECT i.sequence FROM sync_inbox_operation i
               JOIN sync_operation_log o ON o.operationId=i.operationId AND o.syncSpaceId=i.syncSpaceId
                 AND o.actorIncarnationId=i.actorIncarnationId AND o.replicationLaneId=i.replicationLaneId
                 AND o.sequence=i.sequence
               WHERE i.syncSpaceId=? AND i.actorIncarnationId=? AND i.replicationLaneId=? AND i.sequence>?
                 AND i.state!='REJECTED' AND o.authorDeviceId=? AND o.buildStatus='SIGNED' AND o.authorSignature!=''
                 AND NOT EXISTS (SELECT 1 FROM sync_actor_isolation WHERE syncSpaceId=? AND actorIncarnationId=?)
               ORDER BY i.sequence""",
            arrayOf(space, prefix.actor, prefix.lane, end, device, space, prefix.actor),
        ).use { rows ->
            while (rows.moveToNext() && rows.getLong(0) == end + 1L) end++
        }
        return end
    }
}
