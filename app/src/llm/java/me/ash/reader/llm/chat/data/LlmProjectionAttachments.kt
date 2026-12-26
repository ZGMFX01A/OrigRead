package me.ash.reader.llm.chat.data

import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.ash.reader.infrastructure.sync.core.SyncApplyDeferredException
import me.ash.reader.infrastructure.sync.core.SyncBlobAvailabilityState
import me.ash.reader.infrastructure.sync.core.SyncBlobManifestWire
import me.ash.reader.infrastructure.sync.core.SyncBlobStateService
import me.ash.reader.infrastructure.sync.core.SyncFetchedBlob
import me.ash.reader.infrastructure.sync.core.SyncLocalBlobStore
import me.ash.reader.infrastructure.sync.core.SyncPayloadBlobRefWire
import me.ash.reader.infrastructure.sync.core.SyncSnapshotAccess
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** Reader 管理字节清单与引用图，Chat 管理缺失正文的回填义务。 */
internal class LlmProjectionAttachments @Inject constructor(
    private val files: SyncLocalBlobStore,
    private val state: SyncBlobStateService,
    val bodies: LlmSnapshotBodies,
) {
    /** 旧包立即核对字节，分页可以逐文件验证，也可以由发布阶段按冻结索引统一验证。 */
    enum class Verification {
        /** 单包保留原有的损坏文件处理与长度检查。 */
        LEGACY_BYTES,
        /** 流式转换时不装载整个文件。 */
        FILE,
        /** 固定源发布阶段统一验证。 */
        AT_PUBLICATION,
    }

    data class Capture(val now: Long, val verification: Verification)

    fun read(hash: String): ByteArray? = files.readVerified(hash)

    /** 只允许已校验的本地文件直接分块传输。 */
    fun verifiedFile(hash: String): File? = files.getBlobFile(hash)?.takeIf { files.verifyFile(hash, it) }

    /** 文件先落盘，允许正文后到的实体再由回填器在短屏障内核对当前代次和胜出引用。 */
    suspend fun persist(input: SyncFetchedBlob, bytes: ByteArray) {
        val (space, owner, manifest) = input
        files.putVerified(manifest.hash, bytes)
        check(bytes.size.toLong() == manifest.totalBytes) { "BLOB_LENGTH_MISMATCH" }
        if (!metadataFirst(owner.ownerEntityType, owner.referenceKind)) return
        withContext(SyncSnapshotAccess.ownedSpace.asContextElement(space)) {
            bodies.downloaded(LlmSnapshotBodies.Arrival(
                space = space, type = owner.ownerEntityType, id = owner.ownerEntitySyncId,
                generation = owner.ownerEntityGeneration, referenceKind = owner.referenceKind,
                hash = manifest.hash, totalBytes = manifest.totalBytes,
            ))
        }
    }

    /** 两种 Genesis 严格使用所属视图中的同步身份登记引用，时间保持同一切点。 */
    suspend fun capture(owner: SyncIdentityMappingEntity, ref: SyncPayloadBlobRefWire, capture: Capture) {
        val manifest = ref.manifest
        when (capture.verification) {
            Verification.LEGACY_BYTES -> verifyBytes(manifest)
            Verification.FILE -> verifyFile(manifest)
            Verification.AT_PUBLICATION -> Unit
        }
        state.registerManifest(manifest, SyncBlobAvailabilityState.READY, capture.now)
        state.markReadyVerified(manifest.hash, manifest.totalBytes, capture.now)
        state.replaceOwnerReference(
            syncSpaceId = owner.syncSpaceId, lane = "AI_HISTORY", ownerEntityType = owner.entityType,
            ownerEntitySyncId = owner.syncId, ownerEntityGeneration = owner.generation,
            referenceKind = ref.referenceKind, hash = manifest.hash, now = capture.now,
        )
    }

    /** 单包读取和校验原始文件，缺少字节或长度不符均中止捕获。 */
    private fun verifyBytes(manifest: SyncBlobManifestWire) {
        val bytes = files.readVerified(manifest.hash) ?: error("Genesis AI_HISTORY Blob is missing: ${manifest.hash}")
        require(bytes.size.toLong() == manifest.totalBytes) {
            "Genesis AI_HISTORY Blob size mismatch: ${manifest.hash}"
        }
    }

    /** 分页即时验证仅需文件长度与摘要。 */
    private fun verifyFile(manifest: SyncBlobManifestWire) {
        val file = files.getBlobFile(manifest.hash) ?: error("Genesis AI_HISTORY Blob is missing: ${manifest.hash}")
        require(file.length() == manifest.totalBytes && files.verifyFile(manifest.hash, file)) {
            "Genesis AI_HISTORY Blob size or digest mismatch: ${manifest.hash}"
        }
    }

    /** 在 Chat 回执判重之前恢复 Reader 正文图，重放不能遗失此前回滚的引用。 */
    suspend fun materialize(subject: LlmProjectionSubject, payloadJson: String): JsonObject {
        val payload = Json.parseToJsonElement(payloadJson).jsonObject.toMutableMap()
        for (ref in LlmSnapshotBodyField.references(subject.entityType, payloadJson)) {
            val bytes = load(subject, ref) ?: continue
            payload[ref.field] = JsonPrimitive(bytes.toString(Charsets.UTF_8))
        }
        return JsonObject(payload)
    }

    /** 元数据可先行的附件保留回填指针，其他正文缺失时必须显式延后本次应用。 */
    private suspend fun load(subject: LlmProjectionSubject, ref: SyncPayloadBlobRefWire): ByteArray? {
        val manifest = ref.manifest
        val bytes = files.readVerified(manifest.hash)
        state.registerManifest(
            manifest,
            if (bytes == null) SyncBlobAvailabilityState.BLOB_MISSING else SyncBlobAvailabilityState.READY,
        )
        state.replaceOwnerReference(
            syncSpaceId = subject.syncSpaceId, lane = "AI_HISTORY", ownerEntityType = subject.entityType,
            ownerEntitySyncId = subject.entitySyncId, ownerEntityGeneration = subject.entityGeneration,
            referenceKind = ref.referenceKind, hash = manifest.hash,
        )
        if (bytes == null || bytes.size.toLong() != manifest.totalBytes) {
            state.markMissing(manifest.hash)
            if (metadataFirst(subject.entityType, ref.referenceKind)) return null
            throw SyncApplyDeferredException("BLOB_MISSING:" + manifest.hash)
        }
        state.markReadyVerified(manifest.hash, bytes.size.toLong())
        return bytes
    }

    /** 只有上下文快照、证据文本和引用摘录支持先展示元数据再补正文。 */
    fun metadataFirst(entityType: String, referenceKind: String): Boolean =
        LlmSnapshotBodyField.find(entityType, referenceKind) != null
}
