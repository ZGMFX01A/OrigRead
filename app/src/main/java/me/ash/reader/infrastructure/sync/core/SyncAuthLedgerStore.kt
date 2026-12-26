package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import kotlinx.coroutines.sync.withLock
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 每批 AUTH 的提交时刻与首次配对时已核对的静态密钥；普通同步无引导凭据。 */
data class SyncAuthAppend(
    val now: Long = System.currentTimeMillis(),
    val pin: SyncConfirmedIdentity? = null,
)

/** 授权事务所有者。缓存只投影已提交的完整历史，配对与撤销的外层事务自行负责提交后发布。 */
class SyncAuthLedgerStore @Inject constructor(
    private val database: AndroidDatabase,
    private val remoteApply: SyncRemoteApplyCoordinator,
    private val validated: SyncValidatedAuthObjects,
) {
    /** 只复用正文相同的解码结果；DAO 的行顺序按 ID，不能替代签发次序。 */
    internal suspend fun read(space: String): SyncAuthLedgerPage {
        val rows = database.syncAuthLedgerDao().list(space)
        val objects = rows.map(validated::decode).sortedWith(AndroidSyncAuthLedgerService.AUTH_ORDER)
        val checkpoint = objects.findLast { it.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT }
        return SyncAuthLedgerPage(
            objects = objects,
            authEpoch = objects.lastOrNull()?.authEpoch ?: 0L,
            ownerDeviceId = objects.lastOrNull()?.ownerDeviceId,
            authStabilityCheckpointId = checkpoint?.authObjectId,
        )
    }

    /** 外层 Room 事务已持有投影锁；单独的 AUTH 请求则按投影锁、Room 写事务的次序进入。 */
    internal suspend fun commit(
        space: String,
        batch: List<SyncAuthProtocolObject>,
        write: suspend (SyncAuthLedgerPage) -> Unit,
    ): SyncAuthLedgerPage {
        if (database.inTransaction()) {
            write(read(space))
            return read(space)
        }
        return database.syncProjectionMutex.withLock {
            if (batch.isNotEmpty()) database.withTransaction { write(read(space)) }
            publish(space)
        }
    }

    /** 手动配对与撤销提交后按持久历史刷新，不能泄露未提交的设备或撤销状态。 */
    internal suspend fun publish(space: String): SyncAuthLedgerPage {
        check(!database.inTransaction()) { "AUTH peer cache cannot be published before the Room transaction commits" }
        val current = read(space)
        remoteApply.applyAuthLedger(space, current.objects)
        return current
    }

    /** 首次配对只能信任核对过的根，普通端点不能从网络正文临时建立信任。 */
    internal fun rootKey(entry: SyncAuthProtocolObject, pin: SyncConfirmedIdentity?): String? {
        if (pin == null) return remoteApply.trustedPeer(entry.syncSpaceId, entry.authorDeviceId)?.publicKeySpkiBase64
        check(pin.deviceId == entry.authorDeviceId && entry.ownerDeviceId == pin.deviceId) {
            "AUTH_FAILED: pairing bootstrap root does not belong to the confirmed peer"
        }
        return pin.publicKeySpkiBase64
    }

    /** 先校验切点并回滚临时投影，再追加授权、更新名册和晋升稳定记录，全部共用当前事务。 */
    internal suspend fun persist(entry: SyncAuthProtocolObject, row: SyncAuthLedgerEntity, chain: SyncAuthChain) {
        when (entry.objectType) {
            SyncAuthObjectType.MEMBER_REVOKE, SyncAuthObjectType.OWNER_TRANSFER, SyncAuthObjectType.OWNER_RECOVERY -> {
                requireStableCut(entry, chain.stableCoverage())
                remoteApply.rollbackAuthorization(entry, row.updatedAt)
            }
            else -> Unit
        }
        database.syncAuthLedgerDao().upsertAll(listOf(row))
        syncDurableTrustFromAuthObject(entry.syncSpaceId, entry, row.updatedAt)
        if (entry.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT) {
            remoteApply.promoteStableAuthorization(entry.syncSpaceId, entry)
        }
    }

    /** 换代覆盖全空间；成员撤销只约束目标设备已绑定的作者。签名证明与本地 GC 都是下限。 */
    private suspend fun requireStableCut(obj: SyncAuthProtocolObject, stable: SyncCoverage) {
        val member = obj.objectType == SyncAuthObjectType.MEMBER_REVOKE
        val cut = if (member) checkNotNull(obj.revokeCutoffByActorLane) { "MEMBER_REVOKE requires a cutoff" }
            else obj.previousEpochFinalAcceptedPrefixByActorLane
        if (member) {
            SyncRevocationCut(database, obj.syncSpaceId, checkNotNull(obj.targetDeviceId)).requireStable(cut, stable)
        } else {
            check(coverageDominates(cut, stable)) { "Owner epoch cut cannot cross an AuthStabilityCheckpoint" }
        }
        for (row in database.syncInboxDao().listCoverage(obj.syncSpaceId)) {
            if ((cut[row.replicationLaneId]?.get(row.actorIncarnationId) ?: 0L) >= row.stableGcPrefix) continue
            check(member && !database.syncOperationDao().hasActorAuthor(obj.syncSpaceId, row.actorIncarnationId, checkNotNull(obj.targetDeviceId))) {
                "AUTH cutoff cannot revoke stable history"
            }
        }
    }

    /** 撤销同步禁用已持久配对的所有端点，不能等下次启动刷新才生效。 */
    private suspend fun syncDurableTrustFromAuthObject(
        syncSpaceId: String,
        obj: SyncAuthProtocolObject,
        now: Long,
    ) {
        val deviceId = obj.membershipTarget() ?: return
        val trusted = database.syncTrustedDeviceDao().find(syncSpaceId, deviceId) ?: return
        val issued = obj.identityKey()?.second
        // 账本可以授予新密钥，但只有当面配对才能替换 TLS 固定身份。等待重新确认时停用旧端点。
        val nextState = when {
            obj.objectType == SyncAuthObjectType.MEMBER_REVOKE -> "REVOKED"
            issued != null && trusted.staticPublicKey != issued -> "PROVISIONAL"
            else -> "TRUSTED"
        }
        if (trusted.trustState != nextState || trusted.authEpoch != obj.authEpoch) {
            database.syncTrustedDeviceDao().updateTrustState(
                syncSpaceId = syncSpaceId,
                deviceId = deviceId,
                state = nextState,
                authEpoch = obj.authEpoch,
                lastSeenAt = now,
            )
        }
        if (nextState != "TRUSTED") {
            SyncLanEndpointKey(syncSpaceId, deviceId).disable(database.syncEndpointDao(), now)
        }
    }
}
