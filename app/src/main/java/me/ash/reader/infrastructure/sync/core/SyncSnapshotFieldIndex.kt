package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 规范字段键的最后一项才是版本，同字段的候选即使跨页也连续。 */
class SyncSnapshotFieldIndex @Inject constructor(
    private val store: SyncPagedSnapshotStore,
    private val resolver: SyncPagedFieldResolver,
) {
    /** 一个候选只解码一次。当前字段最后一条携带完整因果裁决结果。 */
    data class Entry(val record: SyncSnapshotRecord, val winner: SyncSnapshotRecord?, val bytes: Long)
    private data class Compact(val key: SyncPagedSnapshotRecordKeys.Key, val json: ByteArray?)

    /** 共享恢复、独立实体和别名投影的胜者选择规则。 */
    fun winners(filter: SyncPagedSnapshotStore.RecordFilter): Sequence<SyncSnapshotRecord> =
        entries(filter).mapNotNull { it.winner }

    /** 对共享业务行汇总所有别名字段。只有未缓存全文的文章允许缺少全文版本。 */
    fun aliasWinner(filter: SyncPagedSnapshotStore.RecordFilter, members: Set<String>, name: String): SyncSnapshotRecord? {
        val fullText = filter.entityType == "article" && name == "fullContentHash"
        val field = if (fullText) SYNC_ARTICLE_FULL_CONTENT_FIELD else name
        val candidates = { members.asSequence().flatMap { member ->
            store.derived.fields(filter.copy(kind = "FIELD_VERSION", entitySyncId = member, fieldId = field))
        } }
        if (fullText && candidates().none()) return null
        return resolver.resolveIndexed(SyncPagedFieldResolver.IndexedOptions(fieldId = field, fields = candidates))
    }

    /** 仅保留当前键和后继键，跨页候选也只在最后一次触发裁决。 */
    fun entries(filter: SyncPagedSnapshotStore.RecordFilter): Sequence<Entry> = sequence {
        val keys = SyncPagedSnapshotRecordKeys.read(SyncPagedSnapshotRecordKeys.Read(store.database, filter))
        val input = keys.chunked(PREFETCH_ROWS).flatMap { prefetch(it) }.iterator()
        var current = if (input.hasNext()) input.next() else return@sequence
        var multiple = false
        while (true) {
            SyncSnapshotCancellation.checkpoint()
            val next = if (input.hasNext()) input.next() else null
            val continues = next != null && sameField(current.key, next.key)
            val text = current.json?.toString(Charsets.UTF_8)
                ?: SyncPagedSnapshotText.read(store.database, SyncPagedSnapshotText.Source.RECORD, current.key.rowId)
            val record = SyncSnapshotRecordCodec.decode(text)
            val winner = when {
                continues -> null
                multiple -> resolve(filter, current.key)
                else -> record
            }
            val bytes = current.json?.size ?: text.toByteArray(Charsets.UTF_8).size
            val extra = if (winner != null && winner !== record)
                Json.encodeToString(winner).toByteArray(Charsets.UTF_8).size else 0
            yield(Entry(record, winner, bytes.toLong() + extra))
            current = next ?: break
            multiple = continues
        }
    }

    /** 小记录单次读取，超长正文仍使用原始 UTF-8 分块流；不让 Cursor 跨越写事务。 */
    private fun prefetch(keys: List<SyncPagedSnapshotRecordKeys.Key>): List<Compact> {
        val placeholders = keys.joinToString(",") { "?" }
        val sql = """SELECT rowid,CASE WHEN length(CAST(record_json AS BLOB))<=$SMALL_RECORD_BYTES
            THEN CAST(record_json AS BLOB) END FROM sync_paged_snapshot_record WHERE rowid IN ($placeholders)"""
        val payloads = store.database.rawQuery(sql, keys.map { it.rowId.toString() }.toTypedArray()).use { cursor ->
            buildMap<Long, ByteArray?> {
                while (cursor.moveToNext()) put(cursor.getLong(0), if (cursor.isNull(1)) null else cursor.getBlob(1))
            }
        }
        return keys.map { Compact(it, payloads.getValue(it.rowId)) }
    }

    /** 代次属于字段身份，删除重建后不能继承旧字段。 */
    private fun sameField(left: SyncPagedSnapshotRecordKeys.Key, right: SyncPagedSnapshotRecordKeys.Key): Boolean =
        left.type == right.type && left.id == right.id && left.generation == right.generation && left.field == right.field

    /** 多候选仍从完整轻索引计算极大集，不能按最后一个版本决定值。 */
    private fun resolve(filter: SyncPagedSnapshotStore.RecordFilter, key: SyncPagedSnapshotRecordKeys.Key): SyncSnapshotRecord {
        val group = filter.copy(entityType = key.type, entitySyncId = key.id, generation = key.generation, fieldId = key.field)
        return resolver.resolve(SyncPagedFieldResolver.Options(group, key.field, includeSource = false))
    }

    companion object {
        /** 一个预取窗口最多包含 512 KiB 正文。 */
        private const val PREFETCH_ROWS = 128
        /** 仅决定预取或逐块读取，不限制合法字段长度。 */
        private const val SMALL_RECORD_BYTES = 4096
    }
}
