package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 未指定会话预算的调用者延续原补齐批次大小。 */
private const val DEFAULT_RETRYABLE_PAGE = 100

/** 保持历史清单失败原因的持久化长度上限。 */
private const val FAILURE_REASON_LENGTH = 500

@Serializable
data class SyncBlobReferenceWire(
    val replicationLaneId: String,
    val ownerEntityType: String,
    val ownerEntitySyncId: String,
    val ownerEntityGeneration: Long,
    val referenceKind: String,
    val hash: String,
)

/** 快照和延迟回填只传递引用身份，不外发本地创建时间与空间。 */
internal fun SyncBlobReferenceEntity.toWire() = SyncBlobReferenceWire(
    replicationLaneId, ownerEntityType, ownerEntitySyncId, ownerEntityGeneration, referenceKind, hash,
)

/** 业务拥有者来自原始日志身份，不能替换为共享业务行的别名或日志留存身份。 */
internal fun SyncOperationEntity.blobReference(ref: SyncPayloadBlobRefWire) = SyncBlobReferenceWire(
    replicationLaneId, entityType, entitySyncId, entityGeneration, ref.referenceKind, ref.manifest.hash,
)

data class SyncBlobSnapshotIndexes(
    val manifestIndexJson: String,
    val referenceIndexJson: String,
)

data class SyncBlobRetryCandidate(
    val manifest: SyncBlobManifestWire,
    val references: List<SyncBlobReferenceEntity>,
    val lastAccessedAt: Long = 0L,
)

@Singleton
class SyncBlobStateService @Inject constructor(
    database: AndroidDatabase,
) {
    private val liveDatabase = database
    // 冻结转换只读取当前 cut 的副本，普通业务调用继续访问自身数据库。
    private val database get() = me.ash.reader.infrastructure.sync.core.SyncFrozenSourceContext.database(liveDatabase)

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    suspend fun registerManifest(
        manifest: SyncBlobManifestWire,
        initialState: SyncBlobAvailabilityState = SyncBlobAvailabilityState.METADATA_READY,
        now: Long = System.currentTimeMillis(),
    ): SyncBlobManifestEntity {
        validateManifest(manifest)
        val dao = database.syncBlobDao()
        val existing = dao.findManifest(manifest.hash)
        if (existing != null && existing.totalBytes != manifest.totalBytes) {
            throw IllegalStateException("Blob total size cannot change for the same content hash")
        }
        val durability = strongestDurability(existing?.durability, manifest.durability.name)
        val next = SyncBlobManifestEntity(
            hash = manifest.hash,
            totalBytes = manifest.totalBytes,
            mediaType = manifest.mediaType ?: existing?.mediaType,
            compression = manifest.compression ?: existing?.compression,
            encryptionInfoJson = manifest.encryptionInfoJson ?: existing?.encryptionInfoJson,
            availabilityPolicy = manifest.availabilityPolicy.ifBlank { existing?.availabilityPolicy ?: "LAZY" },
            durability = durability,
            availabilityState = existing?.availabilityState ?: initialState.name,
            failureReason = existing?.failureReason,
            referenceCount = existing?.referenceCount ?: 0,
            persistedAt = existing?.persistedAt,
            lastAccessedAt = now,
        )
        dao.upsertManifest(next)
        return next
    }

    /** 缺件使既有持久化时间和失败原因失效。 */
    suspend fun markMissing(hash: String, now: Long = System.currentTimeMillis()) =
        setAvailability(SyncBlobAvailabilityUpdate(hash, SyncBlobAvailabilityState.BLOB_MISSING.name, now))

    /** 快照已切换到新正文时，旧阅读缓存立即失效。空间待办与物理缺件在同一个短事务中生效。 */
    internal suspend fun markArticleMissing(space: String, hash: String) = database.withTransaction {
        val dao = database.syncBlobDao()
        dao.requireArticleProjection(space, hash)
        check(dao.hasArticleProjection(space, hash)) { "Snapshot article has no bound Blob reference: $hash" }
        markMissing(hash)
    }

    /** 领取下载时清除上一轮失败信息，尚未确认持久化。 */
    suspend fun markFetching(hash: String, now: Long = System.currentTimeMillis()) =
        setAvailability(SyncBlobAvailabilityUpdate(hash, SyncBlobAvailabilityState.BLOB_FETCHING.name, now))

    /** 保留受长度约束的失败原因，不能继续沿用旧的持久化时间。 */
    suspend fun markFailed(hash: String, reason: String, now: Long = System.currentTimeMillis()) =
        setAvailability(SyncBlobAvailabilityUpdate(hash, SyncBlobAvailabilityState.BLOB_FAILED.name, now,
            failureReason = reason.take(FAILURE_REASON_LENGTH)))

    /** 分页单篇写失败后用独立待办重入；登记本身失败时仍保留原始缓存错误。 */
    internal suspend fun recordArticleFailure(space: String, hash: String, failure: Throwable) {
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                database.syncBlobDao().requireArticleProjection(space, hash)
            }
        } catch (recordError: Throwable) {
            // 次生故障不得掩盖触发补齐的原始原因。
            if (recordError !== failure) failure.addSuppressed(recordError)
        }
    }

    /** 物理字节与完成当前空间所有正文投影是两个独立的事实。 */
    private data class Verified(val hash: String, val length: Long, val projectedSpace: String? = null)

    /** 上传或非文章消费只确认字节可用，不能借同一 hash 清除其他空间的失败。 */
    suspend fun markReadyVerified(hash: String, totalBytes: Long, now: Long = System.currentTimeMillis()) =
        confirm(Verified(hash, totalBytes), now)

    /** 只有当前空间全部有效文章已写完时，才撤销本机的待补齐记录。 */
    suspend fun markArticlesProjected(space: String, manifest: SyncBlobManifestWire, now: Long) =
        confirm(Verified(manifest.hash, manifest.totalBytes, space), now)

    /** 先保存旧版缺件/失败状态隐含的其他空间义务，再发布全局字节状态；中断最多保留未清待办。 */
    private suspend fun confirm(input: Verified, now: Long) {
        val dao = database.syncBlobDao()
        val manifest = requireNotNull(dao.findManifest(input.hash)) { "Unknown Blob manifest ${input.hash}" }
        require(manifest.totalBytes == input.length) { "Blob size does not match manifest" }
        val space = input.projectedSpace
        val needsRecovery = manifest.availabilityState in RECOVERY_STATES
        if (needsRecovery && manifest.referenceCount > 0 && (space == null || manifest.referenceCount > 1)) {
            dao.preserveArticleProjections(input.hash, space)
        }
        if (space == null || manifest.availabilityState != SyncBlobAvailabilityState.READY.name) {
            setAvailability(SyncBlobAvailabilityUpdate(input.hash, SyncBlobAvailabilityState.READY.name, now, persistedAt = now))
        }
        if (space != null && dao.hasArticleProjection(space, input.hash)) dao.completeArticleProjection(space, input.hash)
    }

    /** 清单必须先于引用落库；重复登记不改写创建时间，计数按真实引用行刷新。 */
    suspend fun addReference(space: String, reference: SyncBlobReferenceWire, now: Long = System.currentTimeMillis()) {
        val dao = database.syncBlobDao()
        requireNotNull(dao.findManifest(reference.hash)) { "Blob reference requires a registered manifest" }
        dao.insertReferenceIgnore(SyncBlobReferenceEntity(
            space, reference.replicationLaneId, reference.ownerEntityType, reference.ownerEntitySyncId,
            reference.ownerEntityGeneration, reference.referenceKind, reference.hash, now,
        ))
        refreshReferenceCount(reference.hash)
    }

    /** 仅替换同一拥有者在同代、同域、同用途下的旧内容；其他引用继续保留。 */
    suspend fun replaceOwnerReference(space: String, reference: SyncBlobReferenceWire, now: Long = System.currentTimeMillis()) {
        val current = database.syncBlobDao().listReferencesForOwner(
            space, reference.replicationLaneId, reference.ownerEntityType, reference.ownerEntitySyncId, reference.ownerEntityGeneration,
        )
        for (old in current) {
            if (old.referenceKind == reference.referenceKind && old.hash != reference.hash) removeReference(old)
        }
        addReference(space, reference, now)
    }

    /** 精确删除原引用；同一哈希还有其他拥有者时仍保留待办。 */
    suspend fun removeReference(reference: SyncBlobReferenceEntity) {
        val dao = database.syncBlobDao()
        dao.deleteReference(reference)
        refreshReferenceCount(reference.hash)
        if (reference.referenceKind == SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND) {
            dao.forgetUnreferencedArticleProjection(reference.syncSpaceId, reference.hash)
        }
    }

    suspend fun recordPersistedAck(ack: SyncBlobPersistedAckWire) {
        require(ack.protocolVersion == SYNC_PROTOCOL_VERSION)
        require(ack.syncSpaceId.isNotBlank() && ack.replicaId.isNotBlank())
        val manifest = requireNotNull(database.syncBlobDao().findManifest(ack.hash)) { "Persisted ACK references an unknown Blob" }
        require(manifest.totalBytes == ack.totalBytes) { "Persisted ACK size does not match Blob manifest" }
        database.syncBlobDao().upsertPersistedAck(
            SyncBlobPersistedAckEntity(
                ack.syncSpaceId,
                ack.hash,
                ack.replicaId,
                ack.totalBytes,
                ack.persistedAt,
                ack.storageGeneration,
                ack.custodyState,
            )
        )
    }

    suspend fun canAutoGc(syncSpaceId: String, hash: String, localReplicaId: String): Boolean {
        val manifest = database.syncBlobDao().findManifest(hash) ?: return true
        if (database.syncBlobDao().countReferences(hash) > 0) return false
        return when (SyncBlobDurability.valueOf(manifest.durability)) {
            SyncBlobDurability.CACHE,
            SyncBlobDurability.REHYDRATABLE,
            -> true
            // 历史 ACK/HOLDING 没有新的责任接管承诺，不释放不可再生内容的最后保管责任。
            SyncBlobDurability.SYNC_DURABLE -> false
        }
    }

    suspend fun transferAllowed(
        syncSpaceId: String,
        hash: String,
        policyByLane: Map<String, String>,
    ): Boolean {
        val references = database.syncBlobDao().listReferencesForBlob(syncSpaceId, hash)
        if (references.isEmpty()) return true
        return references.any { reference ->
            policyByLane[reference.replicationLaneId] !in setOf("PAUSED", "UNSUPPORTED", "LOCAL_PURGE")
        }
    }

    /** 前页失效的拥有者可能仍保留物理缺件状态，不能重复从队首开始。 */
    suspend fun listRetryableReferencedBlobs(
        syncSpaceId: String,
        limit: Int = DEFAULT_RETRYABLE_PAGE,
        after: SyncBlobRetryCandidate? = null,
    ): List<SyncBlobRetryCandidate> {
        require(limit > 0)
        val dao = database.syncBlobDao()
        val page = if (after == null) dao.listRetryableReferencedManifests(syncSpaceId, limit)
        else dao.retryablePage(after.nextPage(syncSpaceId, limit))
        return page.map { entity ->
            SyncBlobRetryCandidate(
                manifest =
                    SyncBlobManifestWire(
                        hash = entity.hash,
                        totalBytes = entity.totalBytes,
                        mediaType = entity.mediaType,
                        compression = entity.compression,
                        encryptionInfoJson = entity.encryptionInfoJson,
                        availabilityPolicy = entity.availabilityPolicy,
                        durability = SyncBlobDurability.valueOf(entity.durability),
                    ),
                references = dao.listReferencesForBlob(syncSpaceId, entity.hash),
                lastAccessedAt = entity.lastAccessedAt ?: 0L,
            )
        }
    }

    /** 删除某一代实体的全部引用，不波及同一实体的其他代次或日志留存引用。 */
    internal suspend fun removeOwnerReferences(owner: ReaderEntityKey, lane: String) {
        val refs = database.syncBlobDao().listReferencesForOwner(owner.space, lane, owner.type, owner.id, owner.generation)
        for (reference in refs) removeReference(reference)
    }

    /** 清除整域时按原始引用身份回收，避免误删其他代次。 */
    suspend fun clearLaneReferences(
        syncSpaceId: String,
        lane: String,
    ) {
        database.syncBlobDao().listReferencesForLane(syncSpaceId, lane).forEach { reference -> removeReference(reference) }
    }

    /** 快照覆盖只移除已物化的引用，日志保留的依赖不在本阶段清除。 */
    suspend fun clearMaterializedLaneReferences(
        syncSpaceId: String,
        lane: String,
    ) {
        while (true) {
            val reference = database.syncBlobDao().findMaterializedLaneReference(syncSpaceId, lane) ?: return
            removeReference(reference)
        }
    }

    /** 保留原有索引排序；每个域只查两次，缺少清单的引用仍明确阻止发布。 */
    suspend fun snapshotIndexes(syncSpaceId: String, lane: String): SyncBlobSnapshotIndexes {
        val refs =
            database.syncBlobDao().listReferencesForLane(syncSpaceId, lane)
                .filter { it.ownerEntityType != "__operation__" }
        val saved = database.syncBlobDao().snapshotManifests(syncSpaceId, lane)
        val referenced = refs.mapTo(mutableSetOf()) { it.hash }
        check(saved.size == referenced.size) {
            "Snapshot Blob reference has no manifest: ${referenced.minus(saved.map { it.hash }).first()}"
        }
        val manifests = saved.map { manifest ->
            SyncBlobManifestWire(
                hash = manifest.hash,
                totalBytes = manifest.totalBytes,
                mediaType = manifest.mediaType,
                compression = manifest.compression,
                encryptionInfoJson = manifest.encryptionInfoJson,
                availabilityPolicy = manifest.availabilityPolicy,
                durability = SyncBlobDurability.valueOf(manifest.durability),
            )
        }
        val wireRefs = refs.map { it.toWire() }
        return SyncBlobSnapshotIndexes(
            manifestIndexJson = SyncOperationCanonicalizer.canonicalJson(json.encodeToString(manifests)),
            referenceIndexJson = SyncOperationCanonicalizer.canonicalJson(json.encodeToString(wireRefs)),
        )
    }

    /** 清单不存在与写入丢失分别报错，不能把零行更新视为状态已发布。 */
    private suspend fun setAvailability(change: SyncBlobAvailabilityUpdate) {
        val dao = database.syncBlobDao()
        requireNotNull(dao.findManifest(change.hash)) { "Unknown Blob manifest ${change.hash}" }
        check(dao.updateAvailability(change) == 1) {
            "Blob availability update was lost"
        }
    }

    private suspend fun refreshReferenceCount(hash: String) {
        val count = database.syncBlobDao().countReferences(hash)
        database.syncBlobDao().updateReferenceCount(hash, count)
    }

    private fun validateManifest(manifest: SyncBlobManifestWire) {
        require(HASH_RE.matches(manifest.hash)) { "Blob hash must be lowercase SHA-256 hex" }
        require(manifest.totalBytes >= 0) { "Blob size must be non-negative" }
        require(manifest.availabilityPolicy.isNotBlank()) { "Blob availability policy must not be blank" }
    }

    private fun strongestDurability(existing: String?, incoming: String): String {
        if (existing == null) return incoming
        val rank = mapOf("CACHE" to 0, "REHYDRATABLE" to 1, "SYNC_DURABLE" to 2)
        return if ((rank[incoming] ?: -1) > (rank[existing] ?: -1)) incoming else existing
    }

    private companion object {
        /** 兼容未拆分投影义务的历史缺件，包括本次下载前已登记的 FETCHING。 */
        val RECOVERY_STATES = setOf(SyncBlobAvailabilityState.BLOB_MISSING.name,
            SyncBlobAvailabilityState.BLOB_FAILED.name, SyncBlobAvailabilityState.BLOB_FETCHING.name)
        /** 协议要求小写十六进制 SHA-256。 */
        val HASH_RE = Regex("^[a-f0-9]{64}$")
    }
}
