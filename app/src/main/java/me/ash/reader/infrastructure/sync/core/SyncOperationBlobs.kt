package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.Json
import me.ash.reader.infrastructure.sync.identity.SyncEntityType

/** 操作引用先按投影要求分流，再按内容分组；队列只跨本轮日志和维护阶段。 */
internal class SyncOperationBlobs(
    private val view: SyncRemoteWindow,
    private val business: AndroidSyncBusinessApplier,
    private val io: SyncSessionBlobIO,
) {
    private val uploads = linkedMapOf<String, List<SyncOwnedBlob>>()
    private val downloads = linkedMapOf<String, List<SyncOwnedBlob>>()

    /** 必需内容在推送日志之前先上传。 */
    suspend fun upload(batch: List<SyncOperationEnvelope>) {
        for (blob in group(partition(batch, uploads))) upload(blob, io.authority)
    }

    /** 未知操作版本由业务应用器判定，不能按本机旧格式读取其附件。 */
    suspend fun fetch(batch: List<SyncOperationEnvelope>) {
        val supported = batch.filter { operation ->
            operation.schemaVersion == OPERATION_SCHEMA && operation.payloadSchemaVersion == PAYLOAD_SCHEMA &&
                SyncMutationType.entries.any { it.name == operation.operationType }
        }
        for (blob in group(partition(supported, downloads))) io.fetch(blob)
    }

    /** 同一操作混有必需引用时保持整体先传输，避免业务投影看到不完整数据。 */
    private fun partition(
        batch: List<SyncOperationEnvelope>,
        lazy: MutableMap<String, List<SyncOwnedBlob>>,
    ): List<SyncOwnedBlob> {
        val required = mutableListOf<SyncOwnedBlob>()
        for (op in batch) {
            if (!view.policy.enabled(op.replicationLaneId)) continue
            val refs = SyncBlobPayloadCodec.references(op.payloadJson)
            if (refs.isEmpty()) continue
            val blobs = refs.map { ref ->
                val owner = SyncBlobReferenceWire(op.replicationLaneId, op.entityType, op.entitySyncId,
                    op.entityGeneration, ref.referenceKind, ref.manifest.hash)
                SyncOwnedBlob(ref.manifest, listOf(owner))
            }
            if (refs.all { business.canApplyWithoutBlob(op.entityType, it.referenceKind) }) {
                lazy[op.operationId] = blobs
            } else required += blobs
        }
        return required
    }

    /** 合并相同内容的拥有者，保留每个引用的授权域供消费前复核。 */
    private fun group(items: List<SyncOwnedBlob>): List<SyncOwnedBlob> =
        items.groupBy { it.manifest.hash }.values.map { same ->
            val manifest = same.first().manifest
            check(same.all { it.manifest.totalBytes == manifest.totalBytes }) { "Blob length differs for the same hash" }
            SyncOwnedBlob(manifest, same.flatMap { it.owners }.distinct())
        }

    /** 维护中新产生的 Outbox 也使用此入口，成功后不重复消费旧队列。 */
    suspend fun flushUploads(auth: SyncSessionAuthority) {
        for (blob in group(uploads.values.flatten())) upload(blob, auth)
        uploads.clear()
    }

    /** 即时和延迟日志共用真实拥有者的域集合，预约和后续每个块复核相同范围。 */
    private suspend fun upload(blob: SyncOwnedBlob, auth: SyncSessionAuthority) {
        val lanes = blob.owners.mapTo(mutableSetOf()) { it.replicationLaneId }
        val authorize: suspend () -> Unit = { auth.authorize(lanes, view) }
        authorize()
        io.upload(blob, snapshot = false, authorize = authorize)
    }

    /** 元数据应用后补齐下载队列。 */
    suspend fun flushDownloads(auth: SyncSessionAuthority) {
        for (blob in group(downloads.values.flatten())) {
            auth.authorize(blob.owners.mapTo(mutableSetOf()) { it.replicationLaneId }, view)
            io.fetch(blob)
        }
        downloads.clear()
    }

    companion object {
        /** 当前支持提取引用的日志信封版本。 */
        private const val OPERATION_SCHEMA = 1
        /** 当前支持提取引用的载荷版本。 */
        private const val PAYLOAD_SCHEMA = 1
    }
}

/** 从已签名快照索引按 hash 关联同域拥有者，逐片处理，不拼接整库。 */
internal class SyncSnapshotBlobs(
    private val business: AndroidSyncBusinessApplier,
    private val io: SyncSessionBlobIO,
) {
    private val json = Json { ignoreUnknownKeys = true }

    // 分页引用按拥有者逐行到达，同一内容只需遍历一次全部当前有效拥有者。
    private val consumedArticles = mutableSetOf<String>()

    /** 分页先固定整轮协商域，不能因为某个附件只有一个拥有域而缩小 GET 和发布的授权范围。 */
    suspend fun fetchPaged(index: SyncSnapshotBlobIndex, authorize: suspend () -> Unit) {
        val authorizePage: suspend (Set<String>) -> Unit = { authorize() }
        if (index.replicationLaneId != SyncReplicationLane.ARTICLE_STATE.wireName) return fetch(index, authorizePage)
        for (blob in decode(index, local = false)) {
            if (blob.owners.any { it.referenceKind != SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND }) {
                io.fetch(blob, authorizePage)
                continue
            }
            if (blob.manifest.hash in consumedArticles) continue
            val optional = business.canApplyWithoutBlob(SyncEntityType.ARTICLE.wireName, SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND)
            io.fetchArticle(blob.manifest, optional, authorizePage)
            consumedArticles += blob.manifest.hash
        }
    }

    /** 日志域不可投影时不向本机写入其正文。 */
    suspend fun fetch(
        index: SyncSnapshotBlobIndex,
        authorize: suspend (Set<String>) -> Unit,
    ) {
        for (blob in decode(index, local = false)) {
            val owners = blob.owners.filter { business.hasProjectionForEntity(it.ownerEntityType) }
            if (owners.isNotEmpty()) io.fetch(blob.copy(owners = owners), authorize)
        }
    }

    /** 同一分片的上一个附件也可能经历长时间网络等待，逐件复核原发布范围再预约。 */
    suspend fun upload(index: SyncSnapshotBlobIndex, authorize: suspend () -> Unit) {
        for (blob in decode(index, local = true)) {
            authorize()
            io.upload(blob, snapshot = true, authorize = authorize)
        }
    }

    /** 保留旧格式空索引表示；非空但损坏的内容携带真实原因终止安装或发布。 */
    private fun decode(index: SyncSnapshotBlobIndex, local: Boolean): List<SyncOwnedBlob> {
        val manifests: List<SyncBlobManifestWire>
        val references: List<SyncBlobReferenceWire>
        try {
            manifests = json.decodeFromString(index.blobManifestIndexJson.ifBlank { "[]" })
            references = json.decodeFromString(index.blobReferenceIndexJson.ifBlank { "[]" })
        } catch (failure: IllegalArgumentException) {
            // 本机损坏无法安全发布，远端损坏不能继续安装。
            val reason = "Snapshot Blob index is invalid for lane ${index.replicationLaneId}"
            if (local) throw SyncRebaseUnsafeException("REBASE_UNSAFE: $reason").also { it.initCause(failure) }
            throw SyncSessionSnapshotInstallException(reason, failure)
        }
        val byHash = manifests.associateBy { it.hash }
        return references.groupBy { it.hash }.map { (hash, owners) ->
            check(owners.all { it.replicationLaneId == index.replicationLaneId }) {
                "Snapshot Blob reference lane does not match its shard"
            }
            val manifest = checkNotNull(byHash[hash]) { "Snapshot Blob reference has no manifest in the same shard" }
            SyncOwnedBlob(manifest, owners)
        }
    }
}
