package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Canonical R10 Snapshot wire encoding.
 *
 * hashSchemaVersion=2 binds the complete shard merge metadata and the bundle
 * manifest. The detached author signature binds the entire canonical wire
 * object except authorSignature itself.
 */
object SyncSnapshotWireCodec {
    /** V2 同时承诺合并证据、删除代次及正文索引。 */
    const val HASH_SCHEMA_VERSION = 2
    /** 与其他签名消息隔离的快照协议域。 */
    private const val SIGNING_DOMAIN = "ORIGREAD_SNAPSHOT_V1"
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    /** 两种传输格式用同一个已持久化的范围；收窄时重新计算策略、身份和根摘要。 */
    data class Export(
        val bundle: SyncSnapshotBundleEntity,
        val shards: List<SyncSnapshotShardEntity>,
        val selectedLanes: Set<String>? = null,
    )

    /** 单包把选中分片装入内存。未选中域不参与业务正文转码或签名。 */
    fun toWire(input: Export, keyStore: SyncDeviceSigningKeyStore): SyncSnapshotBundleWire {
        val (bundle, shards, lanes) = input
        require(shards.all { it.snapshotBundleId == bundle.snapshotBundleId && it.syncSpaceId == bundle.syncSpaceId })
        val descriptors = shards.map { SyncSnapshotShardDescriptorRow(it.replicationLaneId, it.frontierByActorJson, it.shardHash) }
        val manifest = projectManifest(bundle, descriptors, lanes)
        val payload = shards.filter { lanes == null || it.replicationLaneId in lanes }.map(::toWireShard)
        return signWire(manifest, payload, keyStore)
    }

    /** DAO 定向读取和内存整包共用同一签名材料，清单必须已经完成原始范围校验。 */
    internal fun signWire(
        manifest: SyncSnapshotStreamManifestWire, payload: List<SyncSnapshotShardWire>, keyStore: SyncDeviceSigningKeyStore,
    ): SyncSnapshotBundleWire {
        val unsigned = fromStreamManifest(manifest, payload)
        return unsigned.copy(authorSignature = keyStore.signBase64(
            requireNotNull(manifest.authorDeviceId), signingMaterial(unsigned).toByteArray(Charsets.UTF_8),
        ))
    }

    /** 描述符由各真实分片读取；覆盖度只取已选择的 writer 前缀，不能由调用者传入。 */
    internal fun projectManifest(
        bundle: SyncSnapshotBundleEntity,
        descriptors: List<SyncSnapshotShardDescriptorRow>,
        selectedLanes: Set<String>?,
    ): SyncSnapshotStreamManifestWire {
        val available = descriptors.map { it.replicationLaneId }.toSet()
        val lanes = selectedLanes ?: available
        val required = json.decodeFromString<List<String>>(bundle.requiredCoreShardIdsJson)
        require(available.isNotEmpty() && available.containsAll(lanes)) {
            "Snapshot scope contains a lane that is absent from the persisted manifest"
        }
        require(lanes.containsAll(required)) { "Snapshot scope must include required core shards" }
        val selected = descriptors.filter { it.replicationLaneId in lanes }
        val scoped = lanes != available
        val policy = if (scoped) scopedPolicyHash(bundle.replicationPolicyHash, lanes) else bundle.replicationPolicyHash
        val id = if (scoped) scopedSnapshotBundleId(bundle.snapshotBundleId, policy) else bundle.snapshotBundleId
        val coverage = coverageFromDescriptors(selected)
        val manifest = SyncSnapshotStreamManifestWire(
            sourceSnapshotBundleId = bundle.snapshotBundleId, snapshotBundleId = id, syncSpaceId = bundle.syncSpaceId,
            snapshotClass = bundle.snapshotClass, genesisBaselineId = genesisBaselineId(bundle), rootHash = "",
            policyHash = policy, capturedAt = bundle.createdAt,
            shardDescriptors = selected.map { SyncSnapshotShardDescriptorWire(it.replicationLaneId, it.shardHash, it.frontierByActorJson) },
            coverage = coverage, hashSchemaVersion = HASH_SCHEMA_VERSION, schemaVersion = bundle.schemaVersion,
            snapshotEpoch = bundle.snapshotEpoch, crossDbCutId = bundle.crossDbCutId, requiredCoreShardIds = required,
            coverageCommitment = if (bundle.snapshotClass == SyncSnapshotClass.BOOTSTRAP_RECOVERY.name) coverageCommitment(coverage) else null,
            authStabilityCheckpoint = bundle.authStabilityCheckpointId, authorDeviceId = bundle.createdByDeviceId, authorSignature = null,
        )
        val root = bundleHash(toInternalBundle(manifest))
        require(scoped || root == bundle.rootHash) { "Persisted Snapshot rootHash does not match exported full manifest" }
        return manifest.copy(rootHash = root)
    }

    /** 持久分片和传输分片的根承诺使用完全相同的字段与规范化编码。 */
    internal fun bundleHash(bundle: SyncSnapshotBundleEntity): String {
        val material = GenesisBundleHashMaterial(
            schemaVersion = bundle.schemaVersion, snapshotEpoch = bundle.snapshotEpoch, crossDbCutId = bundle.crossDbCutId,
            replicationPolicyHash = bundle.replicationPolicyHash, requiredCoreShardIdsJson = bundle.requiredCoreShardIdsJson,
            shardDescriptorsJson = bundle.shardDescriptorsJson,
        )
        return SyncGenesisCodec.hashCanonicalJson(json.encodeToString(material))
    }

    /** 收窄范围视图沿用既有 16 位策略摘要后缀。 */
    private const val POLICY_SUFFIX_LENGTH = 16

    fun scopedPolicyHash(basePolicyHash: String, lanes: Set<String>): String =
        SyncGenesisCodec.hashCanonicalJson(
            json.encodeToString(
                SnapshotPolicyScopeMaterial(
                    basePolicyHash = basePolicyHash,
                    lanes = lanes.toSortedSet().toList(),
                )
            )
        )

    fun scopedSnapshotBundleId(baseSnapshotBundleId: String, scopedPolicyHash: String): String =
        baseSnapshotBundleId + ":scope:" + scopedPolicyHash.take(POLICY_SUFFIX_LENGTH)

    /** 单包和流式均校验根、前缀、完整作者签名、每片摘要。 */
    fun verifyRichWire(wire: SyncSnapshotBundleWire, publicKeySpkiBase64: String, keyStore: SyncDeviceSigningKeyStore) {
        val manifest = toStreamManifest(wire)
        verifyManifest(manifest)
        val signature = checkNotNull(wire.authorSignature)
        if (!keyStore.verifyBase64(publicKeySpkiBase64, signingMaterial(wire).toByteArray(Charsets.UTF_8), signature)) {
            throw SnapshotCorruptedError("Snapshot author signature verification failed")
        }
        wire.shards.forEach(::verifyContent)
    }

    /** 单包和流式只有分片加载方式不同，持久化目录完全相同。 */
    fun toInternalBundle(wire: SyncSnapshotBundleWire): SyncSnapshotBundleEntity =
        toInternalBundle(toStreamManifest(wire))

    fun toInternalBundle(manifest: SyncSnapshotStreamManifestWire): SyncSnapshotBundleEntity {
        val descriptors =
            manifest.shardDescriptors.map {
                GenesisShardDescriptor(it.replicationLaneId, it.contentHash, it.frontierJson)
            }.sortedBy(GenesisShardDescriptor::replicationLaneId)
        return SyncSnapshotBundleEntity(
            snapshotBundleId = manifest.snapshotBundleId,
            syncSpaceId = manifest.syncSpaceId,
            snapshotClass = manifest.snapshotClass,
            schemaVersion = manifest.schemaVersion,
            snapshotEpoch = manifest.snapshotEpoch,
            crossDbCutId = checkNotNull(manifest.crossDbCutId),
            replicationPolicyHash = manifest.policyHash,
            requiredCoreShardIdsJson = SyncGenesisCodec.encodeStringList(manifest.requiredCoreShardIds),
            shardDescriptorsJson = json.encodeToString(descriptors),
            authStabilityCheckpointId = manifest.authStabilityCheckpoint,
            rootHash = manifest.rootHash,
            createdByDeviceId = checkNotNull(manifest.authorDeviceId),
            createdAt = manifest.capturedAt,
        )
    }

    fun toWireShard(shard: SyncSnapshotShardEntity): SyncSnapshotShardWire =
        SyncSnapshotShardWire(
            replicationLaneId = shard.replicationLaneId,
            frontierJson = shard.frontierByActorJson,
            entityStateJson = shard.entityStateJson,
            fieldVersionStateJson = shard.fieldVersionStateJson,
            causalMetadataJson = shard.causalMergeMetadataJson,
            genesisCoverageJson = shard.genesisCoverageJson,
            deletionGenerationSummaryJson =
                canonicalDeletionGenerationSummary(
                    shard.deletionSummaryJson,
                    shard.generationSummaryJson,
                ),
            contentHash = shard.shardHash,
            deletionSummaryJson = shard.deletionSummaryJson,
            generationSummaryJson = shard.generationSummaryJson,
            blobManifestIndexJson = shard.blobManifestIndexJson,
            blobReferenceIndexJson = shard.blobReferenceIndexJson,
        )

    fun genesisBaselineId(bundle: SyncSnapshotBundleEntity): String? =
        bundle.snapshotBundleId
            .substringBefore(":scope:")
            .removePrefix("genesis:v1:")
            .substringBefore(":merge:")
            .takeIf { it.isNotBlank() }

    fun toInternalShard(
        snapshotBundleId: String,
        syncSpaceId: String,
        shard: SyncSnapshotShardWire,
    ): SyncSnapshotShardEntity =
        SyncSnapshotShardEntity(
                snapshotBundleId = snapshotBundleId,
                syncSpaceId = syncSpaceId,
                replicationLaneId = shard.replicationLaneId,
                frontierByActorJson = shard.frontierJson,
                receivedCoverageSummaryJson = shard.frontierJson,
                entityStateJson = shard.entityStateJson,
                fieldVersionStateJson = shard.fieldVersionStateJson,
                causalMergeMetadataJson = shard.causalMetadataJson,
                genesisCoverageJson = shard.genesisCoverageJson,
                deletionSummaryJson = requireNotNull(shard.deletionSummaryJson) {
                    "REBASE_UNSAFE: deletionSummaryJson is missing"
                },
                generationSummaryJson = requireNotNull(shard.generationSummaryJson) {
                    "REBASE_UNSAFE: generationSummaryJson is missing"
                },
                blobManifestIndexJson = requireNotNull(shard.blobManifestIndexJson) {
                    "REBASE_UNSAFE: blobManifestIndexJson is missing"
                },
                blobReferenceIndexJson = requireNotNull(shard.blobReferenceIndexJson) {
                    "REBASE_UNSAFE: blobReferenceIndexJson is missing"
                },
                shardHash = shard.contentHash,
            )

    fun toInternalShards(wire: SyncSnapshotBundleWire): List<SyncSnapshotShardEntity> =
        wire.shards.map { shard ->
            toInternalShard(
                snapshotBundleId = wire.snapshotBundleId,
                syncSpaceId = wire.syncSpaceId,
                shard = shard,
            )
        }

    fun signingMaterial(wire: SyncSnapshotBundleWire): String {
        val element = json.encodeToJsonElement(SyncSnapshotBundleWire.serializer(), wire).jsonObject
        val withoutSignature = JsonObject(element.filterKeys { it != "authorSignature" })
        return SIGNING_DOMAIN + "\n" + SyncOperationCanonicalizer.canonicalJson(withoutSignature.toString())
    }

    fun toStreamManifest(wire: SyncSnapshotBundleWire): SyncSnapshotStreamManifestWire =
        SyncSnapshotStreamManifestWire(
            sourceSnapshotBundleId = wire.snapshotBundleId,
            snapshotBundleId = wire.snapshotBundleId,
            syncSpaceId = wire.syncSpaceId,
            snapshotClass = wire.snapshotClass,
            genesisBaselineId = wire.genesisBaselineId,
            rootHash = wire.rootHash,
            policyHash = wire.policyHash,
            capturedAt = wire.capturedAt,
            shardDescriptors =
                wire.shards.map {
                    SyncSnapshotShardDescriptorWire(
                        replicationLaneId = it.replicationLaneId,
                        contentHash = it.contentHash,
                        frontierJson = it.frontierJson,
                    )
                },
            coverage = wire.coverage,
            hashSchemaVersion = wire.hashSchemaVersion,
            schemaVersion = wire.schemaVersion,
            snapshotEpoch = wire.snapshotEpoch,
            crossDbCutId = wire.crossDbCutId,
            requiredCoreShardIds = wire.requiredCoreShardIds,
            coverageCommitment = wire.coverageCommitment,
            authStabilityCheckpoint = wire.authStabilityCheckpoint,
            authorDeviceId = wire.authorDeviceId,
            authorSignature = wire.authorSignature,
        )

    fun fromStreamManifest(
        manifest: SyncSnapshotStreamManifestWire,
        shards: List<SyncSnapshotShardWire>,
    ): SyncSnapshotBundleWire =
        SyncSnapshotBundleWire(
            snapshotBundleId = manifest.snapshotBundleId,
            syncSpaceId = manifest.syncSpaceId,
            snapshotClass = manifest.snapshotClass,
            genesisBaselineId = manifest.genesisBaselineId,
            rootHash = manifest.rootHash,
            policyHash = manifest.policyHash,
            capturedAt = manifest.capturedAt,
            shards = shards,
            coverage = manifest.coverage,
            hashSchemaVersion = manifest.hashSchemaVersion,
            schemaVersion = manifest.schemaVersion,
            snapshotEpoch = manifest.snapshotEpoch,
            crossDbCutId = manifest.crossDbCutId,
            requiredCoreShardIds = manifest.requiredCoreShardIds,
            coverageCommitment = manifest.coverageCommitment,
            authStabilityCheckpoint = manifest.authStabilityCheckpoint,
            authorDeviceId = manifest.authorDeviceId,
            authorSignature = manifest.authorSignature,
        )

    /**
     * Produces exactly the same bytes as [signingMaterial] without ever constructing the complete
     * Snapshot JSON. The caller may load one shard at a time from SQLite/staging storage.
     */
    fun signingMaterialChunks(
        manifest: SyncSnapshotStreamManifestWire,
        shardLoader: (String) -> SyncSnapshotShardWire,
    ): Sequence<ByteArray> = sequence {
        yield((SIGNING_DOMAIN + "\n{").toByteArray(Charsets.UTF_8))
        val skeleton =
            fromStreamManifest(manifest.copy(authorSignature = null), emptyList())
        val element =
            json.encodeToJsonElement(SyncSnapshotBundleWire.serializer(), skeleton).jsonObject
                .filterKeys { it != "authorSignature" }
        val sortedKeys = element.keys.sorted()
        sortedKeys.forEachIndexed { index, key ->
            if (index > 0) yield(",".toByteArray(Charsets.UTF_8))
            yield(json.encodeToString(key).toByteArray(Charsets.UTF_8))
            yield(":".toByteArray(Charsets.UTF_8))
            if (key == "shards") {
                yield("[".toByteArray(Charsets.UTF_8))
                manifest.shardDescriptors.forEachIndexed { shardIndex, descriptor ->
                    if (shardIndex > 0) yield(",".toByteArray(Charsets.UTF_8))
                    val shard = shardLoader(descriptor.replicationLaneId)
                    require(
                        shard.replicationLaneId == descriptor.replicationLaneId &&
                            shard.contentHash == descriptor.contentHash &&
                            shard.frontierJson == descriptor.frontierJson
                    ) {
                        "SNAPSHOT_CORRUPTED: streamed shard does not match its signed descriptor"
                    }
                    yield(
                        SyncOperationCanonicalizer.canonicalJson(
                            json.encodeToString(SyncSnapshotShardWire.serializer(), shard)
                        ).toByteArray(Charsets.UTF_8)
                    )
                }
                yield("]".toByteArray(Charsets.UTF_8))
            } else {
                yield(
                    SyncOperationCanonicalizer.canonicalJson(
                        checkNotNull(element[key]).toString()
                    ).toByteArray(Charsets.UTF_8)
                )
            }
        }
        yield("}".toByteArray(Charsets.UTF_8))
    }

    /** 摘要与作者签名消费同一次读取获得的分片，避免每次校验都解码两次大正文。 */
    fun verifyRichStream(input: SnapshotStreamInput, keyStore: SyncDeviceSigningKeyStore) {
        val manifest = input.manifest
        verifyManifest(manifest)
        val chunks = signingMaterialChunks(manifest) { lane -> input.load(lane).also(::verifyContent) }
        val signature = checkNotNull(manifest.authorSignature)
        if (!keyStore.verifyChunksBase64(input.author.publicKeySpkiBase64, chunks, signature)) {
            throw SnapshotCorruptedError("Snapshot author signature verification failed")
        }
    }

    /** 先校验描述符能独立证明的承诺；后续加载时还须检查每个域的真实字节。 */
    private fun verifyManifest(manifest: SyncSnapshotStreamManifestWire) {
        require(manifest.hashSchemaVersion == HASH_SCHEMA_VERSION) {
            "REBASE_UNSAFE: unsupported snapshot hash schema " + manifest.hashSchemaVersion
        }
        require(!manifest.authorDeviceId.isNullOrBlank() && !manifest.authorSignature.isNullOrBlank()) {
            "REBASE_UNSAFE: snapshot author signature is missing"
        }
        require(!manifest.crossDbCutId.isNullOrBlank()) { "REBASE_UNSAFE: snapshot crossDbCutId is missing" }
        require(manifest.requiredCoreShardIds.isNotEmpty()) { "REBASE_UNSAFE: snapshot required core shard manifest is missing" }
        val rows = manifest.shardDescriptors.map {
            SyncSnapshotShardDescriptorRow(it.replicationLaneId, it.frontierJson, it.contentHash)
        }
        require(rows.distinctBy { it.replicationLaneId }.size == rows.size) { "REBASE_UNSAFE: duplicate snapshot lane" }
        if (bundleHash(toInternalBundle(manifest)) != manifest.rootHash) {
            throw SnapshotCorruptedError("Snapshot rootHash mismatch")
        }
        if (normalizeCoverage(manifest.coverage) != coverageFromDescriptors(rows)) {
            throw SnapshotCorruptedError("Snapshot coverage does not match shard frontiers")
        }
    }

    /** 完整摘要包含删除、代次与附件索引，不能仅信任清单内声明的 hash。 */
    private fun verifyContent(shard: SyncSnapshotShardWire) {
        SyncGenesisObservations.baselines(shard.genesisCoverageJson)
        val expected = richShardHash(shard)
        if (expected != shard.contentHash) {
            throw SnapshotCorruptedError(
                "Shard contentHash mismatch for lane ${shard.replicationLaneId}: expected $expected, got ${shard.contentHash}",
            )
        }
    }

    fun richShardHash(shard: SyncSnapshotShardWire): String {
        val material = GenesisShardHashMaterial(
            replicationLaneId = shard.replicationLaneId,
            frontierByActorJson = shard.frontierJson,
            entityStateJson = shard.entityStateJson,
            fieldVersionStateJson = shard.fieldVersionStateJson,
            causalMergeMetadataJson = shard.causalMetadataJson,
            genesisCoverageJson = shard.genesisCoverageJson,
            deletionSummaryJson = requireNotNull(shard.deletionSummaryJson),
            generationSummaryJson = requireNotNull(shard.generationSummaryJson),
            blobManifestIndexJson = requireNotNull(shard.blobManifestIndexJson),
            blobReferenceIndexJson = requireNotNull(shard.blobReferenceIndexJson),
        )
        return SyncGenesisCodec.hashCanonicalJson(json.encodeToString(material))
    }

    fun richRootHash(wire: SyncSnapshotBundleWire): String {
        val descriptors = wire.shards.map {
            GenesisShardDescriptor(it.replicationLaneId, it.contentHash, it.frontierJson)
        }.sortedBy(GenesisShardDescriptor::replicationLaneId)
        val material = GenesisBundleHashMaterial(
            schemaVersion = wire.schemaVersion,
            snapshotEpoch = wire.snapshotEpoch,
            crossDbCutId = checkNotNull(wire.crossDbCutId),
            replicationPolicyHash = wire.policyHash,
            requiredCoreShardIdsJson = SyncGenesisCodec.encodeStringList(wire.requiredCoreShardIds),
            shardDescriptorsJson = json.encodeToString(descriptors),
        )
        return SyncGenesisCodec.hashCanonicalJson(json.encodeToString(material))
    }

    /** 收到的分片与本地清单共用相同的非零前缀规则。 */
    fun coverageFromShards(shards: List<SyncSnapshotShardWire>): SyncCoverage = coverageFromDescriptors(
        shards.map { SyncSnapshotShardDescriptorRow(it.replicationLaneId, it.frontierJson, it.contentHash) },
    )

    /** 捕获切点可能显式包含零前缀，网络覆盖度只承诺已连续接收的非空区间。 */
    private fun coverageFromDescriptors(descriptors: List<SyncSnapshotShardDescriptorRow>): SyncCoverage {
        val result = linkedMapOf<String, Map<String, Long>>()
        for (row in descriptors) {
            val decoded = SyncGenesisCodec.decodeFrontiers(row.frontierByActorJson)
            val laneCoverage = decoded[row.replicationLaneId].orEmpty().filterValues { it > 0L }
            if (laneCoverage.isNotEmpty()) result[row.replicationLaneId] = laneCoverage.toSortedMap()
        }
        return result.toSortedMap()
    }

    fun coverageCommitment(coverage: SyncCoverage): String =
        SyncGenesisCodec.hashCanonicalJson(
            json.encodeToString(normalizeCoverage(coverage))
        )

    private fun normalizeCoverage(value: SyncCoverage): SyncCoverage =
        value.toSortedMap()
            .mapValues { (_, actors) -> actors.filterValues { it > 0L }.toSortedMap() }
            .filterValues { it.isNotEmpty() }

    private fun canonicalDeletionGenerationSummary(deletion: String, generation: String): String =
        SyncOperationCanonicalizer.canonicalJson(
            buildString {
                append("""{"schemaVersion":1,"deleted":""")
                append(deletion)
                append(""","generations":""")
                append(generation)
                append('}')
            },
        )
}

@Serializable
private data class SnapshotPolicyScopeMaterial(
    val basePolicyHash: String,
    val lanes: List<String>,
)
