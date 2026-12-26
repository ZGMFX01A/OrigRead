package me.ash.reader.infrastructure.sync.core

import java.io.File
import me.ash.reader.infrastructure.util.AtomicUtf8File
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class SyncBlobUploadReservationWire(
    val manifest: SyncBlobManifestWire,
    val references: List<SyncBlobReferenceWire>,
)

@Serializable
private data class SavedBlobReservation(
    val space: String,
    val peer: String,
    val value: SyncBlobUploadReservationWire,
)

/** 请求签名已认证的上传引用；预约不代替 Operation/Snapshot 的业务验签。 */
internal object SyncBlobUploadReservations {
    private val json = Json { encodeDefaults = true }
    // 每类附件的业务 lane 固定，禁止将暂停的 AI 字节伪装成 Article 附件。
    private val ownerLanes = mapOf(
        "article" to "ARTICLE_STATE", "conversation" to "AI_HISTORY", "conversation_article" to "AI_HISTORY",
        "message" to "AI_HISTORY", "tool_call" to "AI_HISTORY", "context_ref" to "AI_HISTORY",
        "evidence_block" to "AI_HISTORY", "citation_ref" to "AI_HISTORY", "citation_annotation" to "AI_HISTORY",
        "citation_annotation_ref" to "AI_HISTORY",
    )

    /** 验证 hash、长度、业务引用和当前 lane 策略；策略修改后再次调用同一检查。 */
    fun validate(value: SyncBlobUploadReservationWire, policy: Map<String, String>) {
        kotlin.require(LAN_BLOB_HASH.matches(value.manifest.hash) && value.manifest.totalBytes >= 0) {
            "INVALID_BLOB_RESERVATION"
        }
        kotlin.require(value.references.isNotEmpty()) { "INVALID_BLOB_REFERENCE" }
        value.references.forEach { ref ->
            kotlin.require(ref.hash == value.manifest.hash && ownerLanes[ref.ownerEntityType] == ref.replicationLaneId &&
                ref.ownerEntitySyncId.isNotBlank() && ref.ownerEntityGeneration >= 0 && ref.referenceKind.isNotBlank()) {
                "INVALID_BLOB_REFERENCE"
            }
        }
        check(value.references.any { (policy[it.replicationLaneId] ?: "ENABLED") == "ENABLED" }) {
            "AUTH_FORBIDDEN: Blob reservation belongs exclusively to disabled lanes"
        }
    }

    /** 旧版正式上传可能只删 .stage。孤立凭据仅用于归还旧断点，不重新授予上传权限。 */
    fun previousOwner(file: File, hash: String): LanBlobTarget {
        val prior = json.decodeFromString<SavedBlobReservation>(file.readText())
        check(prior.value.manifest.hash == hash && prior.space.isNotBlank() && prior.peer.isNotBlank()) {
            "BLOB_STAGE_CORRUPTED: invalid legacy reservation owner"
        }
        return LanBlobTarget(prior.space, prior.peer, hash)
    }

    /** 只写入已经核验的空间与设备，重复预约不能劫持他人的在途上传。 */
    fun save(root: File, target: LanBlobTarget, value: SyncBlobUploadReservationWire) {
        val path = File(root, "${target.hash}.reservation")
        if (path.isFile) {
            val previous = json.decodeFromString<SavedBlobReservation>(path.readText())
            check(previous.space == target.space && previous.peer == target.peer &&
                previous.value.manifest.totalBytes == value.manifest.totalBytes) { "BLOB_STAGE_CONFLICT" }
        }
        AtomicUtf8File.write(path, json.encodeToString(SavedBlobReservation(target.space, target.peer, value)))
    }

    /** 恢复断点和写块都重新核对当前策略，返回认证声明中的总长度。 */
    fun require(root: File, target: LanBlobTarget, policy: Map<String, String>): Long {
        val path = File(root, "${target.hash}.reservation")
        check(path.isFile) { "AUTH_FORBIDDEN: authenticated Blob upload reservation is required" }
        val saved = json.decodeFromString<SavedBlobReservation>(path.readText())
        check(saved.space == target.space && saved.peer == target.peer && saved.value.manifest.hash == target.hash) {
            "AUTH_FORBIDDEN: Blob reservation mismatch"
        }
        validate(saved.value, policy)
        return saved.value.manifest.totalBytes
    }
}
