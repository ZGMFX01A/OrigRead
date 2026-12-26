package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.Json

/** Cloud 流式快照的断点以来源 Peer、签名清单及分片描述共同标识。 */
internal class SyncStreamStaging(
    private val peer: SyncSessionPeer,
    private val dao: SyncGenesisDao,
    private val blobs: SyncSnapshotBlobs,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** 只获取协商域，写入 READY 后仍从暂存库逐片读取，避免聚合整份快照。 */
    suspend fun stage(
        manifest: SyncSnapshotStreamManifestWire,
        lanes: Set<String>,
        authorize: suspend () -> Unit,
    ): (String) -> SyncSnapshotShardWire {
        authorize()
        val stage = begin(manifest)
        val descriptors = manifest.shardDescriptors.associateBy { it.replicationLaneId }
        for (descriptor in manifest.shardDescriptors) {
            if (descriptor.replicationLaneId !in lanes) continue
            val shard = stored(manifest.snapshotBundleId, descriptor) ?: receive(manifest, descriptor, authorize)
            // 重用已暂存分片也必须以同一作者和原协商域获取附件。
            blobs.fetch(SyncSnapshotBlobIndex.fromShard(shard)) { authorize() }
        }
        authorize()
        dao.upsertStreamStage(stage.copy(state = "READY", updatedAt = System.currentTimeMillis()))
        return { lane ->
            val descriptor = requireNotNull(descriptors[lane]) { "SNAPSHOT_CORRUPTED: descriptor is missing for lane $lane" }
            requireNotNull(stored(manifest.snapshotBundleId, descriptor)) {
                "SNAPSHOT_CORRUPTED: staged shard is missing for lane $lane"
            }
        }
    }

    /** 固定来源，不允许另一个 Peer 或改变过的清单接管未完成的同名作业。 */
    private suspend fun begin(manifest: SyncSnapshotStreamManifestWire): SyncSnapshotStreamStageEntity {
        val id = manifest.snapshotBundleId
        val encoded = json.encodeToString(SyncSnapshotStreamManifestWire.serializer(), manifest)
        val existing = dao.findStreamStage(peer.space, id)
        check(existing == null || existing.transportPeerDeviceId == peer.negotiation.remoteDeviceId &&
            existing.manifestJson == encoded) {
            "REBASE_UNSAFE: local Snapshot stream staging conflicts with a different source"
        }
        val now = System.currentTimeMillis()
        dao.deleteExpiredStreamShards(now - STAGE_LIFETIME_MS)
        dao.deleteExpiredStreamStages(now - STAGE_LIFETIME_MS)
        val stage = SyncSnapshotStreamStageEntity(
            peer.space, id, manifest.sourceSnapshotBundleId, peer.negotiation.remoteDeviceId,
            encoded, "RECEIVING", existing?.createdAt ?: now, now,
        )
        dao.upsertStreamStage(stage)
        return stage
    }

    /** 缺片可以续传；已存在但损坏不能静默覆盖。 */
    private fun stored(id: String, descriptor: SyncSnapshotShardDescriptorWire): SyncSnapshotShardWire? {
        val row = dao.findStreamShardForStreaming(peer.space, id, descriptor.replicationLaneId) ?: return null
        check(row.contentHash == descriptor.contentHash) { "SNAPSHOT_CORRUPTED: staged shard changed" }
        val shard = json.decodeFromString(SyncSnapshotShardWire.serializer(), row.shardJson)
        verify(shard, descriptor)
        return shard
    }

    /** 使用来源快照标识请求原片，按已协商清单标识保存，不能混用二者。 */
    private suspend fun receive(
        manifest: SyncSnapshotStreamManifestWire,
        descriptor: SyncSnapshotShardDescriptorWire,
        authorize: suspend () -> Unit,
    ): SyncSnapshotShardWire {
        // 本地查询和前一个分片均可跨过撤销，紧邻请求和返回后的持久化重新复核。
        authorize()
        val shard = peer.session.fetchSnapshotStreamShard(manifest.sourceSnapshotBundleId, descriptor.replicationLaneId)
        verify(shard, descriptor)
        authorize()
        dao.upsertStreamShard(SyncSnapshotStreamShardEntity(
            peer.space, manifest.snapshotBundleId, descriptor.replicationLaneId, descriptor.contentHash,
            json.encodeToString(SyncSnapshotShardWire.serializer(), shard), System.currentTimeMillis(),
        ))
        return shard
    }

    /** 读取和接收执行相同的描述符核对。 */
    private fun verify(shard: SyncSnapshotShardWire, descriptor: SyncSnapshotShardDescriptorWire) {
        check(shard.replicationLaneId == descriptor.replicationLaneId && shard.contentHash == descriptor.contentHash &&
            shard.frontierJson == descriptor.frontierJson) {
            "SNAPSHOT_CORRUPTED: streamed shard does not match its signed descriptor"
        }
    }

    /** 只有成功安装后才移除本轮断点。 */
    suspend fun complete(id: String) {
        dao.deleteStreamShards(peer.space, id)
        dao.deleteStreamStage(peer.space, id)
    }

    companion object {
        /** 保留旧协议一天的暂存回收窗口。 */
        private const val STAGE_LIFETIME_MS = 24L * 60L * 60L * 1000L
    }
}
