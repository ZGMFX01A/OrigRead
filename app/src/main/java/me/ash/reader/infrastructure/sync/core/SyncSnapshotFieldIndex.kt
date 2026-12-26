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

    /** 共享恢复、独立实体和别名投影的胜者选择规则。 */
    fun winners(filter: SyncPagedSnapshotStore.RecordFilter): Sequence<SyncSnapshotRecord> =
        entries(filter).mapNotNull { it.winner }

    /** 传入一个完整实体的紧凑字段。多候选只通过完整轻索引裁决，不取窗口首尾值。 */
    internal fun winners(
        filter: SyncPagedSnapshotStore.RecordFilter,
        rows: List<SyncPagedSnapshotRecords.Compact>,
    ): Sequence<SyncSnapshotRecord> = rows.groupBy { it.key.field }.values.asSequence().map { candidates ->
        SyncSnapshotCancellation.checkpoint()
        val first = candidates.first()
        if (candidates.size == 1) SyncSnapshotRecordCodec.decode(first.text(store.database))
        else resolve(filter, first.key)
    }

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
        val input = SyncPagedSnapshotRecords.compact(SyncPagedSnapshotRecordKeys.Read(store.database, filter)).iterator()
        var current = if (input.hasNext()) input.next() else return@sequence
        var multiple = false
        while (true) {
            SyncSnapshotCancellation.checkpoint()
            val next = if (input.hasNext()) input.next() else null
            val continues = next != null && sameField(current.key, next.key)
            val text = current.text(store.database)
            val record = SyncSnapshotRecordCodec.decode(text)
            val winner = when {
                continues -> null
                multiple -> resolve(filter, current.key)
                else -> record
            }
            val bytes = current.encodedSize(text)
            val extra = if (winner != null && winner !== record)
                Json.encodeToString(winner).toByteArray(Charsets.UTF_8).size else 0
            yield(Entry(record, winner, bytes.toLong() + extra))
            current = next ?: break
            multiple = continues
        }
    }

    /** 代次属于字段身份，删除重建后不能继承旧字段。 */
    private fun sameField(left: SyncPagedSnapshotRecordKeys.Key, right: SyncPagedSnapshotRecordKeys.Key): Boolean =
        left.type == right.type && left.id == right.id && left.generation == right.generation && left.field == right.field

    /** 多候选仍从完整轻索引计算极大集，不能按最后一个版本决定值。 */
    private fun resolve(filter: SyncPagedSnapshotStore.RecordFilter, key: SyncPagedSnapshotRecordKeys.Key): SyncSnapshotRecord {
        val group = filter.copy(entityType = key.type, entitySyncId = key.id, generation = key.generation, fieldId = key.field)
        return resolver.resolve(SyncPagedFieldResolver.Options(group, key.field, includeSource = false))
    }
}
