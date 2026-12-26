package me.ash.reader.infrastructure.sync.core

import android.database.sqlite.SQLiteConstraintException
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Base64
import java.util.UUID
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

    /** 单页仅用于索引测试；页摘要、业务身份、字段证据和持久化入口均使用正式实现。 */
    private fun receive(records: List<SyncSnapshotRecord>): SyncPagedSnapshotManifest {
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
            put("versionToken", SyncVersionToken.genesis(genesisBaselineId = bundle, replicationLaneId = lane,
                entitySyncId = index.toString(), fieldId = "name"))
        }
        return SyncSnapshotRecord("FIELD_VERSION", SyncSnapshotRecordCodec.key("FIELD_VERSION", value), value)
    }

    /** 按同一根和域读取真实的接收游标。 */
    private fun cursor(manifest: SyncPagedSnapshotManifest) =
        SyncSnapshotBatchProgress(store.database).cursor(bundle, "index:v2:${manifest.rootHash}:$lane")

    /** 只回收本次独立的接收数据，包括故意制造的派生冲突。 */
    @After fun cleanup() {
        val database = store.database
        try {
            SyncSnapshotContentCleanup.content(database, bundle)
            database.delete("sync_snapshot_field_index", "snapshot_bundle_id=?", arrayOf(bundle))
            database.delete("sync_snapshot_batch_progress", "job_id=?", arrayOf(bundle))
            database.delete("sync_paged_snapshot", "snapshot_bundle_id=?", arrayOf(bundle))
            database.delete("sync_snapshot_revision", "bundle_id=?", arrayOf(bundle))
            store.lifecycle.completed(bundle)
            database.delete("sync_snapshot_resource_usage", "bundle=?", arrayOf(bundle))
            database.delete("sync_snapshot_resource_usage_version", "bundle=?", arrayOf(bundle))
        } finally {
            database.close()
        }
    }

    private companion object {
        /** 对齐接收端的记录提交边界，单个批次跨越多条 SQLite 语句。 */
        const val BATCH = 256
    }
}
