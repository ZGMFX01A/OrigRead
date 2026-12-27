package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 同一签名覆盖向量只读取一次临时投影。最早未稳定序号在前缀内，即足以拒绝这个切点。 */
internal suspend fun SyncInboxDao.provisionalStarts(space: String): Map<Pair<String, String>, Long> =
    firstProvisionalEffects(space).associate { (lane, actor, sequence) -> (lane to actor) to sequence }

/** 晋升和压缩必须以当前已验签的 AUTH 历史为准，不依赖表内哈希的字典序。 */
class SyncStableCheckpoints @Inject constructor(
    private val database: AndroidDatabase,
    private val objects: SyncValidatedAuthObjects,
    private val keys: SyncDeviceSigningKeyStore,
) {
    data class Claim(val space: String, val id: String, val coverage: SyncCoverage)

    /** 只认可本机仍被授权的快照，且每条前缀都必须由同一份证明支配。 */
    suspend fun verify(claim: Claim, recoveryId: String? = null) {
        val history = database.syncAuthLedgerDao().list(claim.space).map(objects::decode)
        val checkpoint = history.asSequence()
            .filter { it.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT }
            .maxWithOrNull(AndroidSyncAuthLedgerService.AUTH_ORDER)
        check(checkpoint != null && checkpoint.authObjectId == claim.id) {
            "REBASE_UNSAFE: current checkpoint required for ${claim.space}"
        }
        verifyAuthority(history, checkpoint, recoveryId == null)
        val payload = objects.payload(checkpoint.payloadJson)
        if (recoveryId != null) check(payload["acceptedSnapshotBundleId"]?.jsonPrimitive?.content == recoveryId) {
            "REBASE_UNSAFE: OWNER acceptance does not name final recovery identity"
        }
        val accepted = payload.getValue("acceptedPrefixByActorLane").jsonObject.mapValues { (_, actors) ->
            actors.jsonObject.mapValues { (_, value) -> value.jsonPrimitive.long }
        }
        verifyEffects(claim, accepted)
    }

    /** GC 必须仍由 ACTIVE 空间的 OWNER 发布。Recovery 则使用显式命名该变体的独立 acceptance。 */
    private suspend fun verifyAuthority(
        history: List<SyncAuthProtocolObject>,
        checkpoint: SyncAuthProtocolObject,
        gc: Boolean,
    ) {
        val device = checkNotNull(database.syncRuntimeDao().findDeviceIdentity())
        val grant = checkNotNull(AndroidSyncAuthLedgerService.computeActiveGrant(history, device.deviceId)) {
            "REBASE_UNSAFE: Snapshot publisher has no active grant"
        }
        if (gc) {
            val binding = database.syncRuntimeDao().findBindingBySpace(checkpoint.syncSpaceId)
            check(grant.isOwner && binding?.lifecycleState == SyncSpaceLifecycleState.ACTIVE.name) {
                "REBASE_UNSAFE: GC requires an ACTIVE binding and the current OWNER"
            }
        }
        val signedBy = checkpoint.authorDeviceId
        val key = if (signedBy == device.deviceId) keys.publicKeySpkiBase64(signedBy)
            else issuerKey(history, checkpoint)
        check(SyncAuthWireCodec.verify(checkpoint, key, keys)) { "AUTH_FAILED: invalid checkpoint signature" }
    }

    /** 旧 OWNER 的证明仍按签发时的授权公钥核对，不借用转移后的本机密钥。 */
    private fun issuerKey(history: List<SyncAuthProtocolObject>, checkpoint: SyncAuthProtocolObject): String {
        val source = history.asSequence().filter {
            AndroidSyncAuthLedgerService.AUTH_ORDER.compare(it, checkpoint) < 0 && when (it.objectType) {
                SyncAuthObjectType.SPACE_ROOT -> it.authorDeviceId == checkpoint.authorDeviceId
                SyncAuthObjectType.OWNER_TRANSFER, SyncAuthObjectType.OWNER_RECOVERY, SyncAuthObjectType.MEMBER_GRANT ->
                    it.targetDeviceId == checkpoint.authorDeviceId
                else -> false
            }
        }.sortedWith(AndroidSyncAuthLedgerService.AUTH_ORDER.reversed())
        return source.firstNotNullOf { entry ->
            val payload = objects.payload(entry.payloadJson)
            (payload["ownerPublicKeySpkiBase64"] ?: payload["publicKeySpkiBase64"])?.jsonPrimitive?.content
        }
    }

    /** 已应用但仍可撤销的投影不能进入稳定基线，哪怕对应操作尚未出现在本机日志里。 */
    private suspend fun verifyEffects(claim: Claim, accepted: SyncCoverage) {
        val provisional = database.syncInboxDao().provisionalStarts(claim.space)
        for ((lane, actors) in claim.coverage) {
            for ((actor, prefix) in actors) {
                val stable = accepted[lane]?.get(actor) ?: 0L
                check(stable >= prefix) {
                    "REBASE_UNSAFE: Snapshot exceeds stable authorized coverage at $lane/$actor: $prefix > $stable"
                }
                val first = provisional[lane to actor]
                check(first == null || first > prefix) {
                    "REBASE_UNSAFE: Snapshot contains provisional effects at $lane/$actor<=$prefix"
                }
            }
        }
    }
}
