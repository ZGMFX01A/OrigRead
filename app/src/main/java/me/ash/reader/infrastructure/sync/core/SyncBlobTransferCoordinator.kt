package me.ash.reader.infrastructure.sync.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

private const val MAX_IN_MEMORY_BLOB_BYTES = 16L * 1024L * 1024L

@Singleton
class SyncBlobTransferCoordinator @Inject constructor(
    private val blobState: SyncBlobStateService,
) {
    private val downloads = SyncPeerSessions()
    suspend fun upload(
        syncSpaceId: String,
        manifest: SyncBlobManifestWire,
        bytes: ByteArray,
        session: SyncEndpointSession,
        policyByLane: Map<String, String>,
        chunkBytes: Int = 1024 * 1024,
        now: Long = System.currentTimeMillis(),
        onChunkSent: suspend (Int) -> Unit = {},
    ): SyncBlobPersistedAckWire? {
        require(chunkBytes > 0)
        require(manifest.totalBytes <= MAX_IN_MEMORY_BLOB_BYTES) {
            "Blob exceeds the in-memory upload limit; use uploadFile"
        }
        require(bytes.size.toLong() == manifest.totalBytes) { "Blob size does not match manifest" }
        require(sha256Hex(bytes) == manifest.hash) { "Blob content hash does not match manifest" }
        blobState.registerManifest(manifest, SyncBlobAvailabilityState.READY, now)
        blobState.markReadyVerified(manifest.hash, manifest.totalBytes, now)
        check(blobState.transferAllowed(syncSpaceId, manifest.hash, policyByLane)) {
            "Blob transfer is blocked by replication lane policy"
        }

        val remoteStatus = session.getBlobStatus(manifest.hash)
        var offset = 0
        var restart = false
        if (remoteStatus != null) {
            require(remoteStatus.hash == manifest.hash && remoteStatus.totalBytes == manifest.totalBytes) {
                "Remote Blob status does not match manifest"
            }
            require(remoteStatus.receivedBytes in 0..manifest.totalBytes) {
                "Remote Blob status has an invalid durable prefix"
            }
            if (remoteStatus.complete) {
                require(
                    remoteStatus.receivedBytes == manifest.totalBytes &&
                        remoteStatus.receivedPrefixSha256 == manifest.hash &&
                        !remoteStatus.replicaId.isNullOrBlank() &&
                        remoteStatus.persistedAt != null
                ) { "Remote completed Blob status is inconsistent" }
                val existingAck =
                    SyncBlobPersistedAckWire(
                        syncSpaceId = syncSpaceId,
                        hash = manifest.hash,
                        replicaId = checkNotNull(remoteStatus.replicaId),
                        totalBytes = manifest.totalBytes,
                        persistedAt = checkNotNull(remoteStatus.persistedAt),
                    )
                blobState.recordPersistedAck(existingAck)
                return existingAck
            }
            val prefixLength = remoteStatus.receivedBytes.toInt()
            val localPrefixHash = sha256Hex(bytes.copyOfRange(0, prefixLength))
            if (localPrefixHash == remoteStatus.receivedPrefixSha256) {
                offset = prefixLength
            } else {
                restart = true
            }
        }

        var finalAck: SyncBlobPersistedAckWire? = null
        var firstChunk = true
        do {
            val end = minOf(bytes.size, offset + chunkBytes)
            val isFinal = end == bytes.size
            val ack =
                session.pushBlob(
                    SyncBlobChunkWire(
                        hash = manifest.hash,
                        offset = offset.toLong(),
                        totalBytes = bytes.size.toLong(),
                        bytesBase64 = Base64.getEncoder().encodeToString(bytes.copyOfRange(offset, end)),
                        isFinal = isFinal,
                        restart = restart && firstChunk,
                    )
                )
            onChunkSent(end - offset)
            if (!isFinal && ack != null) error("BlobPersistedAck arrived before the final chunk")
            if (isFinal) finalAck = ack
            offset = end
            firstChunk = false
        } while (offset < bytes.size)
        if (manifest.durability == SyncBlobDurability.SYNC_DURABLE && finalAck == null) {
            error("SYNC_DURABLE Blob requires a durable replica acknowledgement")
        }
        if (finalAck != null) {
            require(finalAck.syncSpaceId == syncSpaceId && finalAck.hash == manifest.hash)
            blobState.recordPersistedAck(finalAck)
        }
        return finalAck
    }

    /**
     * File-backed upload path used by R11 LAN/Server sessions. Only one negotiated chunk is held
     * in memory at a time; resume prefix hashing is also streamed from disk.
     */
    suspend fun uploadFile(
        syncSpaceId: String,
        manifest: SyncBlobManifestWire,
        file: File,
        session: SyncEndpointSession,
        policyByLane: Map<String, String>,
        chunkBytes: Int = 1024 * 1024,
        now: Long = System.currentTimeMillis(),
        onChunkSent: suspend (Int) -> Unit = {},
    ): SyncBlobPersistedAckWire? {
        require(chunkBytes > 0)
        require(file.isFile) { "Local Blob file is missing" }
        require(file.length() == manifest.totalBytes) { "Blob size does not match manifest" }
        require(sha256FileHex(file) == manifest.hash) { "Blob content hash does not match manifest" }
        blobState.registerManifest(manifest, SyncBlobAvailabilityState.READY, now)
        blobState.markReadyVerified(manifest.hash, manifest.totalBytes, now)
        check(blobState.transferAllowed(syncSpaceId, manifest.hash, policyByLane)) {
            "Blob transfer is blocked by replication lane policy"
        }

        val remoteStatus = session.getBlobStatus(manifest.hash)
        var offset = 0L
        var restart = false
        if (remoteStatus != null) {
            require(remoteStatus.hash == manifest.hash && remoteStatus.totalBytes == manifest.totalBytes) {
                "Remote Blob status does not match manifest"
            }
            require(remoteStatus.receivedBytes in 0..manifest.totalBytes) {
                "Remote Blob status has an invalid durable prefix"
            }
            if (remoteStatus.complete) {
                require(
                    remoteStatus.receivedBytes == manifest.totalBytes &&
                        remoteStatus.receivedPrefixSha256 == manifest.hash &&
                        !remoteStatus.replicaId.isNullOrBlank() &&
                        remoteStatus.persistedAt != null
                ) { "Remote completed Blob status is inconsistent" }
                val existingAck = SyncBlobPersistedAckWire(
                    syncSpaceId = syncSpaceId,
                    hash = manifest.hash,
                    replicaId = checkNotNull(remoteStatus.replicaId),
                    totalBytes = manifest.totalBytes,
                    persistedAt = checkNotNull(remoteStatus.persistedAt),
                )
                blobState.recordPersistedAck(existingAck)
                return existingAck
            }
            if (sha256FileHex(file, remoteStatus.receivedBytes) == remoteStatus.receivedPrefixSha256) {
                offset = remoteStatus.receivedBytes
            } else {
                restart = true
            }
        }

        var finalAck: SyncBlobPersistedAckWire? = null
        var firstChunk = true
        RandomAccessFile(file, "r").use { input ->
            do {
                val remaining = manifest.totalBytes - offset
                val size = minOf(chunkBytes.toLong(), remaining).toInt()
                val bytes = ByteArray(size)
                if (size > 0) {
                    input.seek(offset)
                    input.readFully(bytes)
                }
                val end = offset + size
                val isFinal = end == manifest.totalBytes
                val ack = session.pushBlob(
                    SyncBlobChunkWire(
                        hash = manifest.hash,
                        offset = offset,
                        totalBytes = manifest.totalBytes,
                        bytesBase64 = Base64.getEncoder().encodeToString(bytes),
                        isFinal = isFinal,
                        restart = restart && firstChunk,
                    )
                )
                onChunkSent(size)
                if (!isFinal && ack != null) error("BlobPersistedAck arrived before the final chunk")
                if (isFinal) finalAck = ack
                offset = end
                firstChunk = false
            } while (offset < manifest.totalBytes)
        }
        if (manifest.durability == SyncBlobDurability.SYNC_DURABLE && finalAck == null) {
            error("SYNC_DURABLE Blob requires a durable replica acknowledgement")
        }
        finalAck?.let { ack ->
            require(ack.syncSpaceId == syncSpaceId && ack.hash == manifest.hash)
            blobState.recordPersistedAck(ack)
        }
        return finalAck
    }

    /** 同一轮下载使用协商后的域、分块上限和字节计数器。 */
    data class Download(
        val syncSpaceId: String,
        val manifest: SyncBlobManifestWire,
        val session: SyncEndpointSession,
        val policyByLane: Map<String, String>,
        val chunkBytes: Long,
        val now: Long,
        val onChunkReceived: suspend (Int) -> Unit,
    )

    /** 字节与文件下载都必须先登记清单并按当前引用验证域策略。 */
    private suspend fun begin(request: Download) {
        require(request.chunkBytes > 0)
        blobState.registerManifest(request.manifest, SyncBlobAvailabilityState.BLOB_MISSING, request.now)
        check(blobState.transferAllowed(request.syncSpaceId, request.manifest.hash, request.policyByLane)) {
            "Blob transfer is blocked by replication lane policy"
        }
        blobState.markFetching(request.manifest.hash, request.now)
    }

    /** 只对受内存上限保护的扩展内容使用字节数组；业务存储成功后才发布 READY。 */
    suspend fun fetch(request: Download, persistVerified: suspend (ByteArray) -> Unit): ByteArray {
        val (_, manifest, session, _, chunkBytes, now, onChunkReceived) = request
        require(manifest.totalBytes <= MAX_IN_MEMORY_BLOB_BYTES) {
            "Blob exceeds the in-memory fetch limit; use fetchToFile"
        }
        begin(request)
        try {
            if (manifest.totalBytes == 0L) {
                val empty = ByteArray(0)
                require(sha256Hex(empty) == manifest.hash) { "Fetched empty Blob hash mismatch" }
                persistVerified(empty)
                blobState.markReadyVerified(manifest.hash, 0L, now)
                return empty
            }
            val output = ByteArrayOutputStream()
            var offset = 0L
            while (true) {
                val chunk = session.fetchBlob(manifest.hash, offset, chunkBytes)
                require(chunk.hash == manifest.hash) { "Fetched Blob hash identity mismatch" }
                require(chunk.offset == offset) { "Fetched Blob offset is not contiguous" }
                require(chunk.totalBytes == manifest.totalBytes) { "Fetched Blob size does not match manifest" }
                val bytes = Base64.getDecoder().decode(chunk.bytesBase64)
                require(bytes.isNotEmpty() || chunk.isFinal) { "Blob fetch made no progress" }
                output.write(bytes)
                onChunkReceived(bytes.size)
                offset += bytes.size
                require(offset <= manifest.totalBytes) { "Fetched Blob exceeds manifest size" }
                if (chunk.isFinal) {
                    require(offset == manifest.totalBytes) { "Final Blob chunk is incomplete" }
                    break
                }
            }
            val bytes = output.toByteArray()
            require(sha256Hex(bytes) == manifest.hash) { "Fetched Blob content hash mismatch" }
            persistVerified(bytes)
            blobState.markReadyVerified(manifest.hash, manifest.totalBytes, now)
            return bytes
        } catch (error: Throwable) {
            // 网络、校验或投影失败都需要保留可恢复状态和原异常。
            failTransfer(manifest.hash, error, now)
        }
    }

    /** 文章以文件为断点，持久化和缓存物化均在标记 READY 之前完成。 */
    suspend fun fetchToFile(request: Download, stagedFile: File, persistVerified: suspend (File) -> Unit) =
        downloads.run("${request.syncSpaceId}:${request.manifest.hash}") {
            val (syncSpaceId, manifest, session, _, chunkBytes, now, onChunkReceived) = request
            begin(request)
            stagedFile.parentFile?.mkdirs()
            try {
                val download = SyncBlobDownload(SyncBlobDownload.Input(stagedFile, syncSpaceId, manifest))
                download.use {
                    while (download.offset < manifest.totalBytes) {
                        val offset = download.offset
                        val chunk = session.fetchBlob(manifest.hash, offset, chunkBytes)
                        require(chunk.hash == manifest.hash && chunk.offset == offset && chunk.totalBytes == manifest.totalBytes) {
                            "Fetched Blob chunk identity differs from download manifest"
                        }
                        val bytes = Base64.getDecoder().decode(chunk.bytesBase64)
                        require(bytes.isNotEmpty() || chunk.isFinal) { "Blob fetch made no progress" }
                        download.append(bytes)
                        onChunkReceived(bytes.size)
                        require(!chunk.isFinal || download.offset == manifest.totalBytes) { "Final Blob chunk is incomplete" }
                    }
                    download.verify()
                }
                publishDownload(download, persistVerified)
                blobState.markReadyVerified(manifest.hash, manifest.totalBytes, now)
            } catch (error: Throwable) {
                // 网络中断保留已提交前缀；损坏任务由下载对象清除且错误继续上抛。
                failTransfer(manifest.hash, error, now)
            }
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

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun sha256FileHex(file: File, limit: Long = file.length()): String {
        require(limit in 0..file.length()) { "Blob hash prefix is outside the file" }
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var remaining = limit
            while (remaining > 0L) {
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read < 0) error("Blob file ended before the requested prefix")
                if (read == 0) continue
                digest.update(buffer, 0, read)
                remaining -= read
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
