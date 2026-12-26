package me.ash.reader.infrastructure.sync.core

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.util.AtomicUtf8File

/** 沿用协议暂存区每件、每个空间内单设备及跨空间总配额。 */
private const val MIB = 1024L * 1024L
/** 尚未被正式日志引用的单件上限。 */
private const val MAX_UNREFERENCED_BLOB_BYTES = 256L * MIB
/** 同一设备在同一空间占用的临时字节。 */
private const val MAX_STAGED_BLOB_BYTES_PER_PEER = 512L * MIB
/** 单个安装共享的暂存上限。 */
private const val MAX_STAGED_BLOB_BYTES_TOTAL = 1024L * MIB
/** 从第一次预约计时，续传不会无限延长未引用对象寿命。 */
private val STAGED_BLOB_TTL_MS = TimeUnit.DAYS.toMillis(1)
/** 旧版每行一个字段：设备、空间、声明字节数、预约时间。 */
private const val MARKER_LINES = 4

/** 经过 LAN 会话认证的访问主体。空间只用于授权和限额，物理文件则跨空间共享。 */
internal data class LanBlobTarget(val space: String, val peer: String, val hash: String)

/** 当前磁盘标记的原始归属，不随发送方重试而变化。 */
private data class Marker(val peer: String, val space: String, val total: Long, val created: Long) {
    /** 授权预约与分块标记必须指向同一空间、设备和声明大小。 */
    fun matches(target: LanBlobTarget, bytes: Long) =
        peer == target.peer && space == target.space && total == bytes
}

/** 只在写入或查询预约的临界区使用，正式引用与暂存凭据分别授权。 */
@Singleton
class SyncLanBlobStaging @Inject constructor(
    private val db: AndroidDatabase,
    private val store: SyncLocalBlobStore,
    private val policies: SyncLocalLanePolicy,
) {
    private val root get() = store.getRoot()
    private val quota by lazy {
        val files = checkNotNull(root.listFiles { f -> f.extension == "stage" || f.extension == "reservation" || isLegacyPrefix(f) }) {
            "Cannot enumerate Blob staging"
        }
        val restored = Quota()
        for (file in files) {
            val hash = file.nameWithoutExtension
            if (!LAN_BLOB_HASH.matches(hash)) corruptedStage("Invalid Blob staging filename")
            if (file.extension == "stage") {
                val marker = readMarker(file)
                LanBlobPrefix(root, LanBlobTarget(marker.space, marker.peer, hash)).adoptLegacy()
                restored.add(hash, marker)
            } else if (file.extension == "reservation" && !File(root, "$hash.stage").exists()) {
                restoreOrphan(file, hash)
            }
        }
        // 第一遍已迁移带原始证据的断点；余下的是旧版正式上传，不能交给未来的预约。
        files.filter(::isLegacyPrefix).forEach { LanBlobPrefix.preserveReferenced(root, it.nameWithoutExtension) }
        restored
    }

    private fun isLegacyPrefix(file: File) = file.extension == "part" && LAN_BLOB_HASH.matches(file.nameWithoutExtension)

    /** 没有配额标记的旧预约不能占用 hash。先按原设备迁移断点，再解除残余占位。 */
    private fun restoreOrphan(file: File, hash: String) {
        val owner = SyncBlobUploadReservations.previousOwner(file, hash)
        LanBlobPrefix(root, owner).adoptLegacy()
        Files.delete(file.toPath())
    }

    /** 在分块传输前登记已核验的业务归属，保留首次预约时刻和旧版磁盘格式。 */
    internal suspend fun reserve(target: LanBlobTarget, value: SyncBlobUploadReservationWire, now: Long) {
        require(value.manifest.hash == target.hash) { "INVALID_BLOB_RESERVATION" }
        val policy = policies.read(target.space)
        SyncBlobUploadReservations.validate(value, policy)
        val total = value.manifest.totalBytes
        expire(now)
        // 客户端即使已有引用也会先预约；验证授权清单即可，绝不能接管别人的预约。
        val registered = referencedLength(target, policy)
        if (registered != null) {
            if (registered != total) stageConflict("Blob reservation does not match its manifest")
            return
        }
        val marker = budget(target, total)
        SyncBlobUploadReservations.save(root, target, value)
        if (marker == null) {
            val text = listOf(target.peer, target.space, total, now).joinToString("\n")
            AtomicUtf8File.write(File(root, "${target.hash}.stage"), text)
            quota.add(target.hash, Marker(target.peer, target.space, total, now))
        }
    }

    /** 已引用的内容由启用域中的清单决定长度；只有受控上传可用预约，不允许凭预约下载。 */
    internal suspend fun authorize(target: LanBlobTarget, upload: Boolean): Long {
        val space = target.space
        val hash = target.hash
        val policy = policies.read(space)
        if (upload) expire(System.currentTimeMillis())
        val registered = referencedLength(target, policy)
        if (registered != null) {
            if (upload) prefix(target).adoptReferenced()
            return registered
        }
        if (!upload) denied("Blob has no structured reference in this space")
        val total = SyncBlobUploadReservations.require(root, target, policy)
        val marker = quota[hash] ?: denied("Authenticated staging marker is required")
        if (!marker.matches(target, total)) denied("Blob staging belongs to another reservation")
        if (System.currentTimeMillis() - marker.created > STAGED_BLOB_TTL_MS) denied("Blob reservation has expired")
        return total
    }

    /** 由本空间有效引用授权访问；其他空间即使记录同一摘要也不授予下载权限。 */
    private suspend fun referencedLength(target: LanBlobTarget, policy: Map<String, String>): Long? {
        val (space, _, hash) = target
        val dao = db.syncBlobDao()
        val refs = dao.listReferencesForBlob(space, hash)
        if (refs.isNotEmpty()) {
            if (refs.none { policy.enabled(it.replicationLaneId) }) denied("Blob belongs exclusively to disabled lanes")
            return dao.findManifest(hash)?.totalBytes ?: corruptedStage("Referenced Blob manifest is missing")
        }
        return null
    }

    /** 大批上传只在容量不足时回收已经建立正式引用的名额，常规路径无需逐件重查。 */
    private suspend fun budget(target: LanBlobTarget, bytes: Long): Marker? {
        if (bytes > MAX_UNREFERENCED_BLOB_BYTES) full("Unreferenced Blob exceeds the staging size limit")
        val prior = quota[target.hash]
        if (prior != null) {
            if (prior.matches(target, bytes)) return prior
            if (!releaseReferenced(target.hash, prior)) stageConflict("Blob already reserved by another peer, space or size")
        }
        if (quota.exceeded(target, bytes) == null) return null
        for (hash in quota.hashes()) {
            releaseReferenced(hash, checkNotNull(quota[hash]))
            if (quota.exceeded(target, bytes) == null) return null
        }
        quota.exceeded(target, bytes)?.let(::full)
        return null
    }

    /** 到期队列按初次预约排序。正式清单由稳定 GC 核对全局引用和保管责任。 */
    private suspend fun expire(now: Long) {
        val dao = db.syncBlobDao()
        while (true) {
            val hash = quota.firstExpired(now) ?: return
            val marker = checkNotNull(quota[hash])
            if (releaseReferenced(hash, marker)) continue
            if (dao.findManifest(hash) == null && dao.countReferences(hash) == 0L) {
                check(store.remove(hash)) { "Cannot remove expired staged Blob" }
            }
            // 暂存预约的断点从不属于正式引用上传。只清理本次预约持有的未完成分块。
            val prefix = prefix(LanBlobTarget(marker.space, marker.peer, hash))
            prefix.discard()
            release(hash)
        }
    }

    /** 只按预约所属空间解除临时权限，不能清理其他设备仍在续写的分块。 */
    private suspend fun releaseReferenced(hash: String, marker: Marker): Boolean {
        if (db.syncBlobDao().listReferencesForBlob(marker.space, hash).isEmpty()) return false
        release(hash)
        return true
    }

    /** 先撤销磁盘凭据，再同步本机的容量索引。 */
    private fun release(hash: String) {
        Files.deleteIfExists(File(root, "$hash.reservation").toPath())
        Files.deleteIfExists(File(root, "$hash.stage").toPath())
        quota.remove(hash)
    }

    /** 新版可写断点始终绑定请求主体，只有已验真发布的字节允许共享。 */
    internal fun prefix(target: LanBlobTarget) = LanBlobPrefix(root, target)

    /** 不能把乱码或读取错误当作零字节或过期，否则配额扫描可能删除仍在用的附件。 */
    private fun readMarker(file: File): Marker {
        val fields = file.readLines()
        if (fields.size != MARKER_LINES || fields[0].isBlank() || fields[1].isBlank()) corruptedStage("Invalid Blob staging identity")
        val total = fields[2].toLongOrNull() ?: corruptedStage("Missing Blob staging size")
        val created = fields[3].toLongOrNull() ?: corruptedStage("Missing Blob staging timestamp")
        if (total !in 0..MAX_UNREFERENCED_BLOB_BYTES || created <= 0L) corruptedStage("Invalid Blob staging size or timestamp")
        return Marker(fields[0], fields[1], total, created)
    }

    private fun full(reason: String): Nothing = throw LanRejection(507, "BLOB_STAGING_LIMIT", reason)
    private fun denied(reason: String): Nothing = throw LanRejection(403, "AUTH_FORBIDDEN", reason)
}

internal fun corruptedStage(reason: String): Nothing = throw LanRejection(409, "BLOB_STAGE_CORRUPTED", reason)
internal fun stageConflict(reason: String): Nothing = throw LanRejection(409, "BLOB_STAGE_CONFLICT", reason)

/** 暂存仓库由进程内唯一写端持有。启动时只扫描一次，后续预约按增量维护配额与到期时间。 */
private class Quota {
    private val markers = mutableMapOf<String, Marker>()
    private val owners = mutableMapOf<Pair<String, String>, Long>()
    private val deadlines = java.util.TreeMap<Long, MutableSet<String>>()
    private var total = 0L

    /** 只在磁盘凭据写入成功后计费，续传原声明不重复占用配额。 */
    fun add(hash: String, marker: Marker) {
        check(markers.put(hash, marker) == null) { "Duplicate Blob reservation" }
        total += marker.total
        val owner = marker.space to marker.peer
        owners[owner] = owners.getOrDefault(owner, 0L) + marker.total
        deadlines.getOrPut(marker.created) { mutableSetOf() }.add(hash)
    }

    /** 磁盘标记和凭据同时清理成功后才释放空间。 */
    fun remove(hash: String) {
        val marker = checkNotNull(markers.remove(hash))
        total -= marker.total
        val owner = marker.space to marker.peer
        val next = owners.getOrDefault(owner, 0L) - marker.total
        if (next == 0L) owners.remove(owner) else owners[owner] = next
        val bucket = deadlines.getValue(marker.created)
        bucket.remove(hash)
        if (bucket.isEmpty()) deadlines.remove(marker.created)
    }

    /** 只看最早到期的预约，按过期件数处理，避免每次遍历全部库存。 */
    fun firstExpired(now: Long): String? {
        val first = deadlines.firstEntry() ?: return null
        if (now - first.key <= STAGED_BLOB_TTL_MS) return null
        return first.value.first()
    }

    operator fun get(hash: String) = markers[hash]
    fun hashes() = markers.keys.toList()

    /** 回收刚产生正式引用的预约之前，先按当前账面值快判是否还有空间。 */
    fun exceeded(target: LanBlobTarget, bytes: Long): String? {
        if (total + bytes > MAX_STAGED_BLOB_BYTES_TOTAL) return "Total unreferenced Blob staging quota is exhausted"
        val owned = owners.getOrDefault(target.space to target.peer, 0L)
        if (owned + bytes > MAX_STAGED_BLOB_BYTES_PER_PEER) return "Peer unreferenced Blob staging quota is exhausted"
        return null
    }
}
