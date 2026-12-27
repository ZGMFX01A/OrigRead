package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 单个写事务的授权历史索引，只接纳已持久化的历史和本批已验签的前驱，不跨事务复用。 */
internal class SyncAuthChain(
    private val space: String,
    history: List<SyncAuthProtocolObject>,
    private val keys: SyncDeviceSigningKeyStore,
) {
    private val identities = mutableMapOf<String, String>()
    private val known = mutableMapOf<String, SyncAuthProtocolObject>()
    private val slots = mutableSetOf<Pair<Long, Long>>()
    private var root: SyncAuthProtocolObject? = null
    private var head: SyncAuthProtocolObject? = null
    private var proof: SyncAuthProtocolObject? = null

    init {
        history.forEach(::record)
    }

    /** 公钥和任期必须按签发顺序生效；成员撤销不会改写曾用于验证历史签名的公钥。 */
    private fun record(entry: SyncAuthProtocolObject) {
        known[entry.authObjectId] = entry
        slots.add(entry.authEpoch to entry.authSequence)
        entry.identityKey()?.let { (device, key) -> identities[device] = key }
        when (entry.objectType) {
            SyncAuthObjectType.SPACE_ROOT -> root = entry
            SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT -> proof = entry
            else -> Unit
        }
        head = entry
    }

    /** 原样重放不产生副作用。同 ID 仍需比较全部内容，包括不在 ID 中的签名和授权切点。 */
    suspend fun admit(
        entry: SyncAuthProtocolObject,
        confirmed: suspend (SyncAuthProtocolObject) -> String?,
        knownOwnerKey: suspend (SyncAuthProtocolObject) -> String?,
    ): String? {
        check(entry.syncSpaceId == space) { "AUTH_SPACE_MISMATCH: ${entry.syncSpaceId} != $space" }
        val prior = known[entry.authObjectId]
        if (prior != null) {
            check(prior == entry) { "AUTH object identity collision with different content: ${entry.authObjectId}" }
            return null
        }
        // 编码器在生成入库正文前执行全部线格式、摘要和对象 ID 校验。
        val encoded = SyncAuthWireCodec.encode(entry)
        check((entry.authEpoch to entry.authSequence) !in slots) {
            "AUTH_COLLISION: conflicting object at ${entry.authEpoch}/${entry.authSequence}"
        }
        val previous = head
        val author = identities[entry.authorDeviceId] ?: confirmed(entry)
        if (previous == null) verifyRoot(entry, author) else verifyNext(previous, entry, knownOwnerKey)
        checkNotNull(author) { "Cannot resolve public key for AUTH author: ${entry.authorDeviceId}" }
        val material = SyncAuthWireCodec.signingMaterial(entry).toByteArray(Charsets.UTF_8)
        check(keys.verifyBase64(author, material, entry.authorSignature)) {
            "AUTH object signature verification failed for ${entry.authObjectId}"
        }
        if (entry.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT) {
            check(coverageDominates(checkpointCoverage(entry), stableCoverage())) {
                "AUTH stability checkpoint cannot move backwards"
            }
        }
        record(entry)
        return encoded
    }

    /** 只有证明、撤销和换代需要使用最近一次已经确认的切点。 */
    fun stableCoverage(): SyncCoverage = proof?.let(::checkpointCoverage) ?: emptyMap()

    /** 创世根同时绑定已确认的设备身份与公钥，不能把自签名视为已配对。 */
    private fun verifyRoot(entry: SyncAuthProtocolObject, pinned: String?) {
        check(entry.objectType == SyncAuthObjectType.SPACE_ROOT) { "The first AUTH object must be SPACE_ROOT" }
        check(entry.authEpoch == 0L) { "The first AUTH object must start at epoch 0" }
        check(entry.authSequence == 0L) { "SPACE_ROOT must have authSequence 0" }
        check(entry.authorDeviceId == entry.ownerDeviceId) { "The first AUTH object author must be the initial owner" }
        check(pinned != null && pinned == entry.identityKey()?.second) {
            "AUTH_FAILED: initial root does not match a confirmed identity"
        }
    }

    /** 同一任期只有当前 OWNER 能追加连续授权；换代由单独的交接证明确定权限。 */
    private suspend fun verifyNext(
        previous: SyncAuthProtocolObject,
        entry: SyncAuthProtocolObject,
        knownOwnerKey: suspend (SyncAuthProtocolObject) -> String?,
    ) {
        check(entry.objectType != SyncAuthObjectType.SPACE_ROOT) { "AUTH_FAILED: Space root is immutable" }
        when (entry.objectType) {
            SyncAuthObjectType.OWNER_TRANSFER, SyncAuthObjectType.OWNER_RECOVERY -> {
                val key = verifyTarget(entry, knownOwnerKey(entry))
                return verifyTransition(previous, entry, key)
            }
            SyncAuthObjectType.MEMBER_REVOKE, SyncAuthObjectType.MEMBER_GRANT ->
                check(!entry.targetDeviceId.isNullOrBlank()) { "AUTH_FAILED: ${entry.objectType} requires targetDeviceId" }
            else -> Unit
        }
        check(previous.authSequence != Long.MAX_VALUE && entry.authSequence == previous.authSequence + 1L) {
            "AUTH sequence must advance contiguously"
        }
        check(entry.authEpoch == previous.authEpoch) { "AUTH epoch must remain ${previous.authEpoch} within the current owner reign" }
        check(entry.ownerDeviceId == previous.ownerDeviceId) { "ownerDeviceId must remain ${previous.ownerDeviceId}" }
        check(entry.authorDeviceId == previous.ownerDeviceId) {
            "Only the current owner (${previous.ownerDeviceId}) may issue AUTH objects in the current epoch"
        }
    }

    /** 同批新授予的身份立即约束后继交接，不能用自报新钥完成自我验收。 */
    private fun verifyTarget(entry: SyncAuthProtocolObject, confirmed: String?): String {
        check(entry.ownerDeviceId == entry.targetDeviceId) { "New owner must match targetDeviceId" }
        val key = checkNotNull(entry.identityKey()?.second) { "AUTH_FAILED: missing owner transition target key" }
        val previous = identities[entry.ownerDeviceId]
        // 恢复证明只签目标 ID 和切点，不签新公钥；只有交接还有新 OWNER 独立的验收签名。
        val known = listOfNotNull(previous, confirmed)
        val directTransfer = entry.objectType == SyncAuthObjectType.OWNER_TRANSFER
        check((directTransfer || known.isNotEmpty()) && known.all { it == key }) {
            "AUTH_FAILED: owner transition target key is not confirmed"
        }
        return key
    }

    /** 转移须旧 OWNER 签发且新 OWNER 接受；丢失旧设备时，由空间根证明恢复。 */
    private fun verifyTransition(previous: SyncAuthProtocolObject, entry: SyncAuthProtocolObject, targetKey: String) {
        check(entry.authSequence == 0L) { "New owner epoch must start at authSequence 0" }
        check(entry.authEpoch == previous.authEpoch + 1L) {
            "Owner epoch must advance exactly once (expected ${previous.authEpoch + 1L}, got ${entry.authEpoch})"
        }
        val owner = SyncAuthWireCodec.OwnerTransition(space, entry.authEpoch, entry.ownerDeviceId)
        if (entry.objectType == SyncAuthObjectType.OWNER_RECOVERY) return verifyRecovery(entry, owner)
        check(entry.authorDeviceId == previous.ownerDeviceId) { "Only the current owner (${previous.ownerDeviceId}) can transfer ownership" }
        val payload = Json.parseToJsonElement(entry.payloadJson).jsonObject
        val acceptance = payload["ownerAcceptanceSignature"]?.jsonPrimitive?.content
        check(!acceptance.isNullOrBlank()) { "OWNER_TRANSFER requires the new owner's signed acceptance" }
        val material = SyncAuthWireCodec.ownerRecoverySigningMaterial(
            owner, entry.previousEpochFinalAcceptedPrefixByActorLane,
        ).replaceFirst("ORIGREAD_OWNER_RECOVERY_PROOF_V1", "ORIGREAD_OWNER_TRANSFER_ACCEPTANCE_V1")
        check(keys.verifyBase64(targetKey, material.toByteArray(Charsets.UTF_8), acceptance)) { "Invalid OWNER_TRANSFER acceptance" }
    }

    /** 恢复密钥取自最初确认的空间根，不能采用本次恢复请求自带的凭据。 */
    private fun verifyRecovery(entry: SyncAuthProtocolObject, owner: SyncAuthWireCodec.OwnerTransition) {
        val payload = Json.parseToJsonElement(entry.payloadJson).jsonObject
        val recovery = payload["recoveryProof"]?.jsonPrimitive?.content
        check(!recovery.isNullOrBlank()) { "Owner recovery requires a non-blank recoveryProof when the current owner is unavailable" }
        val genesis = checkNotNull(root) { "Cannot find SPACE_ROOT in AUTH ledger for space $space" }
        val declared = Json.parseToJsonElement(genesis.payloadJson).jsonObject["spaceRootPublicKey"]?.jsonPrimitive?.content
        val key = checkNotNull(declared) { "Cannot resolve SpaceRoot public key for recovery validation" }
        // 保持原证明校验语义：材料编码或根密钥验签失败均拒绝恢复。
        val valid = runCatching {
            val material = SyncAuthWireCodec.ownerRecoverySigningMaterial(owner, entry.previousEpochFinalAcceptedPrefixByActorLane)
            keys.verifyBase64(
                publicKeySpkiBase64 = key,
                material = material.toByteArray(Charsets.UTF_8),
                signatureBase64 = recovery,
            )
        }.getOrDefault(false)
        check(valid) { "OWNER_RECOVERY proof signature verification failed for space $space" }
    }
}

/** Android 与 Desktop 能精确无损交换的最大前缀。 */
private const val MAX_WIRE_INTEGER = 9_007_199_254_740_991L

/** 历史按 AUTH 序排列；最新证明损坏时不能回退到更早的切点。 */
internal fun latestCheckpointCoverage(history: List<SyncAuthProtocolObject>): SyncCoverage =
    history.lastOrNull { it.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT }
        ?.let(::checkpointCoverage) ?: emptyMap()

/** 和 Desktop 一致，签名仅证明来源，非法前缀不能被当作有效授权继续补签。 */
private fun checkpointCoverage(obj: SyncAuthProtocolObject): SyncCoverage {
    check(obj.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT)
    val payload = Json.parseToJsonElement(obj.payloadJson).jsonObject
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
