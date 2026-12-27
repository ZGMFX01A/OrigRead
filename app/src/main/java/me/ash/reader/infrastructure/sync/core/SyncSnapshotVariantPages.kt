package me.ash.reader.infrastructure.sync.core

import java.util.Base64

/** 晋升只更换清单签名，不改原始页面。只复用当前空间中相同来源、域、页号和签名摘要的字节。 */
internal class SyncSnapshotVariantPages(private val store: SyncPagedSnapshotStore) {
    /** 真实接收预约已提交后才补页；不复制来源的授权、派生索引、完成状态或安装回执。 */
    fun populate(target: SyncPagedSnapshotManifest) {
        if (target.sourceSnapshotBundleId == target.snapshotBundleId) return
        val source = source(target) ?: return
        for (lane in target.lanes) copyPages(source, lane)
    }

    /** 主动拉取每次只借一页，不在这里写入。调用方仍逐页核权、验摘要，并按目标状态重新预约。 */
    fun readArticle(target: SyncPagedSnapshotManifest, lane: SyncSnapshotLanePages, index: Int): SyncSnapshotBytePage? {
        var page: ByteArray? = null
        SyncReceivedArticleIndex(store).withMatchingSource(target, lane) { source ->
            page = read(Transfer(source, target), lane, index)
        }
        return page?.let { SyncSnapshotBytePage(lane.replicationLaneId, index, Base64.getEncoder().encodeToString(it)) }
    }

    /** 目标已有页不替换；只写入与目标签名摘要一致的实际字节。 */
    private fun copyPages(source: Transfer, lane: SyncSnapshotLanePages) {
        for (index in lane.pageHashes.indices) {
            SyncSnapshotCancellation.checkpoint()
            val bytes = read(source, lane, index) ?: continue
            val page = SyncSnapshotPageWrite(
                snapshotBundleId = source.target.snapshotBundleId, lane = lane.replicationLaneId, index = index, bytes = bytes,
            )
            store.persistPage(page, lane.pageHashes[index])
        }
    }

    private data class Transfer(val source: String, val target: SyncPagedSnapshotManifest)

    /** 收窄范围后晋升的清单仍保留原始来源 ID。按真实策略定位已验证的本机范围，绝不跨空间借页。 */
    private fun source(target: SyncPagedSnapshotManifest): Transfer? {
        val origin = target.sourceSnapshotBundleId
        val scoped = SyncSnapshotWireCodec.scopedSnapshotBundleId(origin, target.policyHash)
        for (id in listOf(scoped, origin)) {
            val source = store.find(id) ?: continue
            if (source.state != "VERIFIED" || source.syncSpaceId != target.syncSpaceId) continue
            val view = store.verifiedInput(target.syncSpaceId, id)
            if (view.authorDeviceId != target.authorDeviceId || view.crossDbCutId != target.crossDbCutId) continue
            if (id == scoped && view.policyHash != target.policyHash) continue
            return Transfer(id, target)
        }
        return null
    }

    /** 与回收竞争时只取仍处于 VERIFIED 的原页，缺页由现有断点协议请求；已收页不覆盖。 */
    private fun read(input: Transfer, lane: SyncSnapshotLanePages, index: Int): ByteArray? {
        val query = """SELECT p.bytes FROM sync_paged_snapshot_page p
            JOIN sync_paged_snapshot s ON s.snapshot_bundle_id=p.snapshot_bundle_id
            WHERE s.state='VERIFIED' AND s.sync_space_id=? AND p.snapshot_bundle_id=?
              AND p.replication_lane_id=? AND p.page_index=? AND p.content_hash=?
              AND NOT EXISTS(SELECT 1 FROM sync_paged_snapshot_page t WHERE t.snapshot_bundle_id=?
                AND t.replication_lane_id=p.replication_lane_id AND t.page_index=p.page_index)"""
        val args = arrayOf(input.target.syncSpaceId, input.source, lane.replicationLaneId,
            index.toString(), lane.pageHashes[index], input.target.snapshotBundleId)
        return store.database.rawQuery(query, args).use { if (it.moveToFirst()) it.getBlob(0) else null }
    }
}
