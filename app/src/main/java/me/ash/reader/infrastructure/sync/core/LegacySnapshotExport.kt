package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 导出只读取已发布的不可变分片。单包与流式共享策略、根校验和作者身份。 */
class LegacySnapshotExport @Inject constructor(
    private val database: AndroidDatabase,
    private val keys: SyncDeviceSigningKeyStore,
) {
    private val dao get() = database.syncGenesisDao()

    /** 整包仅为不支持分片传输的端点和旧合并器加载完整实体。 */
    suspend fun wire(id: String, lanes: Set<String>): SyncSnapshotBundleWire {
        val view = SyncSnapshotWireCodec.projectManifest(bundle(id), dao.listShardDescriptors(id), lanes)
        // 完整目录用于派生范围 ID；只为协商域读入正文，避免加载已暂停的 AI 历史。
        val payload = view.shardDescriptors.map { shard(id, it.replicationLaneId) }
        return SyncSnapshotWireCodec.signWire(view, payload, keys)
    }

    /** 附件预传仅需要两列索引，不能在正式推送前将每个大分片完整加载一次。 */
    suspend fun blobs(id: String, lane: String): SyncSnapshotBlobIndex =
        requireNotNull(dao.findBlobIndex(id, lane)) { "Snapshot shard not found: $id/$lane" }

    /** 清单和字节提交均以持久来源 ID 读取，不用收窄后的网络 ID 反查。 */
    suspend fun shard(id: String, lane: String): SyncSnapshotShardWire {
        val row = requireNotNull(dao.findShard(id, lane)) { "Snapshot shard not found: $id/$lane" }
        LegacyConfigExport.checkShard(row)
        return SyncSnapshotWireCodec.toWireShard(row)
    }

    /** 签名逐片读取，与旧单包作者签名材料一致。 */
    suspend fun manifest(id: String, lanes: Set<String>? = null): SyncSnapshotStreamManifestWire {
        val bundle = bundle(id)
        val view = SyncSnapshotWireCodec.projectManifest(bundle, dao.listShardDescriptors(id), lanes)
        val chunks = SyncSnapshotWireCodec.signingMaterialChunks(view) { lane ->
            val row = requireNotNull(dao.findShardForStreaming(id, lane)) {
                "Snapshot shard disappeared during streaming export: $lane"
            }
            LegacyConfigExport.checkShard(row)
            SyncSnapshotWireCodec.toWireShard(row)
        }
        return view.copy(authorSignature = keys.signChunksBase64(bundle.createdByDeviceId, chunks))
    }

    private suspend fun bundle(id: String) =
        requireNotNull(dao.findBundle(id)) { "Snapshot bundle not found: $id" }
}
