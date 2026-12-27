package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.withLock
import me.ash.reader.infrastructure.db.AndroidDatabase

data class SyncStableGcResult(
    val snapshotBundleId: String,
    val checkpointId: String,
    val compactedOperations: Int,
    val stableCoverage: SyncCoverage,
)

/** 本机压缩不要求所有端点在线。投影屏障串行化授权和业务写，Reader 只在最终提交时占用写者。 */
@Singleton
class SyncStableGcCoordinator @Inject constructor(
    private val database: AndroidDatabase,
    private val history: SyncStableHistory,
    private val store: SyncPagedSnapshotStore,
) {
    @Inject lateinit var paged: SyncPagedStableGc
    @Inject lateinit var legacy: SyncLegacyStableGc
    @Inject lateinit var localBlobStore: SyncLocalBlobStore
    @Inject lateinit var blobState: SyncBlobStateService
    @Inject lateinit var extensions: Set<@JvmSuppressWildcards SyncBusinessProjectionExtension>

    /** 各格式独立取得证明，扩展库只在 Reader 提交后幂等回收自身的 BUILT 日志。 */
    suspend fun compact(snapshotBundleId: String, now: Long = System.currentTimeMillis()): SyncStableGcResult =
        database.syncProjectionMutex.withLock {
            val bundle = requireNotNull(database.syncGenesisDao().findBundle(snapshotBundleId)) {
                "GC baseline Snapshot was not found: $snapshotBundleId"
            }
            require(bundle.snapshotClass == SyncSnapshotClass.GC_BASELINE.name) { "Stable GC requires a GC_BASELINE Snapshot" }
            val result = if (bundle.schemaVersion == PAGED_SNAPSHOT_FORMAT) {
                store.lifecycle.withLease(snapshotBundleId) {
                    val manifest = paged.prepare(bundle)
                    commit(bundle, now) { paged.confirmedCoverage(manifest) }
                }
            } else {
                val manifest = legacy.prepare(bundle)
                commit(bundle, now) { legacy.confirmedCoverage(manifest) }
            }
            for (extension in extensions) extension.compactStableCoverage(bundle.syncSpaceId, result.stableCoverage)
            result
        }

    /** 证明失效、设备切换或任一来源尚不稳定时，整个 Reader 事务都不得生效。 */
    private suspend fun commit(
        bundle: SyncSnapshotBundleEntity,
        now: Long,
        confirmedCoverage: suspend () -> SyncCoverage,
    ): SyncStableGcResult = database.withTransaction {
        check(database.syncGenesisDao().findBundle(bundle.snapshotBundleId) == bundle) {
            "REVALIDATION_REQUIRED: GC baseline changed before compaction"
        }
        check(database.syncRuntimeDao().findDeviceIdentity()?.deviceId == bundle.createdByDeviceId &&
            database.syncRuntimeDao().findBindingBySpace(bundle.syncSpaceId) != null) {
            "REBASE_UNSAFE: GC baseline is no longer owned by a local binding"
        }
        val checkpoint = checkNotNull(bundle.authStabilityCheckpointId) { "GC baseline has no checkpoint" }
        val coverage = confirmedCoverage()
        val count = history.compact(SyncStableCheckpoints.Claim(bundle.syncSpaceId, checkpoint, coverage), now)
        SyncStableGcResult(bundle.snapshotBundleId, checkpoint, count, coverage)
    }

    /** 同一轮回收共用业务时间和批量，不从主机时间推断远端持久性。 */
    data class Sweep(
        val limit: Int = SWEEP_BATCH,
        val now: Long = System.currentTimeMillis(),
    )

    /** 只释放无有效引用且不负有最后保管责任的本地副本。 */
    suspend fun sweepUnreferencedBlobs(
        syncSpaceId: String,
        localReplicaId: String,
        sweep: Sweep = Sweep(),
    ): Int = database.syncProjectionMutex.withLock {
        val (limit, now) = sweep
        require(syncSpaceId.isNotBlank() && localReplicaId.isNotBlank())
        require(limit > 0)
        var removed = 0
        for (manifest in database.syncBlobDao().listUnreferencedManifests(limit)) {
            if (!blobState.canAutoGc(syncSpaceId, manifest.hash, localReplicaId)) continue
            if (localBlobStore.remove(manifest.hash)) {
                blobState.markMissing(manifest.hash, now)
                removed++
            }
        }
        removed
    }

    companion object {
        /** 保持原维护轮次批量，避免单轮占用全部文件 IO。 */
        private const val SWEEP_BATCH = 500
    }
}
