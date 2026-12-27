package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import me.ash.reader.infrastructure.sync.core.SyncBlobTransferCoordinator.Request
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

/** 推送前置条件和副本凭据随来源而异。 */
internal enum class SyncUploadKind {
    /** 普通日志必须首先验证本机文件。 */
    OPERATION,
    /** 快照允许复用远端已有的完整副本。 */
    SNAPSHOT,
    /** 已收日志只补正文，须取得当前协商副本的持久凭据。 */
    JOIN,
}

/** 日志和快照共用分块、落盘和所有者处理，快照可复用对端已有的持久副本。 */
internal class SyncSessionBlobIO(
    private val peer: SyncSessionPeer,
    private val resources: SyncBlobResources,
    events: Events,
) {
    class Events(val view: SyncRemoteWindow, val progress: SyncSessionProgressLog, val authority: SyncSessionAuthority)
    val authority = events.authority
    private val progress = events.progress
    private val view = events.view
    private val business = resources.business
    private val transfer = resources.transfer

    /** 队列在进入此方法前按日志拥有者或快照发布范围授权，首个请求前不再跨越挂起点。 */
    suspend fun upload(blob: SyncOwnedBlob, kind: SyncUploadKind, authorize: suspend () -> Unit) {
        val manifest = blob.manifest
        val caps = peer.capabilities
        val snapshot = kind == SyncUploadKind.SNAPSHOT
        if (!snapshot) check(caps.blobTransfer) { "Remote endpoint does not support required Blob transfer" }
        if (caps.blobUploadReservations) {
            // 预约必须携带真实拥有者；它并不授予后续状态查询或 PUT 的权限。
            peer.session.reserveBlobUpload(SyncBlobUploadReservationWire(manifest, blob.owners))
        }
        if (!caps.blobTransfer) return missingReplica(manifest, "endpoint cannot persist")
        val request = request(manifest, authorize) { progress.sent(it) }
        val upload = pendingUpload(kind, request) ?: return
        val source = localSource(blob)
        if (source == null) {
            check(snapshot) { "Local operation references an unavailable Blob" }
            return missingReplica(manifest, "no recoverable replica for")
        }
        transfer.upload(upload, source)
        progress.report("SYNCING_BLOBS")
    }

    /** 已确认日志和快照允许先核对远端副本；不完整时沿用同一次探测断点。 */
    private suspend fun pendingUpload(kind: SyncUploadKind, request: Request): SyncBlobTransferCoordinator.Upload? {
        if (kind == SyncUploadKind.OPERATION) return SyncBlobTransferCoordinator.Upload(request)
        if (peer.capabilities.blobUploadReservations) request.authorize()
        val status = peer.session.getBlobStatus(request.manifest.hash)
        val replica = peer.negotiation.remoteDeviceId.takeIf { kind == SyncUploadKind.JOIN }
        if (status?.isDurableCopyOf(request.manifest) == true) {
            if (replica != null) confirmJoinCopy(status, replica)
            return null
        }
        return SyncBlobTransferCoordinator.Upload(request, replica) { status }
    }

    /** 只将服务端实报的持久身份、大小和时间记入当前空间；不借用旧历史或其他端点的回执。 */
    private suspend fun confirmJoinCopy(status: SyncBlobStatusWire, replica: String) {
        check(status.replicaId == replica) { "Blob replica differs from negotiated endpoint" }
        resources.state.recordPersistedAck(SyncBlobPersistedAckWire(
            syncSpaceId = peer.space, hash = status.hash, replicaId = replica,
            totalBytes = status.totalBytes, persistedAt = checkNotNull(status.persistedAt),
        ))
    }

    /** 所有拥有者都没有可流式读取的文件时，才向扩展域读取内存副本。 */
    private fun localSource(blob: SyncOwnedBlob): SyncBlobUploadSource? {
        val hash = blob.manifest.hash
        val file = blob.owners.firstNotNullOfOrNull { business.localBlobFile(it.ownerEntityType, hash) }
        if (file != null) return SyncBlobUploadSource.OnDisk(file)
        val bytes = blob.owners.firstNotNullOfOrNull { business.readLocalBlob(it.ownerEntityType, hash) }
        return bytes?.let { SyncBlobUploadSource.Memory(it) }
    }

    /** 快照允许非持久内容仅携带元数据，不允许丢失必需持久副本。 */
    private fun missingReplica(manifest: SyncBlobManifestWire, reason: String) {
        if (manifest.durability == SyncBlobDurability.SYNC_DURABLE) {
            throw SyncRebaseUnsafeException("REBASE_UNSAFE: $reason durable Snapshot Blob ${manifest.hash}")
        }
    }

    /** 本机驱逐与投影能力按引用过滤，不能因第一个拥有者被排除而跳过其余拥有者。 */
    suspend fun fetch(blob: SyncOwnedBlob, authorize: suspend (Set<String>) -> Unit = ::authorizeOwners) {
        val manifest = blob.manifest
        val owners = blob.owners.filter { owner -> business.shouldFetchBlob(peer.space, owner) }
        if (owners.isEmpty()) return
        if (owners.all { business.localBlobFile(it.ownerEntityType, manifest.hash) != null }) return
        val optional = owners.all { business.canApplyWithoutBlob(it.ownerEntityType, it.referenceKind) }
        if (!peer.capabilities.blobTransfer) {
            check(optional) { "Remote endpoint does not support required Blob transfer" }
            return
        }
        val lanes = owners.mapTo(mutableSetOf()) { it.replicationLaneId }
        val request = downloadRequest(manifest, lanes, authorize)
        // 普通日志与旧单包在安装之前只暂存字节，不能提前覆盖当前业务投影。
        if (owners.all { it.ownerEntityType == SyncEntityType.ARTICLE.wireName }) {
            downloadFile(request, optional)
            return
        }
        downloadBytes(request, optional) { bytes ->
            publishOwners(request, owners) { owner ->
                val input = SyncFetchedBlob(peer.space, owner, manifest)
                business.persistFetchedBlob(input, bytes)
            }
        }
    }

    /** 只有实际尝试传输或物化时才消费补齐预算；失效引用由投影屏障内核实并结案。 */
    suspend fun fetchArticle(
        manifest: SyncBlobManifestWire,
        optional: Boolean,
        authorize: suspend (Set<String>) -> Unit = ::authorizeOwners,
    ): Boolean {
        val lane = SyncReplicationLane.ARTICLE_STATE.wireName
        check(view.policy.enabled(lane)) { "LANE_POLICY_BLOCKED: article projection paused" }
        val request = downloadRequest(manifest, setOf(lane), authorize)
        val missing = business.localBlobFile(SyncEntityType.ARTICLE.wireName, manifest.hash) == null
        if (missing) {
            if (!resources.articles.needed(peer, manifest.hash)) return false
            if (!peer.capabilities.blobTransfer) {
                check(optional) { "Remote endpoint does not support required Blob transfer" }
                return false
            }
            if (!downloadFile(request, optional)) return true
        }
        // 正式字节发布、进度回调和命中本机文件都不代表当前连接仍可物化正文。
        request.authorize()
        val projected = resources.articles.publish(peer, manifest)
        return missing || projected
    }

    /** 接收断点文件，投影义务由正式字节发布路径持久保留。 */
    private suspend fun downloadFile(request: Request, optional: Boolean) = download(optional) {
        val hash = request.manifest.hash
        transfer.fetchToFile(request, business.createArticleBlobStagingFile(hash)) { file ->
            business.installFetchedArticleBlob(hash, file)
        }
    }

    /** 扩展域按业务存储的字节回调落库。 */
    suspend fun downloadBytes(request: Request, optional: Boolean, persist: suspend (ByteArray) -> Unit) =
        download(optional) { transfer.fetch(request, persist) }

    /** 下载或本地命中已紧邻首次发布复核；每个后续拥有者须跨过前一次业务写入重新准入。 */
    suspend fun <T> publishOwners(request: Request, owners: List<T>, persist: suspend (T) -> Unit) {
        for ((index, owner) in owners.withIndex()) {
            if (index > 0) request.authorize()
            persist(owner)
        }
    }

    /** 日志和独立补齐按有效拥有者复核；快照由调用方保留完整协商域和对应的身份检查。 */
    fun downloadRequest(
        manifest: SyncBlobManifestWire,
        lanes: Set<String>,
        authorize: suspend (Set<String>) -> Unit = ::authorizeOwners,
    ): Request = request(manifest, { authorize(lanes) }) { progress.received(it) }

    /** 同一会话实时核验配对身份及当前域策略。 */
    private suspend fun authorizeOwners(lanes: Set<String>) = authority.authorize(lanes, view)

    /** 本轮传输共用已协商分块上限和当前域策略，按方向计量真实传输量。 */
    private fun request(
        manifest: SyncBlobManifestWire,
        authorize: suspend () -> Unit,
        onChunk: suspend (Int) -> Unit,
    ) = Request(
        syncSpaceId = peer.space, manifest = manifest, session = peer.session, policyByLane = view.policy,
        chunkBytes = peer.chunk, now = peer.now, authorize = authorize, onChunk = onChunk,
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
