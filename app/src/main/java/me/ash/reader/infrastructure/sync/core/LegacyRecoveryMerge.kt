package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 只合并已经验签的目标与本次实际捕获的固定视图。结果为本机新工作包，签名留到真正导出时再做。 */
class LegacyRecoveryMerge @Inject constructor(
    private val database: AndroidDatabase,
    private val export: LegacySnapshotExport,
) {
    internal data class Input(
        val source: String, val target: SyncSnapshotBundleWire, val lanes: Set<String>, val now: Long,
        val authorize: suspend () -> Unit, val verified: VerifiedRecoveryFields,
    )

    /** 合并后覆盖双方是恢复成功的前提；写入前不能推进任何接收回执。 */
    internal suspend fun persist(input: Input): String {
        input.authorize()
        val (source, target, lanes, now) = input
        val dao = database.syncGenesisDao()
        val base = requireNotNull(dao.findBundle(source)) { "Local recovery Snapshot bundle not found: $source" }
        require(target.syncSpaceId == base.syncSpaceId) { "REBASE_UNSAFE: cannot merge Snapshots from different Sync Spaces" }
        val session = requireNotNull(dao.findPublishedSessionForBundle(base.syncSpaceId, source)) {
            "Genesis session is missing for recovery Snapshot merge"
        }
        val cut = requireNotNull(session.crossDbCutId) { "Genesis session has no cross-database cut for recovery Snapshot merge" }
        check(cut == base.crossDbCutId) { "SNAPSHOT_CONFLICT: recovery source no longer matches its published cut" }
        val local = export.wire(source, lanes)
        val merged = SyncSnapshotRecoveryMergeEngine.merge(local, target, SyncSnapshotRecoveryMergeEngine.Selection(lanes, now, input.verified))
        require(coverageDominates(merged.coverage, local.coverage)) {
            "REBASE_UNSAFE: merged recovery Snapshot does not dominate local recovery state"
        }
        require(coverageDominates(merged.coverage, target.coverage.filterKeys { it in lanes })) {
            "REBASE_UNSAFE: merged recovery Snapshot does not dominate target Snapshot"
        }
        val unsigned = local.copy(
            snapshotBundleId = mergedId(input, local.rootHash), snapshotClass = SyncSnapshotClass.WORKING.name,
            capturedAt = now, shards = merged.shards, coverage = merged.coverage, crossDbCutId = cut,
            authStabilityCheckpoint = null, coverageCommitment = null, authorSignature = null,
        )
        val result = unsigned.copy(rootHash = SyncSnapshotWireCodec.richRootHash(unsigned))
        val bundle = SyncSnapshotWireCodec.toInternalBundle(result)
        val shards = SyncSnapshotWireCodec.toInternalShards(result)
        database.withTransaction {
            input.authorize()
            dao.upsertBundle(bundle)
            for (row in shards) dao.upsertShard(row)
        }
        return result.snapshotBundleId
    }

    /** 保留旧版恢复身份算法；同一对输入与策略在断线重入时定位相同工作包。 */
    private fun mergedId(input: Input, localRoot: String): String {
        val key = buildJsonObject {
            put("localRootHash", localRoot)
            put("targetRootHash", input.target.rootHash)
            put("lanes", legacyJson.encodeToJsonElement(input.lanes.sorted()))
        }
        val stamp = SyncGenesisCodec.hashCanonicalJson(key.toString()).take(STAMP_LENGTH)
        return input.source.substringBefore(":merge:") + ":merge:" + stamp
    }

    private companion object {
        /** 既有合并包 ID 使用根承诺的前 24 个十六进制字符。 */
        const val STAMP_LENGTH = 24
    }
}
