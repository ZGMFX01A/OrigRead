package me.ash.reader.infrastructure.sync.core

/** CORE、FULL 与 WORKING 分别发布。只共享字节完全相同的文章索引，不共享授权、安装或激活回执。 */
internal class SyncReceivedArticleIndex(private val store: SyncPagedSnapshotStore) {
    private data class Source(val id: String, val root: String)

    /** 主动拉取和被动接收都可能先完成。首张页摘要只用于查找，完整描述和已验证修订才是复用依据。 */
    fun copy(target: SyncPagedSnapshotManifest): SyncSnapshotLanePages? {
        val lane = target.lanes.singleOrNull { it.replicationLaneId == SyncReplicationLane.ARTICLE_STATE.wireName }
            ?: return null
        val copied = withMatchingSource(target, lane) { source ->
            SyncSnapshotScopeCopy(store).copyReceived(source, target.snapshotBundleId, lane.replicationLaneId)
        }
        return if (copied) lane else null
    }

    /** 补齐原始页和复制索引共享同一选择条件。租约仅包围本地操作，不跨网络持有。 */
    fun withMatchingSource(target: SyncPagedSnapshotManifest, lane: SyncSnapshotLanePages, consume: (String) -> Unit): Boolean {
        if (lane.replicationLaneId != SyncReplicationLane.ARTICLE_STATE.wireName || lane.recordCount == 0L) return false
        if (lane.pageHashes.isEmpty()) return false
        for (source in candidates(target, lane)) {
            if (!store.reusableIndex(source.id, source.root)) continue
            val lease = store.lifecycle.hold(source.id)
            try {
                val revision = store.derivedRevision(source.id)
                if (!matches(source, target, lane)) continue
                consume(source.id)
                check(store.derivedRevision(source.id) == revision) { "SNAPSHOT_CORRUPTED: received index changed during copy" }
                return true
            } finally {
                store.lifecycle.release(source.id, lease)
            }
        }
        return false
    }

    /** 已完成原始接收的源才有逐行核验记录；本机捕获、半成品和另一个空间的同名页均不参与。 */
    private fun candidates(target: SyncPagedSnapshotManifest, lane: SyncSnapshotLanePages): List<Source> {
        val sql = """SELECT s.snapshot_bundle_id,r.root FROM sync_paged_snapshot s
            JOIN sync_snapshot_index_receipt r ON r.bundle=s.snapshot_bundle_id
            JOIN sync_paged_snapshot_page p ON p.snapshot_bundle_id=s.snapshot_bundle_id
            WHERE s.sync_space_id=? AND s.state='VERIFIED' AND s.snapshot_bundle_id<>?
              AND p.replication_lane_id=? AND p.page_index=0 AND p.content_hash=?
            ORDER BY s.rowid DESC"""
        val args = arrayOf(target.syncSpaceId, target.snapshotBundleId, lane.replicationLaneId, lane.pageHashes.first())
        return store.database.rawQuery(sql, args).use { cursor ->
            buildList { while (cursor.moveToNext()) add(Source(cursor.getString(0), cursor.getString(1))) }
        }
    }

    /** 索引对应的源视图在复制前后必须是同一修订。目标仍由 publish 逐页验摘要及核对记录数。 */
    private fun matches(source: Source, target: SyncPagedSnapshotManifest, lane: SyncSnapshotLanePages): Boolean {
        if (!store.reusableIndex(source.id, source.root)) return false
        val view = store.verifiedInput(target.syncSpaceId, source.id)
        if (view.rootHash != source.root || !sameCut(view, target) || lane !in view.lanes) return false
        val phase = "index:v2:${source.root}:${lane.replicationLaneId}"
        return SyncSnapshotBatchProgress(store.database).cursor(source.id, phase) == lane.recordCount.toString()
    }

    /** 共享的是同一作者固定切点中的一个域；范围、类别及签名根仍由各自清单持有。 */
    private fun sameCut(source: SyncPagedSnapshotManifest, target: SyncPagedSnapshotManifest): Boolean =
        source.formatVersion == target.formatVersion && source.authorDeviceId == target.authorDeviceId &&
            source.sourceSnapshotBundleId == target.sourceSnapshotBundleId &&
            source.crossDbCutId == target.crossDbCutId && source.genesisBaselineId == target.genesisBaselineId
}
