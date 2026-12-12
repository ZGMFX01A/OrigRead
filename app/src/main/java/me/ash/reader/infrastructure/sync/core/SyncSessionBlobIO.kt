package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import me.ash.reader.infrastructure.sync.identity.SyncEntityType

/** 只共享无会话状态的存储和传输实现；队列与字节数在每轮连接中独立。 */
class SyncBlobResources @Inject constructor(
    internal val business: AndroidSyncBusinessApplier,
    internal val state: SyncBlobStateService,
    internal val transfer: SyncBlobTransferCoordinator,
) {
    @Inject lateinit var articles: SyncArticleBodyProjection
}

/** 同一个内容可有多个拥有者，是否允许稍后补齐须按每个引用判定。 */
internal data class SyncOwnedBlob(val manifest: SyncBlobManifestWire, val owners: List<SyncBlobReferenceWire>)

/** 日志和快照共用分块、落盘和所有者处理，快照可复用对端已有的持久副本。 */
internal class SyncSessionBlobIO(
    private val peer: SyncSessionPeer,
    private val resources: SyncBlobResources,
    events: Events,
) {
    class Events(val view: SyncRemoteWindow, val progress: SyncSessionProgressLog, val authority: SyncSessionAuthority)
    private val auth = events.authority
    private val progress = events.progress
    private val view = events.view
    private val business = resources.business
    private val transfer = resources.transfer

    /** 预约绑定实际拥有者；上传时优先使用可流式读取的本地文件。 */
    suspend fun upload(blob: SyncOwnedBlob, snapshot: Boolean) {
        val manifest = blob.manifest
        val caps = peer.capabilities
        if (!snapshot) check(caps.blobTransfer) { "Remote endpoint does not support required Blob transfer" }
        if (caps.blobUploadReservations) {
            peer.session.reserveBlobUpload(SyncBlobUploadReservationWire(manifest, blob.owners))
        }
        if (snapshot && caps.blobTransfer && durable(manifest)) return
        if (!caps.blobTransfer) return missingReplica(manifest, "endpoint cannot persist")
        val file = blob.owners.firstNotNullOfOrNull { business.localBlobFile(it.ownerEntityType, manifest.hash) }
        if (file != null) {
            transfer.uploadFile(peer.space, manifest, file, peer.session, view.policy, peer.chunk, peer.now) { progress.sent(it) }
        } else {
            val bytes = blob.owners.firstNotNullOfOrNull { business.readLocalBlob(it.ownerEntityType, manifest.hash) }
            if (bytes == null) {
                check(snapshot) { "Local operation references an unavailable Blob" }
                return missingReplica(manifest, "no recoverable replica for")
            }
            transfer.upload(peer.space, manifest, bytes, peer.session, view.policy, peer.chunk, peer.now) { progress.sent(it) }
        }
        progress.report("SYNCING_BLOBS")
    }

    /** 远端完整哈希、持久身份与长度都一致才允许跳过快照正文。 */
    private suspend fun durable(manifest: SyncBlobManifestWire): Boolean {
        val status = peer.session.getBlobStatus(manifest.hash) ?: return false
        return status.hash == manifest.hash && status.totalBytes == manifest.totalBytes &&
            status.complete && status.receivedBytes == manifest.totalBytes &&
            status.receivedPrefixSha256 == manifest.hash && !status.replicaId.isNullOrBlank() &&
            status.persistedAt != null
    }

    /** 快照允许非持久内容仅携带元数据，不允许丢失必需持久副本。 */
    private fun missingReplica(manifest: SyncBlobManifestWire, reason: String) {
        if (manifest.durability == SyncBlobDurability.SYNC_DURABLE) {
            throw SyncRebaseUnsafeException("REBASE_UNSAFE: $reason durable Snapshot Blob ${manifest.hash}")
        }
    }

    /** 本机驱逐与投影能力按引用过滤，不能因第一个拥有者被排除而跳过其余拥有者。 */
    suspend fun fetch(blob: SyncOwnedBlob) {
        val manifest = blob.manifest
        val owners = blob.owners.filter { owner ->
            business.shouldFetchBlob(peer.space, owner.ownerEntityType, owner.ownerEntitySyncId, owner.ownerEntityGeneration,
                SyncPayloadBlobRefWire(field(owner.referenceKind), owner.referenceKind, manifest))
        }
        if (owners.isEmpty()) return
        if (owners.all { business.localBlobFile(it.ownerEntityType, manifest.hash) != null }) return
        val optional = owners.all { business.canApplyWithoutBlob(it.ownerEntityType, it.referenceKind) }
        if (!peer.capabilities.blobTransfer) {
            check(optional) { "Remote endpoint does not support required Blob transfer" }
            return
        }
        // 普通日志与旧单包在安装之前只暂存字节，不能提前覆盖当前业务投影。
        if (owners.all { it.ownerEntityType == SyncEntityType.ARTICLE.wireName }) {
            downloadFile(manifest, optional)
            return
        }
        downloadBytes(manifest, optional) { bytes ->
            for (owner in owners) business.persistFetchedBlob(
                peer.space, owner.ownerEntityType, owner.ownerEntitySyncId, owner.ownerEntityGeneration,
                owner.referenceKind, manifest, bytes,
            )
        }
    }

    /** 只有实际尝试传输或物化时才消费补齐预算；失效引用由投影屏障内核实并结案。 */
    suspend fun fetchArticle(manifest: SyncBlobManifestWire, optional: Boolean): Boolean {
        check(view.policy.enabled(SyncReplicationLane.ARTICLE_STATE.wireName)) { "LANE_POLICY_BLOCKED: article projection paused" }
        if (business.localBlobFile(SyncEntityType.ARTICLE.wireName, manifest.hash) == null) {
            if (!resources.articles.needed(peer, manifest.hash)) return false
            if (!peer.capabilities.blobTransfer) {
                check(optional) { "Remote endpoint does not support required Blob transfer" }
                return false
            }
            val lanes = setOf(SyncReplicationLane.ARTICLE_STATE.wireName)
            auth.authorize(lanes, view)
            if (!downloadFile(manifest, optional)) return true
            // 分块传输确认的只是物理字节。跨过网络等待后复核当前权限才继续本空间投影。
            auth.authorize(lanes, view)
            resources.articles.publish(peer, manifest)
            return true
        }
        return resources.articles.publish(peer, manifest)
    }

    /** 正文引用协议名称与业务字段名称不同。 */
    private fun field(kind: String) =
        if (kind == SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND) SYNC_ARTICLE_FULL_CONTENT_FIELD else kind

    /** 接收断点文件，投影义务由正式字节发布路径持久保留。 */
    private suspend fun downloadFile(manifest: SyncBlobManifestWire, optional: Boolean) =
        download(optional) {
            transfer.fetchToFile(request(manifest), business.createArticleBlobStagingFile(manifest.hash)) { file ->
                business.installFetchedArticleBlob(manifest.hash, file)
            }
        }

    /** 扩展域按业务存储的字节回调落库。 */
    suspend fun downloadBytes(manifest: SyncBlobManifestWire, optional: Boolean, persist: suspend (ByteArray) -> Unit) =
        download(optional) {
            transfer.fetch(request(manifest), persist)
        }

    /** 从当前远端历史构造传输请求，统计实际收到的字节数。 */
    private fun request(manifest: SyncBlobManifestWire) = SyncBlobTransferCoordinator.Download(
        syncSpaceId = peer.space, manifest = manifest, session = peer.session, policyByLane = view.policy,
        chunkBytes = peer.chunk.toLong(), now = peer.now, onChunkReceived = { progress.received(it) },
    )

    /** 只有允许缺失的正文可在 404 时稍后补齐，投影失败和取消必须中止。 */
    private suspend fun download(optional: Boolean, transferBody: suspend () -> Unit): Boolean {
        try {
            transferBody()
        } catch (error: SyncHttpStatusException) {
            // 授权或其他 HTTP 错误继续抛出，不能视为远端缺件。
            SyncOptionalBlobFailure.handle(error, optional)
            return false
        }
        progress.report("SYNCING_BLOBS")
        return true
    }
}
