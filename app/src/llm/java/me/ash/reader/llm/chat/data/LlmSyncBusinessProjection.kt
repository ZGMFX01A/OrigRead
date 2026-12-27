package me.ash.reader.llm.chat.data

import androidx.room.RoomDatabase
import androidx.room.withTransaction
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.ash.reader.infrastructure.sync.core.SyncApplyDeferredException
import me.ash.reader.infrastructure.sync.core.SyncBusinessProjectionExtension
import me.ash.reader.infrastructure.sync.core.SyncCoverage
import me.ash.reader.infrastructure.sync.core.SyncFetchedBlob
import me.ash.reader.infrastructure.sync.core.SyncFrozenSourceContext
import me.ash.reader.infrastructure.sync.core.SyncGenesisCut
import me.ash.reader.infrastructure.sync.core.SyncGenesisProjectionEntity
import me.ash.reader.infrastructure.sync.core.SyncJoinBaselineInput
import me.ash.reader.infrastructure.sync.core.SyncLegacyChatReceiver
import me.ash.reader.infrastructure.sync.core.SyncMutationType
import me.ash.reader.infrastructure.sync.core.SyncOperationEntity
import me.ash.reader.infrastructure.sync.core.SyncOperationWireCodec
import me.ash.reader.infrastructure.sync.core.SyncOutboxAllocator
import me.ash.reader.infrastructure.sync.core.SyncOutboxDraft
import me.ash.reader.infrastructure.sync.core.SyncPagedProjectionEntity
import me.ash.reader.infrastructure.sync.core.SyncProjectionDeletion
import me.ash.reader.infrastructure.sync.core.SyncProjectionGenesisCutEntity
import me.ash.reader.infrastructure.sync.core.SyncProjectionGenesisInclusion
import me.ash.reader.infrastructure.sync.core.SyncProjectionGenesisStream
import me.ash.reader.infrastructure.sync.core.SyncProjectionResume
import me.ash.reader.infrastructure.sync.core.SyncReplicationLane
import me.ash.reader.infrastructure.sync.core.SyncSourceCopyProgress

/** AI_HISTORY 的跨库提交边界：管理切点、恢复顺序和 Chat 事务内的完成回执。 */
@Singleton
class LlmSyncBusinessProjection @Inject internal constructor(
    private val liveChatDatabase: LlmChatDatabase,
    private val index: LlmProjectionIndex,
    private val entities: LlmProjectionEntities,
) : SyncBusinessProjectionExtension, SyncLegacyChatReceiver {
    private val chatDatabase get() = SyncFrozenSourceContext.database(liveChatDatabase, "chat")
    @Inject internal lateinit var attachments: LlmProjectionAttachments
    @Inject internal lateinit var genesis: LlmProjectionGenesis
    @Inject internal lateinit var frozenGenesis: LlmFrozenGenesis
    @Inject internal lateinit var pagedOperationMerge: LlmPagedOperationMerge
    @Inject internal lateinit var pagedDeletion: LlmPagedDeletion
    @Inject lateinit var identityBackfill: LlmGenesisIdentityBackfill
    @Inject lateinit var operationBuilder: LlmOperationBuilder
    @Inject lateinit var stableOutbox: LlmStableOutbox
    @Inject lateinit var pagedGenesisInclusion: LlmPagedGenesisInclusion
    @Inject lateinit var joinOutboxAllocator: SyncOutboxAllocator

    override fun owns(entityType: String): Boolean = entities.owns(entityType)

    /** 身份只在冻结前对活库回填，固定副本和后续业务修改互不影响。 */
    override suspend fun prepareRawGenesis(space: String, now: Long) { identityBackfill.backfill(space, now) }
    override suspend fun freezeRawGenesis(cut: SyncGenesisCut) = frozenGenesis.freeze(cut.crossDbCutId)
    override fun rawGenesisReady(cut: String): Boolean = frozenGenesis.ready(cut)

    /** 已有 Chat 写入完成后围栏才开始破坏性安装，Reader 事务不会跨库等待。 */
    override suspend fun drainSnapshotWriters() = chatDatabase.withTransaction { Unit }
    override suspend fun retireRawGenesis(cut: String) = frozenGenesis.retire(cut)
    override suspend fun openFrozenGenesis(cut: String, progress: SyncSourceCopyProgress?): Pair<String, RoomDatabase> =
        "chat" to frozenGenesis.open(cut, progress)

    /** AI 入组基线在 Chat 库内原子分配，后续变更沿用同一条作者序列。 */
    override suspend fun captureJoinBaseline(input: SyncJoinBaselineInput) {
        val (context, history, baselineId, observed) = input
        val entries = history.map(::joinEntry)
        chatDatabase.withTransaction {
            // 与 AI Outbox 同库提交的完成记录：Reader 回滚/重试不能重复分配已提交的 AI 基线。
            // 使用独立命名空间，不与普通 Genesis 的 crossDbCutId 混用。
            val journalId = "join-baseline:$baselineId"
            val journal = chatDatabase.syncProjectionGenesisCutDao()
            if (journal.listForCut(context.syncSpaceId, journalId).isNotEmpty()) return@withTransaction
            // 同一基线只持久化一次见证，入组回执仍与 Chat Outbox 同事务。
            joinOutboxAllocator.allocate(chatDatabase.syncOutboxDao(), context, SyncOutboxAllocator.Batch(entries, observed))
            val writer = checkNotNull(chatDatabase.syncOutboxDao().findWriterState(
                context.syncSpaceId, context.actorIncarnationId, "AI_HISTORY"))
            journal.insertAll(listOf(SyncProjectionGenesisCutEntity(syncSpaceId = context.syncSpaceId,
                crossDbCutId = journalId, replicationLaneId = "AI_HISTORY", actorIncarnationId = context.actorIncarnationId,
                sequence = writer.lastSequence, capturedAt = System.currentTimeMillis())))
        }
    }

    /** 与正常 Chat 写入一样发送裸字段，正文在顶层参与传输与裁决；两种关联按关系操作写入。 */
    private fun joinEntry(entity: SyncGenesisProjectionEntity): SyncOutboxAllocator.Entry {
        check(owns(entity.entityType)) { "Join baseline entity is outside AI_HISTORY" }
        LlmSnapshotBodyField.references(entity.entityType, entity.fieldsJson)
        val draft = SyncOutboxDraft(
            entityType = entity.entityType, entitySyncId = entity.entitySyncId, entityGeneration = entity.generation,
            mutationType = LlmProjectionSubject.stateMutation(entity.entityType), payloadJson = entity.fieldsJson,
        )
        return SyncOutboxAllocator.Entry(SyncReplicationLane.AI_HISTORY, draft)
    }

    override fun canApplyWithoutBlob(entityType: String, referenceKind: String): Boolean =
        attachments.metadataFirst(entityType, referenceKind)

    override fun readLocalBlob(hash: String): ByteArray? = attachments.read(hash)

    override fun localBlobFile(hash: String): File? = attachments.verifiedFile(hash)

    override suspend fun persistFetchedBlob(input: SyncFetchedBlob, bytes: ByteArray) = attachments.persist(input, bytes)

    /** 单包在活库屏障内回填身份后导出；分页的固定视图已在冻结之前回填。 */
    override suspend fun prepareGenesis(
        syncSpaceId: String,
        genesisBaselineId: String,
        now: Long,
    ): List<SyncGenesisProjectionEntity> {
        identityBackfill.backfill(syncSpaceId, now)
        return genesis.collect(syncSpaceId, now)
    }

    override suspend fun streamGenesis(options: SyncProjectionGenesisStream) = genesis.stream(options)

    override suspend fun markPagedGenesisIncluded(options: SyncProjectionGenesisInclusion) =
        pagedGenesisInclusion.mark(options)

    /** 恢复同一跨库切点时使用首次记录的前缀，不能采纳中断后新增的写入。 */
    override suspend fun genesisLaneFrontiers(cut: SyncGenesisCut, actorIncarnationIds: Set<String>): SyncCoverage =
        chatDatabase.withTransaction {
            val cutDao = chatDatabase.syncProjectionGenesisCutDao()
            val existing = cutDao.listForCut(cut.syncSpaceId, cut.crossDbCutId)
            if (existing.isNotEmpty()) {
                return@withTransaction existing.groupBy { it.replicationLaneId }
                    .mapValues { (_, rows) -> rows.associate { it.actorIncarnationId to it.sequence } }
            }

            val outbox = chatDatabase.syncOutboxDao()
            val rows = actorIncarnationIds.sorted().map { actorId ->
                val writer = outbox.findWriterState(cut.syncSpaceId, actorId, "AI_HISTORY")
                SyncProjectionGenesisCutEntity(
                    syncSpaceId = cut.syncSpaceId, crossDbCutId = cut.crossDbCutId,
                    replicationLaneId = "AI_HISTORY", actorIncarnationId = actorId,
                    sequence = writer?.lastSequence ?: 0L, capturedAt = cut.capturedAt,
                )
            }
            cutDao.insertAll(rows)
            mapOf("AI_HISTORY" to rows.associate { it.actorIncarnationId to it.sequence })
        }

    /** 两种格式由同一批已确认的 Chat 写者日志推进，不扫描或伪造未构建草稿的回执。 */
    override suspend fun markGenesisIncluded(
        syncSpaceId: String,
        laneFrontiers: SyncCoverage,
        now: Long,
    ) {
        pagedGenesisInclusion.mark(SyncProjectionGenesisInclusion(syncSpaceId, laneFrontiers, now))
    }

    override suspend fun buildPendingOperations(
        syncSpaceId: String,
        limit: Int,
        now: Long,
    ): Int = operationBuilder.buildPending(syncSpaceId, limit, now)

    override suspend fun hasPendingOutbox(syncSpaceId: String): Boolean =
        chatDatabase.syncOutboxDao().listPending(syncSpaceId, SINGLE_PENDING_CHECK).isNotEmpty()

    /** 两库分开提交，只有删除事实持久化后才能清除扩展库的本地草稿。 */
    override suspend fun compactStableCoverage(
        syncSpaceId: String,
        stableCoverage: SyncCoverage,
    ) = stableOutbox.compact(syncSpaceId, stableCoverage)

    override suspend fun materializeSnapshotEntity(
        syncSpaceId: String,
        entity: SyncGenesisProjectionEntity,
        now: Long,
    ): Boolean = install(syncSpaceId, entity, null)

    override suspend fun materializePagedEntity(options: SyncPagedProjectionEntity): Boolean =
        install(options.space, options.entity, options)

    /** 两种快照都先恢复 Reader 引用，再提交 Chat 实体。只有分页安装有不可变记录回执。 */
    private suspend fun install(space: String, entity: SyncGenesisProjectionEntity, page: SyncPagedProjectionEntity?): Boolean {
        if (!owns(entity.entityType)) return false
        val subject = LlmProjectionSubject.snapshot(space, entity)
        if (index.deleted(subject, snapshot = true)) return true
        val payload = attachments.materialize(subject, entity.fieldsJson)
        val record = index.prepare(subject, payload, page)
        val receipt = page?.let(index::snapshotReceipt)
        chatDatabase.withTransaction {
            val journal = chatDatabase.syncApplyJournalDao()
            // Reader 可能回滚，已写过的分页实体仍须重建正文义务，但不能覆盖后续编辑。
            if (page != null) attachments.bodies.register(page)
            if (receipt != null && journal.find(receipt.operationId) != null) return@withTransaction
            entities.write(record)
            journal.resetMaterialization(space, entity.entityType, entity.entitySyncId)
            if (receipt != null) journal.insert(receipt)
        }
        return true
    }

    /** 实体回执不代表正文完成，最终发布仍须复核真正的字节义务。 */
    override suspend fun requirePagedBodies(syncSpaceId: String, snapshotBundleId: String) =
        attachments.bodies.requireComplete(syncSpaceId, snapshotBundleId)

    /** 安装预检与正式投影采用相同的本机代次约束。 */
    override suspend fun validateSnapshotEntity(
        syncSpaceId: String,
        entity: SyncGenesisProjectionEntity,
        resume: SyncProjectionResume?,
    ) {
        if (!owns(entity.entityType)) return
        index.validateSnapshot(syncSpaceId, entity, resume)
    }

    /** 仅对 Chat 拥有的实体核对删除与存活代次。 */
    override suspend fun validateSnapshotTombstone(deletion: SyncProjectionDeletion) {
        if (owns(deletion.type)) index.validateSnapshotTombstone(deletion)
    }

    /** 先核实本地新代确实包含在这份快照中，再登记旧代删除，不能伤及重建后的实体。 */
    override suspend fun materializeSnapshotTombstone(
        deletion: SyncProjectionDeletion,
        versionToken: String,
        deletedAt: Long,
    ): Boolean {
        if (!owns(deletion.type)) return false
        index.validateSnapshotTombstone(deletion)
        val subject = LlmProjectionSubject(
            syncSpaceId = deletion.space, entityType = deletion.type, entitySyncId = deletion.id,
            entityGeneration = deletion.generation, operationType = SyncMutationType.GLOBAL_DELETE.name,
        )
        pagedDeletion.delete(LlmPagedDeletion.Options(subject, versionToken, deletedAt))
        return true
    }

    /** 核销前复用真实写端的字段及实体变更类型校验，不提前打开 Chat 事务。 */
    override fun requireSnapshotOperation(operation: SyncOperationEntity) {
        if (!owns(operation.entityType)) throw SyncApplyDeferredException("Unsupported AI_HISTORY entity")
        if (operation.operationType == SyncMutationType.FIELD_SET.name) {
            LlmSmallFieldUpdate.change(operation.entityType, Json.parseToJsonElement(operation.payloadJson).jsonObject)
        } else {
            LlmProjectionSubject.operation(operation).requireStateMutation()
        }
    }

    /** 真实操作单独保存签名回执，不再通过 ID 前缀决定是否按快照处理。 */
    override suspend fun apply(operation: SyncOperationEntity) {
        val prepared = prepare(operation) ?: return
        write(listOf(prepared))
    }

    /** 先在 Reader 侧按同一授权视图准备胜者与正文，全部就绪后再原子写入 Chat。 */
    override suspend fun applyLegacyChat(operations: Flow<SyncOperationEntity>) {
        write(operations.mapNotNull { prepare(it) }.toList())
    }

    override fun legacyChatReferences(type: String, payload: JsonObject) = LlmSnapshotBodyField.joinReferences(type, payload)

    override suspend fun legacyChatBounds(space: String) = chatDatabase.syncProjectionGenesisCutDao().listJoinBounds(space)

    private data class Prepared(val row: LlmProjectionRecord, val receipt: LlmSyncApplyJournalEntity)

    /** Chat 已提交但 Reader 回滚时重建字段与正文图，不再次覆盖后续本机编辑。 */
    private suspend fun prepare(operation: SyncOperationEntity): Prepared? {
        if (!owns(operation.entityType)) throw SyncApplyDeferredException("Unsupported AI_HISTORY entity")
        val subject = LlmProjectionSubject.operation(operation)
        if (operation.operationType != SyncMutationType.GLOBAL_DELETE.name && index.deleted(subject)) return null
        val previous = pagedOperationMerge.journal(operation.operationId)
        val encoded = SyncOperationWireCodec.encode(SyncOperationWireCodec.toWire(operation))
        check(previous == null || previous.operationJson == encoded) { "DOT_COLLISION in Chat apply journal" }
        if (operation.operationType == SyncMutationType.GLOBAL_DELETE.name) {
            // Chat 已提交后若 Reader 回滚，仍须重建墓碑及引用清理。
            pagedDeletion.operation(operation)
            return null
        }

        val merged = pagedOperationMerge.winningPayload(operation)
        val payload = attachments.materialize(subject, merged)
        if (previous?.materialized == true) return null
        val record = index.prepare(subject, payload, page = null)
        val receipt = LlmSyncApplyJournalEntity(
            operationId = operation.operationId, syncSpaceId = operation.syncSpaceId, entityType = operation.entityType,
            entitySyncId = operation.entitySyncId, entityGeneration = operation.entityGeneration, operationJson = encoded,
        )
        return Prepared(record, receipt)
    }

    /** 任一父行、外键或正文缺失均回滚整段，不让子项未提交时父行单独可见。 */
    private suspend fun write(batch: List<Prepared>) {
        if (batch.isEmpty()) return
        chatDatabase.withTransaction {
            val journal = chatDatabase.syncApplyJournalDao()
            for (item in batch) {
                entities.write(item.row)
                journal.insert(item.receipt)
            }
        }
    }

    private companion object {
        /** 只判断是否存在待建草稿，无需加载整批正文。 */
        const val SINGLE_PENDING_CHECK = 1
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class LlmSyncBusinessProjectionModule {
    @Binds
    @IntoSet
    abstract fun bindProjection(
        implementation: LlmSyncBusinessProjection,
    ): SyncBusinessProjectionExtension
}
