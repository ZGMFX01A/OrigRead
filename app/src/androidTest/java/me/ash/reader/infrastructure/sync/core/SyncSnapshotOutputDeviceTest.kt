package me.ash.reader.infrastructure.sync.core

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 正式分页输出的批次边界不应改变历史记录排序、UTF-8 字节或来源完整性。 */
class SyncSnapshotOutputDeviceTest {
    private val bundle = UUID.randomUUID().toString()
    private val lane = SyncReplicationLane.LIBRARY.wireName

    /** 与逐条规范序列化比较全部输出。跨越一个以上批次，同时覆盖大单元格和不同记录类型。 */
    @Test fun canonicalOutputMatchesOriginalRecords() = withCapture { store ->
        val groups = (0 until GROUPS).map { index -> group(index.toString(), "中文\u0000📰$index") }
        val large = group("long", "📰中文".repeat(LARGE_TEXT_REPEATS))
        val proof = field()
        val records = (groups + large + proof).sortedWith(compareBy(SyncSnapshotRecord::kind, SyncSnapshotRecord::key))
        for (record in records.asReversed()) store.writeRecord(bundle, lane, record)
        // 初版冻结记录保留紧凑 JSON 的字段顺序，不能原样透传成规范页。
        store.database.execSQL("UPDATE sync_paged_snapshot_record SET record_json=? WHERE snapshot_bundle_id=? AND record_key=?",
            arrayOf(Json.encodeToString(large), bundle, large.key))
        store.writeRecord(bundle, "AUTH", genesis())
        val expected = records.iterator()
        store.writeCanonicalRecords(bundle, lane) { wire ->
            val row = expected.next()
            assertEquals(SyncOperationCanonicalizer.canonicalJson(Json.encodeToString(row)), wire.joinToString(""))
        }
        assertTrue(!expected.hasNext())
    }

    /** 已建立的来源链接断裂不能变成无来源的成功输出。 */
    @Test fun danglingSourceCannotBeReissued() = withCapture { store ->
        val row = field()
        store.writeRecord(bundle, lane, row)
        store.database.execSQL("INSERT INTO sync_snapshot_source_link VALUES(?,?,?,?)",
            arrayOf(bundle, lane, row.key, "missing-source"))
        val failure = assertThrows(IllegalStateException::class.java) {
            store.writeCanonicalRecords(bundle, lane) { it.joinToString("") }
        }
        assertTrue(failure.message.orEmpty().contains("field source is missing"))
    }

    /** 第一条写完后删除共用的真实来源。即使下一条已预取，整轮也不能进入签名步骤。 */
    @Test fun changedSourceInvalidatesInFlightOutput() = withCapture { store ->
        val source = """{"operationId":"source"}"""
        val key = SyncOperationCanonicalizer.sha256Hex(source)
        store.database.execSQL("INSERT INTO sync_snapshot_source VALUES(?,?)", arrayOf(key, source))
        for (id in listOf("a", "b")) {
            val row = field(id)
            store.writeRecord(bundle, lane, row)
            store.database.execSQL("INSERT INTO sync_snapshot_source_link VALUES(?,?,?,?)",
                arrayOf(bundle, lane, row.key, key))
        }
        var first = true
        val failure = assertThrows(IllegalStateException::class.java) {
            store.writeCanonicalRecords(bundle, lane) { wire ->
                assertTrue(wire.joinToString("").contains(source))
                if (first) store.database.execSQL("DELETE FROM sync_snapshot_source WHERE source_key=?", arrayOf(key))
                first = false
            }
        }
        assertTrue(failure.message.orEmpty().contains("index changed"))
    }

    /** 事务内使用真实索引，结束后回滚当前用例的所有记录与预算。 */
    private fun withCapture(test: (SyncPagedSnapshotStore) -> Unit) {
        val store = SyncPagedSnapshotStore(InstrumentationRegistry.getInstrumentation().targetContext)
        store.database.beginTransaction()
        try {
            store.beginCapture(SyncPagedSnapshotStore.Capture(bundle, bundle, System.currentTimeMillis()))
            test(store)
        } finally {
            store.database.endTransaction()
            store.database.close()
        }
    }

    private fun group(id: String, name: String): SyncSnapshotRecord {
        val value = buildJsonObject {
            put("entityType", "group"); put("entitySyncId", id); put("generation", 0L)
            put("fields", buildJsonObject { put("name", name) })
        }
        return SyncSnapshotRecord("ENTITY", SyncSnapshotRecordCodec.key("ENTITY", value), value)
    }

    /** 同域真实基线字段，令 kind 改变时记录键继续按正确顺序寻址。 */
    private fun field(id: String = "0"): SyncSnapshotRecord {
        val value = buildJsonObject {
            put("entityType", "group"); put("entitySyncId", id); put("entityGeneration", 0L)
            put("fieldId", "name"); put("valueJson", Json.encodeToString("中文\u0000📰0"))
            put("versionToken", SyncVersionToken.genesis(SyncVersionToken.Genesis(bundle, lane), id, "name"))
        }
        return SyncSnapshotRecord("FIELD_VERSION", SyncSnapshotRecordCodec.key("FIELD_VERSION", value), value)
    }

    private fun genesis(): SyncSnapshotRecord {
        val value = buildJsonObject { put("genesisBaselineId", bundle) }
        return SyncSnapshotRecord("GENESIS", SyncSnapshotRecordCodec.key("GENESIS", value), value)
    }

    private companion object {
        /** 跨多个 128 行输出批次。 */
        const val GROUPS = 257
        /** 每项 UTF-8 占 10 字节，总长度超过常见的 2 MiB CursorWindow。 */
        const val LARGE_TEXT_REPEATS = 220_000
    }
}
