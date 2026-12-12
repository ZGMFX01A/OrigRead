package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 类别晋升生成新固定身份，原 WORKING 页面和 root 永远不原地改写。 */
class SyncPagedSnapshotPromotion @Inject constructor(
    private val database: AndroidDatabase,
    private val store: SyncPagedSnapshotStore,
    private val exporter: SyncPagedSnapshotExport,
) {
    @Inject lateinit var checkpoints: SyncStableCheckpoints
    data class Options(val source: SyncPagedSnapshotManifest, val snapshotClass: String, val checkpointId: String, val now: Long)

    /** 最终恢复 ID 在 OWNER 签发 acceptance 前计算，checkpoint ID 不参与这一身份。 */
    fun variantId(source: SyncPagedSnapshotManifest, snapshotClass: String): String {
        require(snapshotClass in setOf(SyncSnapshotClass.GC_BASELINE.name, SyncSnapshotClass.BOOTSTRAP_RECOVERY.name))
        val identity = buildJsonObject {
            put("sourceSnapshotBundleId", source.snapshotBundleId)
            put("policyHash", source.policyHash)
            put("snapshotClass", snapshotClass)
        }
        return "snapshot:variant:" + SyncGenesisCodec.hashCanonicalJson(identity.toString())
    }

    /** 先在独立页库完成私有副本，短事务内只发布仍有签名授权的同一固定视图。 */
    suspend fun promote(options: Options): SyncPagedSnapshotManifest {
        val source = options.source
        check(source.snapshotClass == SyncSnapshotClass.WORKING.name) { "REBASE_UNSAFE: promotion requires WORKING source" }
        val id = variantId(source, options.snapshotClass)
        val claim = SyncStableCheckpoints.Claim(source.syncSpaceId, options.checkpointId, source.coverage)
        val recovery = id.takeIf { options.snapshotClass == SyncSnapshotClass.BOOTSTRAP_RECOVERY.name }
        val binding = checkNotNull(database.syncRuntimeDao().findBindingBySpace(source.syncSpaceId))
        return store.lifecycle.withLease(source.snapshotBundleId) {
            requirePublished(source)
            checkpoints.verify(claim, recovery)
            store.verifyAndPublish(source, options.now)
            val manifest = signVariant(options, id)
            store.lifecycle.withLease(id) {
                store.copyScope(SyncPagedSnapshotStore.Scope(source.snapshotBundleId, manifest, options.now))
                // 重启可能仅留下已发布的页副本，必须复核其修订，不能因目标 ID 相同跳过检查。
                store.verifyAndPublish(manifest, options.now)
                publish(options, binding, manifest)
                manifest
            }
        }
    }

    /** 复制期间允许并发写入；只有原账户仍拥有相同视图且 checkpoint 未前移才能发布。 */
    private suspend fun publish(
        options: Options,
        binding: SyncLocalSpaceBindingEntity,
        manifest: SyncPagedSnapshotManifest,
    ) {
        val publication = publication(manifest, options.now)
        val claim = SyncStableCheckpoints.Claim(manifest.syncSpaceId, options.checkpointId, manifest.coverage)
        val recovery = manifest.snapshotBundleId.takeIf { manifest.snapshotClass == SyncSnapshotClass.BOOTSTRAP_RECOVERY.name }
        database.syncProjectionMutex.withLock {
            database.withTransaction {
                check(database.syncRuntimeDao().findBindingBySpace(manifest.syncSpaceId) == binding) {
                    "REVALIDATION_REQUIRED: promotion binding changed"
                }
                requirePublished(options.source)
                if (recovery == null) {
                    val origin = database.syncGenesisDao().findPublishedSessionForBundle(
                        manifest.syncSpaceId, manifest.sourceSnapshotBundleId)
                    check(origin?.state == SyncGenesisStage.ACTIVE.name) { "REBASE_UNSAFE: GC requires an active Genesis" }
                }
                checkpoints.verify(claim, recovery)
                check(store.reusable(options.source) && store.reusable(manifest)) {
                    "REVALIDATION_REQUIRED: promotion pages changed"
                }
                database.syncGenesisDao().upsertBundle(publication)
            }
        }
    }

    /** 导出入口同时核验本机作者、已完成 Genesis 与派生 scope 的真实内容。 */
    private suspend fun requirePublished(source: SyncPagedSnapshotManifest) {
        check(exporter.manifest(SyncPagedSnapshotExport.Scope(source.snapshotBundleId)) == source) {
            "SNAPSHOT_CONFLICT: promotion source changed"
        }
    }

    /** 同一晋升重入沿用已发布的原签名；恢复承诺仅绑定最终 recovery ID。 */
    private fun signVariant(options: Options, id: String): SyncPagedSnapshotManifest {
        val source = options.source
        val unsigned = source.copy(snapshotBundleId = id, snapshotClass = options.snapshotClass,
            authStabilityCheckpoint = options.checkpointId,
            coverageCommitment = if (options.snapshotClass == SyncSnapshotClass.BOOTSTRAP_RECOVERY.name)
                SyncSnapshotWireCodec.coverageCommitment(source.coverage) else null, rootHash = "", authorSignature = "")
        val rooted = unsigned.copy(rootHash = SyncPagedSnapshotWire.rootHash(unsigned))
        return exporter.signLocal(rooted)
    }

    /** 只继承来源的不可变 cut 信息，类别、范围和根均取自最终签名。 */
    private suspend fun publication(manifest: SyncPagedSnapshotManifest, now: Long): SyncSnapshotBundleEntity {
        val origin = checkNotNull(database.syncGenesisDao().findBundle(manifest.sourceSnapshotBundleId))
        return origin.copy(snapshotBundleId = manifest.snapshotBundleId, snapshotClass = manifest.snapshotClass,
            authStabilityCheckpointId = manifest.authStabilityCheckpoint, rootHash = manifest.rootHash,
            replicationPolicyHash = manifest.policyHash, shardDescriptorsJson = Json.encodeToString(manifest.lanes), createdAt = now)
    }
}
