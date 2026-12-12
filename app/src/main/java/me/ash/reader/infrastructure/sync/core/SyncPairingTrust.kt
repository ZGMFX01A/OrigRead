package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 本地 actor 标识延用既有设备前缀及随机后缀长度。 */
private const val ACTOR_ID_PART = 8

/** 授权历史由 AUTH 账本维护；配对只决定是否需要当前 OWNER 新签成员授权。 */
class SyncPairingMembership @Inject constructor(
    private val ledger: AndroidSyncAuthLedgerService,
    private val keys: SyncDeviceSigningKeyStore,
    private val accounts: SyncPairingAccountBinding,
) {
    /** 只有当前有效 OWNER 可以不向对端拉取 AUTH 历史。 */
    internal suspend fun isOwner(space: String, device: String): Boolean {
        val history = ledger.getAuthLedger(space).objects
        return AndroidSyncAuthLedgerService.computeActiveGrant(history, device)?.isOwner == true
    }

    /** 首次加入的静态公钥只作为本次事务的引导约束，不是提前授予信任。 */
    internal suspend fun authorize(
        attempt: PairingAttempt,
        objects: List<SyncAuthProtocolObject>,
        now: Long,
    ): Long {
        val session = attempt.session
        accounts.requireOrigin(attempt.origin)
        accounts.validateTarget(session.localAccountId, session.syncSpaceId)
        if (objects.isNotEmpty()) {
            ledger.appendAuthObjects(
                syncSpaceId = session.syncSpaceId, incomingObjects = objects, now = now, refreshPeerCache = false,
                bootstrapPin = SyncAuthBootstrapPin(
                    deviceId = session.remoteDeviceId, publicKeySpkiBase64 = session.remoteStaticPublicKey,
                ),
            )
        }
        return ensureGrant(session, attempt.origin.deviceId)
    }

    /** 当前安装必须已授权；只有 OWNER 可以为未授权的新设备或新公钥签发授权。 */
    private suspend fun ensureGrant(session: ActivePairingSession, local: String): Long {
        val history = ledger.getAuthLedger(session.syncSpaceId).objects
        val head = checkNotNull(history.lastOrNull()) { "OWNER_APPROVAL_REQUIRED: Sync Space has no verified AUTH root" }
        check(history.any { it.objectType == SyncAuthObjectType.SPACE_ROOT }) { "AUTH_FAILED: Missing SPACE_ROOT" }
        val grant = checkNotNull(AndroidSyncAuthLedgerService.computeActiveGrant(history, local)) {
            "AUTH_FAILED: This device is not currently authorized in the Sync Space"
        }
        if (matchesGrant(history, session)) return head.authEpoch
        check(grant.isOwner && head.ownerDeviceId == local) {
            "OWNER_APPROVAL_REQUIRED: The Space owner must authorize this device key before pairing"
        }
        val signed = signGrant(head, session)
        return ledger.appendAuthObjects(session.syncSpaceId, listOf(signed), refreshPeerCache = false).authEpoch
    }

    /** 不能用任一历史 grant 替代当前授权，损坏载荷必须暴露而不是触发重新签发。 */
    private fun matchesGrant(history: List<SyncAuthProtocolObject>, session: ActivePairingSession): Boolean {
        val grant = AndroidSyncAuthLedgerService.computeActiveGrant(history, session.remoteDeviceId) ?: return false
        val record = history.first { it.authObjectId == grant.authGrantId }
        val payload = Json.parseToJsonElement(record.payloadJson).jsonObject
        val key = (payload["publicKeySpkiBase64"] ?: payload["ownerPublicKeySpkiBase64"])?.jsonPrimitive?.content
        val target = if (record.objectType == SyncAuthObjectType.SPACE_ROOT) record.ownerDeviceId else record.targetDeviceId
        return target == session.remoteDeviceId && key == session.remoteStaticPublicKey
    }

    /** 使用统一 AUTH 编码器计算对象 ID、摘要和签名。 */
    private fun signGrant(head: SyncAuthProtocolObject, session: ActivePairingSession): SyncAuthProtocolObject {
        require(session.remoteDeviceId.isNotBlank() && session.remoteStaticPublicKey.isNotBlank()) {
            "AUTH_FAILED: Pairing target identity is incomplete"
        }
        val payload = buildJsonObject {
            put("targetDeviceId", session.remoteDeviceId)
            put("publicKeySpkiBase64", session.remoteStaticPublicKey)
        }
        val unsigned = SyncAuthProtocolObject(
            authObjectId = "pending", syncSpaceId = session.syncSpaceId,
            authEpoch = head.authEpoch, authSequence = head.authSequence + 1L,
            objectType = SyncAuthObjectType.MEMBER_GRANT, authorDeviceId = head.ownerDeviceId,
            ownerDeviceId = head.ownerDeviceId, targetDeviceId = session.remoteDeviceId,
            payloadJson = payload.toString(), payloadHash = "pending", signingDigest = "pending", authorSignature = "pending",
        )
        return SyncAuthWireCodec.sign(unsigned, keys)
    }

    internal suspend fun refresh(space: String) = ledger.refreshPeerAuthorizationCache(space)
}

// 配对记录与授权账本共用同一事务内已验证的 epoch。
internal data class PairingCommit(val now: Long, val authEpoch: Long) {
    /** 持久化当前账本代次，让重启后的监听器按原授权恢复。 */
    fun trustedDevice(session: ActivePairingSession): SyncTrustedDeviceEntity =
        SyncTrustedDeviceEntity(
            id = "${session.syncSpaceId}:${session.remoteDeviceId}", syncSpaceId = session.syncSpaceId,
            deviceId = session.remoteDeviceId, staticPublicKey = session.remoteStaticPublicKey,
            fingerprint = session.remoteFingerprint, displayName = session.remoteDisplayName, platform = session.remotePlatform,
            trustState = "TRUSTED", pairedAt = now, lastSeenAt = now, authEpoch = authEpoch,
        )
}

/** 写入持久信任与 LAN 端点；外层事务完成前不改变监听器的授权视图。 */
class SyncPairingRegistration @Inject constructor(
    private val remoteApply: SyncRemoteApplyCoordinator,
    private val endpoints: AndroidSyncEndpointRegistry,
    private val listener: dagger.Lazy<AndroidSyncLanSocketListener>,
) {
    /** 保留既有绑定、端点 ID 及 IPv6 地址规范。 */
    internal suspend fun persist(database: AndroidDatabase, session: ActivePairingSession, commit: PairingCommit) {
        database.syncTrustedDeviceDao().upsert(commit.trustedDevice(session))
        val endpoint = AndroidSyncEndpointConfig(
            endpointId = SyncLanEndpointKey(session.syncSpaceId, session.remoteDeviceId).legacy, syncSpaceId = session.syncSpaceId,
            baseUrl = SyncPairing.formatSyncUrl(checkNotNull(session.remoteHost), checkNotNull(session.remotePort)),
            transport = "LAN", enabled = true,
        )
        endpoints.save(endpoint, commit.now)
    }

    /** 监听器注册同时更新远端应用缓存，避免对同一 peer 重复发布。 */
    internal fun publish(session: ActivePairingSession) {
        // 使用已验证账本生成的完整 epoch 和撤销截点，不能以默认 epoch 覆盖。
        val key = checkNotNull(remoteApply.trustedPeer(session.syncSpaceId, session.remoteDeviceId))
        check(key.status == "ACTIVE" && key.publicKeySpkiBase64 == session.remoteStaticPublicKey) {
            "AUTH_FAILED: committed pairing key does not match the active grant"
        }
        listener.get().registerPeer(session.syncSpaceId, session.remoteDeviceId, key)
    }
}

/** 配对写入唯一事务所有者，投影锁先于 Room 事务取得。 */
class SyncPairingTrust @Inject constructor(
    private val database: AndroidDatabase,
    private val membership: SyncPairingMembership,
    private val registration: SyncPairingRegistration,
) {
    internal suspend fun isOwner(attempt: PairingAttempt): Boolean =
        membership.isOwner(attempt.session.syncSpaceId, attempt.origin.deviceId)

    /** 授权、空间、actor、信任和端点一起提交。提交成功后只重建缓存，不重复写授权。 */
    internal suspend fun commit(
        attempt: PairingAttempt,
        objects: List<SyncAuthProtocolObject>,
        committed: () -> Unit,
    ) {
        val session = attempt.session
        check(session.localConfirmed && session.remoteConfirmed) { "Both devices must confirm the pairing session" }
        database.syncProjectionMutex.withLock {
            database.withTransaction {
                val now = System.currentTimeMillis()
                check(session.expiresAt > now) { "Pairing session expired before durable commit" }
                val epoch = membership.authorize(attempt, objects, now)
                join(attempt, now)
                registration.persist(database, session, PairingCommit(now, epoch))
            }
            committed()
            membership.refresh(session.syncSpaceId)
            registration.publish(session)
        }
    }

    /** 切空间需重新捕获基线，并停止旧端点调度；同空间仍需确保本机 actor 已存在。 */
    private suspend fun join(attempt: PairingAttempt, now: Long) {
        val session = attempt.session
        val binding = attempt.origin.binding
        if (binding.syncSpaceId != session.syncSpaceId) {
            val updated = binding.copy(
                syncSpaceId = session.syncSpaceId, genesisSessionId = "join-${session.sessionId}", updatedAt = now,
            )
            database.syncRuntimeDao().upsertBinding(updated)
            val endpoints = database.syncEndpointDao()
            endpoints.listEnabled().filter { it.syncSpaceId == binding.syncSpaceId }.forEach {
                endpoints.upsert(it.copy(enabled = false, updatedAt = now))
            }
        }
        if (database.syncRuntimeDao().findActiveActor(session.syncSpaceId) != null) return
        val device = attempt.origin.deviceId
        val actor = SyncActorIncarnationEntity(
            actorIncarnationId = "actor-${device.take(ACTOR_ID_PART)}-${UUID.randomUUID().toString().take(ACTOR_ID_PART)}",
            syncSpaceId = session.syncSpaceId, deviceId = device, status = "ACTIVE", createdAt = now,
        )
        database.syncRuntimeDao().insertActor(actor)
    }
}

/** 撤销只能基于刚读取的 OWNER 账本头，截点取各 actor / lane 仍保留的连续前缀。 */
internal data class PairingRevocation(val head: SyncAuthProtocolObject, val deviceId: String) {
    /** 摘要和签名由正式 AUTH 编码器生成，撤销不引入独立的签名格式。 */
    fun signed(coverage: List<SyncCoverageEntity>, keys: SyncDeviceSigningKeyStore): SyncAuthProtocolObject {
        val cutoff = coverage.groupBy { it.replicationLaneId }.mapValues { (_, rows) ->
            rows.associate { it.actorIncarnationId to it.retainedPrefix }.filterValues { it > 0L }
        }.filterValues { it.isNotEmpty() }
        val unsigned = SyncAuthProtocolObject(
            authObjectId = "pending", syncSpaceId = head.syncSpaceId, authEpoch = head.authEpoch,
            authSequence = head.authSequence + 1L, objectType = SyncAuthObjectType.MEMBER_REVOKE,
            authorDeviceId = head.ownerDeviceId, ownerDeviceId = head.ownerDeviceId, targetDeviceId = deviceId,
            revokeCutoffByActorLane = cutoff, payloadJson = buildJsonObject { put("targetDeviceId", deviceId) }.toString(),
            payloadHash = "pending", signingDigest = "pending", authorSignature = "pending",
        )
        return SyncAuthWireCodec.sign(unsigned, keys)
    }
}
