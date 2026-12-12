package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 旧单包和流式快照按分片核对持久内容，避免为了 GC 在内存拼装整份 wire。 */
class SyncLegacyStableGc @Inject constructor(
    private val database: AndroidDatabase,
    private val genesis: SyncGenesisSnapshotService,
    private val requiredBlobs: SyncRequiredSnapshotBlobs,
) {
    /** 正式流式导出重算根并由本机签名；每个分片单独验证实际字段与附件。 */
    suspend fun prepare(bundle: SyncSnapshotBundleEntity): SyncSnapshotStreamManifestWire {
        val manifest = genesis.exportStreamManifest(bundle.snapshotBundleId)
        check(manifest.rootHash == bundle.rootHash) { "SNAPSHOT_CONFLICT: GC baseline changed during export" }
        for (descriptor in manifest.shardDescriptors) {
            val shard = genesis.exportStreamShard(bundle.snapshotBundleId, descriptor.replicationLaneId)
            check(shard.frontierJson == descriptor.frontierJson &&
                SyncSnapshotWireCodec.richShardHash(shard) == descriptor.contentHash) {
                "SNAPSHOT_CORRUPTED: GC shard differs from manifest: ${descriptor.replicationLaneId}"
            }
            requiredBlobs.verify(shard)
        }
        return manifest
    }

    /** 只确认主库发布的不可变描述符仍与验过的视图相同，不再加载分片正文。 */
    suspend fun confirmedCoverage(manifest: SyncSnapshotStreamManifestWire): SyncCoverage {
        val source = manifest.snapshotBundleId.substringBefore(":scope:")
        val journal = database.syncGenesisDao().findPublishedSessionForBundle(manifest.syncSpaceId, source)
        check(journal?.state == SyncGenesisStage.ACTIVE.name) { "REBASE_UNSAFE: GC requires an active Genesis" }
        val descriptors = database.syncGenesisDao().listShardDescriptors(manifest.snapshotBundleId)
        check(descriptors == manifest.shardDescriptors.map {
            SyncSnapshotShardDescriptorRow(it.replicationLaneId, it.frontierJson, it.contentHash)
        }) { "REVALIDATION_REQUIRED: GC shard descriptors changed" }
        return manifest.coverage
    }
}
