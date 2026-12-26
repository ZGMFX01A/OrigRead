package me.ash.reader.infrastructure.sync.core

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

/** 在真实 Android SQLite 上验证批量复制、跨页裁决和断点重入。 */
class SyncSnapshotCandidateCopyTest {
    private val lane = "LIBRARY"
    private val space = UUID.randomUUID().toString()
    private val index = SyncPagedRecoveryIndex("local:$space", "remote:$space", "merge:$space", listOf(lane))

    /** 旧代次与同代删除均不带入候选，跨预取页的多候选仍按完整因果集合裁决。 */
    @Test fun mergeAndResume() {
        val store = SyncPagedSnapshotStore(InstrumentationRegistry.getInstrumentation().targetContext)
        val bundles = listOf(index.localId, index.targetId, index.workId)
        try {
            for (id in bundles) store.beginCapture(SyncPagedSnapshotStore.Capture(id, space, System.currentTimeMillis()))
            store.database.beginTransaction()
            try {
                writeFixture(store)
                store.database.setTransactionSuccessful()
            } finally { store.database.endTransaction() }
            val fields = SyncSnapshotFieldIndex(store, SyncPagedFieldResolver(store))
            val merger = SyncPagedRecoveryEntities(store, fields)
            merger.merge(index)
            merger.merge(index)
            val filter = SyncPagedSnapshotStore.RecordFilter(index.workId, lane)
            assertEquals(CANDIDATES + 1, store.records(filter.copy(kind = "FIELD_VERSION")).count())
            val winners = fields.winners(filter.copy(kind = "FIELD_VERSION")).toList()
            assertEquals(2, winners.size)
            val entities = store.records(filter.copy(kind = "ENTITY")).associateBy { it.value.getValue("entitySyncId").jsonPrimitive.content }
            assertEquals(setOf("changed", "recreated"), entities.keys)
            assertEquals(JsonPrimitive("new"), entities.getValue("recreated").value.getValue("fields").jsonObject["name"])
            assertEquals(1, store.records(filter.copy(kind = "TOMBSTONE")).count())
        } finally {
            bundles.forEach(store::discardCapture)
            store.database.close()
        }
    }

    /** 使用真实规范的记录键和 Genesis token，不修改接收索引或裁决结果。 */
    private fun writeFixture(store: SyncPagedSnapshotStore) {
        val local = listOf(Group("deleted", 1, "deleted"), Group("recreated", 1, "old"), Group("changed", 1, "previous"))
        for (item in local) writeGroup(store, index.localId, item)
        writeGroup(store, index.targetId, Group("recreated", 2, "new"))
        writeGroup(store, index.targetId, Group("changed", 1, "current"))
        repeat(CANDIDATES - 2) { writeField(store, Group("changed", 1, "history-$it"), "source-$it") }
        val tombstone = buildJsonObject {
            put("entityType", "group"); put("entitySyncId", "deleted"); put("generation", 1)
            put("deletedAt", 1); put("versionToken", SyncVersionToken.genesis(SyncVersionToken.Genesis(index.targetId, lane), "deleted", "name"))
        }
        store.writeRecord(index.targetId, lane, record("TOMBSTONE", tombstone))
    }

    private data class Group(val id: String, val generation: Long, val name: String)

    /** 同一逻辑身份在两个固定输入中可有不同代次。 */
    private fun writeGroup(store: SyncPagedSnapshotStore, bundle: String, group: Group) {
        val value = buildJsonObject {
            put("entityType", "group"); put("entitySyncId", group.id); put("generation", group.generation)
            put("fields", buildJsonObject { put("name", group.name) })
        }
        store.writeRecord(bundle, lane, record("ENTITY", value))
        writeField(store, group, bundle)
    }

    /** 额外历史归入目标快照，基线身份不依赖物理存储位置。 */
    private fun writeField(store: SyncPagedSnapshotStore, group: Group, baseline: String) {
        val fields = buildJsonObject {
            put("entityType", "group"); put("entitySyncId", group.id); put("entityGeneration", group.generation)
            put("fieldId", "name"); put("valueJson", JsonPrimitive(group.name).toString())
            put("versionToken", SyncVersionToken.genesis(SyncVersionToken.Genesis(baseline, lane), group.id, "name"))
        }
        val source = if (baseline == index.localId) index.localId else index.targetId
        store.writeRecord(source, lane, record("FIELD_VERSION", fields))
    }

    private fun record(kind: String, value: JsonObject) = SyncSnapshotRecord(kind, SyncSnapshotRecordCodec.key(kind, value), value)

    private companion object {
        /** 使同一字段跨过 128 项预取窗口及 256 项写入边界。 */
        const val CANDIDATES = 260
    }
}
