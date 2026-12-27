package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import me.ash.reader.infrastructure.db.AndroidDatabase

class SyncAuthNotGrantedException(message: String) : IllegalStateException(message)

/** 签名前的作者身份。新操作必须来自有效授权；恢复只认已经落账的原始授权。 */
internal data class SyncOperationAuthor(val device: String, val grantId: String?, val epoch: Long?) {
    companion object {
        /** 生产写入不能把缺失授权伪装成未签名的合法操作。 */
        fun active(device: String, grant: ActiveAuthGrant?): SyncOperationAuthor {
            if (grant == null) throw SyncAuthNotGrantedException("Device $device has no active AUTH grant")
            return SyncOperationAuthor(device, grant.authGrantId, grant.authEpoch)
        }
    }
}

/** Reader 持有全局日志和操作级正文引用；外部业务数据库独立提交自己的 Outbox 回执。 */
@Singleton
class ReaderOperationBuilder @Inject constructor(
    private val database: AndroidDatabase,
    private val blobs: SyncBlobStateService,
    private val authority: SyncOperationAuthority,
) {
    /** Reader 自有草稿与生成的日志同事务提交，每个本地写者只解析一次有效授权。 */
    suspend fun buildPending(
        syncSpaceId: String,
        limit: Int = DEFAULT_BATCH,
        now: Long = System.currentTimeMillis(),
    ): Int = database.withTransaction {
        val outbox = database.syncOutboxDao()
        val pending = outbox.listPending(syncSpaceId, limit)
        if (pending.isEmpty()) return@withTransaction 0
        val ledger = authority.history(syncSpaceId)
        val authors = mutableMapOf<String, SyncOperationAuthor>()
        for (draft in pending) {
            val author = authors.getOrPut(draft.actorIncarnationId) { currentAuthor(draft, ledger) }
            val operation = buildOperation(draft, author, now)
            if (insert(operation)) {
                for (ref in SyncBlobPayloadCodec.references(operation.payloadJson)) {
                    blobs.registerManifest(ref.manifest, now = now)
                    retain(operation, ref)
                }
            }
            check(outbox.markBuilt(draft.outboxId, now) == 1) { "Reader outbox changed: ${draft.outboxId}" }
        }
        pending.size
    }

    /** 外部草稿重入先比对原操作；附件可能已被后续编辑替换，不能把旧引用重新挂到业务实体。 */
    internal suspend fun commitExternal(
        draft: SyncOutboxEntity,
        now: Long,
        verifiedReferences: (SyncOutboxEntity) -> List<SyncPayloadBlobRefWire>,
    ) {
        val existing = findDot(draft)
        if (existing != null) {
            confirmCommitted(draft, existing)
            if (existing.operationType == SyncMutationType.GLOBAL_DELETE.name) {
                // 旧版跨库中断时，Reader 已有原日志但可能缺删除见证，不能直接丢弃最后一份草稿。
                database.withTransaction { recordDeletion(existing) }
            }
            return
        }
        // 外部写者拥有历史载荷格式；只在首次提交前核验文件，重入不得恢复已解除的实体引用。
        val references = verifiedReferences(draft)
        database.withTransaction {
            val author = currentAuthor(draft, authority.history(draft.syncSpaceId))
            val operation = buildOperation(draft, author, now)
            if (!insert(operation)) return@withTransaction
            if (operation.operationType == SyncMutationType.GLOBAL_DELETE.name) {
                recordDeletion(operation)
            } else if (references.isNotEmpty()) {
                attach(operation, references)
            }
        }
    }

    /** 外部提交被中断时，Reader 日志是唯一提交凭据，不能按新的 OWNER 世代重建。 */
    private suspend fun confirmCommitted(draft: SyncOutboxEntity, original: SyncOperationEntity) {
        val device = deviceFor(draft)
        val issued = authority.history(draft.syncSpaceId).originalGrant(original)
        val author = SyncOperationAuthor(device, issued.authObjectId, original.authEpoch)
        requireSame(original, buildOperation(draft, author, original.createdAt))
    }

    /** 作者来自草稿创建时的 actor，即使本机后来已轮换 actor 也不能改写历史。 */
    private suspend fun deviceFor(draft: SyncOutboxEntity): String {
        val actor = database.syncRuntimeDao().findActor(draft.actorIncarnationId)
        check(actor != null && actor.syncSpaceId == draft.syncSpaceId) {
            "Missing actor ${draft.actorIncarnationId} in ${draft.syncSpaceId} for outbox ${draft.outboxId}"
        }
        return actor.deviceId
    }

    /** 当前授权与新日志在同一 Reader 事务中读取和固化。 */
    private suspend fun currentAuthor(draft: SyncOutboxEntity, ledger: SyncGrantHistory): SyncOperationAuthor {
        val device = deviceFor(draft)
        return SyncOperationAuthor.active(device, ledger.activeGrant(device))
    }

    private suspend fun findDot(draft: SyncOutboxEntity) = database.syncOperationDao().findByDot(
        draft.actorIncarnationId, draft.replicationLaneId, draft.sequence,
    )

    /** SQLite 唯一约束冲突时必须找到对应 Dot，不能把其他插入失败当作重放。 */
    private suspend fun insert(operation: SyncOperationEntity): Boolean {
        val dao = database.syncOperationDao()
        if (dao.insertIgnore(operation) != NOT_INSERTED) return true
        val existing = dao.findById(operation.operationId)
            ?: dao.findByDot(operation.actorIncarnationId, operation.replicationLaneId, operation.sequence)
            ?: error("Missing operation after ignored insert: ${operation.operationId}")
        requireSame(existing, operation)
        return false
    }

    /** 只有签名进度和本地处理时间可变化；原始 ID、载荷、授权与签名摘要必须逐项相同。 */
    private fun requireSame(existing: SyncOperationEntity, operation: SyncOperationEntity) {
        val expected = operation.copy(
            authorSignature = existing.authorSignature, buildStatus = existing.buildStatus,
            createdAt = existing.createdAt, updatedAt = existing.updatedAt,
        )
        if (existing != expected) throw SyncDotCollisionException(
            "DOT_COLLISION for ${operation.actorIncarnationId}/${operation.replicationLaneId}/${operation.sequence}: " +
                "incoming operationId=${operation.operationId}"
        )
    }

    /** 删除关系后即使 Chat 草稿被 GC，Reader 中的原始删除代次仍可阻止旧消息复活。 */
    private suspend fun recordDeletion(op: SyncOperationEntity) {
        database.syncInboxDao().upsertTombstone(SyncTombstoneEntity(
            syncSpaceId = op.syncSpaceId, entityType = op.entityType, entitySyncId = op.entitySyncId,
            entityGeneration = op.entityGeneration, sourceOperationId = op.operationId, updatedAt = op.createdWallClock,
            versionToken = SyncVersionToken.operation(op.actorIncarnationId, op.replicationLaneId, op.sequence),
        ))
        blobs.removeOwnerReferences(
            syncSpaceId = op.syncSpaceId, lane = op.replicationLaneId, ownerEntityType = op.entityType,
            ownerEntitySyncId = op.entitySyncId, ownerEntityGeneration = op.entityGeneration,
        )
    }

    /** Chat 草稿可能早于远端删除、日志却晚于删除。写事务内按代次判定业务归属，历史字节仍由操作保留。 */
    private suspend fun attach(op: SyncOperationEntity, references: List<SyncPayloadBlobRefWire>) {
        val deletion = database.syncInboxDao().findTombstone(op.syncSpaceId, op.entityType, op.entitySyncId)
        val live = deletion == null || op.entityGeneration > deletion.entityGeneration
        for (ref in references) {
            blobs.registerManifest(ref.manifest, SyncBlobAvailabilityState.READY, op.createdAt)
            if (live) blobs.replaceOwnerReference(
                syncSpaceId = op.syncSpaceId, lane = op.replicationLaneId, ownerEntityType = op.entityType,
                ownerEntitySyncId = op.entitySyncId, ownerEntityGeneration = op.entityGeneration,
                referenceKind = ref.referenceKind, hash = ref.manifest.hash, now = op.createdAt,
            )
            retain(op, ref)
        }
    }

    /** 旧签名只补日志边，不恢复已被编辑或删除的业务归属；字节仍需由传输层验真。 */
    internal suspend fun retainJoin(op: SyncOperationEntity, references: List<SyncPayloadBlobRefWire>) {
        check(database.inTransaction())
        for (ref in references) {
            blobs.registerManifest(ref.manifest)
            retain(op, ref)
        }
    }

    /** 旧正文必须保留到原始日志越过稳定回收前缀。 */
    private suspend fun retain(op: SyncOperationEntity, ref: SyncPayloadBlobRefWire) {
        blobs.addReference(
            syncSpaceId = op.syncSpaceId, lane = op.replicationLaneId, ownerEntityType = "__operation__",
            ownerEntitySyncId = op.operationId, ownerEntityGeneration = 0,
            referenceKind = "payload:${ref.referenceKind}", hash = ref.manifest.hash, now = op.createdAt,
        )
    }

    /** 由已冻结草稿构造协议 v1 签名材料；本地构建时间不影响重放时的签名摘要。 */
    internal fun buildOperation(outbox: SyncOutboxEntity, author: SyncOperationAuthor, now: Long): SyncOperationEntity {
        val payload = Json.parseToJsonElement(outbox.payloadJson)
        SyncConfigExport.checkOperation(outbox.entityType, outbox.mutationType, payload)
        val canonical = SyncOperationCanonicalizer.canonicalValue(payload)
        val provisional = SyncOperationEntity(
            operationId = SyncOperationCanonicalizer.operationId(
                syncSpaceId = outbox.syncSpaceId, actorIncarnationId = outbox.actorIncarnationId,
                replicationLaneId = outbox.replicationLaneId, sequence = outbox.sequence,
            ),
            syncSpaceId = outbox.syncSpaceId, authorDeviceId = author.device,
            actorIncarnationId = outbox.actorIncarnationId, replicationLaneId = outbox.replicationLaneId,
            // 因果关系由上下文承载；v1 仅用同一 Dot 的序号作确定性排序。
            sequence = outbox.sequence, logicalClock = outbox.sequence,
            causalContextJson = SyncOperationCanonicalizer.canonicalJson(outbox.causalContextJson),
            dependencyDotsJson = "[]", entityType = outbox.entityType, entitySyncId = outbox.entitySyncId,
            entityGeneration = outbox.entityGeneration, operationType = outbox.mutationType,
            payloadSchemaVersion = outbox.payloadSchemaVersion, payloadJson = canonical, schemaVersion = OPERATION_SCHEMA,
            authGrantId = author.grantId, authEpoch = author.epoch, createdWallClock = outbox.createdAt,
            payloadHash = SyncOperationCanonicalizer.sha256Hex(canonical), signingDigest = "",
            buildStatus = SyncOperationBuildStatus.AWAITING_SIGNATURE.name, createdAt = now, updatedAt = now,
        )
        return provisional.copy(signingDigest = SyncOperationCanonicalizer.signingDigest(provisional))
    }

    private companion object {
        /** 本地 Reader 的默认建日志批量，网络会话传入协商上限。 */
        const val DEFAULT_BATCH = 100
        /** 现有签名材料对应的操作版本。 */
        const val OPERATION_SCHEMA = 1
        /** Room IGNORE 返回的未插入标记。 */
        const val NOT_INSERTED = -1L
    }
}
