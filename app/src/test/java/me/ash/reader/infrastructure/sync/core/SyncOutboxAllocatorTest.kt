package me.ash.reader.infrastructure.sync.core

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncOutboxAllocatorTest {
    @Test fun stagingMutationIsDurablyCaptured() = runTest {
        val dao = FakeSyncOutboxDao()
        val allocator = SyncOutboxAllocator(FakeWitnessStore())
        val context = SyncWritableActorContext(1, "space", "device", "actor", SyncSpaceLifecycleState.STAGING)
        val row = allocator.allocate(dao, context, articleBatch()).single()
        assertEquals(listOf(row), dao.outbox)
    }

    @Test
    fun allocate_usesContiguousLaneSequenceAndFreezesPriorLocalDot() = runTest {
        val witness = FakeWitnessStore()
        val dao = FakeSyncOutboxDao()
        val allocator = SyncOutboxAllocator(witness)
        val context =
            SyncWritableActorContext(
                localAccountId = 1,
                syncSpaceId = "space-1",
                deviceId = "device-1",
                actorIncarnationId = "actor-1",
                lifecycleState = SyncSpaceLifecycleState.GENESIS_CAPTURING,
            )
        val draft =
            SyncOutboxDraft(
                entityType = "article",
                entitySyncId = "sync-article-1",
                mutationType = SyncMutationType.FIELD_SET,
                payloadJson = "{\"field\":\"isUnread\",\"value\":false}",
            )

        val entry = SyncOutboxAllocator.Entry(SyncReplicationLane.ARTICLE_STATE, draft)
        val (first, second) = allocator.allocate(dao, context, SyncOutboxAllocator.Batch(listOf(entry, entry)))
        assertEquals(1, witness.batchWrites)
        assertEquals(1L, first.sequence)
        assertEquals(2L, second.sequence)
        assertEquals("{\"schemaVersion\":1,\"lanes\":[]}", first.causalContextJson)
        assertEquals(
            "{\"schemaVersion\":1,\"lanes\":[{\"replicationLaneId\":\"ARTICLE_STATE\",\"actors\":[{\"actorIncarnationId\":\"actor-1\",\"prefix\":1}]}]}",
            second.causalContextJson,
        )
        assertEquals(2L, witness.highWater("actor-1", "ARTICLE_STATE"))
        assertEquals(listOf(1L, 2L), dao.outbox.map(SyncOutboxEntity::sequence))
    }

    @Test
    fun allocate_rejectsDatabaseStateBehindNonRollbackWitness() = runTest {
        val witness = FakeWitnessStore()
        val dao = FakeSyncOutboxDao()
        val allocator = SyncOutboxAllocator(witness)
        val context =
            SyncWritableActorContext(
                localAccountId = 1,
                syncSpaceId = "space-1",
                deviceId = "device-1",
                actorIncarnationId = "actor-1",
                lifecycleState = SyncSpaceLifecycleState.ACTIVE,
            )

        witness.reserveSequence("actor-1", "ARTICLE_STATE", 1)
        val error =
            runCatching {
                allocator.allocate(dao, context, articleBatch())
            }.exceptionOrNull()

        assertTrue(error is SyncActorRollbackDetectedException)
        assertEquals(0, dao.outbox.size)
    }

    @Test
    fun allocate_freezesObservedGenesisBaselineInTailCausalContext() = runTest {
        val witness = FakeWitnessStore()
        val dao = FakeSyncOutboxDao()
        val allocator = SyncOutboxAllocator(witness)
        val context =
            SyncWritableActorContext(
                localAccountId = 1,
                syncSpaceId = "space-1",
                deviceId = "device-1",
                actorIncarnationId = "actor-1",
                lifecycleState = SyncSpaceLifecycleState.ACTIVE,
                observedGenesisBaselinesByLane = mapOf("ARTICLE_STATE" to listOf("baseline-1")),
            )

        val outbox = allocator.allocate(dao, context, articleBatch()).single()

        assertEquals(
            "{\"schemaVersion\":1,\"lanes\":[],\"observedGenesisBaselinesByLane\":{\"ARTICLE_STATE\":[\"baseline-1\"]}}",
            outbox.causalContextJson,
        )
    }

    /** A 的第二次预约未提交。B 首次写入只观察 A 的第一个待构建 Dot，不把预约高水位当成事实。 */
    @Test fun rotationIncludesOnlyCommittedDotsAcrossLanes() = runTest {
        val witness = FakeWitnessStore()
        val allocator = SyncOutboxAllocator(witness)
        val dao = FakeSyncOutboxDao()
        val actor = SyncWritableActorContext(1, "space", "device", "A", SyncSpaceLifecycleState.ACTIVE)
        val committed = allocator.allocate(dao, actor, articleBatch()).single()
        witness.reserveSequence("A", committed.replicationLaneId, committed.sequence + 1L)
        val group = SyncOutboxAllocator.Entry(SyncReplicationLane.LIBRARY, SyncOutboxDraft(
            entityType = "group", entitySyncId = "g", mutationType = SyncMutationType.UPSERT, payloadJson = "{}",
        ))
        val batch = SyncOutboxAllocator.Batch(listOf(group) + articleBatch().entries)
        val (first, second) = allocator.allocate(dao, actor.copy(actorIncarnationId = "B"), batch)
        val original = FrozenLaneFrontierV1("ARTICLE_STATE", listOf(FrozenActorPrefixV1("A", 1L)))
        val current = FrozenLaneFrontierV1("LIBRARY", listOf(FrozenActorPrefixV1("B", 1L)))
        assertEquals(listOf(original), SyncCausalContextCodec.decode(first.causalContextJson)?.lanes)
        assertEquals(listOf(original, current), SyncCausalContextCodec.decode(second.causalContextJson)?.lanes)
        assertEquals(1L, second.sequence)
    }

    /** 正式写入器使用的单条文章变更。 */
    private fun articleBatch(): SyncOutboxAllocator.Batch {
        val draft = SyncOutboxDraft(entityType = "article", entitySyncId = "sync-article-1",
            mutationType = SyncMutationType.FIELD_SET, payloadJson = "{}")
        return SyncOutboxAllocator.Batch(listOf(SyncOutboxAllocator.Entry(SyncReplicationLane.ARTICLE_STATE, draft)))
    }
}

private class FakeWitnessStore : SyncRollbackWitnessStore {
    private var value = SyncRollbackWitnessV1()

    var batchWrites = 0
        private set

    /** 与文件实现一样先完整检查全部域再发布。 */
    override fun reserveBatch(context: SyncWritableActorContext, ranges: List<SyncWriterReservation>) {
        val updates = ranges.associate { range ->
            val key = "${context.actorIncarnationId}|${range.lane}"
            key to range.checkedLast(value.actorLaneHighWater[key])
        }
        value = value.copy(actorLaneHighWater = value.actorLaneHighWater + updates)
        batchWrites++
    }

    override fun snapshot(): SyncRollbackWitnessV1 = value

    override fun replaceDevice(deviceId: String, witnessId: String) {
        value = value.copy(deviceId = deviceId, deviceWitnessId = witnessId)
    }

    override fun highWater(actorIncarnationId: String, replicationLaneId: String): Long? =
        value.actorLaneHighWater["$actorIncarnationId|$replicationLaneId"]

    override fun reserveSequence(actorIncarnationId: String, replicationLaneId: String, sequence: Long) {
        val key = "$actorIncarnationId|$replicationLaneId"
        val existing = value.actorLaneHighWater[key] ?: 0L
        check(sequence == existing + 1L)
        value = value.copy(actorLaneHighWater = value.actorLaneHighWater + (key to sequence))
    }
}

private class FakeSyncOutboxDao : SyncOutboxDao {
    private val writerStates = linkedMapOf<Triple<String, String, String>, SyncLaneWriterStateEntity>()
    private val frontiers = linkedMapOf<Triple<String, String, String>, SyncAppliedFrontierEntity>()
    val outbox = mutableListOf<SyncOutboxEntity>()

    override suspend fun findWriterState(
        syncSpaceId: String,
        actorIncarnationId: String,
        replicationLaneId: String,
    ): SyncLaneWriterStateEntity? = writerStates[Triple(syncSpaceId, actorIncarnationId, replicationLaneId)]

    override suspend fun listWriterStates(
        syncSpaceId: String,
        actorIncarnationId: String,
    ): List<SyncLaneWriterStateEntity> =
        writerStates.values.filter { it.syncSpaceId == syncSpaceId && it.actorIncarnationId == actorIncarnationId }

    override suspend fun upsertWriterState(state: SyncLaneWriterStateEntity) {
        writerStates[Triple(state.syncSpaceId, state.actorIncarnationId, state.replicationLaneId)] = state
    }

    override suspend fun listAppliedFrontiers(syncSpaceId: String): List<SyncAppliedFrontierEntity> =
        frontiers.values.filter { it.syncSpaceId == syncSpaceId }

    override suspend fun upsertAppliedFrontier(frontier: SyncAppliedFrontierEntity) {
        frontiers[Triple(frontier.syncSpaceId, frontier.replicationLaneId, frontier.actorIncarnationId)] = frontier
    }

    override suspend fun committedWriters(space: String): List<SyncLaneWriterStateEntity> =
        writerStates.values.filter { it.syncSpaceId == space }

    override suspend fun insertOutboxRows(rows: List<SyncOutboxEntity>) {
        for (row in rows) {
            check(outbox.none { it.outboxId == row.outboxId })
            outbox += row
        }
    }

    override suspend fun listPending(syncSpaceId: String, limit: Int): List<SyncOutboxEntity> =
        outbox.filter { it.syncSpaceId == syncSpaceId && it.status == SyncOutboxStatus.PENDING_BUILD.name }.take(limit)

    override suspend fun countBySpace(syncSpaceId: String): Int = outbox.count { it.syncSpaceId == syncSpaceId }

    override suspend fun markBuilt(outboxId: String, updatedAt: Long): Int {
        val index = outbox.indexOfFirst {
            it.outboxId == outboxId && it.status == SyncOutboxStatus.PENDING_BUILD.name
        }
        if (index < 0) return 0
        outbox[index] =
            outbox[index].copy(
                status = SyncOutboxStatus.BUILT.name,
                updatedAt = updatedAt,
            )
        return 1
    }

    override suspend fun deleteBuiltThroughPrefix(
        syncSpaceId: String,
        lane: String,
        actor: String,
        prefix: Long,
    ): Int {
        val before = outbox.size
        outbox.removeAll {
            it.syncSpaceId == syncSpaceId &&
                it.replicationLaneId == lane &&
                it.actorIncarnationId == actor &&
                it.sequence <= prefix &&
                it.status == SyncOutboxStatus.BUILT.name
        }
        return before - outbox.size
    }
}
