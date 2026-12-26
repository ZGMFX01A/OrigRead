package me.ash.reader.infrastructure.sync.core

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/** 内存路径只接收现有小型扩展内容；正文走文件，不受该限制。 */
internal const val MAX_IN_MEMORY_BLOB_BYTES = 16L * 1024L * 1024L

/** 同一个打开的内容源负责完整校验、续传前缀校验和取块，避免换文件后读取另一份内容。 */
internal sealed class SyncBlobUploadSource : Closeable {
    abstract val size: Long

    /** 仅哈希指定前缀，不为断点分配等长数组。 */
    abstract fun sha256(length: Long): String

    /** 只取一个协商块；调用者在真正发包前复核授权。 */
    abstract fun read(offset: Long, count: Int): ByteArray

    class Memory(private val bytes: ByteArray) : SyncBlobUploadSource() {
        override val size = bytes.size.toLong()

        init {
            require(size <= MAX_IN_MEMORY_BLOB_BYTES) { "Blob exceeds the in-memory upload limit; use a file" }
        }

        /** 直接消费已有数组，前缀长度已按清单校验。 */
        override fun sha256(length: Long): String = blobDigest(bytes, length.toInt())

        /** 整块发送时编码器可直接读取源数组。 */
        override fun read(offset: Long, count: Int): ByteArray {
            if (count == bytes.size) return bytes
            return bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
        }

        override fun close() = Unit
    }

    class OnDisk(file: File) : SyncBlobUploadSource() {
        init {
            require(file.isFile) { "Local Blob file is missing" }
        }

        private val input = RandomAccessFile(file, "r")
        override val size get() = input.length()

        /** 用固定缓冲区计算文件或已确认前缀的摘要，截断时由 readFully 显式失败。 */
        override fun sha256(length: Long): String {
            input.seek(0)
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var remaining = length
            while (remaining > 0L) {
                val count = minOf(buffer.size.toLong(), remaining).toInt()
                input.readFully(buffer, 0, count)
                digest.update(buffer, 0, count)
                remaining -= count
            }
            return digest.digest().toHexString()
        }

        /** 断点和偏移保留 Long，内存只容纳当前块。 */
        override fun read(offset: Long, count: Int): ByteArray {
            input.seek(offset)
            return ByteArray(count).also { input.readFully(it) }
        }

        override fun close() = input.close()
    }
}

/** 上传前缀与内存下载的完整校验沿用线上的小写十六进制格式。 */
internal fun blobDigest(bytes: ByteArray, length: Int = bytes.size): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(bytes, 0, length)
    return digest.digest().toHexString()
}
