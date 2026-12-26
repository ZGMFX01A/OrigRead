package me.ash.reader.infrastructure.sync.core

import java.util.Base64
import javax.inject.Inject
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 仅导出 Reader 已发布、当前设备拥有的分页固定视图，私有接收 stage 不成为对外来源。 */
class SyncPagedSnapshotExport @Inject constructor(
    private val database: AndroidDatabase,
    private val store: SyncPagedSnapshotStore,
    private val keys: SyncDeviceSigningKeyStore,
) {
    data class Scope(val bundleId: String, val selectedLanes: Set<String>? = null)
    data class Page(val bundleId: String, val lane: String, val index: Int)
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = false }
    private data class CheckedLane(val bundle: String, val root: String, val lane: String, val revision: Long)
    // 连续请求同一域时只解码一次；不保留配置正文，页或索引变化会使证明失效。
    @Volatile private var checkedLane: CheckedLane? = null

    /** 政策收窄产生独立签名身份，源页面在数据库内复制，不汇总任何正文。 */
    suspend fun manifest(options: Scope): SyncPagedSnapshotManifest {
        val stored = requireNotNull(store.find(options.bundleId)) { "SNAPSHOT_INCOMPATIBLE: source has no paged Snapshot" }
        check(stored.state == "VERIFIED") { "SNAPSHOT_CORRUPTED: Snapshot pages are not verified" }
        val manifest = json.decodeFromString<SyncPagedSnapshotManifest>(stored.manifestJson)
        check(manifest.snapshotBundleId == options.bundleId) { "SNAPSHOT_CORRUPTED: Snapshot identity differs from page store" }
        requireOwnedSource(manifest)
        val selected = options.selectedLanes ?: manifest.lanes.map { it.replicationLaneId }.toSet()
        val names = manifest.lanes.map { it.replicationLaneId }.toSet()
        require(selected.containsAll(manifest.requiredCoreShardIds + listOf("AUTH", "CORE_META")) && names.containsAll(selected)) {
            "SNAPSHOT_INCOMPATIBLE: invalid paged Snapshot lane scope"
        }
        if (selected == names) return manifest
        // Recovery acceptance 绑定最终 ID，不能在 acceptance 之后再改变签名视图。
        require(manifest.snapshotClass != SyncSnapshotClass.BOOTSTRAP_RECOVERY.name) {
            "REBASE_UNSAFE: recovery scope must be determined before OWNER acceptance"
        }
        val policy = SyncSnapshotWireCodec.scopedPolicyHash(manifest.policyHash, selected)
        val unsigned = manifest.copy(snapshotBundleId = SyncSnapshotWireCodec.scopedSnapshotBundleId(manifest.snapshotBundleId, policy),
            policyHash = policy, lanes = manifest.lanes.filter { it.replicationLaneId in selected },
            coverage = manifest.coverage.filterKeys { it in selected }, rootHash = "", authorSignature = "")
        val rooted = unsigned.copy(rootHash = SyncPagedSnapshotWire.rootHash(unsigned))
        val signed = signLocal(rooted)
        store.copyScope(SyncPagedSnapshotStore.Scope(manifest.snapshotBundleId, signed, System.currentTimeMillis()))
        return signed
    }

    /** P-256 重签可能产生不同签名字节；断点也必须验签并沿用原清单，不能直接视作已发布。 */
    internal fun signLocal(rooted: SyncPagedSnapshotManifest): SyncPagedSnapshotManifest {
        val stored = store.find(rooted.snapshotBundleId)
        if (stored == null) {
            val signature = keys.signBase64(rooted.authorDeviceId,
                SyncPagedSnapshotWire.signingMaterial(rooted).toByteArray(Charsets.UTF_8))
            return rooted.copy(authorSignature = signature)
        }
        check(stored.state == "RECEIVING" || stored.state == "VERIFIED") {
            "SNAPSHOT_CONFLICT: variant ID is occupied by another capture"
        }
        val saved = json.decodeFromString<SyncPagedSnapshotManifest>(stored.manifestJson)
        check(stored.syncSpaceId == rooted.syncSpaceId && saved.copy(authorSignature = "") == rooted) {
            "SNAPSHOT_CONFLICT: Snapshot ID names another fixed view"
        }
        SyncPagedSnapshotWire.verifyManifest(saved, SyncPeerKey(keys.publicKeySpkiBase64(rooted.authorDeviceId)), keys)
        return saved
    }

    /** 字节页路径使用收窄后的固定身份，页号与摘要均由该签名清单决定。 */
    suspend fun page(options: Page): SyncSnapshotBytePage {
        val manifest = manifest(Scope(options.bundleId))
        val lane = requireNotNull(manifest.lanes.singleOrNull { it.replicationLaneId == options.lane }) {
            "SNAPSHOT_CORRUPTED: requested page lane is outside published manifest"
        }
        require(options.index in lane.pageHashes.indices) { "SNAPSHOT_CORRUPTED: requested page index is outside published manifest" }
        checkConfig(manifest, lane)
        check(store.hasVerifiedPage(manifest, options.lane, options.index)) { "SNAPSHOT_CORRUPTED: published page is missing" }
        return SyncSnapshotBytePage(options.lane, options.index,
            Base64.getEncoder().encodeToString(store.readPage(manifest.snapshotBundleId, options.lane, options.index)))
    }

    /** GET 可从任意页开始，按当前签名根检查整个请求域，其他未选中域不影响导出。 */
    private fun checkConfig(manifest: SyncPagedSnapshotManifest, lane: SyncSnapshotLanePages) {
        val name = lane.replicationLaneId
        if (name !in SyncConfigExport.CONFIG_LANES) return
        val id = manifest.snapshotBundleId
        val key = CheckedLane(id, manifest.rootHash, name, store.derivedRevision(id))
        if (checkedLane == key) return
        SyncVerifiedConfigPages.check(lane) { store.readPage(id, name, it) }
        check(store.derivedRevision(id) == key.revision) { "SNAPSHOT_CONFLICT: exported Snapshot changed during config inspection" }
        checkedLane = key
    }

    /** 接收方暂存的别人的页面不允许冒充本机来源；已完成的 Reader 发布记录才可发送。 */
    private suspend fun requireOwnedSource(manifest: SyncPagedSnapshotManifest) {
        if (manifest.snapshotClass != SyncSnapshotClass.WORKING.name) requirePromoted(manifest)
        val origin = requireNotNull(database.syncGenesisDao().findBundle(manifest.sourceSnapshotBundleId)) {
            "SNAPSHOT_INCOMPATIBLE: Snapshot source is not published"
        }
        val device = requireNotNull(database.syncRuntimeDao().findDeviceIdentity())
        val journal = requireNotNull(database.syncGenesisDao().findPublishedSessionForBundle(manifest.syncSpaceId, origin.snapshotBundleId)) {
            "SNAPSHOT_INCOMPATIBLE: Snapshot capture has no published Genesis journal"
        }
        if (manifest.snapshotClass == SyncSnapshotClass.GC_BASELINE.name) {
            check(journal.state == SyncGenesisStage.ACTIVE.name) { "REBASE_UNSAFE: GC requires an active Genesis" }
        }
        require(origin.syncSpaceId == manifest.syncSpaceId && origin.createdByDeviceId == device.deviceId &&
            manifest.authorDeviceId == device.deviceId && origin.schemaVersion == PAGED_SNAPSHOT_FORMAT) {
            "SNAPSHOT_INCOMPATIBLE: Snapshot source is not owned by this device"
        }
    }

    /** 晋升的页面先于 Reader 提交；即使知道变体 ID，未提交的私有页也不能导出。 */
    private suspend fun requirePromoted(manifest: SyncPagedSnapshotManifest) {
        val id = manifest.snapshotBundleId
        val base = id.substringBeforeLast(":scope:")
        val scoped = id == SyncSnapshotWireCodec.scopedSnapshotBundleId(base, manifest.policyHash)
        val published = database.syncGenesisDao().findBundle(if (scoped) base else id)
        check(published != null && published.syncSpaceId == manifest.syncSpaceId &&
            published.snapshotClass == manifest.snapshotClass && published.createdByDeviceId == manifest.authorDeviceId &&
            published.authStabilityCheckpointId == manifest.authStabilityCheckpoint &&
            (scoped || published.rootHash == manifest.rootHash)) {
            "REBASE_UNSAFE: promoted Snapshot has no matching Reader publication"
        }
    }
}
