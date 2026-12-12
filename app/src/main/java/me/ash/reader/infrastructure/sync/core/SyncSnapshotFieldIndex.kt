package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject

/** 快照键的最后一项才是版本；同字段的全部候选在跨页读取时也必然相邻。 */
class SyncSnapshotFieldIndex @Inject constructor(
    private val store: SyncPagedSnapshotStore,
    private val resolver: SyncPagedFieldResolver,
) {
    /** 仅保留当前组首个轻量键。单候选无需裁决，多候选交回完整因果索引。 */
    fun winners(filter: SyncPagedSnapshotStore.RecordFilter): Sequence<SyncSnapshotRecord> = sequence {
        val keys = SyncPagedSnapshotRecordKeys.read(SyncPagedSnapshotRecordKeys.Read(store.database, filter))
        var first: SyncPagedSnapshotRecordKeys.Key? = null
        var multiple = false
        for (key in keys) {
            val previous = first
            if (previous != null && sameField(previous, key)) {
                multiple = true
                continue
            }
            if (previous != null) yield(winner(filter, previous, multiple))
            first = key
            multiple = false
        }
        first?.let { yield(winner(filter, it, multiple)) }
    }

    /** 代次也属于字段身份，不能把删除重建前的旧值作为新实体候选。 */
    private fun sameField(left: SyncPagedSnapshotRecordKeys.Key, right: SyncPagedSnapshotRecordKeys.Key): Boolean =
        left.type == right.type && left.id == right.id && left.generation == right.generation && left.field == right.field

    /** 来源签名已在安装前独立验证，这一步只取紧凑的字段记录。 */
    private fun winner(filter: SyncPagedSnapshotStore.RecordFilter, key: SyncPagedSnapshotRecordKeys.Key,
        multiple: Boolean): SyncSnapshotRecord {
        if (!multiple) return store.fieldRecord(filter, key.key, includeSource = false)
        val group = filter.copy(entityType = key.type, entitySyncId = key.id, generation = key.generation, fieldId = key.field)
        return resolver.resolve(SyncPagedFieldResolver.Options(group, key.field, includeSource = false))
    }
}
