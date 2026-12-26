package me.ash.reader.infrastructure.sync.core

import java.io.File
import java.nio.file.Files
import javax.inject.Inject
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.util.AtomicUtf8File

/** 已解析的传输边界；旧客户端可无头传输单块，显式非法值不能按缺省值处理。 */
internal data class LanBlobChunk(val offset: Long, val total: Long, val last: Boolean, val bytes: ByteArray) {
    companion object {
        /** 先检查剩余空间再计算尾偏移，防止溢出后错误接纳超界分块。 */
        fun parse(request: SyncHttpRequest): LanBlobChunk {
            val headers = request.headers
            val offset = headers["x-sync-offset"]?.toLong() ?: 0L
            val length = request.bodyBytes.size.toLong()
            val total = headers["x-sync-total-bytes"]?.toLong() ?: length
            require(offset in 0L..total && length <= total - offset) { "INVALID_CHUNK: invalid Blob chunk bounds" }
            val complete = length == total - offset
            val last = headers["x-sync-final"]?.lowercase()?.toBooleanStrict() ?: complete
            require(!last || complete) { "INVALID_CHUNK: final chunk does not reach the declared size" }
            return LanBlobChunk(offset, total, last, request.bodyBytes)
        }
    }
}

/** 续传状态与发布回执共用一个文件仓库；只有通过整件验证和持久化之后才更新 HOLDING。 */
class SyncLanBlobChunks @Inject constructor(
    private val db: AndroidDatabase,
    private val store: SyncLocalBlobStore,
    private val staging: SyncLanBlobStaging,
) {
    /** 不存在 .meta 的历史断点仍按授权清单返回总长度，前缀只能证明已接收的字节数。 */
    internal suspend fun status(target: LanBlobTarget): SyncBlobStatusWire? {
        val total = staging.authorize(target, upload = true)
        val hash = target.hash
        val published = store.getBlobFile(hash)
        if (published != null && store.verifyFile(hash, published, true)) {
            if (published.length() != total) stageConflict("Stored Blob size differs from authorized manifest")
            return SyncBlobStatusWire(
                hash = hash, totalBytes = total, receivedBytes = total, receivedPrefixSha256 = hash,
                complete = true, replicaId = replica(), persistedAt = published.lastModified(),
            )
        }
        val prefix = staging.prefix(target)
        val part = prefix.data
        if (!part.isFile) return null
        verifyPrefix(prefix.meta, total, part.length())
        return SyncBlobStatusWire(
            hash = hash, totalBytes = total, receivedBytes = part.length(), receivedPrefixSha256 = store.hashFile(part),
            complete = false, replicaId = replica(), persistedAt = part.lastModified(),
        )
    }

    /** 明确的元数据损坏应保留断点并报告冲突，不可自动清掉资料或用当前长度兜底。 */
    private fun verifyPrefix(meta: File, total: Long, prefix: Long) {
        if (prefix > total) corruptedStage("Blob prefix exceeds authorized total")
        if (meta.exists() && meta.readText().trim().toLongOrNull() != total) corruptedStage("Invalid Blob resume metadata")
    }

    /** 非最终块只保存进度，单块和多块发布共用同一条持久回执路径。 */
    internal suspend fun push(target: LanBlobTarget, chunk: LanBlobChunk): SyncBlobPersistedAckWire? {
        val total = staging.authorize(target, upload = true)
        if (chunk.total != total) stageConflict("Blob upload size differs from the authorized manifest")
        val hash = target.hash
        val prefix = staging.prefix(target)
        val part = prefix.data
        val meta = prefix.meta
        try {
            if (chunk.offset == 0L && chunk.last) {
                store.putVerified(hash, chunk.bytes)
                Files.deleteIfExists(part.toPath())
            } else {
                writePrefix(prefix, chunk)
                if (!chunk.last) return null
                store.installVerifiedFile(hash, part)
            }
        } catch (failure: SyncBlobContentMismatch) {
            // 仅丢弃已验证不匹配的完整组合；磁盘读写、发布失败保留原异常和现场。
            if (chunk.offset != 0L) {
                prefix.discard()
            }
            throw LanRejection(400, "CHECKSUM_MISMATCH", failure.message.orEmpty())
        }
        Files.deleteIfExists(meta.toPath())
        return acknowledge(target, total)
    }

    /** 只有从零开始的上传可以覆盖未完成文件；续写必须正好接在已持有的前缀后。 */
    private fun writePrefix(prefix: LanBlobPrefix, chunk: LanBlobChunk) {
        val part = prefix.data
        if (chunk.offset == 0L) {
            part.writeBytes(chunk.bytes)
            AtomicUtf8File.write(prefix.meta, chunk.total.toString())
            return
        }
        if (!part.isFile || part.length() != chunk.offset) {
            throw LanRejection(409, "CHUNK_ORDER_MISMATCH", "Offset does not match the current Blob prefix")
        }
        verifyPrefix(prefix.meta, chunk.total, chunk.offset)
        part.appendBytes(chunk.bytes)
    }

    /** 原预约可能早于业务日记到达，不能要求已写入正式清单，也不能凭预约建立业务引用。 */
    private suspend fun acknowledge(target: LanBlobTarget, total: Long): SyncBlobPersistedAckWire {
        val ack = SyncBlobPersistedAckWire(
            syncSpaceId = target.space, hash = target.hash, totalBytes = total, replicaId = replica(),
            persistedAt = System.currentTimeMillis(), storageGeneration = store.storageGeneration, custodyState = "HOLDING",
        )
        db.syncBlobDao().upsertPersistedAck(SyncBlobPersistedAckEntity(
            syncSpaceId = ack.syncSpaceId, hash = ack.hash, replicaId = ack.replicaId, totalBytes = ack.totalBytes,
            persistedAt = ack.persistedAt, storageGeneration = ack.storageGeneration, custodyState = ack.custodyState,
        ))
        return ack
    }

    private suspend fun replica() = checkNotNull(db.syncRuntimeDao().findDeviceIdentity()?.deviceId) {
        "Sync Device Identity is not initialized"
    }
}

/** 只有验真发布后的内容寻址文件全局共享，未完成上传按空间和设备隔离。 */
internal class LanBlobPrefix(root: File, target: LanBlobTarget) {
    // 固定长度、不含路径分隔符的目录键，长度前缀消除设备和空间标识拼接歧义。
    private val owner = SyncOperationCanonicalizer.sha256Hex("${target.space.length}:${target.space}${target.peer}")
    private val legacy = File(root, target.hash)
    val data = File(root, "${target.hash}.$owner.part")
    val meta = File(root, "${target.hash}.$owner.meta")

    /** 已证实原上传者的旧版预约在恢复库存时一次认领。 */
    fun adoptLegacy() = migrate(legacy, data, meta)

    /** 预约转正式引用后仍沿用本设备的断点，不能覆盖它，也不占用其他身份的旧断点。 */
    fun adoptReferenced() {
        if (data.exists()) return
        migrate(File("${legacy.path}.referenced"), data, meta)
    }

    companion object {
        /** 新预约不能成为旧断点的归属证据，先把无凭据前缀标记为仅限正式引用。 */
        fun preserveReferenced(root: File, hash: String) {
            migrate(File(root, hash), File(root, "$hash.referenced.part"), File(root, "$hash.referenced.meta"))
        }

        /** 先移声明，后移字节。进程中断后原字节文件仍可继续迁移，不覆盖已有断点。 */
        private fun migrate(source: File, data: File, meta: File) {
            val oldData = File("${source.path}.part")
            if (!oldData.isFile) return
            val oldMeta = File("${source.path}.meta")
            if (oldMeta.exists()) Files.move(oldMeta.toPath(), meta.toPath())
            Files.move(oldData.toPath(), data.toPath())
        }
    }

    /** 只移除当前认证身份的可写前缀，保留其他空间的部分文件。 */
    fun discard() {
        Files.deleteIfExists(data.toPath())
        Files.deleteIfExists(meta.toPath())
    }
}
