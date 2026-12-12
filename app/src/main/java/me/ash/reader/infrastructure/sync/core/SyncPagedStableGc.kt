package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject

/** 分页压缩的证据分两段取得：事务外验证内容，事务内只接受同一份修订和本机发布身份。 */
class SyncPagedStableGc @Inject constructor(
    private val exporter: SyncPagedSnapshotExport,
    private val validation: SyncPagedInstallValidation,
    private val requiredBlobs: SyncRequiredSnapshotBlobs,
) {
    /** 通过正式导出入口检查主库 Genesis、当前设备和已验证的本机清单。 */
    suspend fun prepare(bundle: SyncSnapshotBundleEntity): SyncPagedSnapshotManifest {
        val manifest = exporter.manifest(SyncPagedSnapshotExport.Scope(bundle.snapshotBundleId))
        check(manifest.snapshotBundleId == bundle.snapshotBundleId && manifest.snapshotClass == bundle.snapshotClass &&
            manifest.rootHash == bundle.rootHash && manifest.policyHash == bundle.replicationPolicyHash &&
            manifest.syncSpaceId == bundle.syncSpaceId && manifest.authStabilityCheckpoint == bundle.authStabilityCheckpointId) {
            "SNAPSHOT_CORRUPTED: paged GC differs from published bundle"
        }
        validation.verifyWithinProjectionBarrier(manifest)
        requiredBlobs.verify(bundle.snapshotBundleId)
        return manifest
    }

    /** 准备期间发生授权、绑定或索引变化时拒绝压缩，不在写事务内重扫大文件。 */
    suspend fun confirmedCoverage(manifest: SyncPagedSnapshotManifest): SyncCoverage {
        validation.verifyWithinDatabaseTransaction(manifest)
        check(exporter.manifest(SyncPagedSnapshotExport.Scope(manifest.snapshotBundleId)) == manifest) {
            "REVALIDATION_REQUIRED: GC publication changed"
        }
        return manifest.coverage
    }
}
