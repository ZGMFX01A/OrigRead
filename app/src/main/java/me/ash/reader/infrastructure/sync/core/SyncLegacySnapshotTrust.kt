package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 从传输清单或本机副本建立安装输入，流式来源始终按域读取。 */
internal class LegacySnapshotInput(
    val bundle: SyncSnapshotBundleEntity,
    val descriptors: List<GenesisShardDescriptor>,
    val load: (String) -> SyncSnapshotShardEntity,
) {
    companion object {
        /** 本机重入和经过签名验证的单包都保留原始描述符顺序，重复域在安装前拒绝。 */
        fun memory(bundle: SyncSnapshotBundleEntity, shards: List<SyncSnapshotShardEntity>): LegacySnapshotInput {
            val indexed = shards.associateBy { it.replicationLaneId }
            val descriptors = shards.map { GenesisShardDescriptor(it.replicationLaneId, it.shardHash, it.frontierByActorJson) }
            return LegacySnapshotInput(bundle, descriptors) { lane -> indexed.getValue(lane) }
        }
    }
}

/** 流式签名材料来自同一持久化暂存清单，加载器不可替换为远端实时查询。 */
data class SnapshotStreamInput(
    val manifest: SyncSnapshotStreamManifestWire,
    val author: SyncPeerKey,
    val load: (String) -> SyncSnapshotShardWire,
)

/** 验签、历史授权证明及 AUTH 账本核对，不接受快照自行授予写权限。 */
class SyncLegacySnapshotTrust @Inject constructor(
    private val database: AndroidDatabase,
    private val signingKeys: SyncDeviceSigningKeyStore,
) {
    private val json = legacySnapshotJson

    /** 本地重入没有传输验签步骤，必须从全部原始分片重新计算摘要，包括暂停域。 */
    internal fun local(bundle: SyncSnapshotBundleEntity, shards: List<SyncSnapshotShardEntity>): LegacySnapshotInput {
        for (shard in shards) {
            require(
                shard.syncSpaceId == bundle.syncSpaceId &&
                    shard.snapshotBundleId == bundle.snapshotBundleId
            ) {
                "Snapshot shard belongs to a different bundle or space"
            }
            SyncGenesisObservations.baselines(shard.genesisCoverageJson)
            val material = GenesisShardHashMaterial(
                replicationLaneId = shard.replicationLaneId,
                frontierByActorJson = shard.frontierByActorJson,
                entityStateJson = shard.entityStateJson,
                fieldVersionStateJson = shard.fieldVersionStateJson,
                causalMergeMetadataJson = shard.causalMergeMetadataJson,
                genesisCoverageJson = shard.genesisCoverageJson,
                deletionSummaryJson = shard.deletionSummaryJson,
                generationSummaryJson = shard.generationSummaryJson,
                blobManifestIndexJson = shard.blobManifestIndexJson,
                blobReferenceIndexJson = shard.blobReferenceIndexJson,
            )
            val expectedShardHash = SyncGenesisCodec.hashCanonicalJson(json.encodeToString(material))
            if (shard.shardHash != expectedShardHash) {
                throw SnapshotCorruptedError(
                    "Shard hash mismatch for lane ${shard.replicationLaneId}: expected $expectedShardHash, got ${shard.shardHash}",
                )
            }
        }
        return LegacySnapshotInput.memory(bundle, shards)
    }

    /** 先核对本机稳定点，再验证原始单包签名和全部分片摘要。 */
    internal suspend fun verify(wire: SyncSnapshotBundleWire, author: SyncPeerKey): LegacySnapshotInput {
        requireProof(wire, author)
        SyncSnapshotWireCodec.verifyRichWire(wire, author.publicKeySpkiBase64, signingKeys)
        return LegacySnapshotInput.memory(
            SyncSnapshotWireCodec.toInternalBundle(wire), SyncSnapshotWireCodec.toInternalShards(wire),
        )
    }

    /** 暂存区可能跨越挂起点；每次重新取片都要对照已验签的描述符及内容，不能仅信任行内声明。 */
    internal suspend fun verify(input: SnapshotStreamInput): LegacySnapshotInput {
        val (manifest, author, load) = input
        requireProof(SyncSnapshotWireCodec.fromStreamManifest(manifest, emptyList()), author)
        SyncSnapshotWireCodec.verifyRichStream(input, signingKeys)
        val descriptors = manifest.shardDescriptors.map {
            GenesisShardDescriptor(it.replicationLaneId, it.contentHash, it.frontierJson)
        }
        val index = descriptors.associateBy { it.replicationLaneId }
        return LegacySnapshotInput(SyncSnapshotWireCodec.toInternalBundle(manifest), descriptors) { lane ->
            val shard = load(lane)
            val expected = index.getValue(lane)
            if (shard.replicationLaneId != lane || shard.frontierJson != expected.frontierByActorJson ||
                shard.contentHash != expected.shardHash || SyncSnapshotWireCodec.richShardHash(shard) != expected.shardHash
            ) {
                throw SnapshotCorruptedError("Streamed shard changed after verification: $lane")
            }
            SyncSnapshotWireCodec.toInternalShard(manifest.snapshotBundleId, manifest.syncSpaceId, shard)
        }
    }

    /** 普通工作快照不要求稳定点；GC 和 OWNER 接受的恢复包必须能定位到本地已验证的证明。 */
    private suspend fun requireProof(wire: SyncSnapshotBundleWire, author: SyncPeerKey) {
        if (wire.hashSchemaVersion != SyncSnapshotWireCodec.HASH_SCHEMA_VERSION) {
            throw SyncRebaseUnsafeException("REBASE_UNSAFE: legacy Snapshot wire does not carry merge-complete hash metadata")
        }
        if (wire.authorDeviceId.isNullOrBlank()) throw SyncRebaseUnsafeException("REBASE_UNSAFE: snapshot author is missing")
        if (author.status != "ACTIVE") throw SyncRebaseUnsafeException("REBASE_UNSAFE: snapshot author is revoked")
        if (wire.snapshotClass == SyncSnapshotClass.GC_BASELINE.name && wire.authStabilityCheckpoint.isNullOrBlank()) {
            throw SyncRebaseUnsafeException("REBASE_UNSAFE: GC baseline has no AuthStabilityCheckpoint")
        }
        if (wire.snapshotClass == SyncSnapshotClass.BOOTSTRAP_RECOVERY.name &&
            (wire.coverageCommitment.isNullOrBlank() || wire.authStabilityCheckpoint.isNullOrBlank())
        ) {
            throw SyncRebaseUnsafeException("REBASE_UNSAFE: recovery snapshot proof is incomplete")
        }
        validateStabilityProof(wire)
    }

    /** 按清单声明的历史检查点核对，后续新检查点不应使已授权的快照失效。 */
    private suspend fun validateStabilityProof(wire: SyncSnapshotBundleWire) {
        if (
            wire.snapshotClass != SyncSnapshotClass.GC_BASELINE.name &&
            wire.snapshotClass != SyncSnapshotClass.BOOTSTRAP_RECOVERY.name
        ) {
            return
        }
        val history =
            database.syncAuthLedgerDao().list(wire.syncSpaceId)
                .map { SyncAuthWireCodec.decode(it.authObjectJson) }
                .sortedWith(AndroidSyncAuthLedgerService.AUTH_ORDER)
        val checkpoint =
            history.firstOrNull {
                it.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT &&
                    it.authObjectId == wire.authStabilityCheckpoint && it.syncSpaceId == wire.syncSpaceId
            }
                ?: throw SyncRebaseUnsafeException(
                    "REBASE_UNSAFE: stable Snapshot has no verified local AuthStabilityCheckpoint"
                )
        val payload =
            runCatching { json.parseToJsonElement(checkpoint.payloadJson).jsonObject }
                .getOrElse {
                    throw SyncRebaseUnsafeException(
                        "REBASE_UNSAFE: AuthStabilityCheckpoint payload is invalid"
                    )
                }
        val accepted = acceptedCoverage(payload)
        if (!coverageDominates(accepted, wire.coverage)) {
            throw SyncRebaseUnsafeException(
                "REBASE_UNSAFE: Snapshot coverage exceeds the current stable authorization proof"
            )
        }
        if (wire.snapshotClass == SyncSnapshotClass.BOOTSTRAP_RECOVERY.name) {
            if (payload["acceptedSnapshotBundleId"]?.jsonPrimitive?.content != wire.snapshotBundleId) {
                throw SyncRebaseUnsafeException(
                    "REBASE_UNSAFE: OWNER recovery acceptance does not name this Snapshot"
                )
            }
            if (wire.coverageCommitment != SyncSnapshotWireCodec.coverageCommitment(wire.coverage)) {
                throw SyncRebaseUnsafeException(
                    "REBASE_UNSAFE: recovery Snapshot coverage commitment is invalid"
                )
            }
        }
    }

    /** 稳定点中的所有前缀都要能解析，损坏时不能缩小授权范围继续处理。 */
    private fun acceptedCoverage(payload: JsonObject): SyncCoverage {
        val acceptedElement =
            payload["acceptedPrefixByActorLane"]?.jsonObject
                ?: throw SyncRebaseUnsafeException(
                    "REBASE_UNSAFE: AuthStabilityCheckpoint accepted coverage is missing"
                )
        return acceptedElement.entries.associate { (lane, actorsElement) ->
            lane to actorsElement.jsonObject.entries.associate { (actor, prefixElement) ->
                actor to (prefixElement.jsonPrimitive.longOrNull
                    ?: throw SyncRebaseUnsafeException("REBASE_UNSAFE: AuthStabilityCheckpoint coverage is malformed"))
            }
        }
    }

    /** 同一域内逐作者检查授权上界。 */
    private fun coverageDominates(left: SyncCoverage, right: SyncCoverage): Boolean =
        right.all { (lane, actors) ->
            actors.all { (actor, prefix) -> (left[lane]?.get(actor) ?: 0L) >= prefix }
        }

    /** AUTH 只能引用本机已核验的签名对象，不能由安装过程直接写入授权历史。 */
    internal suspend fun validateAuthShard(
        syncSpaceId: String,
        entityStateJson: String,
    ) {
        val root =
            runCatching { json.parseToJsonElement(entityStateJson).jsonObject }
                .getOrElse {
                    throw SnapshotCorruptedError("Corrupted AUTH entityStateJson: " + it.message)
                }
        val ledgerEntity =
            root["entities"]?.jsonArray
                ?.map { it.jsonObject }
                ?.singleOrNull()?.takeIf { it["entityType"]?.jsonPrimitive?.content == "auth_ledger" }
                ?: throw SnapshotCorruptedError("AUTH Snapshot must contain exactly one auth_ledger entity")
        val objects =
            ledgerEntity["fields"]?.jsonObject
                ?.get("objects")?.jsonArray
                ?: throw SnapshotCorruptedError("AUTH Snapshot is missing signed ledger objects")
        val snapshotObjects =
            objects.map { element ->
                runCatching {
                    json.decodeFromJsonElement<SyncAuthProtocolObject>(element)
                }.getOrElse {
                    throw SnapshotCorruptedError("AUTH Snapshot contains an invalid protocol object")
                }
            }
        if (snapshotObjects.none { it.objectType == SyncAuthObjectType.SPACE_ROOT }) {
            throw SnapshotCorruptedError("AUTH Snapshot has no SPACE_ROOT")
        }
        if (snapshotObjects.any { it.syncSpaceId != syncSpaceId }) {
            throw SnapshotCorruptedError("AUTH Snapshot contains an object from another Sync Space")
        }
        val localById =
            database.syncAuthLedgerDao().list(syncSpaceId)
                .map { SyncAuthWireCodec.decode(it.authObjectJson) }
                .associateBy(SyncAuthProtocolObject::authObjectId)
        snapshotObjects.forEach { snapshot ->
            if (localById[snapshot.authObjectId] != snapshot) {
                throw SyncRebaseUnsafeException(
                    "REBASE_UNSAFE: Snapshot AUTH history is not present in the verified local ledger",
                )
            }
        }
    }
}
