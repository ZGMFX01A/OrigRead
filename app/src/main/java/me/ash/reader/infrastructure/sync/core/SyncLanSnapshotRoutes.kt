package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 当前 LAN 兼容版本只允许分页传输和独立的 OWNER 接受证明，旧单包能力仍由云端路径承担。 */
class SyncLanSnapshotRoutes @Inject constructor(
    private val database: AndroidDatabase,
    private val ledger: AndroidSyncAuthLedgerService,
    private val pages: SyncPagedSnapshotRoutes,
) {
    /** 页操作保留既有路由的请求与响应类型，绝不走旧版整库安装。 */
    internal suspend fun handle(call: LanSpaceCall): LanHttpResponse {
        when (call.segments.getOrNull(5)) {
            "pages" -> {
                val response = pages.handle(SyncPagedSnapshotRoutes.Request(
                    space = call.space, peer = call.peer, method = call.method,
                    segments = call.segments, query = call.query, body = call.request.body,
                ))
                return LanHttpResponse(response.status, "application/json; charset=utf-8", response.body)
            }
            "accept" -> if (call.method == "POST") return accept(call)
        }
        return lanJson(409, LanHttpError("SNAPSHOT_INCOMPATIBLE", "LAN requires paged Snapshot routes"))
    }

    /** OWNER 在校验与提交之间不可切换；已存在的同名证明同样必须逐项一致且仍为最新。 */
    private suspend fun accept(call: LanSpaceCall): LanHttpResponse {
        val id = requireNotNull(call.action)
        val entry = SyncStrictJson.parse(call.request.body).jsonObject["acceptance"]
            ?: throw IllegalArgumentException("SNAPSHOT_INCOMPATIBLE: recovery acceptance is required")
        val proof = lanWire.decodeFromJsonElement(SyncAuthProtocolObject.serializer(), entry)
        database.syncProjectionMutex.withLock {
            database.withTransaction {
                requireCandidate(call.space, id, proof)
                val history = ledger.getAuthLedger(call.space)
                val owner = history.ownerDeviceId ?: error("AUTH_FAILED: Sync Space has no current OWNER")
                require(proof.authorDeviceId == owner && proof.ownerDeviceId == owner) {
                    "AUTH_FAILED: recovery acceptance is not issued by the current OWNER"
                }
                val updated = ledger.appendAuthObjects(call.space, listOf(proof))
                require(updated.authStabilityCheckpointId == proof.authObjectId) {
                    "SNAPSHOT_INCOMPATIBLE: recovery acceptance is not the current AUTH checkpoint"
                }
            }
        }
        return lanJson(200, buildJsonObject {
            put("ok", true)
            put("snapshotBundleId", id)
            put("authStabilityCheckpointId", proof.authObjectId)
        })
    }

    /** 检查待发布变体而非本机预览；确认签名既绑定同一空间，也明确点名该候选。 */
    private suspend fun requireCandidate(space: String, id: String, proof: SyncAuthProtocolObject) {
        val bundle = database.syncGenesisDao().findBundle(id)
            ?: error("SNAPSHOT_INCOMPATIBLE: recovery Snapshot candidate was not found")
        require(bundle.syncSpaceId == space && proof.syncSpaceId == space) {
            "SNAPSHOT_INCOMPATIBLE: Snapshot or acceptance belongs to a different Sync Space"
        }
        require(bundle.snapshotClass == SyncSnapshotClass.BOOTSTRAP_RECOVERY.name) {
            "SNAPSHOT_INCOMPATIBLE: only BOOTSTRAP_RECOVERY Snapshot may be accepted"
        }
        require(proof.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT) {
            "SNAPSHOT_INCOMPATIBLE: recovery acceptance must be an AUTH stability checkpoint"
        }
        require(bundle.authStabilityCheckpointId == proof.authObjectId) {
            "SNAPSHOT_INCOMPATIBLE: recovery Snapshot references a different AUTH checkpoint"
        }
        val payload = lanWire.parseToJsonElement(proof.payloadJson).jsonObject
        require(payload["acceptedSnapshotBundleId"]?.jsonPrimitive?.content == id) {
            "SNAPSHOT_INCOMPATIBLE: OWNER acceptance does not name this Snapshot candidate"
        }
    }
}
