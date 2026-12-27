package me.ash.reader.infrastructure.sync.core

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 使用独立 Room 和真实签名。只在本用例的内存库注入 SQLite 故障，不碰用户的 Reader 数据。 */
class SyncInboxCommitDeviceTest {
    private val space = UUID.randomUUID().toString()
    private val actor = "remote-actor"
    private val lane = SyncReplicationLane.LIBRARY.wireName
    private val author = "commit-test"
    private val keys = SyncDeviceSigningKeyStore()

    /** 同代真实删除优先于首版缺列的本机标记；两种到达顺序都不丢失真实见证。 */
    @Test fun sameGenerationRetainsRealDeletionEvidence(): Unit = fixture { db, _, _ ->
        val inbox = db.syncInboxDao()
        for (id in listOf("old-first", "real-first")) {
            val actual = SyncTombstoneEntity(space, "feed", id, 1L,
                SyncVersionToken.operation(actor, lane, 1L), updatedAt = NOW)
            val inferred = actual.copy(versionToken = "TOMBSTONE|snapshot|feed|$id")
            val pair = listOf(actual, inferred)
            for (row in if (id == "old-first") pair.reversed() else pair) inbox.upsertTombstone(row)
            assertEquals(actual, inbox.findTombstone(space, "feed", id))
        }
    }

    /** 旧删除经别名边传播后，另一成员补到的真实操作仍要成为整个同代组件的见证。 */
    @Test fun aliasesPropagateTheRealWitnessInEitherOrder(): Unit = fixture { db, _, _ ->
        val aliases = AndroidSyncAliasResolver(db)
        val inbox = db.syncInboxDao()
        val token = SyncVersionToken.operation(actor, lane, 1L)
        for (order in listOf("old-first", "real-first")) {
            val a = "$order-a"
            val b = "$order-b"
            aliases.applyEdge(AndroidSyncAliasResolver.Edge(space, SyncAliasEdgePayloadV1("group", a, 0L, b, 0L)))
            val members = if (order == "old-first") listOf(a, b) else listOf(b, a)
            for (id in members) {
                val version = if (id == a) "TOMBSTONE|old" else token
                inbox.upsertTombstone(SyncTombstoneEntity(space, "group", id, 0L, version, updatedAt = NOW))
                aliases.reconcileDeleteWins(ReaderEntityKey(space, "group", id, 0L), NOW)
            }
            for (id in members) assertEquals(token, inbox.findTombstone(space, "group", id)?.versionToken)
        }
    }

    /** 前缀写入失败时既不能返回成功回执，也不能留下孤立操作、actor 归属或 Inbox。 */
    @Test fun coverageFailureRollsBackEverything(): Unit = fixture { db, receiver, grant ->
        val operation = envelope(grant, 1L)
        val sql = db.openHelper.writableDatabase
        sql.execSQL("""CREATE TRIGGER refuse_coverage BEFORE INSERT ON sync_coverage
            BEGIN SELECT RAISE(ABORT,'refuse_coverage'); END""")
        try {
            receiver.ingest(listOf(operation), NOW)
            error("前缀失败被包装成正常的批次回执")
        } catch (failure: SQLiteConstraintException) {
            // 必须能从调用方观察到真实存储故障，其他约束不属于此故障注入。
            if (!failure.message.orEmpty().contains("refuse_coverage")) throw failure
        }
        assertNull(db.syncOperationDao().findById(operation.operationId))
        assertNull(db.syncInboxDao().findState(operation.operationId))
        assertNull(db.syncInboxDao().findCoverage(space, lane, actor))
        assertEquals(false, db.syncOperationDao().hasActorAuthor(space, actor, author))
        sql.execSQL("DROP TRIGGER refuse_coverage")
        val committed = receiver.ingest(listOf(operation), NOW)
        assertEquals(listOf(operation.operationId), committed.acceptedOperationIds)
        assertEquals(1L, committed.coverage.received[lane]?.get(actor))
    }

    /** 先收第二条，再并发补洞和重放。对同一 Dot 只能有一次接受，前缀不能回退。 */
    @Test fun concurrentDeliveryDoesNotLoseTheContiguousPrefix(): Unit = fixture { db, receiver, grant ->
        val first = envelope(grant, 1L)
        val second = envelope(grant, 2L)
        assertNull(receiver.ingest(listOf(second), NOW).coverage.received[lane]?.get(actor))
        val reports = coroutineScope {
            listOf(first, first, second).map { async(Dispatchers.IO) { receiver.ingest(listOf(it), NOW) } }.awaitAll()
        }
        assertEquals(listOf(first.operationId), reports.flatMap { it.acceptedOperationIds })
        assertEquals(setOf(first.operationId, second.operationId), reports.flatMap { it.duplicateOperationIds }.toSet())
        assertEquals(emptyList<SyncRejectedOperation>(), reports.flatMap { it.rejected })
        val progress = checkNotNull(db.syncInboxDao().findCoverage(space, lane, actor))
        assertEquals(2L, progress.receivedPrefix)
        assertEquals(2L, progress.retainedPrefix)
        assertEquals(0L, progress.appliedPrefix)
    }

    /** 无效签名不能隔离 actor；两份真实签名冲突时，隔离必须在拒绝回执返回之前落库。 */
    @Test fun onlyAuthenticatedConflictIsolatesActor(): Unit = fixture { db, receiver, grant ->
        val first = envelope(grant, 1L)
        val other = envelope(grant, 1L, "another")
        receiver.ingest(listOf(first), NOW)
        val forged = other.copy(authorSignature = first.authorSignature)
        assertEquals("AUTH_FAILED", receiver.ingest(listOf(forged), NOW).rejected.single().code)
        assertNull(db.syncIntegrityDao().isolation(space, actor))
        assertEquals("DOT_COLLISION", receiver.ingest(listOf(other), NOW).rejected.single().code)
        assertNotNull(db.syncIntegrityDao().isolation(space, actor))
        val relay = SyncLanRelay(db, space) { mapOf(lane to "ENABLED") }
        val vector = relay.state().coverage
        assertEquals(1L, vector.received[lane]?.get(actor))
        assertNull(vector.retained[lane])
        val request = missingRanges(vector.received, emptyMap(), LAN_OPERATION_BATCH)
        assertTrue((relay.read(request) as SyncLanRelay.Reply.Page).value.operations.isEmpty())
        assertEquals(first.signingDigest, db.syncOperationDao().findById(first.operationId)?.signingDigest)
    }

    /** 旧库恢复跨越多个查询窗口，首个缺失序号和 REJECTED 必须分别截断四类进度。 */
    @Test fun restoresPrefixesAcrossWindowsWithoutCrossingGaps(): Unit = fixture { db, _, _ ->
        val dao = db.syncInboxDao()
        val scope = SyncCoverageProgress.Scope(space = space, lane = lane, actor = actor, now = NOW)
        db.withTransaction {
            for (sequence in 1L..520L) {
                if (sequence == 518L) continue
                val state = if (sequence == 513L) "REJECTED" else "APPLIED"
                dao.insertIgnore(SyncInboxOperationEntity(
                    operationId = "old-$sequence", syncSpaceId = space, actorIncarnationId = actor,
                    replicationLaneId = lane, sequence = sequence, state = state, operationJson = "{}", receivedAt = NOW,
                ))
            }
            SyncCoverageProgress.advanceLocked(db, scope)
        }
        val row = checkNotNull(dao.findCoverage(space, lane, actor))
        assertEquals(517L, row.receivedPrefix)
        assertEquals(517L, row.processedPrefix)
        assertEquals(512L, row.appliedPrefix)
        assertEquals(512L, row.retainedPrefix)
    }

    /** 稳定切点只受本空间已投影的临时操作影响；拒绝后应立刻看到下一条，而不是旧最小值。 */
    @Test fun provisionalCutFollowsCommittedEffects(): Unit = fixture(owner = "cut-owner") { db, receiver, grant ->
        val first = envelope(grant, 1L)
        val next = envelope(grant, 2L)
        val inbox = db.syncInboxDao()
        receiver.ingest(listOf(first, next), NOW)
        assertTrue(inbox.provisionalStarts(space).isEmpty())
        db.withTransaction {
            assertEquals(1, inbox.markApplied(first.operationId, NOW))
            assertEquals(1, inbox.markApplied(next.operationId, NOW))
            assertEquals(mapOf((lane to actor) to first.sequence), inbox.provisionalStarts(space))
            assertTrue(inbox.provisionalStarts("other-space").isEmpty())
            assertEquals(1, inbox.markRevoked(first.operationId, "AUTH_REVOKED", "digest", NOW))
            assertEquals(mapOf((lane to actor) to next.sequence), inbox.provisionalStarts(space))
        }
    }

    /** WORKING 先覆盖第一条，再撤销其临时授权；第二条仍可投影，但不能补回被拒绝的历史。 */
    @Test fun revokedSnapshotSourceBlocksAppliedButNotProcessing(): Unit = fixture { db, receiver, grant ->
        val inbox = db.syncInboxDao()
        val first = envelope(grant, 1L)
        val next = envelope(grant, 2L)
        receiver.ingest(listOf(first), NOW)
        val scope = SyncCoverageProgress.Scope(space = space, lane = lane, actor = actor, now = NOW)
        db.withTransaction {
            assertEquals(1, inbox.markApplied(first.operationId, NOW))
            val coverage = checkNotNull(inbox.findCoverage(space, lane, actor))
            SyncCoverageProgress.restore(inbox, coverage.copy(snapshotPrefix = 1L, appliedPrefix = 1L))
            assertEquals(1, inbox.markRevoked(first.operationId, "AUTH_REVOKED", "digest", NOW))
            assertEquals(0L, inbox.findCoverage(space, lane, actor)?.appliedPrefix)
            SyncCoverageProgress.advanceLocked(db, scope)
        }
        val revoked = checkNotNull(inbox.findCoverage(space, lane, actor))
        assertEquals(0L, revoked.appliedPrefix)
        assertEquals(0L, revoked.retainedPrefix)
        assertEquals(1L, revoked.receivedPrefix)
        assertEquals(1L, revoked.processedPrefix)
        assertEquals(1L, revoked.snapshotPrefix)
        receiver.ingest(listOf(next), NOW)
        checkpoint(db, 2L)
        val report = projection(db).run { assertEquals(next.operationId, it.operationId) }
        assertEquals(listOf(next.operationId), report.appliedOperationIds)
        assertEquals(revoked.copy(receivedPrefix = 2L, processedPrefix = 2L), inbox.findCoverage(space, lane, actor))
        assertTrue(db.syncRuntimeDao().readerCutPrefixes(space).isEmpty())
    }

    /** 恢复日志中保存的是撤销之前的进度；重复完成分页安装仍以本地首条真实拒绝为准。 */
    @Test fun pagedCompletionBoundsBothPrefixesAndPreservesProcessedTail(): Unit = fixture { db, receiver, grant ->
        val inbox = db.syncInboxDao()
        val coverage = SyncPagedInstallCoverage(db)
        val operations = (1L..4L).map { envelope(grant, it) }
        receiver.ingest(operations, NOW)
        db.withTransaction {
            // 安装期间已处理到第四条，早先 journal 只保留了四条原始日志的接收进度。
            val previous = coverage.current(space)
            for (operation in operations) assertEquals(1, inbox.markApplied(operation.operationId, NOW))
            val row = checkNotNull(inbox.findCoverage(space, lane, actor))
            inbox.upsertCoverage(row.copy(appliedPrefix = 4L, processedPrefix = 4L))
            assertEquals(1, inbox.markRevoked(operations[2].operationId, "AUTH_REVOKED", "third", NOW))
            assertEquals(1, inbox.markRevoked(operations[1].operationId, "AUTH_REVOKED", "second", NOW))
            val manifest = SyncPagedSnapshotManifest(
                formatVersion = PAGED_SNAPSHOT_FORMAT, snapshotBundleId = "bundle", sourceSnapshotBundleId = "source",
                syncSpaceId = space, snapshotClass = "WORKING", genesisBaselineId = "genesis", crossDbCutId = "cut",
                policyHash = "policy", capturedAt = NOW, authorDeviceId = author, rootHash = "root", authorSignature = "signature",
                lanes = listOf(SyncSnapshotLanePages(replicationLaneId = lane, frontierJson = """{"$actor":3}""",
                    pageHashes = emptyList(), recordCount = 0L)),
                coverage = mapOf(lane to mapOf(actor to 3L)), requiredCoreShardIds = emptyList(),
                authStabilityCheckpoint = null, coverageCommitment = null,
            )
            repeat(2) { coverage.finish(SyncPagedInstallCoverage.Finish(manifest, previous, NOW)) }
            assertEquals(row.copy(appliedPrefix = 1L, retainedPrefix = 1L, snapshotPrefix = 3L, processedPrefix = 4L),
                inbox.findCoverage(space, lane, actor))
        }
    }

    /** 旧库已越过拒绝点时，首次读取前修正；稳定 GC 不倒退，其他 actor 保持原样。 */
    @Test fun openedReaderRepairsOnlyStaleRejectedPrefixes(): Unit = fixture { db, _, _ ->
        val inbox = db.syncInboxDao()
        val stale = SyncCoverageEntity(
            syncSpaceId = space, replicationLaneId = lane, actorIncarnationId = actor, receivedPrefix = 9L,
            appliedPrefix = 9L, retainedPrefix = 7L, snapshotPrefix = 8L, stableGcPrefix = 4L, processedPrefix = 9L, updatedAt = NOW,
        )
        val unaffected = stale.copy(actorIncarnationId = "other")
        inbox.upsertCoverage(stale)
        inbox.upsertCoverage(unaffected)
        for (seq in listOf(8L, 6L)) {
            inbox.insertIgnore(SyncInboxOperationEntity(
                operationId = "rejected-$seq", syncSpaceId = space, actorIncarnationId = actor,
                replicationLaneId = lane, sequence = seq, state = "REJECTED", operationJson = "{}", receivedAt = NOW,
            ))
        }
        val sql = db.openHelper.writableDatabase
        val plan = sql.query("EXPLAIN QUERY PLAN $REJECTED_COVERAGE_LIMITS").use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("detail"))) }
        }
        assertTrue(plan.toString(), plan.any { "SEARCH" in it && "index_sync_inbox_operation_syncSpaceId_state_receivedAt" in it })
        repairRejectedCoverage(sql)
        assertEquals(stale.copy(appliedPrefix = 5L, retainedPrefix = 5L), inbox.findCoverage(space, lane, actor))
        assertEquals(unaffected, inbox.findCoverage(space, lane, unaffected.actorIncarnationId))
        sql.execSQL("""CREATE TRIGGER forbid_clean_rewrite BEFORE UPDATE ON sync_coverage
            BEGIN SELECT RAISE(ABORT,'already_repaired'); END""")
        repairRejectedCoverage(sql)
    }

    /** 撤销只拒绝切点以后的操作；重复传输不覆盖首次拒绝，也不把同一操作同时计入 ACK 和拒绝。 */
    @Test fun revokedTailCommitsOnceAndNeverBecomesRetained(): Unit = fixture(owner = "owner") { db, receiver, grant ->
        val accepted = envelope(grant, 1L)
        val outside = envelope(grant, 2L)
        val cutoff = mapOf(lane to mapOf(actor to 1L))
        append(db, root(db).copy(
            objectType = SyncAuthObjectType.MEMBER_REVOKE, authSequence = 2L, targetDeviceId = author,
            revokeCutoffByActorLane = cutoff, payloadJson = "{}",
        ))
        val result = receiver.ingest(listOf(outside, accepted, outside, accepted), NOW)
        assertEquals(listOf(accepted.operationId), result.acceptedOperationIds)
        assertEquals(emptyList<String>(), result.duplicateOperationIds)
        val refusal = result.rejected.single()
        assertEquals(outside.operationId, refusal.operationId)
        assertEquals("AUTH_REVOKED", refusal.code)
        val stored = checkNotNull(db.syncInboxDao().find(outside.operationId))
        assertEquals("REJECTED", stored.state)
        assertNotNull(stored.rejectionDigest)
        assertEquals(stored.rejectionDigest, refusal.rejectionDigest)
        assertEquals(2L, result.coverage.received[lane]?.get(actor))
        assertEquals(1L, result.coverage.retained[lane]?.get(actor))
        assertEquals(listOf(outside.operationId), receiver.ingest(listOf(outside), NOW).duplicateOperationIds)
        assertEquals(listOf(accepted.operationId), db.syncInboxDao().admittedIds(listOf(outside.operationId, accepted.operationId)))
    }

    /** B 只有 A 的快照和第 11 条日志。C 需要先取基线；C 已有基线时直接拉 11。 */
    @Test fun snapshotOnlyPeerOffersTailWithoutAcknowledgingMissingHistory(): Unit = fixture { db, receiver, grant ->
        val inbox = db.syncInboxDao()
        val relay = SyncLanRelay(db, space) { mapOf(lane to "ENABLED") }
        inbox.upsertCoverage(SyncCoverageEntity(
            syncSpaceId = space, actorIncarnationId = actor, replicationLaneId = lane, receivedPrefix = 10L,
            appliedPrefix = 10L, processedPrefix = 10L, snapshotPrefix = 10L, updatedAt = NOW,
        ))
        assertNull(relay.state().coverage.retained[lane])
        val tail = envelope(grant, 11L)
        val receipt = receiver.ingest(listOf(tail, envelope(grant, 13L)), NOW)
        assertEquals(11L, receipt.coverage.received[lane]?.get(actor))
        assertNull(receipt.coverage.retained[lane])
        val target = relay.state().coverage
        assertEquals(11L, target.retained[lane]?.get(actor))
        assertEquals(10L, target.snapshot[lane]?.get(actor))
        val first = missingRanges(target.retained, emptyMap(), LAN_OPERATION_BATCH)
        assertEquals(SyncLanRelay.Reply.BaselineRequired, relay.read(first))
        val ranges = missingRanges(target.retained, target.snapshot, LAN_OPERATION_BATCH)
        val page = relay.read(ranges) as SyncLanRelay.Reply.Page
        assertEquals(listOf(tail), page.value.operations)
        assertNull(page.value.coverage.retained[lane])
        // 墓碑或字段恢复可留下少量早期来源，不能因此跨过后面的缺口。
        receiver.ingest(listOf(envelope(grant, 1L)), NOW, SyncInboxReceiver.Origin.SNAPSHOT)
        assertEquals(SyncLanRelay.Reply.BaselineRequired, relay.read(first))
        assertEquals(1L, inbox.findCoverage(space, lane, actor)?.retainedPrefix)
        val paused = SyncLanRelay(db, space) { mapOf(lane to "PAUSED") }
        assertNull(paused.state().coverage.retained[lane])
        assertNull(paused.state().coverage.snapshot[lane])
        assertTrue((paused.read(ranges) as SyncLanRelay.Reply.Page).value.operations.isEmpty())
    }

    /** 同一历史签名在主动推送、第三端取页和尾部公告上都应拒绝，不能删字段或在错误中回显地址。 */
    @Test fun signedFeedCredentialsNeverLeaveTheDevice(): Unit = verifyFeedExport(::feed)

    /** 单字段更新使用 value 存储地址，不能绕过完整来源的检查。 */
    @Test fun fieldSetUsesItsActualConfigurationKey(): Unit = verifyFeedExport(::feedField)

    /** 已持有快照之前全部原始日志时，不能把 retained 当作凭据导出检查的起点。 */
    @Test fun retainedTailIsStillCheckedBeforeAdvertisement(): Unit = verifyFeedExport(::feedField, retainHistory = true)

    /** 两种操作使用相同的接收、导出和原签名完整性断言。 */
    private fun verifyFeedExport(
        operation: (String, Long, String) -> SyncOperationEnvelope,
        retainHistory: Boolean = false,
    ): Unit = fixture { db, receiver, grant ->
        val secret = UUID.randomUUID().toString()
        val policy = mapOf(lane to "ENABLED")
        val relay = SyncLanRelay(db, space) { policy }
        val inbox = db.syncInboxDao()
        if (retainHistory) {
            val history = (1L..10L).map { envelope(grant, it) }
            val receipt = receiver.ingest(history, NOW)
            assertEquals(10L, receipt.coverage.retained[lane]?.get(actor))
            val coverage = checkNotNull(inbox.findCoverage(space, lane, actor))
            inbox.upsertCoverage(coverage.copy(snapshotPrefix = 10L))
        } else {
            inbox.upsertCoverage(SyncCoverageEntity(
                syncSpaceId = space, actorIncarnationId = actor, replicationLaneId = lane,
                snapshotPrefix = 10L, receivedPrefix = 10L, updatedAt = NOW,
            ))
        }
        val ordinary = operation(grant, 11L, "https://reader.invalid/feed?source=public")
        val restricted = operation(grant, 12L, "https://reader.invalid/feed?access_token=$secret")
        val baseline = mapOf(lane to mapOf(actor to 10L))
        val target = mapOf(lane to mapOf(actor to 12L))
        val options = SyncPushRanges.Options(space = space, policy = policy, received = baseline,
            limit = LAN_OPERATION_BATCH, acknowledged = emptySet(), target = target)
        val ranges = missingRanges(target, baseline, LAN_OPERATION_BATCH)
        assertEquals(listOf(ordinary.operationId), receiver.ingest(listOf(ordinary), NOW).acceptedOperationIds)
        assertEquals(listOf(ordinary), SyncPushRanges.collect(db, options))
        assertEquals(listOf(ordinary), (relay.read(ranges) as SyncLanRelay.Reply.Page).value.operations)
        assertEquals(11L, relay.state().coverage.retained[lane]?.get(actor))
        assertEquals(listOf(restricted.operationId), receiver.ingest(listOf(restricted), NOW).acceptedOperationIds)
        if (retainHistory) assertEquals(12L, inbox.findCoverage(space, lane, actor)?.retainedPrefix)
        requireCredentialsBlocked(secret) { SyncPushRanges.collect(db, options) }
        requireCredentialsBlocked(secret) { relay.read(ranges) }
        requireCredentialsBlocked(secret) { relay.state() }
        val stored = checkNotNull(db.syncOperationDao().findById(restricted.operationId))
        assertEquals(restricted, SyncOperationWireCodec.toWire(stored))
    }

    /** 模拟历史 FIELD_SET 消息，仍使用原始签名格式。 */
    private fun feedField(grant: String, sequence: Long, url: String): SyncOperationEnvelope {
        val payload = buildJsonObject { put("field", "url"); put("value", url) }.toString()
        return signed(SyncOperationWireCodec.fromWire(envelope(grant, sequence)).copy(
            entityType = "feed", entitySyncId = "feed", operationType = SyncMutationType.FIELD_SET.name,
            payloadJson = payload, payloadHash = SyncOperationCanonicalizer.sha256Hex(payload),
        ))
    }

    /** 使用有完整签名的历史来源，以免验签失败掩盖导出问题。 */
    private fun feed(grant: String, sequence: Long, url: String): SyncOperationEnvelope {
        val payload = buildJsonObject { put("fields", buildJsonObject { put("url", url) }) }.toString()
        return signed(SyncOperationWireCodec.fromWire(envelope(grant, sequence)).copy(
            entityType = "feed", entitySyncId = "feed", payloadJson = payload,
            payloadHash = SyncOperationCanonicalizer.sha256Hex(payload),
        ))
    }

    /** 明确检查拒绝分类及错误文案；遇到其它异常直接让测试失败。 */
    private suspend fun requireCredentialsBlocked(secret: String, action: suspend () -> Unit) {
        val failure = runCatching { action() }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        val message = checkNotNull(failure?.message)
        assertTrue(message.startsWith("CREDENTIAL_REQUIRED:"))
        assertTrue(secret !in message)
    }

    /** 压缩前缀内的普通重放无需重建待办；快照恢复仍能显式登记其原始来源。 */
    @Test fun compactedReplayDoesNotBlockNextOperation(): Unit = fixture { db, receiver, grant ->
        val old = envelope(grant, 5L)
        val next = envelope(grant, 11L)
        val inbox = db.syncInboxDao()
        inbox.upsertCoverage(SyncCoverageEntity(
            syncSpaceId = space, actorIncarnationId = actor, replicationLaneId = lane, receivedPrefix = 10L,
            appliedPrefix = 10L, retainedPrefix = 10L, processedPrefix = 10L, stableGcPrefix = 10L,
            snapshotPrefix = 10L, updatedAt = NOW,
        ))
        val receipt = receiver.ingest(listOf(old, next), NOW)
        assertEquals(listOf(old.operationId), receipt.duplicateOperationIds)
        assertEquals(listOf(next.operationId), receipt.acceptedOperationIds)
        assertNull(inbox.find(old.operationId))
        assertNull(db.syncOperationDao().findById(old.operationId))
        checkpoint(db, 11L)
        val applied = mutableListOf<String>()
        val report = projection(db).run { applied.add(it.operationId) }
        assertEquals(listOf(next.operationId), applied)
        assertEquals(applied, report.appliedOperationIds)
        assertEquals(11L, inbox.findCoverage(space, lane, actor)?.appliedPrefix)
        assertEquals(emptyList<SyncInboxOperationEntity>(), inbox.listPending(space, 1))
        val restored = receiver.ingest(listOf(old), NOW, SyncInboxReceiver.Origin.SNAPSHOT)
        assertEquals(listOf(old.operationId), restored.acceptedOperationIds)
        assertNotNull(db.syncOperationDao().findById(old.operationId))
    }

    /** 收到空记录和后续修复后才发生撤销；投影不能因兼容旧版而漏过授权切点。 */
    @Test fun revokedLegacyUpsertIsNotAnAppliedRepair(): Unit = fixture(owner = "owner") { db, receiver, grant ->
        val first = legacy(grant)
        val later = envelope(grant, 2L)
        receiver.ingest(listOf(first, later), NOW)
        assertEquals(true, db.syncOperationDao().hasLaterNonEmptyUpsert(first.operationId))
        append(db, root(db).copy(
            objectType = SyncAuthObjectType.MEMBER_REVOKE, authSequence = 2L, targetDeviceId = author,
            revokeCutoffByActorLane = emptyMap(), payloadJson = "{}",
        ))
        val result = projection(db).run { error("撤销后不能执行业务") }
        assertEquals(SyncApplyResult(emptyList(), emptyList(), emptyList()), result)
        assertEquals("REJECTED", db.syncInboxDao().findState(first.operationId))
        assertEquals("REJECTED", db.syncInboxDao().findState(later.operationId))
        assertEquals(false, db.syncOperationDao().hasLaterNonEmptyUpsert(first.operationId))
        val row = checkNotNull(db.syncInboxDao().findCoverage(space, lane, actor))
        assertEquals(0L, row.appliedPrefix)
        assertEquals(2L, row.processedPrefix)
        assertEquals(emptyList<SyncUnfinishedRollback>(), db.syncInboxDao().unfinishedRollbacks(space))
    }

    /** 即使是有后续修复的旧操作，暂停域、外部依赖和稳定证明也必须逐一满足。 */
    @Test fun legacyRepairWaitsForDependenciesAndStability(): Unit = fixture { db, receiver, grant ->
        val first = legacy(grant, """[{"actorIncarnationId":"parent","replicationLaneId":"LIBRARY","sequence":1}]""")
        val later = envelope(grant, 2L)
        val ids = listOf(first.operationId, later.operationId)
        receiver.ingest(listOf(first, later), NOW)
        val inbox = db.syncInboxDao()
        val request = SyncProjectionRequest(space = space, limit = 1)
        val head = inbox.listPendingPage(request.pageAfter(null)).single()
        assertEquals(first.operationId, head.operationId)
        assertEquals(later.operationId, inbox.listPendingPage(request.pageAfter(head)).single().operationId)
        val paused = request.copy(policy = mapOf(lane to "PAUSED"))
        assertEquals(emptyList<SyncInboxPosition>(), inbox.listPendingPage(paused.pageAfter(null)))
        assertEquals(ids, projection(db).run { error("无依赖") }.deferredOperationIds)
        inbox.upsertCoverage(SyncCoverageEntity(
            syncSpaceId = space, replicationLaneId = lane, actorIncarnationId = "parent", appliedPrefix = 1L, updatedAt = NOW,
        ))
        assertEquals(ids, projection(db).run { error("未稳定") }.deferredOperationIds)
        checkpoint(db, 2L)
        val calls = mutableListOf<String>()
        assertEquals(ids, projection(db).run { calls.add(it.operationId) }.appliedOperationIds)
        assertEquals(listOf(later.operationId), calls)
        assertEquals("STABLE_AUTHORIZED", inbox.findAuthorizationState(first.operationId))
    }

    /** 网络预拒绝与正式接收必须按 ID 互斥，顺序交换和重复非法行不影响结论。 */
    @Test fun lanPreflightPartitionsConflictingIds(): Unit = fixture { db, receiver, grant ->
        val valid = envelope(grant, 1L)
        val outside = valid.copy(syncSpaceId = "other")
        val paused = valid.copy(replicationLaneId = "AI_HISTORY")
        for (ops in listOf(listOf(valid, outside, outside), listOf(outside, valid), listOf(paused, valid, paused))) {
            val page = SyncLanOperationBatch(ops, space, mapOf(lane to "ENABLED"))
            val result = page.response(receiver.ingest(page.admitted, NOW), SyncCoverageVector())
            assertEquals(valid.operationId, result.rejected.single().operationId)
            assertEquals(emptyList<String>(), result.acceptedOperationIds)
            assertEquals(emptyList<String>(), result.duplicateOperationIds)
            assertNull(db.syncInboxDao().findState(valid.operationId))
        }
    }

    /** 各投影轮独立持有进度，授权从相同的真实 Reader 读取。 */
    private fun projection(db: AndroidDatabase) = SyncInboxProjection(
        db, SyncOperationAuthority(db, SyncValidatedAuthObjects(), keys), SyncProjectionRequest(space = space, now = NOW),
    )

    /** 保留旧版空 UPSERT 的原始签名形态。 */
    private fun legacy(grant: String, dependencies: String = "[]"): SyncOperationEnvelope {
        val payload = """{"fields":{}}"""
        return signed(SyncOperationWireCodec.fromWire(envelope(grant, 1L)).copy(
            payloadJson = payload, payloadHash = SyncOperationCanonicalizer.sha256Hex(payload), dependencyDotsJson = dependencies,
        ))
    }

    private suspend fun root(db: AndroidDatabase) = db.syncAuthLedgerDao().list(space)
        .map { SyncAuthWireCodec.decode(it.authObjectJson) }.single { it.objectType == SyncAuthObjectType.SPACE_ROOT }

    /** 写入根作者对测试前缀的真实签名证明。 */
    private suspend fun checkpoint(db: AndroidDatabase, sequence: Long) {
        append(db, root(db).copy(
            objectType = SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT, authSequence = 1L,
            payloadJson = """{"acceptedPrefixByActorLane":{"$lane":{"$actor":$sequence}}}""",
        ))
    }

    /** 账本以实际 SPACE_ROOT 签名；每个场景使用不同同步空间。 */
    private fun fixture(owner: String = author, test: suspend (AndroidDatabase, SyncInboxReceiver, String) -> Unit) =
        runBlocking(Dispatchers.IO) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val db = Room.inMemoryDatabaseBuilder(context, AndroidDatabase::class.java).build()
            val pages = SyncPagedSnapshotStore(context)
            try {
                val sql = db.openHelper.writableDatabase
                installActorAuthorTrigger(sql)
                sql.execSQL(SYNC_REJECTION_REWIND_TRIGGER)
                val payload = buildJsonObject { put("ownerPublicKeySpkiBase64", keys.publicKeySpkiBase64(owner)) }
                val root = append(db, SyncAuthProtocolObject(
                    authObjectId = "pending", syncSpaceId = space, authEpoch = 0L, authSequence = 0L,
                    objectType = SyncAuthObjectType.SPACE_ROOT, authorDeviceId = owner, ownerDeviceId = owner,
                    payloadJson = payload.toString(), payloadHash = "pending", signingDigest = "pending", authorSignature = "pending",
                ))
                val grant = if (owner == author) root else append(db, root.copy(
                    objectType = SyncAuthObjectType.MEMBER_GRANT, authSequence = 1L, targetDeviceId = author,
                    payloadJson = buildJsonObject { put("publicKeySpkiBase64", keys.publicKeySpkiBase64(author)) }.toString(),
                ))
                val authority = SyncOperationAuthority(db, SyncValidatedAuthObjects(), keys)
                test(db, SyncInboxReceiver(db, SyncVerifiedOperationDecoder(keys, pages), authority), grant.authObjectId)
            } finally {
                db.close()
                pages.database.close()
            }
        }

    /** 写入真实签名的协议对象，接收方从持久账本重新读取，而不依赖预设的成员缓存。 */
    private suspend fun append(db: AndroidDatabase, draft: SyncAuthProtocolObject): SyncAuthProtocolObject {
        val signed = SyncAuthWireCodec.sign(draft, keys)
        db.syncAuthLedgerDao().upsertAll(listOf(SyncAuthLedgerEntity(
            authObjectId = signed.authObjectId, syncSpaceId = space, authEpoch = signed.authEpoch,
            authObjectJson = SyncAuthWireCodec.encode(signed), updatedAt = NOW,
        )))
        return signed
    }

    /** 同一 Dot 修改实体身份后重新计算承诺，覆盖真实签名冲突而不是格式错误。 */
    private fun envelope(grant: String, sequence: Long, id: String = "group"): SyncOperationEnvelope {
        val payload = """{"fields":{"name":"group"}}"""
        val operation = SyncOperationEntity(
            operationId = SyncOperationCanonicalizer.operationId(space, SyncOperationDot(actor, lane, sequence)), syncSpaceId = space,
            authorDeviceId = author, actorIncarnationId = actor, replicationLaneId = lane, sequence = sequence,
            logicalClock = sequence, causalContextJson = "{}", dependencyDotsJson = "[]", entityType = "group",
            entitySyncId = id, entityGeneration = 0, operationType = "UPSERT", payloadSchemaVersion = 1,
            payloadJson = payload, schemaVersion = 1, authGrantId = grant, authEpoch = 0L, createdWallClock = NOW,
            payloadHash = SyncOperationCanonicalizer.sha256Hex(payload), signingDigest = "pending",
            buildStatus = SyncOperationBuildStatus.SIGNED.name, createdAt = NOW, updatedAt = NOW,
        )
        return signed(operation)
    }

    /** 重新签署所有变更字段，防止在意外的验签分支上通过测试。 */
    private fun signed(operation: SyncOperationEntity): SyncOperationEnvelope {
        return SyncOperationWireCodec.toWire(operation.copy(
            signingDigest = SyncOperationCanonicalizer.signingDigest(operation),
            authorSignature = keys.signBase64(author, SyncOperationCanonicalizer.signingMaterial(operation).toByteArray()),
        ))
    }

    private companion object {
        /** 固定测试时钟，重放同一操作时只允许改变接收时间。 */
        const val NOW = 1_000L
    }
}
