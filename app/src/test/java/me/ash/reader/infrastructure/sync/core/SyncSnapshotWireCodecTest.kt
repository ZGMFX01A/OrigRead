package me.ash.reader.infrastructure.sync.core

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class SyncSnapshotWireCodecTest {
    @Test
    fun crossPlatformSnapshotV2FixtureIsStable() {
        val bundle = fixture()
        val rootHash = SyncSnapshotWireCodec.richRootHash(bundle)
        assertEquals(
            "3b1cd419111a9f56233a6cef3677a21a654d9e94106f5d4d40ebc69799a43694",
            rootHash,
        )
        assertEquals(
            "423d1f696383f65a01129b61b2d21d52a0767d5fe404ef9560da36876590b4f6",
            SyncOperationCanonicalizer.sha256Hex(
                SyncSnapshotWireCodec.signingMaterial(bundle.copy(rootHash = rootHash)),
            ),
        )
    }

    /** 由既有跨端单包签出，流式入口每片只读一次；加载失败不能被解释成错误公钥。 */
    @Test fun streamVerificationUsesOneReadAndPreservesLoadFailure() {
        val keys = SyncDeviceSigningKeyStore()
        val unsigned = fixture()
        val signed = unsigned.copy(rootHash = SyncSnapshotWireCodec.richRootHash(unsigned))
        val author = requireNotNull(signed.authorDeviceId)
        val signature = keys.signBase64(author, SyncSnapshotWireCodec.signingMaterial(signed).toByteArray())
        val manifest = SyncSnapshotWireCodec.toStreamManifest(signed.copy(authorSignature = signature))
        val key = SyncPeerKey(keys.publicKeySpkiBase64(author))
        var reads = 0
        SyncSnapshotWireCodec.verifyRichStream(SnapshotStreamInput(manifest, key) { lane ->
            reads++
            signed.shards.single { it.replicationLaneId == lane }
        }, keys)
        assertEquals(signed.shards.size, reads)
        val failure = IOException("staging read failed")
        val actual = assertThrows(IOException::class.java) {
            SyncSnapshotWireCodec.verifyRichStream(SnapshotStreamInput(manifest, key) { throw failure }, keys)
        }
        assertSame(failure, actual)
    }

    /** 两端历史覆盖有三种序列化形状，恢复不能把第二份合并前的共同历史截短。 */
    @Test fun recoveryRetainsAllObservedGenerations() {
        val left = fixture()
        val right = left.copy(genesisBaselineId = null, shards = left.shards.map { it.copy(
            genesisCoverageJson = """{"genesisBaselines":["base-0","base-2","base-3"]}""",
        ) })
        val result = SyncSnapshotRecoveryMergeEngine.merge(
            left, right, SyncSnapshotRecoveryMergeEngine.Selection(setOf("ARTICLE_STATE"), left.capturedAt),
        )
        val ids = SyncGenesisObservations.baselines(result.shards.single().genesisCoverageJson)
        assertEquals(listOf("base-0", "base-1", "base-2", "base-3"), ids)
        assertEquals(listOf("base-2"), SyncGenesisObservations.baselines("""{"genesisBaselineId":"base-2"}"""))
    }

    /** 协议承诺值固定，不能随两端实现改动重新计算预期。 */
    private fun fixture(): SyncSnapshotBundleWire {
        val shard =
            SyncSnapshotShardWire(
                replicationLaneId = "ARTICLE_STATE",
                frontierJson = """[{"actorFrontiers":{"actor-A":4},"replicationLaneId":"ARTICLE_STATE"}]""",
                entityStateJson = """{"articles":[],"schemaVersion":1}""",
                fieldVersionStateJson = "[]",
                causalMetadataJson = """{"crossDbCutId":"cut-1","schemaVersion":1}""",
                genesisCoverageJson = """["base-1"]""",
                deletionGenerationSummaryJson = """{"deleted":[],"generations":{},"schemaVersion":1}""",
                contentHash = "",
                deletionSummaryJson = "[]",
                generationSummaryJson = "{}",
                blobManifestIndexJson = "[]",
                blobReferenceIndexJson = "[]",
            )
        val contentHash = SyncSnapshotWireCodec.richShardHash(shard)
        assertEquals(
            "fa2a24f74e976676ba8374cc6b5bb8ece969a110e0df77c43744532df14af7fa",
            contentHash,
        )
        return SyncSnapshotBundleWire(
                snapshotBundleId = "snap-fixture",
                syncSpaceId = "space-1",
                snapshotClass = SyncSnapshotClass.WORKING.name,
                genesisBaselineId = "base-1",
                rootHash = "",
                policyHash = "policy-1",
                capturedAt = 123456789L,
                shards = listOf(shard.copy(contentHash = contentHash)),
                coverage = mapOf("ARTICLE_STATE" to mapOf("actor-A" to 4L)),
                hashSchemaVersion = 2,
                schemaVersion = 1,
                snapshotEpoch = 1L,
                crossDbCutId = "cut-1",
                requiredCoreShardIds = listOf("AUTH", "CORE_META"),
                coverageCommitment = null,
                authStabilityCheckpoint = null,
                authorDeviceId = "device-A",
                authorSignature = null,
            )
    }
}
