package me.ash.reader.infrastructure.sync.core

import java.util.UUID
import javax.inject.Inject

/** 安装身份由 noBackup 见证锚定；每个空间的 actor 仅在设备或 writer 历史变更时轮换。 */
class SyncActorAuthority @Inject constructor(
    private val runtime: SyncRuntimeDao,
    private val witnesses: SyncRollbackWitnessStore,
    private val writers: Set<@JvmSuppressWildcards SyncOutboxDao>,
) {
    /**
     * 调用方持有投影屏障和 Reader 事务。屏障内只读各库的本地 writer，不把远端
     * Applied 或快照覆盖当成已分配的本地序号，也不在这里启动跨库写事务。
     */
    suspend fun resolve(space: String, now: Long, rotate: Boolean = false): SyncActorIncarnationEntity {
        val witness = witnesses.snapshot()
        val device = restoreDevice(witness, now)
        val active = runtime.findActiveActor(space)
        if (active != null && !rotate && active.deviceId == device.deviceId && matches(active, witness)) {
            return active
        }
        if (active != null) retire(active, now)
        val actor = SyncActorIncarnationEntity(
            actorIncarnationId = UUID.randomUUID().toString(),
            syncSpaceId = space,
            deviceId = device.deviceId,
            status = SyncActorStatus.ACTIVE.name,
            createdAt = now,
        )
        runtime.insertActor(actor)
        return actor
    }

    /** 解绑只退役当前 actor，保留历史签名和空间数据供恢复。 */
    suspend fun detach(space: String, now: Long) {
        val actor = runtime.findActiveActor(space) ?: return
        retire(actor, now)
    }

    /** 禁止在任何数据库回退或账户解绑之后复用旧 Dot 命名空间。 */
    private suspend fun retire(actor: SyncActorIncarnationEntity, now: Long) {
        runtime.updateActor(actor.copy(status = SyncActorStatus.RETIRED.name, retiredAt = now))
    }

    /** 全部写者必须逐域相等；缺行、额外行或同一域有两个序号来源均不能证明连续性。 */
    private suspend fun matches(actor: SyncActorIncarnationEntity, witness: SyncRollbackWitnessV1): Boolean {
        val expected = witness.laneHighWater(actor.actorIncarnationId)
        val states = writers.flatMap { it.listWriterStates(actor.syncSpaceId, actor.actorIncarnationId) }
        return states.size == expected.size &&
            states.associate { it.replicationLaneId to it.lastSequence } == expected
    }

    /** 数据库还原时以本机见证为准；新装先持久化见证，事务重入才能找回原身份。 */
    private suspend fun restoreDevice(witness: SyncRollbackWitnessV1, now: Long): SyncDeviceIdentityEntity {
        val stored = runtime.findDeviceIdentity()
        if (stored != null && witness.deviceId == stored.deviceId && witness.deviceWitnessId == stored.witnessId) {
            return stored
        }
        val device = if (witness.deviceId == null) {
            val deviceId = UUID.randomUUID().toString()
            val witnessId = UUID.randomUUID().toString()
            witnesses.replaceDevice(deviceId, witnessId)
            SyncDeviceIdentityEntity(deviceId = deviceId, witnessId = witnessId, createdAt = now, updatedAt = now)
        } else {
            SyncDeviceIdentityEntity(
                deviceId = witness.deviceId,
                witnessId = requireNotNull(witness.deviceWitnessId),
                createdAt = stored?.createdAt ?: now,
                updatedAt = now,
            )
        }
        runtime.replaceDeviceIdentity(device)
        return device
    }
}
