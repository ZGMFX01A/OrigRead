package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.coroutines.sync.withLock
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 由设备挑战或双端人工核对确认的身份，不能由 AUTH 回包自报。 */
data class SyncConfirmedIdentity(
    val deviceId: String,
    val publicKeySpkiBase64: String,
)

/** 恢复变体的签名确认；外部覆盖必须与被接受的快照 ID 一起传递。 */
data class SyncSnapshotAcceptance(val bundleId: String, val coverage: SyncCoverage?, val authorize: suspend () -> Unit)

/** OWNER 负责签发证明，授权链负责验签和排序约束，账本存储统一管理事务及发布。 */
@Singleton
class AndroidSyncAuthLedgerService @Inject constructor(
    private val database: AndroidDatabase,
    private val signingKeys: SyncDeviceSigningKeyStore,
    private val store: SyncAuthLedgerStore,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** 常规同步可确认本机连续签名日志；外部覆盖度必须由已接受的快照提供。 */
    suspend fun issueStabilityCheckpoint(
        syncSpaceId: String,
        now: Long = System.currentTimeMillis(),
        acceptance: SyncSnapshotAcceptance? = null,
    ): SyncAuthProtocolObject? =
        database.syncProjectionMutex.withLock { database.withTransaction {
            val history = getAuthLedger(syncSpaceId).objects
            val head = history.lastOrNull() ?: return@withTransaction null
            val device = database.syncRuntimeDao().findDeviceIdentity() ?: return@withTransaction null
            if (head.ownerDeviceId != device.deviceId) return@withTransaction null
            // 外部切点必须在签发事务内复核。此前的网络交换可能已撤销作者或暂停某个域。
            acceptance?.authorize?.invoke()
            val previous = latestCheckpointCoverage(history)
            val accepted = mergeCoverage(previous, retainedCoverage(syncSpaceId), acceptance?.coverage.orEmpty())
            val contiguous = signedPrefixes(syncSpaceId, accepted)
            if (contiguous == previous && acceptance == null) return@withTransaction null
            val checkpoint = signCheckpoint(head, contiguous, acceptance?.bundleId)
            appendAuthObjects(syncSpaceId, listOf(checkpoint), SyncAuthAppend(now))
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
        appendAuthObjects(space, listOfNotNull(proof, revoke))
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

    /** 完整回执和本地授权始终读取同一份持久历史。 */
    suspend fun getAuthLedger(syncSpaceId: String): SyncAuthLedgerPage = store.read(syncSpaceId)

    /** 创世切点前由本机安装密钥签发不可变的初始根，后续初始化复用已提交的根。 */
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
        appendAuthObjects(syncSpaceId, listOf(signed), SyncAuthAppend(now))
        return signed
    }

    /** 每批只读一次前驱历史组装索引，逐条写入以保持回滚、证明及配对的事务内可见顺序。 */
    suspend fun appendAuthObjects(
        syncSpaceId: String,
        incomingObjects: List<SyncAuthProtocolObject>,
        context: SyncAuthAppend = SyncAuthAppend(),
    ): SyncAuthLedgerPage = store.commit(syncSpaceId, incomingObjects) { history ->
        val chain = SyncAuthChain(syncSpaceId, history.objects, signingKeys)
        for (entry in incomingObjects.sortedWith(AUTH_ORDER)) {
            val json = chain.admit(entry, { confirmedKey(it, context.pin) }, ::knownOwnerKey) ?: continue
            val row = SyncAuthLedgerEntity(
                authObjectId = entry.authObjectId, syncSpaceId = syncSpaceId,
                authEpoch = entry.authEpoch, authObjectJson = json, updatedAt = context.now,
            )
            store.persist(entry, row, chain)
        }
    }

    /** 初始根可以绑定配对凭据，其余缺失作者只能从当前安装的真实本机身份解析。 */
    private suspend fun confirmedKey(entry: SyncAuthProtocolObject, pin: SyncConfirmedIdentity?): String? {
        val root = entry.objectType == SyncAuthObjectType.SPACE_ROOT
        if (root && pin != null) return store.rootKey(entry, pin)
        val device = database.syncRuntimeDao().findDeviceIdentity()
        if (device?.deviceId == entry.authorDeviceId) return signingKeys.publicKeySpkiBase64(device.deviceId)
        return if (root) store.rootKey(entry, null) else null
    }

    /** 授权换代不能覆盖本机安装身份或用户已核对的配对密钥。 */
    private suspend fun knownOwnerKey(entry: SyncAuthProtocolObject): String? {
        val device = entry.ownerDeviceId
        val local = database.syncRuntimeDao().findDeviceIdentity()?.deviceId
        if (device == local) return signingKeys.publicKeySpkiBase64(device)
        return database.syncTrustedDeviceDao().find(entry.syncSpaceId, device)
            ?.takeIf { it.trustState == "TRUSTED" }?.staticPublicKey
    }

    /** 已建立的 LAN 连接不能继承同一设备 ID 的新授权。早期无公钥的授权保留原配对身份。 */
    internal suspend fun isPairedMember(space: String, identity: SyncConfirmedIdentity): Boolean {
        val device = identity.deviceId
        val paired = database.syncTrustedDeviceDao().findBoundPeer(space, device) ?: return false
        if (paired.staticPublicKey != identity.publicKeySpkiBase64) return false
        val ordered = getAuthLedger(space).objects
        if (activeGrant(ordered, device) == null) return false
        val key = ordered.asReversed().firstNotNullOfOrNull { it.identityKey(device)?.second }
        return key == null || key == paired.staticPublicKey
    }

    /** 显式外层事务的持有者在提交成功后发布。 */
    suspend fun refreshPeerAuthorizationCache(syncSpaceId: String) {
        store.publish(syncSpaceId)
    }

    /** 不缓存授权结论；切换前台账户或本机重启后仍依据当前账本。 */
    suspend fun findActiveGrant(syncSpaceId: String, deviceId: String): ActiveAuthGrant? =
        activeGrant(getAuthLedger(syncSpaceId).objects, deviceId)

    companion object {
        /** 控制面以任期、任期内的签发序号排序，不能按本机落库时刻确定归属。 */
        val AUTH_ORDER: Comparator<SyncAuthProtocolObject> =
            compareBy<SyncAuthProtocolObject> { it.authEpoch }.thenBy { it.authSequence }

        /** 快照和配对的调用者可能持有任意物理顺序的历史。 */
        fun computeActiveGrant(objects: List<SyncAuthProtocolObject>, deviceId: String): ActiveAuthGrant? =
            activeGrant(objects.sortedWith(AUTH_ORDER), deviceId)

        /** 只投影本次请求的设备；前任 OWNER 在新任期保留其原授权，直至被撤销。 */
        private fun activeGrant(ordered: List<SyncAuthProtocolObject>, device: String): ActiveAuthGrant? {
            val epoch = ordered.lastOrNull()?.authEpoch ?: return null
            val grant = ordered.lastOrNull { it.membershipTarget() == device } ?: return null
            if (grant.objectType == SyncAuthObjectType.MEMBER_REVOKE) return null
            val owner = ordered.lastOrNull { it.objectType in OWNER_GRANTS }
            if (owner?.ownerDeviceId == device) return ActiveAuthGrant(owner.authObjectId, epoch, isOwner = true)
            return ActiveAuthGrant(grant.authObjectId, epoch, isOwner = false)
        }

        /** 只有初始根、交接和恢复能赋予 OWNER 身份，重新签发普通成员授权不替换 OWNER 证明。 */
        private val OWNER_GRANTS = setOf(
            SyncAuthObjectType.SPACE_ROOT, SyncAuthObjectType.OWNER_TRANSFER, SyncAuthObjectType.OWNER_RECOVERY,
        )
    }
}

/** 只认领设备身份或撤销的事件，不把稳定证明当成授权。 */
internal fun SyncAuthProtocolObject.membershipTarget(): String? = when (objectType) {
    SyncAuthObjectType.SPACE_ROOT -> ownerDeviceId
    SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT -> null
    else -> targetDeviceId
}

data class ActiveAuthGrant(
    val authGrantId: String,
    val authEpoch: Long,
    val isOwner: Boolean,
)
