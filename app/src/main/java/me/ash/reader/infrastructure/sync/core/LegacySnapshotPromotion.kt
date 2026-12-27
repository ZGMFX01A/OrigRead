package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.ash.reader.infrastructure.db.AndroidDatabase

/** GC 证明与恢复接受都绑定已持久化范围。仅恢复接受绑定特定包，不能由普通稳定前缀代替。 */
class LegacySnapshotPromotion @Inject constructor(
    private val database: AndroidDatabase,
    private val ledger: AndroidSyncAuthLedgerService,
) {
    data class Request(val source: String, val lanes: Set<String>, val checkpoint: String, val now: Long, val authorize: suspend () -> Unit)

    /** 在 Reader 同一事务内比对当前授权、来源描述符和范围，再原子提交晋升。 */
    suspend fun promote(request: Request, target: SyncSnapshotClass): String = database.withTransaction {
        request.authorize()
        val dao = database.syncGenesisDao()
        val base = requireNotNull(dao.findBundle(request.source)) { "Snapshot bundle not found: ${request.source}" }
        require(base.snapshotClass == SyncSnapshotClass.WORKING.name || base.snapshotClass == target.name) {
            "Only WORKING Snapshot can be promoted to $target"
        }
        val manifest = SyncSnapshotWireCodec.projectManifest(base, dao.listShardDescriptors(request.source), request.lanes)
        val proof = checkpoint(manifest.syncSpaceId, request.checkpoint)
        require(coverageDominates(latestCheckpointCoverage(listOf(proof)), manifest.coverage)) {
            "$target Snapshot exceeds stable authorized coverage"
        }
        when (target) {
            SyncSnapshotClass.GC_BASELINE -> requireStable(manifest)
            SyncSnapshotClass.BOOTSTRAP_RECOVERY -> requireAccepted(manifest, proof)
            else -> error("Unexpected Snapshot promotion: $target")
        }
        val variant = SyncSnapshotWireCodec.toInternalBundle(manifest).copy(
            snapshotClass = target.name, authStabilityCheckpointId = request.checkpoint, createdAt = request.now,
        )
        dao.upsertBundle(variant)
        if (variant.snapshotBundleId != base.snapshotBundleId) {
            dao.copyScopedShards(request.source, variant.snapshotBundleId, request.lanes)
        }
        variant.snapshotBundleId
    }

    /** 过期 checkpoint 不能为已撤销成员重新授权。 */
    private suspend fun checkpoint(space: String, id: String): SyncAuthProtocolObject {
        val history = ledger.getAuthLedger(space)
        val latest = history.objects.lastOrNull { it.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT }
        require(latest != null && latest.authObjectId == id) { "Snapshot promotion requires the current AuthStabilityCheckpoint" }
        return latest
    }

    /** 仍有临时投影时，GC 不得丢失回滚前任及原始签名。 */
    private suspend fun requireStable(view: SyncSnapshotStreamManifestWire) {
        val provisional = database.syncInboxDao().provisionalStarts(view.syncSpaceId)
        for ((lane, actors) in view.coverage) for ((actor, prefix) in actors) {
            val first = provisional[lane to actor]
            check(first == null || first > prefix) {
                "GC_BASELINE contains provisional effect at $lane/$actor<=$prefix"
            }
        }
    }

    /** OWNER 只接受本次已协商范围的快照，不是未经收窄的来源。 */
    private fun requireAccepted(view: SyncSnapshotStreamManifestWire, proof: SyncAuthProtocolObject) {
        val payload = legacyJson.parseToJsonElement(proof.payloadJson).jsonObject
        require(payload["acceptedSnapshotBundleId"]?.jsonPrimitive?.content == view.snapshotBundleId) {
            "Recovery checkpoint does not accept Snapshot ${view.snapshotBundleId}"
        }
    }
}
