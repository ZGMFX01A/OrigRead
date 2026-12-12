package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** AI 历史必须随快照可恢复；文章正文由延迟队列负责，不阻止基线发布。 */
class SyncRequiredSnapshotBlobs @Inject constructor(
    private val store: SyncPagedSnapshotStore,
    private val blobs: SyncLocalBlobStore,
) {
    /** 从私有分页索引逐条读取，避免聚合附件或正文。 */
    fun verify(bundle: String) {
        for (record in store.records(SyncPagedSnapshotStore.RecordFilter(bundle, "AI_HISTORY", "BLOB_MANIFEST"))) {
            verifyFile(record.value.getValue("hash").jsonPrimitive.content, record.value.getValue("totalBytes").jsonPrimitive.long)
        }
    }

    /** 旧格式同样需要完整的 AI 附件，空索引沿用既有的无附件表示。 */
    fun verify(shard: SyncSnapshotShardWire) {
        if (shard.replicationLaneId != SyncReplicationLane.AI_HISTORY.wireName) return
        val index = shard.blobManifestIndexJson
        if (index.isNullOrBlank()) return
        for (manifest in Json.decodeFromString<List<SyncBlobManifestWire>>(index)) {
            verifyFile(manifest.hash, manifest.totalBytes)
        }
    }

    /** 删除日志前再次读取物理内容，不能只信捕获时写下的 READY。 */
    private fun verifyFile(hash: String, bytes: Long) {
        val file = checkNotNull(blobs.getBlobFile(hash)) { "Snapshot AI_HISTORY Blob is missing: $hash" }
        check(file.length() == bytes && blobs.verifyFile(hash, file)) {
            "Snapshot AI_HISTORY Blob size or digest mismatch: $hash"
        }
    }
}
