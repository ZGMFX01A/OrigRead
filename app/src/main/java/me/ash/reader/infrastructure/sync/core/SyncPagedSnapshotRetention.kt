package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 按空间回收快照。替换未完成下载只保护在途接收目标，完整 GC 还必须保护本机生成根与安装围栏。 */
class SyncPagedSnapshotRetention @Inject constructor(
    private val database: AndroidDatabase,
    private val store: SyncPagedSnapshotStore,
    private val owners: SyncSnapshotSpaceOwner,
) {
    @Inject lateinit var deliveries: SyncPagedMergeDelivery

    /** 已验签的新清单可以接管下载预算，但不能覆盖其他连接仍在使用的合并源。 */
    internal suspend fun supersede(manifest: SyncPagedSnapshotManifest) {
        owners.afterPending(manifest.syncSpaceId) {
            val protected = deliveries.protectedRoots(manifest.syncSpaceId).toMutableSet()
            owners.current(manifest.syncSpaceId)?.takeIf { it.state != "COMPLETED" }?.let { owner ->
                SyncPagedMergeOwnerIdentityCodec.decode(owner.identity)?.let { protected.add(it.targetBundleId) }
            }
            store.lifecycle.supersedeDownloads(manifest, protected)
        }
    }

    /** 回收与本空间的捕获、安装和合并串行，不用一个空间的保护清单清理其他空间。 */
    internal suspend fun collectUnused(space: String, now: Long) = owners.afterPending(space) {
        val protected = protectedRoots(space)
        val owner = owners.current(space)
        if (owner != null && owner.state != "COMPLETED") {
            SyncPagedMergeOwnerIdentityCodec.decode(owner.identity)?.let {
                protected.add(it.localBundleId)
                protected.add(it.targetBundleId)
            }
        }
        owners.installFence(space)?.let { fence ->
            val fixed = checkNotNull(store.findVerifiedByRoot(space, fence.rootHash)) {
                "REBASE_UNSAFE: fenced paged Snapshot has no verified root"
            }
            protected.add(fixed.snapshotBundleId)
        }
        store.lifecycle.collect(space, now, protected)
        Unit
    }

    /** 保留跨库恢复义务、当前 Genesis 和 Reader 仍会选出的出站头，特别是下次压缩的稳定基线。 */
    private suspend fun protectedRoots(space: String): MutableSet<String> {
        val protected = database.syncGenesisDao().protectedRoots(space, SyncGenesisObservations.ARCHIVE).toMutableSet()
        protected.addAll(deliveries.protectedRoots(space))
        val binding = database.syncRuntimeDao().findBindingBySpace(space)
        val active = binding?.genesisSessionId?.let { database.syncGenesisDao().findSession(it) }
        if (active != null) protected.add("genesis:paged:${active.genesisBaselineId}")
        val device = database.syncRuntimeDao().findDeviceIdentity() ?: return protected
        for (type in SyncSnapshotClass.entries) {
            database.syncGenesisDao().findLatestOwnedPagedBundle(space, device.deviceId, type.name)?.let {
                protected.add(it.snapshotBundleId)
            }
        }
        return protected
    }
}
