package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.coroutines.sync.withLock
import me.ash.reader.infrastructure.db.AndroidDatabase

data class SyncAuthBootstrapPin(
    val deviceId: String,
    val publicKeySpkiBase64: String,
)

/**
 * Android 端 AUTH Ledger 存储、链式校验与持久化服务。
 *
 * 遵循 R10-R13 规范：
 * 1. 提供 GET / POST /v1/spaces/{spaceId}/auth/ledger 读写能力；
 * 2. 对每个写入的 AUTH 对象执行严格验证：结构合法性、author 签名验签、OWNER 链完整性与 epoch 单调性；
 * 3. 持久化后自动更新内存 Peer 授权状态与公钥缓存。
 */
@Singleton
class AndroidSyncAuthLedgerService @Inject constructor(
    private val database: AndroidDatabase,
    private val signingKeys: SyncDeviceSigningKeyStore,
    private val remoteApply: SyncRemoteApplyCoordinator,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** 常规同步可确认本机连续签名日志；外部覆盖度必须由已接受的快照提供。 */
    suspend fun issueStabilityCheckpoint(
        syncSpaceId: String,
        now: Long = System.currentTimeMillis(),
        acceptedSnapshotBundleId: String? = null,
        verifiedExternalCoverage: SyncCoverage? = null,
    ): SyncAuthProtocolObject? =
        database.syncProjectionMutex.withLock { database.withTransaction {
            require(verifiedExternalCoverage == null || acceptedSnapshotBundleId != null) {
                "AUTH_FAILED: external stable coverage requires an accepted Snapshot"
            }
            val history = getAuthLedger(syncSpaceId).objects
            val head = history.lastOrNull() ?: return@withTransaction null
            val device = database.syncRuntimeDao().findDeviceIdentity() ?: return@withTransaction null
            if (head.ownerDeviceId != device.deviceId) return@withTransaction null
            val previous = latestCheckpointCoverage(history)
            val accepted = mergeCoverage(previous, retainedCoverage(syncSpaceId), verifiedExternalCoverage.orEmpty())
            val contiguous = signedPrefixes(syncSpaceId, accepted)
            if (contiguous == previous && acceptedSnapshotBundleId == null) return@withTransaction null
            val checkpoint = signCheckpoint(head, contiguous, acceptedSnapshotBundleId)
            appendAuthObjects(syncSpaceId, listOf(checkpoint), now)
            checkpoint
        } }

    /** 设置页已持有投影锁和 Room 写事务。补签与撤销连续入账，端点清理提交后才发布授权。 */
    internal suspend fun revokeMemberLocked(space: String, device: String) {
        check(database.inTransaction()) { "Member revocation requires a Reader transaction" }
        val owner = database.syncRuntimeDao().findDeviceIdentity()
        val history = getAuthLedger(space).objects
        val head = history.lastOrNull()
        check(head != null && head.ownerDeviceId == owner?.deviceId) {
            "AUTH_FAILED: Only the Sync Space OWNER can revoke members"
        }
        // 日志提交与 ACK 之间可能中断。只证明撤销所需的切点，不顺带确认其他本机签名日志。
        val previous = latestCheckpointCoverage(history)
        val cut = SyncRevocationCut(database, space, device).resolve(retainedCoverage(space), previous)
        val proof = if (coverageDominates(previous, cut)) null else signCheckpoint(head, mergeCoverage(previous, cut))
        val payload = buildJsonObject { put("targetDeviceId", device) }
        val draft = nextAuth(proof ?: head, SyncAuthObjectType.MEMBER_REVOKE, payload)
        val revoke = SyncAuthWireCodec.sign(draft.copy(targetDeviceId = device, revokeCutoffByActorLane = cut), signingKeys)
        appendAuthObjects(space, listOfNotNull(proof, revoke), refreshPeerCache = false)
    }

    /** 普通同步和撤销共用稳定证明载荷与签名；撤销不伪造快照接受记录。 */
    private fun signCheckpoint(
        head: SyncAuthProtocolObject,
        accepted: SyncCoverage,
        bundle: String? = null,
    ): SyncAuthProtocolObject {
        val payload = buildJsonObject {
            put("acceptedPrefixByActorLane", json.encodeToJsonElement(accepted))
            bundle?.let { put("acceptedSnapshotBundleId", it) }
        }
        return SyncAuthWireCodec.sign(nextAuth(head, SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT, payload), signingKeys)
    }

    /** 同一任期内紧接当前账本头；摘要、规范化和对象 ID 仍由 AUTH 编码器生成。 */
    private fun nextAuth(head: SyncAuthProtocolObject, type: SyncAuthObjectType, payload: JsonObject) =
        SyncAuthProtocolObject(
            authObjectId = "pending", syncSpaceId = head.syncSpaceId, authEpoch = head.authEpoch,
            authSequence = head.authSequence + 1L, objectType = type,
            authorDeviceId = head.ownerDeviceId, ownerDeviceId = head.ownerDeviceId, payloadJson = payload.toString(),
            payloadHash = "pending", signingDigest = "pending", authorSignature = "pending",
        )

    /** 只取持久收件记录的保留前缀，零值不能出现在签名切点。 */
    private suspend fun retainedCoverage(space: String): SyncCoverage =
        database.syncInboxDao().listCoverage(space).filter { it.retainedPrefix > 0L }
            .groupBy { it.replicationLaneId }
            .mapValues { (_, rows) -> rows.associate { it.actorIncarnationId to it.retainedPrefix } }

    /** 逐个通道和作者保留最高证明，避免本次切点覆盖掉其他已稳定的历史。 */
    private fun mergeCoverage(vararg values: SyncCoverage): SyncCoverage {
        val merged = mutableMapOf<String, MutableMap<String, Long>>()
        for (coverage in values) {
            for ((lane, actors) in coverage) {
                val prefixes = merged.getOrPut(lane) { mutableMapOf() }
                for ((actor, prefix) in actors) prefixes[actor] = maxOf(prefixes[actor] ?: 0L, prefix)
            }
        }
        return merged
    }

    /** 稳定前缀只读签名操作的轻量 Dot，不能把全量正文日志装入 Room CursorWindow。 */
    private fun signedPrefixes(space: String, initial: SyncCoverage): SyncCoverage {
        val result = initial.mapValues { it.value.toMutableMap() }.toMutableMap()
        database.openHelper.writableDatabase.query("""SELECT o.replicationLaneId,o.actorIncarnationId,o.sequence
            FROM sync_operation_log o WHERE o.syncSpaceId=? AND o.buildStatus='SIGNED' AND NOT EXISTS(
              SELECT 1 FROM sync_inbox_operation i WHERE i.operationId=o.operationId AND i.state='REJECTED')
            AND NOT EXISTS (SELECT 1 FROM sync_actor_isolation a
              WHERE a.syncSpaceId=o.syncSpaceId AND a.actorIncarnationId=o.actorIncarnationId)
            ORDER BY o.replicationLaneId,o.actorIncarnationId,o.sequence""", arrayOf(space)).use { cursor ->
            while (cursor.moveToNext()) {
                val lane = cursor.getString(0)
                val actor = cursor.getString(1)
                val sequence = cursor.getLong(2)
                val prefix = result[lane]?.get(actor) ?: 0L
                if (sequence == prefix + 1L) result.getOrPut(lane) { mutableMapOf() }[actor] = sequence
            }
        }
        return result.mapValues { it.value.toMap() }
    }

    /**
     * 读取指定 Sync Space 的完整 AUTH ledger 分页。
     *
     * @param syncSpaceId 同步空间 ID
     * @return 包含当前 Space 所有 AUTH 历史的 [SyncAuthLedgerPage]
     */
    suspend fun getAuthLedger(syncSpaceId: String): SyncAuthLedgerPage {
        val rows = database.syncAuthLedgerDao().list(syncSpaceId)
        val objects = rows.map { SyncAuthWireCodec.decode(it.authObjectJson) }.sortedWith(AUTH_ORDER)
        val currentEpoch = objects.lastOrNull()?.authEpoch ?: 0L
        val currentOwner = objects.lastOrNull()?.ownerDeviceId
        val checkpoint = objects.findLast { it.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT }
        return SyncAuthLedgerPage(
            objects = objects,
            authEpoch = currentEpoch,
            ownerDeviceId = currentOwner,
            authStabilityCheckpointId = checkpoint?.authObjectId,
        )
    }

    /**
     * Create the immutable epoch-0 SPACE_ROOT for a newly created local Sync Space.
     *
     * Genesis establishes the local installation as owner before any tail Operation is built, so
     * production writers never need an implicit no-AUTH authorization mode.
     */
    suspend fun ensureLocalSpaceRoot(
        syncSpaceId: String,
        now: Long = System.currentTimeMillis(),
    ): SyncAuthProtocolObject {
        val existing = getAuthLedger(syncSpaceId).objects
        if (existing.isNotEmpty()) {
            return checkNotNull(existing.firstOrNull { it.objectType == SyncAuthObjectType.SPACE_ROOT }) {
                "AUTH ledger for $syncSpaceId has no SPACE_ROOT"
            }
        }

        val device = checkNotNull(database.syncRuntimeDao().findDeviceIdentity()) {
            "Device identity must exist before creating SPACE_ROOT"
        }
        val publicKey = signingKeys.publicKeySpkiBase64(device.deviceId)
        val payloadJson =
            SyncOperationCanonicalizer.canonicalJson(
                buildJsonObject {
                    put("ownerPublicKeySpkiBase64", publicKey)
                    put("publicKeySpkiBase64", publicKey)
                    put("spaceRootPublicKey", publicKey)
                }.toString()
            )
        val signed =
            SyncAuthWireCodec.sign(
                SyncAuthProtocolObject(
                    authObjectId = "pending",
                    syncSpaceId = syncSpaceId,
                    authEpoch = 0L,
                    authSequence = 0L,
                    objectType = SyncAuthObjectType.SPACE_ROOT,
                    authorDeviceId = device.deviceId,
                    ownerDeviceId = device.deviceId,
                    payloadJson = payloadJson,
                    payloadHash = "pending",
                    signingDigest = "pending",
                    authorSignature = "pending",
                ),
                signingKeys,
            )
        appendAuthObjects(syncSpaceId, listOf(signed), now)
        return signed
    }

    /** 单元测试中若使用 mock database，可置为 false；生产环境严格为 true 保证原子提交 */
    internal var runInTransaction: Boolean = true

    /**
     * 接收并验证一批 AUTH 对象，通过严格校验后持久化并刷新内存映射。
     *
     * @param syncSpaceId 同步空间 ID
     * @param incomingObjects 待追加的 AUTH 对象列表
     * @param now 当前系统时间戳（毫秒）
     * @return 更新后的最新 [SyncAuthLedgerPage]
     */
    suspend fun appendAuthObjects(
        syncSpaceId: String,
        incomingObjects: List<SyncAuthProtocolObject>,
        now: Long = System.currentTimeMillis(),
        refreshPeerCache: Boolean = true,
        bootstrapPin: SyncAuthBootstrapPin? = null,
    ): SyncAuthLedgerPage {
        val request = AppendRequest(syncSpaceId, incomingObjects, now, refreshPeerCache, bootstrapPin)
        // 调用方的外层事务（配对或 checkpoint）已经持有投影锁，禁止在事务内部倒序取锁。
        if (database.inTransaction()) return appendLocked(request)
        return database.syncProjectionMutex.withLock { appendLocked(request) }
    }

    private data class AppendRequest(val space: String, val objects: List<SyncAuthProtocolObject>, val now: Long,
        val refresh: Boolean, val pin: SyncAuthBootstrapPin?)

    /** AUTH rollback、持久账本及缓存发布与普通 apply、分页安装使用同一投影顺序。 */
    private suspend fun appendLocked(request: AppendRequest): SyncAuthLedgerPage {
        val (syncSpaceId, incomingObjects, now, refreshPeerCache, bootstrapPin) = request
        if (incomingObjects.isEmpty()) {
            val current = getAuthLedger(syncSpaceId)
            if (refreshPeerCache && !database.inTransaction()) {
                remoteApply.applyAuthLedger(syncSpaceId, current.objects)
            }
            return current
        }

        if (runInTransaction) {
            database.withTransaction {
                for (obj in incomingObjects.sortedWith(AUTH_ORDER)) {
                    appendSingleObject(syncSpaceId, obj, now, bootstrapPin)
                }
            }
        } else {
            for (obj in incomingObjects.sortedWith(AUTH_ORDER)) {
                appendSingleObject(syncSpaceId, obj, now, bootstrapPin)
            }
        }

        // 重新查询最新 AUTH 记录并刷新内存中的 Peer 授权缓存
        val latestPage = getAuthLedger(syncSpaceId)
        if (refreshPeerCache && !database.inTransaction()) {
            remoteApply.applyAuthLedger(syncSpaceId, latestPage.objects)
        }
        return latestPage
    }

    /** Refresh the in-memory authorization cache only after the caller's outer Room transaction commits. */
    suspend fun refreshPeerAuthorizationCache(syncSpaceId: String) {
        check(!database.inTransaction()) { "AUTH peer cache cannot be published before the Room transaction commits" }
        remoteApply.applyAuthLedger(syncSpaceId, getAuthLedger(syncSpaceId).objects)
    }

    /**
     * 对单个 AUTH 对象进行幂等检查、签名验签、OWNER 链与 Epoch 规则校验并写入数据库。
     */
    private suspend fun appendSingleObject(
        syncSpaceId: String,
        obj: SyncAuthProtocolObject,
        now: Long,
        bootstrapPin: SyncAuthBootstrapPin? = null,
    ) {
        check(obj.syncSpaceId == syncSpaceId) {
            "AUTH object Sync Space (${obj.syncSpaceId}) does not match endpoint ($syncSpaceId)"
        }

        // 1. 结构与摘要规范性校验
        SyncAuthWireCodec.validate(obj)

        // 2. 幂等去重检查
        val existingRows = database.syncAuthLedgerDao().list(syncSpaceId)
        val existingObj = existingRows.firstOrNull { it.authObjectId == obj.authObjectId }
        if (existingObj != null) {
            val decoded = SyncAuthWireCodec.decode(existingObj.authObjectJson)
            check(SyncAuthWireCodec.encode(decoded) == SyncAuthWireCodec.encode(obj)) {
                "AUTH object identity collision with different content: ${obj.authObjectId}"
            }
            return
        }

        // 旧对象只允许原样重放；新成员事件必须能投影到具体设备，否则不能先提交再让名册刷新失败。
        if (obj.objectType == SyncAuthObjectType.MEMBER_GRANT || obj.objectType == SyncAuthObjectType.MEMBER_REVOKE) {
            check(!obj.targetDeviceId.isNullOrBlank()) { "AUTH_FAILED: ${obj.objectType} requires targetDeviceId" }
        }
        if (obj.objectType != SyncAuthObjectType.SPACE_ROOT) obj.identityKey()
        val existingObjects = existingRows.map { SyncAuthWireCodec.decode(it.authObjectJson) }.sortedWith(AUTH_ORDER)
        check(existingObjects.none { it.authEpoch == obj.authEpoch && it.authSequence == obj.authSequence }) {
            "AUTH_COLLISION: conflicting object at ${obj.authEpoch}/${obj.authSequence}"
        }
        check(existingObjects.isEmpty() || obj.objectType != SyncAuthObjectType.SPACE_ROOT) {
            "AUTH_FAILED: Space root is immutable"
        }

        // 3. 获取 author 的公钥并验证数字签名
        val authorPublicKey = resolveAuthorPublicKey(syncSpaceId, obj, existingObjects)
        checkNotNull(authorPublicKey) {
            "Cannot resolve public key for AUTH author: ${obj.authorDeviceId}"
        }
        val signatureValid = SyncAuthWireCodec.verify(obj, authorPublicKey, signingKeys)
        check(signatureValid) {
            "AUTH object signature verification failed for ${obj.authObjectId}"
        }
        if (existingObjects.isEmpty()) {
            val localDevice = database.syncRuntimeDao().findDeviceIdentity()
            val pinnedKey = when {
                bootstrapPin != null -> {
                    check(bootstrapPin.deviceId == obj.authorDeviceId && obj.ownerDeviceId == bootstrapPin.deviceId) {
                        "AUTH_FAILED: pairing bootstrap root does not belong to the confirmed peer"
                    }
                    bootstrapPin.publicKeySpkiBase64
                }
                localDevice?.deviceId == obj.authorDeviceId -> signingKeys.publicKeySpkiBase64(localDevice.deviceId)
                else -> remoteApply.trustedPeer(syncSpaceId, obj.authorDeviceId)?.publicKeySpkiBase64
            }
            check(pinnedKey != null && pinnedKey == authorPublicKey) { "AUTH_FAILED: initial root does not match a confirmed identity" }
        }

        // 4. OWNER 链及 Epoch 校验
        if (existingObjects.isEmpty()) {
            // 首个对象必须是 epoch 0 的 SPACE_ROOT，且 author 即 owner
            check(obj.objectType == SyncAuthObjectType.SPACE_ROOT) {
                "The first AUTH object must be SPACE_ROOT"
            }
            check(obj.authEpoch == 0L) {
                "The first AUTH object must start at epoch 0"
            }
            check(obj.authSequence == 0L) { "SPACE_ROOT must have authSequence 0" }
            check(obj.authorDeviceId == obj.ownerDeviceId) {
                "The first AUTH object author must be the initial owner"
            }
        } else {
            val current = existingObjects.last()
            val currentEpoch = current.authEpoch
            val currentOwner = current.ownerDeviceId

            val isOwnershipTransition =
                obj.objectType == SyncAuthObjectType.OWNER_TRANSFER ||
                    obj.objectType == SyncAuthObjectType.OWNER_RECOVERY

            if (isOwnershipTransition) {
                check(obj.authSequence == 0L) { "New owner epoch must start at authSequence 0" }
                check(obj.ownerDeviceId == obj.targetDeviceId) { "New owner must match targetDeviceId" }
                check(obj.authEpoch == currentEpoch + 1L) {
                    "Owner epoch must advance exactly once (expected ${currentEpoch + 1L}, got ${obj.authEpoch})"
                }
                if (obj.objectType == SyncAuthObjectType.OWNER_TRANSFER) {
                    check(obj.authorDeviceId == currentOwner) {
                        "Only the current owner ($currentOwner) can transfer ownership"
                    }
                    val payload = json.parseToJsonElement(obj.payloadJson).jsonObject
                    val targetKey = payload["publicKeySpkiBase64"]?.jsonPrimitive?.content
                    val acceptance = payload["ownerAcceptanceSignature"]?.jsonPrimitive?.content
                    check(!targetKey.isNullOrBlank() && !acceptance.isNullOrBlank()) { "OWNER_TRANSFER requires the new owner's signed acceptance" }
                    val material = SyncAuthWireCodec.ownerRecoverySigningMaterial(syncSpaceId, obj.authEpoch, obj.targetDeviceId.orEmpty(), obj.previousEpochFinalAcceptedPrefixByActorLane)
                        .replace("ORIGREAD_OWNER_RECOVERY_PROOF_V1", "ORIGREAD_OWNER_TRANSFER_ACCEPTANCE_V1")
                    check(signingKeys.verifyBase64(targetKey, material.toByteArray(Charsets.UTF_8), acceptance)) { "Invalid OWNER_TRANSFER acceptance" }
                }
                if (obj.objectType == SyncAuthObjectType.OWNER_RECOVERY) {
                    // 当非当前 Owner 发起恢复时，必须提供由 SpaceRootPublicKey 签发的 recoveryProof 数字签名
                    val payloadJson = runCatching {
                        kotlinx.serialization.json.Json.parseToJsonElement(obj.payloadJson) as? kotlinx.serialization.json.JsonObject
                    }.getOrNull()
                    val recoveryProof = payloadJson?.get("recoveryProof")?.let {
                        if (it is kotlinx.serialization.json.JsonPrimitive) it.content else null
                    }
                    check(!recoveryProof.isNullOrBlank()) {
                        "Owner recovery requires a non-blank recoveryProof when the current owner is unavailable"
                    }

                    val spaceRoot = existingObjects.firstOrNull { it.objectType == SyncAuthObjectType.SPACE_ROOT }
                    checkNotNull(spaceRoot) { "Cannot find SPACE_ROOT in AUTH ledger for space $syncSpaceId" }

                    val spaceRootPayload = runCatching {
                        kotlinx.serialization.json.Json.parseToJsonElement(spaceRoot.payloadJson) as? kotlinx.serialization.json.JsonObject
                    }.getOrNull()
                    val declaredRootKey = spaceRootPayload?.get("spaceRootPublicKey")?.let {
                        if (it is kotlinx.serialization.json.JsonPrimitive) it.content else null
                    }
                    val rootKey = declaredRootKey
                    checkNotNull(rootKey) { "Cannot resolve SpaceRoot public key for recovery validation" }

                    val valid = SyncAuthWireCodec.verifyOwnerRecoveryProof(
                        syncSpaceId = syncSpaceId,
                        authEpoch = obj.authEpoch,
                        targetDeviceId = obj.targetDeviceId.orEmpty(),
                        previousCut = obj.previousEpochFinalAcceptedPrefixByActorLane,
                        recoveryProofBase64 = recoveryProof,
                        spaceRootPublicKeySpkiBase64 = rootKey,
                        keyStore = signingKeys,
                    )
                    check(valid) {
                        "OWNER_RECOVERY proof signature verification failed for space $syncSpaceId"
                    }
                }
                check(!obj.targetDeviceId.isNullOrBlank()) {
                    "New owner targetDeviceId must be specified"
                }
            } else {
                check(current.authSequence != Long.MAX_VALUE && obj.authSequence == current.authSequence + 1L) {
                    "AUTH sequence must advance contiguously"
                }
                check(obj.authEpoch == currentEpoch) {
                    "AUTH epoch must remain $currentEpoch within the current owner reign"
                }
                check(obj.ownerDeviceId == currentOwner) {
                    "ownerDeviceId must remain $currentOwner"
                }
                check(obj.authorDeviceId == currentOwner) {
                    "Only the current owner ($currentOwner) may issue AUTH objects in the current epoch"
                }
            }
        }

        if (obj.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT) {
            val accepted = checkpointCoverage(obj)
            val previousStable = latestCheckpointCoverage(existingObjects)
            check(coverageDominates(accepted, previousStable)) {
                "AUTH stability checkpoint cannot move backwards"
            }
        }

        // 回滚与新增账本行同事务，传递原签名对象以保持空间、世代和授权切点一致。
        if (obj.objectType in setOf(SyncAuthObjectType.MEMBER_REVOKE,
                SyncAuthObjectType.OWNER_TRANSFER, SyncAuthObjectType.OWNER_RECOVERY)) {
            requireStableCut(obj, latestCheckpointCoverage(existingObjects))
            remoteApply.rollbackAuthorization(obj, now)
        }
        // 5. 校验通过，持久化写入数据库
        val entity = SyncAuthLedgerEntity(
            authObjectId = obj.authObjectId,
            syncSpaceId = syncSpaceId,
            authEpoch = obj.authEpoch,
            authObjectJson = SyncAuthWireCodec.encode(obj),
            updatedAt = now,
        )
        database.syncAuthLedgerDao().upsertAll(listOf(entity))
        syncDurableTrustFromAuthObject(syncSpaceId, obj, now)
        if (obj.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT) {
            remoteApply.promoteStableAuthorization(syncSpaceId, obj)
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

    private suspend fun syncDurableTrustFromAuthObject(
        syncSpaceId: String,
        obj: SyncAuthProtocolObject,
        now: Long,
    ) {
        val deviceId =
            when (obj.objectType) {
                SyncAuthObjectType.SPACE_ROOT -> obj.ownerDeviceId
                SyncAuthObjectType.MEMBER_GRANT,
                SyncAuthObjectType.MEMBER_REVOKE,
                SyncAuthObjectType.OWNER_TRANSFER,
                SyncAuthObjectType.OWNER_RECOVERY,
                -> obj.targetDeviceId
                SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT -> null
            } ?: return
        val trusted = database.syncTrustedDeviceDao().find(syncSpaceId, deviceId) ?: return
        val nextState =
            if (obj.objectType == SyncAuthObjectType.MEMBER_REVOKE) "REVOKED" else "TRUSTED"
        if (trusted.trustState != nextState || trusted.authEpoch != obj.authEpoch) {
            database.syncTrustedDeviceDao().updateTrustState(
                syncSpaceId = syncSpaceId,
                deviceId = deviceId,
                state = nextState,
                authEpoch = obj.authEpoch,
                lastSeenAt = now,
            )
        }
        if (nextState == "REVOKED") {
            SyncLanEndpointKey(syncSpaceId, deviceId).disable(database.syncEndpointDao(), now)
        }
    }

    /** 历史按 AUTH 序排列；最新证明损坏时不能回退到更早的切点。 */
    private fun latestCheckpointCoverage(history: List<SyncAuthProtocolObject>): SyncCoverage =
        history.lastOrNull { it.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT }
            ?.let(::checkpointCoverage) ?: emptyMap()

    /** 和 Desktop 一致，签名仅证明来源，非法前缀不能被当作有效授权继续补签。 */
    private fun checkpointCoverage(obj: SyncAuthProtocolObject): SyncCoverage {
        check(obj.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT)
        val payload = json.parseToJsonElement(obj.payloadJson).jsonObject
        val accepted = payload["acceptedPrefixByActorLane"]?.jsonObject
            ?: error("AUTH stability checkpoint requires acceptedPrefixByActorLane")
        return accepted.mapValues { (lane, value) ->
            check(lane.isNotBlank() && value is JsonObject) { "AUTH_FAILED: invalid checkpoint lane: $lane" }
            value.mapValues { (actor, prefix) -> checkpointPrefix(lane, actor, prefix as? JsonPrimitive) }
                .filterValues { it > 0L }
        }.filterValues { it.isNotEmpty() }
    }

    /** 不接受字符串数字，避免 Android 和 Desktop 对同一签名载荷作出不同的覆盖判断。 */
    private fun checkpointPrefix(lane: String, actor: String, value: JsonPrimitive?): Long {
        val prefix = value?.longOrNull
        check(actor.isNotBlank() && value?.isString == false && prefix != null && prefix in 0L..MAX_WIRE_INTEGER) {
            "AUTH_FAILED: invalid checkpoint prefix for $lane/$actor"
        }
        return prefix
    }

    private fun coverageDominates(left: SyncCoverage, right: SyncCoverage): Boolean =
        right.all { (lane, actors) ->
            actors.all { (actor, prefix) -> (left[lane]?.get(actor) ?: 0L) >= prefix }
        }

    /**
     * 解析 AUTH 对象 author 的公钥。
     * 优先从已有的 SPACE_ROOT 或 MEMBER_GRANT 历史中查找；若是创世 SPACE_ROOT，则从 payload 中读取。
     */
    private suspend fun resolveAuthorPublicKey(
        syncSpaceId: String,
        obj: SyncAuthProtocolObject,
        existingObjects: List<SyncAuthProtocolObject>,
    ): String? {
        if (obj.objectType == SyncAuthObjectType.SPACE_ROOT) obj.identityKey()?.let { return it.second }
        for (entry in existingObjects.asReversed()) {
            entry.identityKey(obj.authorDeviceId)?.let { return it.second }
        }
        // 只有本机签发的授权能从本机密钥库取身份，持久化或密钥库故障须直接暴露。
        val device = database.syncRuntimeDao().findDeviceIdentity() ?: return null
        if (device.deviceId != obj.authorDeviceId) return null
        return signingKeys.publicKeySpkiBase64(device.deviceId)
    }

    /**
     * 计算并返回指定设备在目标 Sync Space 下当前生效的活跃 AUTH Grant。
     *
     * @param syncSpaceId 同步空间 ID
     * @param deviceId 设备 ID
     * @return 若当前设备拥有合法活跃授权，返回 [ActiveAuthGrant]；若未授权或已被撤销，返回 null
     */
    suspend fun findActiveGrant(syncSpaceId: String, deviceId: String): ActiveAuthGrant? {
        val rows = database.syncAuthLedgerDao().list(syncSpaceId)
        val objects = rows.map { SyncAuthWireCodec.decode(it.authObjectJson) }
        return computeActiveGrant(objects, deviceId)
    }

    companion object {
        /** Android 和 Desktop 均可精确表示的协议整数上限。 */
        private const val MAX_WIRE_INTEGER = 9_007_199_254_740_991L

        val AUTH_ORDER: Comparator<SyncAuthProtocolObject> =
            compareBy<SyncAuthProtocolObject> { it.authEpoch }.thenBy { it.authSequence }
        /**
         * 依据 R10-R13 AUTH 规范，从全量有序的 AUTH 协议对象历史中推导指定设备的生效 Grant。
         */
        fun computeActiveGrant(objects: List<SyncAuthProtocolObject>, deviceId: String): ActiveAuthGrant? {
            if (objects.isEmpty()) return null

            val sorted = objects.sortedWith(AUTH_ORDER)

            var currentOwner = ""
            var currentOwnerGrantId = ""
            var currentEpoch = 0L
            val activeGrants = mutableMapOf<String, Pair<String, Long>>()
            val revoked = mutableSetOf<String>()

            for (obj in sorted) {
                currentEpoch = maxOf(currentEpoch, obj.authEpoch)

                when (obj.objectType) {
                    SyncAuthObjectType.SPACE_ROOT -> {
                        currentOwner = obj.ownerDeviceId
                        currentOwnerGrantId = obj.authObjectId
                        activeGrants[obj.ownerDeviceId] = obj.authObjectId to obj.authEpoch
                        revoked.remove(obj.ownerDeviceId)
                    }
                    SyncAuthObjectType.OWNER_TRANSFER,
                    SyncAuthObjectType.OWNER_RECOVERY -> {
                        obj.targetDeviceId?.let {
                            currentOwner = it
                            currentOwnerGrantId = obj.authObjectId
                            activeGrants[it] = obj.authObjectId to obj.authEpoch
                            revoked.remove(it)
                        }
                    }
                    SyncAuthObjectType.MEMBER_GRANT -> {
                        obj.targetDeviceId?.let {
                            activeGrants[it] = obj.authObjectId to obj.authEpoch
                            revoked.remove(it)
                        }
                    }
                    SyncAuthObjectType.MEMBER_REVOKE -> {
                        obj.targetDeviceId?.let {
                            revoked.add(it)
                            activeGrants.remove(it)
                        }
                    }
                    SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT -> Unit
                }
            }

            if (revoked.contains(deviceId)) {
                return null
            }

            if (deviceId == currentOwner && currentOwnerGrantId.isNotBlank()) {
                return ActiveAuthGrant(
                    authGrantId = currentOwnerGrantId,
                    authEpoch = currentEpoch,
                    isOwner = true,
                )
            }

            val memberGrant = activeGrants[deviceId]
            if (memberGrant != null) {
                return ActiveAuthGrant(
                    authGrantId = memberGrant.first,
                    authEpoch = currentEpoch,
                    isOwner = false,
                )
            }

            return null
        }
    }
}

data class ActiveAuthGrant(
    val authGrantId: String,
    val authEpoch: Long,
    val isOwner: Boolean,
)
