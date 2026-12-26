package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 协议层能拒绝的输入。数据库损坏、IO 和取消不得被包装成对端操作非法。 */
internal class SyncInputRefusal(val code: String, message: String) : IllegalStateException(message)

/** 只有签发身份的对象能提供公钥，撤销不能换钥，历史无目标授权不产生新身份。 */
private fun SyncAuthProtocolObject.identityDevice(): String? = when (objectType) {
    SyncAuthObjectType.SPACE_ROOT -> ownerDeviceId
    SyncAuthObjectType.MEMBER_GRANT, SyncAuthObjectType.OWNER_TRANSFER, SyncAuthObjectType.OWNER_RECOVERY -> targetDeviceId
    SyncAuthObjectType.MEMBER_REVOKE, SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT -> null
}

/** 入账和名册投影使用同一套身份字段，按需复用已验证历史的 JSON。 */
internal fun SyncAuthProtocolObject.identityKey(
    author: String? = null,
    decode: (String) -> JsonObject = {
        Json.parseToJsonElement(it) as? JsonObject ?: error("AUTH_FAILED: identity payload must be an object")
    },
): Pair<String, String>? {
    val device = identityDevice() ?: return null
    if (author != null && device != author) return null
    val payload = decode(payloadJson)
    val root = if (objectType == SyncAuthObjectType.SPACE_ROOT) payload["ownerPublicKeySpkiBase64"] else null
    // 早期配对授权可不携带公钥；显式携带的无效字段不能等提交后才让名册刷新失败。
    val key = root ?: payload["publicKeySpkiBase64"] ?: return null
    check(key is JsonPrimitive && key.isString && key.content.isNotBlank()) { "AUTH_FAILED: invalid identity key" }
    return device to key.content
}

/** 同一份有序、已验签的持久历史决定作者、授权、撤销切点和稳定证明。 */
internal class SyncGrantHistory(
    private val ordered: List<SyncAuthProtocolObject>,
    private val validated: SyncValidatedAuthObjects,
) {
    data class Decision(val rejection: String?, val checkpoint: String?)

    /** 按签发顺序投影成员状态，保留配对时登记但历史未携带公钥的原设备。 */
    fun project(known: Map<String, SyncPeerKey>, author: String? = null): Map<String, SyncPeerKey> {
        if (ordered.isEmpty()) return known
        val keys = known.mapValues { it.value.publicKeySpkiBase64 }.toMutableMap()
        val active = mutableSetOf<String>()
        for (entry in ordered) {
            entry.identityKey(author, validated::payload)?.let { (device, key) -> keys[device] = key }
            when (entry.objectType) {
                SyncAuthObjectType.SPACE_ROOT -> active.add(entry.ownerDeviceId)
                SyncAuthObjectType.MEMBER_GRANT, SyncAuthObjectType.OWNER_TRANSFER,
                // 旧版本可能保存无目标的成员事件；原签名链不改写，没有目标就没有可授予的设备。
                SyncAuthObjectType.OWNER_RECOVERY -> entry.targetDeviceId?.let(active::add)
                SyncAuthObjectType.MEMBER_REVOKE -> entry.targetDeviceId?.let(active::remove)
                SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT -> Unit
            }
        }
        return keys.mapValues { (id, key) ->
            SyncPeerKey(publicKeySpkiBase64 = key, status = if (id in active) "ACTIVE" else "REVOKED",
                authEpoch = ordered.last().authEpoch)
        }
    }

    /** 撤销只影响原授予之后、稳定证明之外的尾部；换代截止线独立生效。 */
    fun decide(operation: SyncOperationEntity): Decision {
        val index = grantIndex(operation)
        val epoch = checkNotNull(operation.authEpoch)
        val checkpoint = stableAfter(index, operation)
        for (entry in ordered) {
            if (checkpoint == null && revoked(entry, ordered[index], operation)) return Decision("AUTH_REVOKED", null)
            if (entry.authEpoch > epoch && entry.objectType in OWNER_CHANGES &&
                operation.sequence > entry.previousEpochFinalAcceptedPrefixByActorLane.prefix(operation)) {
                return Decision("AUTH_EPOCH_CUT", checkpoint)
            }
        }
        return Decision(null, checkpoint)
    }

    /** 已经提交的操作仅核验原始授予；之后的撤销不改变当时已提交的载荷和作者。 */
    fun originalGrant(operation: SyncOperationEntity): SyncAuthProtocolObject = ordered[grantIndex(operation)]

    /** 只有新建操作才按当前生效的授权封包。 */
    fun activeGrant(device: String): ActiveAuthGrant? =
        AndroidSyncAuthLedgerService.computeActiveGrant(ordered, device)

    /** 解析签名所引用的原授权，而非用当前名册替代历史授权。 */
    private fun grantIndex(operation: SyncOperationEntity): Int {
        val epoch = operation.authEpoch ?: refuse("authEpoch is required")
        if (ordered.isEmpty() || epoch > ordered.last().authEpoch) refuse("unknown author epoch")
        val index = ordered.indexOfFirst { it.authObjectId == operation.authGrantId }
        if (index < 0 || !grants(ordered[index], operation)) refuse("invalid author grant")
        return index
    }

    /** 授予必须属于该作者，且不能晚于原操作的授权世代。 */
    private fun grants(grant: SyncAuthProtocolObject, operation: SyncOperationEntity): Boolean {
        if (grant.authEpoch > checkNotNull(operation.authEpoch)) return false
        return when (grant.objectType) {
            SyncAuthObjectType.SPACE_ROOT -> grant.ownerDeviceId == operation.authorDeviceId
            SyncAuthObjectType.MEMBER_GRANT, SyncAuthObjectType.OWNER_TRANSFER,
            SyncAuthObjectType.OWNER_RECOVERY -> grant.targetDeviceId == operation.authorDeviceId
            else -> false
        }
    }

    private fun revoked(entry: SyncAuthProtocolObject, grant: SyncAuthProtocolObject, op: SyncOperationEntity): Boolean =
        entry.objectType == SyncAuthObjectType.MEMBER_REVOKE && entry.targetDeviceId == op.authorDeviceId &&
            AndroidSyncAuthLedgerService.AUTH_ORDER.compare(entry, grant) > 0 &&
            op.sequence > checkNotNull(entry.revokeCutoffByActorLane) { "MEMBER_REVOKE requires a cutoff" }.prefix(op)

    /** 仅接受原授权之后覆盖该 Dot 的最近检查点。 */
    private fun stableAfter(grant: Int, op: SyncOperationEntity): String? {
        for (index in ordered.lastIndex downTo grant + 1) {
            val entry = ordered[index]
            if (entry.objectType != SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT) continue
            val accepted = validated.payload(entry.payloadJson).getValue("acceptedPrefixByActorLane").jsonObject
            val prefix = accepted[op.replicationLaneId]?.jsonObject?.get(op.actorIncarnationId)?.jsonPrimitive?.long ?: 0L
            if (prefix >= op.sequence) return entry.authObjectId
        }
        return null
    }

    private fun SyncCoverage.prefix(op: SyncOperationEntity): Long =
        get(op.replicationLaneId)?.get(op.actorIncarnationId) ?: 0L

    private fun refuse(reason: String): Nothing = throw SyncInputRefusal("AUTH_FAILED", "AUTH_FAILED: $reason")

    companion object {
        /** 只有所有权转移或恢复能关闭前一世代。 */
        private val OWNER_CHANGES = setOf(SyncAuthObjectType.OWNER_TRANSFER, SyncAuthObjectType.OWNER_RECOVERY)

        /** 已落账的 checkpoint 缺少必需前缀时必须报损坏，不能解释为“尚未稳定”。 */
        fun acceptedPrefix(entry: SyncAuthProtocolObject, validated: SyncValidatedAuthObjects): SyncCoverage {
            val payload = validated.payload(entry.payloadJson)
            return payload.getValue("acceptedPrefixByActorLane").jsonObject.mapValues { (_, lane) ->
                lane.jsonObject.mapValues { (_, prefix) -> prefix.jsonPrimitive.long }
            }
        }
    }
}

/** 绑定已提交的信任视图；事务内读取单独的授权历史，不把未提交状态发布给 LAN。 */
@Singleton
class SyncOperationAuthority @Inject constructor(
    private val database: AndroidDatabase,
    private val validated: SyncValidatedAuthObjects,
    private val keys: SyncDeviceSigningKeyStore,
) {
    private val peers = mutableMapOf<String, Map<String, SyncPeerKey>>()
    private val revisions = mutableMapOf<String, Long>()

    /** 配对完成才发布公钥，修订随真实授权变化失效。 */
    @Synchronized fun register(space: String, device: String, key: SyncPeerKey) {
        require(space.isNotBlank() && device.isNotBlank())
        replace(space, peers[space].orEmpty() + (device to key))
    }

    @Synchronized fun revision(space: String): Long = revisions[space] ?: 0L
    @Synchronized fun trusted(space: String, device: String): SyncPeerKey? = peers[space]?.get(device)

    /** 不在 monitor 内获取 Room 连接，避免与已持有读写事务的校验者互锁。 */
    internal suspend fun history(space: String): SyncGrantHistory {
        val entries = database.syncAuthLedgerDao().list(space).map(validated::decode)
        return SyncGrantHistory(entries.sortedWith(AndroidSyncAuthLedgerService.AUTH_ORDER), validated)
    }

    /** 读取持久账本后再进入内存缓存锁。 */
    suspend fun refresh(space: String) {
        val view = history(space)
        synchronized(this) { replace(space, view.project(peers[space].orEmpty())) }
    }

    /** 对来自本地已验证账本的对象重建派生缓存，缓存从不替代授权依据。 */
    fun publish(space: String, entries: List<SyncAuthProtocolObject>) {
        entries.forEach(validated::validate)
        val view = SyncGrantHistory(entries.sortedWith(AndroidSyncAuthLedgerService.AUTH_ORDER), validated)
        synchronized(this) { replace(space, view.project(peers[space].orEmpty())) }
    }

    /** 只投影当前作者，不写全局缓存；事务内的撤销或换钥必须对本条操作生效。 */
    internal fun peer(operation: SyncOperationEnvelope, view: SyncGrantHistory): SyncPeerKey {
        val id = operation.authorDeviceId
        val prior = trusted(operation.syncSpaceId, id)
        val known = if (prior == null) emptyMap() else mapOf(id to prior)
        return view.project(known, id)[id] ?: throw SyncInputRefusal("AUTH_FAILED", "AUTH_FAILED: unknown author device")
    }

    /** 调用方持有同一把内存锁；相同授权历史不应使所有快照证明失效。 */
    private fun replace(space: String, projected: Map<String, SyncPeerKey>) {
        if (peers[space].orEmpty() == projected) return
        peers[space] = projected
        revisions[space] = (revisions[space] ?: 0L) + 1L
    }

    /** 快照与普通入站共享 actor 归属约束。 */
    internal suspend fun requireAuthor(op: SyncOperationEntity) {
        if (database.syncOperationDao().hasOtherActorAuthor(op.syncSpaceId, op.actorIncarnationId, op.authorDeviceId)) {
            throw SyncInputRefusal("AUTH_FAILED", "AUTH_FAILED: actor belongs to another author")
        }
    }

    /** 只有两份原作者签名才是冲突证据。返回拒绝而不抛出，便于接收事务单独提交隔离记录。 */
    internal suspend fun conflict(op: SyncOperationEntity, peer: SyncPeerKey, now: Long): String? {
        val integrity = database.syncIntegrityDao()
        if (integrity.isolation(op.syncSpaceId, op.actorIncarnationId) != null) return "DOT_COLLISION: actor remains isolated"
        val old = database.syncOperationDao().findByDot(op.actorIncarnationId, op.replicationLaneId, op.sequence) ?: return null
        if (old.syncSpaceId != op.syncSpaceId || old.authorDeviceId != op.authorDeviceId) {
            throw SyncInputRefusal("AUTH_FAILED", "AUTH_FAILED: actor belongs to another author or space")
        }
        if (old.signingDigest == op.signingDigest) return null
        if (!SyncOperationWireCodec.verify(SyncOperationWireCodec.toWire(old), peer.publicKeySpkiBase64, keys)) return null
        integrity.isolate(SyncActorIsolationEntity(op.syncSpaceId, op.actorIncarnationId, op.replicationLaneId,
            op.sequence, old.signingDigest, op.signingDigest, now))
        return "DOT_COLLISION: authenticated actor history conflict; actor is isolated"
    }

    /** 稳定性晋升只能使用正式检查点内容。 */
    internal fun acceptedPrefix(entry: SyncAuthProtocolObject): SyncCoverage = SyncGrantHistory.acceptedPrefix(entry, validated)
}
