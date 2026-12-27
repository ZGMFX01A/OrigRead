package me.ash.reader.infrastructure.sync.core

import android.database.sqlite.SQLiteConstraintException
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** 用真实页库从接收入口检查重复键、SQL 拆分、回滚和断点重入。 */
class SyncSnapshotReceivedIndexDeviceTest {
    private val store = SyncPagedSnapshotStore(InstrumentationRegistry.getInstrumentation().targetContext)
    private val bundle = UUID.randomUUID().toString()
    private val promoted = "variant:$bundle"
    private val lane = "LIBRARY"
    private val filter = SyncPagedSnapshotStore.RecordFilter(bundle, lane)

    /** 同一批中重复提交相同实体也必须失败，不允许整批去重后推进断点。 */
    @Test fun duplicateWithinBatch() {
        val manifest = receive(listOf(entity(0), entity(0)))
        val failure = assertThrows(IllegalStateException::class.java) { store.indexReceived(manifest) }
        assertEquals("SNAPSHOT_CORRUPTED: duplicate Snapshot business record", failure.message)
        assertNull(cursor(manifest))
        assertEquals(0, store.records(filter).count())
    }

    /** 已提交的同键异值不能被下一批覆盖；失败批次中排在冲突之前的记录也不保留。 */
    @Test fun conflictingCommittedKey() {
        val first = List(BATCH) { entity(it) }
        val manifest = receive(first + field(0) + entity(0, "changed"))
        val failure = assertThrows(IllegalStateException::class.java) { store.indexReceived(manifest) }
        assertEquals("SNAPSHOT_CORRUPTED: conflicting Snapshot record key", failure.message)
        assertEquals(BATCH.toString(), cursor(manifest))
        assertEquals(first.toSet(), store.records(filter).toSet())
    }

    /** 最后一段字段 SQL 遇到约束冲突，之前各段和主表一起回滚；清除冲突后只续收第二批。 */
    @Test fun failedDerivedWriteResumesAtPreviousBatch() {
        val fields = List(BATCH, ::field)
        val manifest = receive(List(BATCH) { entity(it) } + fields)
        val conflict = store.prepareRecord(bundle, lane, fields.last())
        store.derived.write(conflict.facts)
        assertThrows(SQLiteConstraintException::class.java) { store.indexReceived(manifest) }
        assertEquals(BATCH.toString(), cursor(manifest))
        assertEquals(BATCH, store.records(filter).count())
        assertEquals(1, store.database.delete("sync_snapshot_field_index", "snapshot_bundle_id=?", arrayOf(bundle)))
        store.indexReceived(manifest)
        assertEquals(manifest.lanes.single().recordCount.toString(), cursor(manifest))
        assertEquals(fields.toSet(), store.records(filter.copy(kind = "FIELD_VERSION")).toSet())
        assertEquals(fields.map { it.key }.toSet(), store.derived.fields(filter).map { it.key }.toSet())
    }

    /** 无来源的日志 Dot 仍须核对稳定前缀；缺索引不能误当成 Genesis，真实候选也必须全部保留。 */
    @Test fun sourceEvidenceExcludesOnlyUnlinkedGenesis() {
        val genesis = field(0)
        val draft = field(1)
        val value = buildJsonObject {
            draft.value.forEach { (name, item) -> put(name, item) }
            put("versionToken", SyncVersionToken.operation("peer", lane, 1L))
            put("logicalClock", 1L)
            put("causalContextJson", """{"schemaVersion":1,"lanes":[]}""")
        }
        val dot = SyncSnapshotRecord("FIELD_VERSION", SyncSnapshotRecordCodec.key("FIELD_VERSION", value), value)
        val manifest = receive(listOf(entity(0), entity(1), genesis, dot))
        store.verifyAndPublish(manifest, System.currentTimeMillis())
        val fields = filter.copy(kind = "FIELD_VERSION")
        assertEquals(setOf(genesis.key, dot.key), store.derived.fields(fields).map { it.key }.toSet())
        val row = store.evidenceFields(fields).single()
        assertEquals(dot.key, row.metadata.key)
        assertNull(row.source)
        store.database.delete("sync_snapshot_field_index", "snapshot_bundle_id=? AND record_key=?", arrayOf(bundle, genesis.key))
        val error = assertThrows(IllegalStateException::class.java) { store.evidenceFields(fields).toList() }
        assertEquals("SNAPSHOT_CORRUPTED: field causal index is missing", error.message)
    }

    /** 核心范围或另一个作者的清单不能替代本次完整范围；只认真实新增页，不认重复请求。 */
    @Test fun promotedViewSharesOnlyVerifiedBytes() {
        val now = System.currentTimeMillis()
        val working = receive(listOf(entity(0), field(0)))
        store.verifyAndPublish(working, now)
        val draft = working.copy(snapshotBundleId = promoted, snapshotClass = "GC_BASELINE", authStabilityCheckpoint = "proof")
        val target = draft.copy(rootHash = SyncPagedSnapshotWire.rootHash(draft))
        val journal = SyncPagedSnapshotJournal(store)
        journal.begin(SyncPagedSnapshotJournal.Receive(target, bundle, now))
        val start = checkNotNull(journal.promotion(working, promoted))
        assertEquals(0L, start.pages)
        assertNull(journal.promotion(working.copy(authorDeviceId = "other"), promoted))
        assertNull(journal.promotion(working.copy(lanes = emptyList()), promoted))
        SyncSnapshotVariantPages(store).populate(target)
        val copied = checkNotNull(journal.promotion(working, promoted))
        // 即使握手前已经收到全部页，真实入站信号也只允许消费一次。
        assertEquals(true, journal.advanced(copied, copied))
        assertEquals(true, journal.advanced(start, copied))
        assertEquals(listOf(0), store.pageStatus(target).receivedPages.getValue(lane))
        assertEquals("RECEIVING", store.find(promoted)?.state)
        assertEquals(0, store.records(filter.copy(bundleId = promoted)).count())
        SyncSnapshotVariantPages(store).populate(target)
        journal.begin(SyncPagedSnapshotJournal.Receive(target, bundle, now + 1L))
        assertEquals(false, journal.advanced(copied, checkNotNull(journal.promotion(working, promoted))))
        store.verifyAndPublish(target, now)
        assertEquals(store.records(filter).toList(), store.records(filter.copy(bundleId = promoted)).toList())
    }

    /** 设备只协商了 CORE，本机没有原始 FULL 的页面，晋升仍可复用带策略后缀的真实视图。 */
    @Test fun scopedSourceUsesItsActualWorkingPages() {
        val now = System.currentTimeMillis()
        val incoming = receive(listOf(entity(0), field(0)))
        val base = incoming.copy(snapshotBundleId = SyncSnapshotWireCodec.scopedSnapshotBundleId(bundle, incoming.policyHash))
        val scope = base.copy(rootHash = SyncPagedSnapshotWire.rootHash(base))
        store.beginReceive(scope, now)
        store.lifecycle.reserve(scope, bundle, now)
        store.writePage(SyncSnapshotPageWrite(snapshotBundleId = scope.snapshotBundleId, lane = lane,
            index = 0, bytes = store.readPage(bundle, lane, 0)))
        try {
            store.verifyAndPublish(scope, now)
            val draft = scope.copy(snapshotBundleId = promoted, snapshotClass = "GC_BASELINE", authStabilityCheckpoint = "proof")
            val target = draft.copy(rootHash = SyncPagedSnapshotWire.rootHash(draft))
            SyncPagedSnapshotJournal(store).begin(SyncPagedSnapshotJournal.Receive(target, bundle, now))
            SyncSnapshotVariantPages(store).populate(target)
            assertEquals(listOf(0), store.pageStatus(target).receivedPages.getValue(lane))
        } finally {
            cleanupBundle(scope.snapshotBundleId)
        }
    }

    /** 字节已损坏时，不能只凭来源元数据中的摘要给新清单补页。 */
    @Test fun damagedSourceNeverAcknowledgesVariantPage() {
        val now = System.currentTimeMillis()
        val working = receive(listOf(entity(0), field(0)))
        store.verifyAndPublish(working, now)
        store.database.execSQL("UPDATE sync_paged_snapshot_page SET bytes=? WHERE snapshot_bundle_id=?",
            arrayOf(byteArrayOf(0), bundle))
        val target = working.copy(snapshotBundleId = promoted)
        SyncPagedSnapshotJournal(store).begin(SyncPagedSnapshotJournal.Receive(target, bundle, now))
        assertThrows(IllegalStateException::class.java) { SyncSnapshotVariantPages(store).populate(target) }
        assertEquals(emptyList<Int>(), store.pageStatus(target).receivedPages.getValue(lane))
    }

    /** WORKING 先请求时兄弟包还在接收，只有后续缺页检查才能看见先完成的晋升包。 */
    @Test fun workingCanResumeFromAnEarlierVerifiedPromotion() = runBlocking {
        val (working, variant) = articleViews()
        val pages = SyncSnapshotVariantPages(store)
        val lane = working.lanes.single()
        assertEquals(1, store.database.delete("sync_paged_snapshot_page", "snapshot_bundle_id=?", arrayOf(bundle)))
        assertNull(pages.readArticle(working, lane, 0))
        store.publishReceived(variant, variant.capturedAt)
        assertNull(pages.readArticle(working.copy(crossDbCutId = "different"), lane, 0))
        assertNull(pages.readArticle(working.copy(authorDeviceId = "other"), lane, 0))
        assertEquals(false, store.hasVerifiedPage(working, ARTICLES, 0))
        val page = checkNotNull(pages.readArticle(working, lane, 0))
        assertEquals(false, store.hasVerifiedPage(working, ARTICLES, 0))
        store.receivePage(working, page)
        assertEquals(true, store.hasVerifiedPage(working, ARTICLES, 0))
        assertEquals("RECEIVING", store.find(bundle)?.state)
        store.publishReceived(working, working.capturedAt)
        assertEquals("VERIFIED", store.find(bundle)?.state)
    }

    /** 目标页损坏不能用同源包掩盖；持久化冲突应继续走原有的显式错误。 */
    @Test fun siblingNeverRepairsAnAlreadyAcknowledgedDamagedPage() = runBlocking {
        val (working, variant) = articleViews()
        store.publishReceived(variant, variant.capturedAt)
        store.database.execSQL("UPDATE sync_paged_snapshot_page SET bytes=? WHERE snapshot_bundle_id=?",
            arrayOf(byteArrayOf(0), bundle))
        assertNull(SyncSnapshotVariantPages(store).readArticle(working, working.lanes.single(), 0))
        val failure = assertThrows(IllegalArgumentException::class.java) { store.hasVerifiedPage(working, ARTICLES, 0) }
        assertEquals("SNAPSHOT_CORRUPTED: persisted Snapshot page differs from signed index", failure.message)
    }

    /** 验证后已结清预约的缺页仍走正式收页入口，授权在读取后撤回时不能写入或发布。 */
    @Test fun missingDeliveredPageRechecksPermissionAndReservesSpace() = runBlocking {
        val (working, variant) = articleViews()
        store.publishReceived(working, working.capturedAt)
        store.publishReceived(variant, variant.capturedAt)
        store.lifecycle.completed(bundle)
        assertEquals(1, store.database.delete("sync_paged_snapshot_page", "snapshot_bundle_id=?", arrayOf(bundle)))
        val offline = okhttp3.OkHttpClient.Builder().addInterceptor { error("不应发出网络请求") }.build()
        val session = AndroidSyncHttpEndpointSession(client = offline, baseUrl = "http://127.0.0.1",
            syncSpaceId = bundle, deviceId = bundle)
        var checks = 0
        val options = SyncPagedSnapshotTransfer.Options(working, session, {
            checks++
            // 会话开始和请求前两次允许，取回页面之后已暂停。
            if (checks > PRE_READ_CHECKS) error("LANE_POLICY_BLOCKED")
        }, working.capturedAt)
        val transfer = SyncPagedSnapshotTransfer(store)
        val failure = runCatching { transfer.receive(options) }.exceptionOrNull()
        assertEquals("LANE_POLICY_BLOCKED", failure?.message)
        assertEquals(false, store.hasVerifiedPage(working, ARTICLES, 0))
        transfer.receive(options.copy(authorize = { checks++ }))
        assertEquals(true, store.hasVerifiedPage(working, ARTICLES, 0))
        assertEquals(true, store.reusable(working))
        session.close()
    }

    /** 同源晋升可复用已验证的文章域，但目标的回执和页摘要必须独立成立。 */
    @Test fun matchesEveryArticlePageBeforePublishingCopiedRows() = runBlocking {
        val (source, target) = articleViews()
        store.publishReceived(source, source.capturedAt)
        store.publishReceived(target, target.capturedAt)
        val phase = "index:copy:v2:$bundle:$ARTICLES"
        val progress = SyncSnapshotBatchProgress(store.database)
        checkNotNull(progress.cursor(promoted, phase))
        assertEquals(target.lanes.single().recordCount.toString(), progress.cursor(promoted, "index:v2:${target.rootHash}:$ARTICLES"))
        assertEquals(store.records(SyncPagedSnapshotStore.RecordFilter(bundle, ARTICLES)).toList(),
            store.records(SyncPagedSnapshotStore.RecordFilter(promoted, ARTICLES)).toList())
        assertEquals("VERIFIED", store.find(promoted)?.state)
        assertUsage()
    }

    /** 旧版复制中断留下的错误预约须在打开时修正，不能让它妨碍新任务预约。 */
    @Test fun restoresLegacyReservationOnOpen() = runBlocking {
        val (source, target) = articleViews()
        store.publishReceived(source, source.capturedAt)
        store.publishReceived(target, target.capturedAt)
        val db = store.database
        db.execSQL("UPDATE sync_snapshot_resource_usage SET bytes=-1 WHERE bundle=?", arrayOf(promoted))
        db.execSQL("UPDATE sync_snapshot_resource_usage_version SET version=2 WHERE bundle=?", arrayOf(promoted))
        SyncSnapshotResourceBudget(db)
        assertUsage()
    }

    /** 复制的后一批失败时不承认任何行号；丢失源后靠本包已经持久化的原始页面完成重建。 */
    @Test fun interruptedCopyNeverMixesLogicalKeysAndWirePositions() = runBlocking {
        val (source, target) = articleViews()
        store.publishReceived(source, source.capturedAt)
        val db = store.database
        db.execSQL("""CREATE TEMP TRIGGER stop_copy BEFORE INSERT ON sync_snapshot_batch_progress
            WHEN NEW.phase LIKE 'index:copy:%' AND EXISTS (SELECT 1 FROM sync_snapshot_batch_progress
              WHERE job_id=NEW.job_id AND phase=NEW.phase) BEGIN SELECT RAISE(ABORT,'stop-copy'); END""")
        val error = runCatching { store.publishReceived(target, target.capturedAt) }.exceptionOrNull()
        check(error is SQLiteConstraintException && error.message.orEmpty().contains("stop-copy")) { error.toString() }
        db.execSQL("DROP TRIGGER stop_copy")
        assertEquals("INDEXING", store.find(promoted)?.state)
        assertNull(SyncSnapshotBatchProgress(db).cursor(promoted, "index:v2:${target.rootHash}:$ARTICLES"))
        val rows = SyncPagedSnapshotStore.RecordFilter(promoted, ARTICLES)
        assertEquals(BATCH, store.records(rows).count())
        assertUsage()
        cleanupBundle(bundle)
        store.publishReceived(target, target.capturedAt)
        assertEquals(BATCH + 1, store.records(rows).count())
        assertEquals("VERIFIED", store.find(promoted)?.state)
        assertUsage()
    }

    /** 来源索引一旦发生变动，目标应重新从已校验的页面解码，不能复制半份旧索引。 */
    @Test fun modifiedSourceIsNotACopyProof() = runBlocking {
        val (source, target) = articleViews()
        store.publishReceived(source, source.capturedAt)
        store.database.delete("sync_paged_snapshot_record", "snapshot_bundle_id=?", arrayOf(bundle))
        store.publishReceived(target, target.capturedAt)
        assertNull(SyncSnapshotBatchProgress(store.database).cursor(promoted, "index:copy:v2:$bundle:$ARTICLES"))
        assertEquals(BATCH + 1, store.records(SyncPagedSnapshotStore.RecordFilter(promoted, ARTICLES)).count())
    }

    /** 重算页、原记录和三张派生表的实际字节。回滚重算，避免测试替恢复路径修正累计值。 */
    private fun assertUsage() {
        val db = store.database
        fun bytes() = db.rawQuery("SELECT bytes FROM sync_snapshot_resource_usage WHERE bundle=?", arrayOf(promoted))
            .use { check(it.moveToFirst()); it.getLong(0) }
        val actual = bytes()
        db.beginTransaction()
        try {
            db.delete("sync_snapshot_resource_usage_version", "bundle=?", arrayOf(promoted))
            SyncSnapshotResourceUsage.initialize(db, promoted)
            assertEquals(bytes(), actual)
        } finally {
            db.endTransaction()
        }
    }

    /** 文章的 Feed 关系同时生成实体索引、父边和字段承诺，保证计量覆盖全部派生表。 */
    private fun articleRecords(id: Int): List<SyncSnapshotRecord> {
        val entity = buildJsonObject {
            put("entityType", "article"); put("entitySyncId", id.toString()); put("generation", 1)
            put("fields", buildJsonObject { put("feedSyncId", "订阅源") })
        }
        val field = buildJsonObject {
            put("entityType", "article"); put("entitySyncId", id.toString()); put("entityGeneration", 1)
            put("fieldId", "feedSyncId"); put("valueJson", JsonPrimitive("订阅源").toString())
            put("versionToken", SyncVersionToken.genesis(SyncVersionToken.Genesis(bundle, ARTICLES),
                entitySyncId = id.toString(), fieldId = "feedSyncId"))
        }
        return listOf(SyncSnapshotRecord("ENTITY", SyncSnapshotRecordCodec.key("ENTITY", entity), entity),
            SyncSnapshotRecord("FIELD_VERSION", SyncSnapshotRecordCodec.key("FIELD_VERSION", field), field))
    }

    /** 规范记录跨过 SQL 批边界，两个独立接收身份使用同一份真实页。 */
    private fun articleViews(): Pair<SyncPagedSnapshotManifest, SyncPagedSnapshotManifest> {
        val value = buildJsonObject { put("genesisBaselineId", bundle) }
        val records = List(BATCH / 2, ::articleRecords).flatten() +
            SyncSnapshotRecord("GENESIS", SyncSnapshotRecordCodec.key("GENESIS", value), value)
        val source = receive(records, ARTICLES)
        val draft = source.copy(snapshotBundleId = promoted, snapshotClass = "GC_BASELINE", authStabilityCheckpoint = "proof")
        val target = draft.copy(rootHash = SyncPagedSnapshotWire.rootHash(draft))
        val now = System.currentTimeMillis()
        store.lifecycle.reserve(target, bundle, now)
        store.beginReceive(target, now)
        store.writePage(SyncSnapshotPageWrite(promoted, ARTICLES, 0, store.readPage(bundle, ARTICLES, 0)))
        return source to target
    }

    /** 单页仅用于索引测试；页摘要、业务身份、字段证据和持久化入口均使用正式实现。 */
    private fun receive(records: List<SyncSnapshotRecord>, lane: String = this.lane): SyncPagedSnapshotManifest {
        val bytes = records.joinToString("\n", postfix = "\n") { Json.encodeToString(it) }.toByteArray()
        val pages = SyncSnapshotLanePages(replicationLaneId = lane, frontierJson = "{}",
            pageHashes = listOf(SyncPagedSnapshotWire.hashBytes(bytes)), recordCount = records.size.toLong())
        val base = SyncPagedSnapshotManifest(
            formatVersion = PAGED_SNAPSHOT_FORMAT, snapshotBundleId = bundle, sourceSnapshotBundleId = bundle,
            syncSpaceId = bundle, snapshotClass = "WORKING", genesisBaselineId = bundle, crossDbCutId = bundle,
            policyHash = bundle, capturedAt = 0L, lanes = listOf(pages), coverage = emptyMap(),
            requiredCoreShardIds = emptyList(), authStabilityCheckpoint = null, coverageCommitment = null,
            authorDeviceId = bundle, rootHash = "", authorSignature = "",
        )
        val manifest = base.copy(rootHash = SyncPagedSnapshotWire.rootHash(base))
        val now = System.currentTimeMillis()
        store.lifecycle.reserve(manifest, bundle, now)
        store.beginReceive(manifest, now)
        store.receivePage(manifest, SyncSnapshotBytePage(lane, 0, Base64.getEncoder().encodeToString(bytes)))
        return manifest
    }

    /** 每个实体只带一个 name 字段，便于把实体和对应候选分在相邻两个提交中。 */
    private fun entity(index: Int, name: String = "组$index"): SyncSnapshotRecord {
        val value = buildJsonObject {
            put("entityType", "group")
            put("entitySyncId", index.toString())
            put("generation", 1)
            put("fields", buildJsonObject { put("name", name) })
        }
        return SyncSnapshotRecord("ENTITY", SyncSnapshotRecordCodec.key("ENTITY", value), value)
    }

    /** 使用真实 Genesis 身份和中文字段值，覆盖可空因果列的批量绑定。 */
    private fun field(index: Int): SyncSnapshotRecord {
        val value = buildJsonObject {
            put("entityType", "group")
            put("entitySyncId", index.toString())
            put("entityGeneration", 1)
            put("fieldId", "name")
            put("valueJson", JsonPrimitive("组$index").toString())
            put("versionToken", SyncVersionToken.genesis(SyncVersionToken.Genesis(bundle, lane),
                entitySyncId = index.toString(), fieldId = "name"))
        }
        return SyncSnapshotRecord("FIELD_VERSION", SyncSnapshotRecordCodec.key("FIELD_VERSION", value), value)
    }

    /** 按同一根和域读取真实的接收游标。 */
    private fun cursor(manifest: SyncPagedSnapshotManifest) =
        SyncSnapshotBatchProgress(store.database).cursor(bundle, "index:v2:${manifest.rootHash}:$lane")

    /** 只回收本次独立的接收数据，包括故意制造的派生冲突。 */
    @After fun cleanup() {
        try {
            for (id in listOf(bundle, promoted)) cleanupBundle(id)
        } finally {
            store.database.close()
        }
    }

    /** 同时清理接收身份、变体预约及测试租约。 */
    private fun cleanupBundle(bundle: String) {
        val database = store.database
        database.delete("sync_paged_snapshot_receive_journal", "snapshot_bundle_id=?", arrayOf(bundle))
        database.delete("sync_snapshot_lease", "bundle_id=?", arrayOf(bundle))
        SyncSnapshotContentCleanup.content(database, bundle)
        database.delete("sync_snapshot_field_index", "snapshot_bundle_id=?", arrayOf(bundle))
        database.delete("sync_snapshot_batch_progress", "job_id=?", arrayOf(bundle))
        database.delete("sync_paged_snapshot", "snapshot_bundle_id=?", arrayOf(bundle))
        database.delete("sync_snapshot_revision", "bundle_id=?", arrayOf(bundle))
        store.lifecycle.completed(bundle)
        database.delete("sync_snapshot_resource_usage", "bundle=?", arrayOf(bundle))
        database.delete("sync_snapshot_resource_usage_version", "bundle=?", arrayOf(bundle))
    }

    private companion object {
        /** 主动接收在开始及每页读取前各检查一次授权。 */
        const val PRE_READ_CHECKS = 2
        /** CORE 与 FULL 共享的文章域，两个视图各自保有一套原始页和索引。 */
        const val ARTICLES = "ARTICLE_STATE"
        /** 对齐接收端的记录提交边界，单个批次跨越多条 SQLite 语句。 */
        const val BATCH = 256
    }
}
