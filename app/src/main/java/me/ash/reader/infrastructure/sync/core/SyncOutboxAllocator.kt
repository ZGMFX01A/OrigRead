package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import javax.inject.Singleton

/** 调用方持有业务库写事务；见证先于任何 Dot 落盘，回滚后交由下一次写者选择换代。 */
@Singleton
class SyncOutboxAllocator @Inject constructor(private val witnessStore: SyncRollbackWitnessStore) {
    data class Entry(val lane: SyncReplicationLane, val draft: SyncOutboxDraft)
    data class Batch(
        val entries: List<Entry>,
        val observed: List<SyncAppliedFrontierEntity> = emptyList(),
        val now: Long = System.currentTimeMillis(),
    )

    /** 同一事务只读取一次已提交前缀，按业务顺序推进各域，不把后续已预约序号当成观察。 */
    suspend fun allocate(dao: SyncOutboxDao, context: SyncWritableActorContext, batch: Batch): List<SyncOutboxEntity> {
        if (batch.entries.isEmpty()) return emptyList()
        check(context.lifecycleState in WRITABLE_STATES) {
            "Outbox allocation is not allowed in ${context.lifecycleState}"
        }
        val committed = dao.committedWriters(context.syncSpaceId)
        val (active, previousActors) = committed.partition { it.actorIncarnationId == context.actorIncarnationId }
        val current = active.associateBy { it.replicationLaneId }.toMutableMap()
        val frontiers = dao.listAppliedFrontiers(context.syncSpaceId) + batch.observed
        val ranges = batch.entries.groupingBy { it.lane.wireName }.eachCount().map { (lane, count) ->
            val previous = current[lane]?.lastSequence ?: 0L
            SyncWriterReservation(lane, previous, Math.addExact(previous, count.toLong()))
        }
        witnessStore.reserveBatch(context, ranges)
        val rows = batch.entries.map { entry ->
            val causal = SyncCausalContextCodec.freeze(
                writerStates = previousActors + current.values,
                appliedFrontiers = frontiers,
                observedGenesisBaselinesByLane = context.observedGenesisBaselinesByLane,
            )
            val lane = entry.lane.wireName
            val sequence = (current[lane]?.lastSequence ?: 0L) + 1L
            val writer = SyncLaneWriterStateEntity(syncSpaceId = context.syncSpaceId,
                actorIncarnationId = context.actorIncarnationId, replicationLaneId = lane,
                lastSequence = sequence, updatedAt = batch.now)
            current[lane] = writer
            outbox(writer, entry.draft, causal)
        }
        for (range in ranges) dao.upsertWriterState(current.getValue(range.lane))
        dao.insertOutboxRows(rows)
        return rows
    }

    /** 业务数据与冻结因果保持分列，签名构建阶段继续使用原 Outbox 线格式。 */
    private fun outbox(writer: SyncLaneWriterStateEntity, draft: SyncOutboxDraft, causal: String) =
        SyncOutboxEntity(
            outboxId = "${writer.actorIncarnationId}:${writer.replicationLaneId}:${writer.lastSequence}",
            syncSpaceId = writer.syncSpaceId,
            actorIncarnationId = writer.actorIncarnationId,
            replicationLaneId = writer.replicationLaneId,
            sequence = writer.lastSequence,
            entityType = draft.entityType,
            entitySyncId = draft.entitySyncId,
            entityGeneration = draft.entityGeneration,
            mutationType = draft.mutationType.name,
            payloadSchemaVersion = draft.payloadSchemaVersion,
            payloadJson = draft.payloadJson,
            causalContextJson = causal,
            observedEntityVersionJson = draft.observedEntityVersionJson,
            status = SyncOutboxStatus.PENDING_BUILD.name,
            createdAt = writer.updatedAt,
            updatedAt = writer.updatedAt,
        )

    private companion object {
        /** 普通写入和入组基线允许的生命周期，调用方仍负责验证具体操作来源。 */
        val WRITABLE_STATES = setOf(
            SyncSpaceLifecycleState.GENESIS_CAPTURING, SyncSpaceLifecycleState.REBASE_PREPARE,
            SyncSpaceLifecycleState.STAGING, SyncSpaceLifecycleState.ACTIVE,
        )
    }
}
