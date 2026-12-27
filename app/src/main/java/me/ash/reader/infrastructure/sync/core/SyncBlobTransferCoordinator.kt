package me.ash.reader.infrastructure.sync.core

import java.io.File
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** 快照可复用远端副本，普通日志还会把同一证据登记为持久回执。 */
internal fun SyncBlobStatusWire.isDurableCopyOf(manifest: SyncBlobManifestWire): Boolean =
    complete && hash == manifest.hash && totalBytes == manifest.totalBytes &&
        receivedBytes == totalBytes && receivedPrefixSha256 == hash &&
        !replicaId.isNullOrBlank() && persistedAt != null

@Singleton
class SyncBlobTransferCoordinator @Inject constructor(
    private val blobState: SyncBlobStateService,
) {
    private val downloads = SyncPeerSessions()

    /** 单个内容的传输上下文；分块上限和进度计量均以字节为单位。 */
    data class Request(
        val syncSpaceId: String,
        val manifest: SyncBlobManifestWire,
        val session: SyncEndpointSession,
        val policyByLane: Map<String, String>,
        val chunkBytes: Int,
        val now: Long,
        val authorize: suspend () -> Unit,
        val onChunk: suspend (Int) -> Unit,
    )

    /** 日志在本机校验后查询断点；快照复用探测持久副本时取得的状态，包括确认为空的断点。 */
    internal class Upload(
        val request: Request,
        /** 补查按副本标记完成，不能用其他身份的回执完成本轮补查。 */
        val expectedReplica: String? = null,
        val status: suspend () -> SyncBlobStatusWire? = {
            request.authorize()
            request.session.getBlobStatus(request.manifest.hash)
        },
    )

    /** 同一上传流程校验内存与文件内容，仅完整持久副本或最后一块可产生 ACK。 */
    internal suspend fun upload(input: Upload, source: SyncBlobUploadSource): SyncBlobPersistedAckWire? = source.use {
        val request = input.request
        val manifest = request.manifest
        verifyLocal(request, source)
        val status = input.status()
        if (status != null) validateStatus(status, manifest)
        val ack = if (status?.complete == true) {
            SyncBlobPersistedAckWire(
                syncSpaceId = request.syncSpaceId, hash = manifest.hash, replicaId = checkNotNull(status.replicaId),
                totalBytes = manifest.totalBytes, persistedAt = checkNotNull(status.persistedAt),
            )
        } else {
            send(input, source, status)
        }
        if (ack == null) {
            check(manifest.durability != SyncBlobDurability.SYNC_DURABLE) {
                "SYNC_DURABLE Blob requires a durable replica acknowledgement"
            }
        } else {
            require(ack.syncSpaceId == request.syncSpaceId && ack.hash == manifest.hash)
            check(input.expectedReplica == null || input.expectedReplica == ack.replicaId) {
                "Blob replica differs from negotiated endpoint"
            }
            // 存储层统一检查协议版本、持久身份、清单长度并保留保管代次。
            blobState.recordPersistedAck(ack)
        }
        ack
    }

    /** 不以远端前缀替代本地完整性检查；本机发布 READY 后按现有引用核实传输策略。 */
    private suspend fun verifyLocal(request: Request, source: SyncBlobUploadSource) {
        val manifest = request.manifest
        require(request.chunkBytes > 0)
        require(source.size == manifest.totalBytes) { "Blob size does not match manifest" }
        require(source.sha256(manifest.totalBytes) == manifest.hash) { "Blob content hash does not match manifest" }
        blobState.registerManifest(manifest, SyncBlobAvailabilityState.READY, request.now)
        blobState.markReadyVerified(manifest.hash, manifest.totalBytes, request.now)
        checkPolicy(request)
    }

    /** 不接受越界的断点、其他内容的状态或缺少持久身份的完成声明。 */
    private fun validateStatus(status: SyncBlobStatusWire, manifest: SyncBlobManifestWire) {
        require(status.hash == manifest.hash && status.totalBytes == manifest.totalBytes) {
            "Remote Blob status does not match manifest"
        }
        require(status.receivedBytes in 0..manifest.totalBytes) { "Remote Blob status has an invalid durable prefix" }
        require(!status.complete || status.isDurableCopyOf(manifest)) { "Remote completed Blob status is inconsistent" }
    }

    /** 只有前缀一致才续传；前缀冲突仅首块标记重启。零字节或已传完的未提交内容也需发末块。 */
    private suspend fun send(
        input: Upload,
        source: SyncBlobUploadSource,
        status: SyncBlobStatusWire?,
    ): SyncBlobPersistedAckWire? {
        val request = input.request
        val manifest = request.manifest
        val restart = status != null && source.sha256(status.receivedBytes) != status.receivedPrefixSha256
        var offset = if (restart) 0L else status?.receivedBytes ?: 0L
        while (true) {
            val size = minOf(request.chunkBytes.toLong(), manifest.totalBytes - offset).toInt()
            val chunk = SyncBlobChunkWire(
                hash = manifest.hash, offset = offset, totalBytes = manifest.totalBytes,
                bytesBase64 = Base64.getEncoder().encodeToString(source.read(offset, size)),
                isFinal = offset + size == manifest.totalBytes, restart = restart && offset == 0L,
            )
            // 状态查询、上一块的 ACK 等待和本地读盘都可能跨过撤销，必须在编码完毕后逐块复核。
            request.authorize()
            val ack = request.session.pushBlob(chunk)
            request.onChunk(size)
            if (chunk.isFinal) return ack
            check(ack == null) { "BlobPersistedAck arrived before the final chunk" }
            offset += size
        }
    }

    /** 出入站都遵守库内引用所属域的传输策略。 */
    private suspend fun checkPolicy(request: Request) {
        check(blobState.transferAllowed(request.syncSpaceId, request.manifest.hash, request.policyByLane)) {
            "Blob transfer is blocked by replication lane policy"
        }
    }

    /** 成功发布后才标记 READY；网络、校验和投影失败均保留可恢复状态与原异常。 */
    private suspend fun <T> download(request: Request, publish: suspend () -> T): T {
        val manifest = request.manifest
        require(request.chunkBytes > 0)
        blobState.registerManifest(manifest, SyncBlobAvailabilityState.BLOB_MISSING, request.now)
        checkPolicy(request)
        blobState.markFetching(manifest.hash, request.now)
        try {
            val result = publish()
            blobState.markReadyVerified(manifest.hash, manifest.totalBytes, request.now)
            return result
        } catch (error: Throwable) {
            // 下载或发布未完成，登记失败而不覆盖原始错误。
            failTransfer(manifest.hash, error, request.now)
        }
    }

    /** 统一核实远端块归属、连续性和长度，越界字节不得进入内存或断点文件。 */
    private suspend fun receive(request: Request, offset: Long, append: (ByteArray) -> Unit): Boolean {
        val manifest = request.manifest
        // 每块紧邻 GET 复核，不沿用排队、打开断点或前一个网络请求前的许可。
        request.authorize()
        val chunk = request.session.fetchBlob(manifest.hash, offset, request.chunkBytes.toLong())
        require(chunk.hash == manifest.hash) { "Fetched Blob hash identity mismatch" }
        require(chunk.offset == offset) { "Fetched Blob offset is not contiguous" }
        require(chunk.totalBytes == manifest.totalBytes) { "Fetched Blob size does not match manifest" }
        val bytes = Base64.getDecoder().decode(chunk.bytesBase64)
        require(bytes.isNotEmpty() || chunk.isFinal) { "Blob fetch made no progress" }
        require(bytes.size <= manifest.totalBytes - offset) { "Fetched Blob exceeds manifest size" }
        append(bytes)
        request.onChunk(bytes.size)
        require(!chunk.isFinal || offset + bytes.size == manifest.totalBytes) { "Final Blob chunk is incomplete" }
        return chunk.isFinal
    }

    /** 小型扩展内容只分配一份清单长度的结果，保留空内容免请求及末块确认语义。 */
    suspend fun fetch(request: Request, persistVerified: suspend (ByteArray) -> Unit): ByteArray {
        val manifest = request.manifest
        require(manifest.totalBytes <= MAX_IN_MEMORY_BLOB_BYTES) {
            "Blob exceeds the in-memory fetch limit; use fetchToFile"
        }
        return download(request) {
            val bytes = receiveBytes(request)
            require(blobDigest(bytes) == manifest.hash) {
                if (bytes.isEmpty()) "Fetched empty Blob hash mismatch" else "Fetched Blob content hash mismatch"
            }
            // 最后一块等待期间也可能撤销；零字节无 GET，同样必须授权才能发布。
            request.authorize()
            persistVerified(bytes)
            bytes
        }
    }

    /** 对端可将末块标志放在独立的空块中，字节流按末块标志结束。 */
    private suspend fun receiveBytes(request: Request): ByteArray {
        val bytes = ByteArray(request.manifest.totalBytes.toInt())
        if (bytes.isEmpty()) return bytes
        var offset = 0
        do {
            val isFinal = receive(request, offset.toLong()) { chunk ->
                chunk.copyInto(bytes, offset)
                offset += chunk.size
            }
        } while (!isFinal)
        return bytes
    }

    /** 文件下载按已提交前缀续传；已有完整断点只需校验并发布，不重复拉取。 */
    suspend fun fetchToFile(request: Request, stagedFile: File, persistVerified: suspend (File) -> Unit) =
        downloads.run("${request.syncSpaceId}:${request.manifest.hash}") {
            download(request) {
                stagedFile.parentFile?.mkdirs()
                val task = SyncBlobDownload(SyncBlobDownload.Input(stagedFile, request.syncSpaceId, request.manifest))
                receiveFile(request, task)
                // 完整断点可跳过 GET，但不能跳过文件正式发布前的复核。
                request.authorize()
                publishDownload(task, persistVerified)
            }
        }

    /** 每块先落盘再计量；关闭文件后才允许业务层原子移动。 */
    private suspend fun receiveFile(request: Request, task: SyncBlobDownload) = task.use {
        while (task.offset < request.manifest.totalBytes) {
            receive(request, task.offset, task::append)
        }
        task.verify()
    }

    /** 文件原子移入正式卷后，即使投影写入失败，后续也从正式副本恢复，不留失效断点。 */
    private suspend fun publishDownload(download: SyncBlobDownload, persistVerified: suspend (File) -> Unit) {
        try {
            persistVerified(download.file)
        } catch (error: Throwable) {
            // 尚未移走文件时保留可用前缀；已移走时需删除悬空检查点。
            if (!download.file.exists()) download.complete()
            throw error
        }
        download.complete()
    }

    /** 即使协程被取消也登记缺件；状态落库错误附到原始失败，不覆盖正文或缓存异常。 */
    internal suspend fun failTransfer(hash: String, error: Throwable, now: Long): Nothing {
        try {
            withContext(NonCancellable) {
                blobState.markFailed(hash, error.message ?: error::class.java.simpleName, now)
            }
        } catch (stateError: Throwable) {
            // 两个失败都交给会话历史，便于定位为何补齐记录没有提交。
            if (stateError !== error) error.addSuppressed(stateError)
        }
        throw error
    }
}
