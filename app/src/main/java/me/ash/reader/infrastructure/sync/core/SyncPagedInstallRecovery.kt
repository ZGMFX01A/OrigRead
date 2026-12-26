package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 只恢复已领取的安装和待激活的 Reader 回执，不负责选择新快照或传输正文。 */
class SyncPagedInstallRecovery @Inject constructor(
    private val database: AndroidDatabase,
    private val store: SyncPagedSnapshotStore,
    private val owners: SyncSnapshotSpaceOwner,
) {
    @Inject lateinit var installer: SyncPagedSnapshotInstaller
    @Inject lateinit var validation: SyncPagedInstallValidation
    @Inject lateinit var deliveries: SyncPagedMergeDelivery
    @Inject lateinit var receiveJournal: SyncPagedSnapshotJournal
    @Inject lateinit var jobs: SyncSnapshotJobs
    @Inject lateinit var auth: AndroidSyncAuthLedgerService
    @Inject lateinit var remote: SyncRemoteApplyCoordinator
    @Inject lateinit var localPolicy: SyncLocalLanePolicy

    private data class Installation(val manifest: SyncPagedSnapshotManifest, val owner: SyncSnapshotSpaceOwner.Record)

    /** 选根后可能长时间等待网络，安装器领取代次时必须原子比对原 owner，不得覆盖后来的新安装。 */
    internal suspend fun resume(peer: SyncSessionPeer): AndroidSnapshotInstallResult? {
        val selected = owners.afterPending(peer.space) { pendingInstall(peer) } ?: return null
        val manifest = selected.manifest
        val view = SyncRemoteWindow(peer)
        view.refresh()
        val session = SyncPagedMergeSession(peer.space, peer.account, peer.negotiation.remoteDeviceId, peer.options.endpointId, view.lanes)
        val scope = manifest.lanes.map { it.replicationLaneId }.toSet()
        session.requireBinding(database)
        check(session.lanes.containsAll(scope)) { "LANE_POLICY_BLOCKED: unfinished install scope is no longer available" }
        SyncSessionAuthority(peer, auth, localPolicy).authorize(scope, view)
        validation.verifyAuthor(manifest)
        val stage = requireInstallSource(session, manifest)
        val source = if (stage == null) SyncInstallSource.outbound(peer) else SyncInstallSource(
            account = peer.account, peer = stage.peer, endpoint = null, paged = true, inbound = true,
        )
        check(owners.current(peer.space) == selected.owner) { "SNAPSHOT_JOB_CONFLICT: selected installation was superseded" }
        val options = SyncPagedSnapshotInstaller.Options(accountId = peer.account, manifest = manifest, now = peer.now,
            source = source, expected = selected.owner)
        if (stage == null) return installer.install(options)
        // 同一被动任务只有接收 journal 也写回 READY 后才能向轮询方报告完成。
        return jobs.resume(SyncSnapshotJobInput(peer.space, stage.peer, manifest), selected.owner) {
            val result = installer.install(options)
            receiveJournal.save(stage.copy(state = "READY", updatedAt = peer.now))
            result
        }
    }

    /** STARTED 属于当前安装；新作业先写 fence 时，Reader 仍可能保留上一次成功的 READY。 */
    private suspend fun pendingInstall(peer: SyncSessionPeer): Installation? {
        val space = peer.space
        val owner = owners.current(space)
        val fence = owners.installFence(space)
        val started = SyncSnapshotInstallJournal.readStarted(database, space)
        val root = when {
            started != null -> SyncSnapshotInstallJournal.scope(started).rootHash
            fence != null -> fence.rootHash
            owner == null || !owner.identity.startsWith("install:") -> return null
            owner.state == "COMPLETED" -> interruptedRoot(space) ?: return null
            else -> owner.identity.removePrefix("install:").substringBeforeLast(':')
        }
        val manifest = if (started != null) store.verifiedInput(space, started.targetSnapshotBundleId)
            else checkNotNull(store.findVerifiedByRoot(space, root)) { "REBASE_UNSAFE: unfinished install has no verified root" }
        val selected = Installation(manifest, checkNotNull(owner) { "SNAPSHOT_JOB_CONFLICT: missing original owner" })
        requireSelection(peer, selected, started)
        if (fence != null) requireFence(fence, peer.account, owner)
        return selected
    }

    /** 主库已 READY 且空间执行器已经退出，但进程可能尚未写 jobs=v1 最终回执。 */
    private suspend fun interruptedRoot(space: String): String? {
        val bundle = jobs.interruptedBundle(space) ?: return null
        val ready = SyncSnapshotInstallJournal.read(database, space) ?: return null
        if (ready.targetSnapshotBundleId != bundle) return null
        return SyncSnapshotInstallJournal.scope(ready).rootHash
    }

    /** fence 之前的断点从 owner 保留来源，STARTED 后两处来源都须符合当前连接。 */
    private fun requireSelection(peer: SyncSessionPeer, selected: Installation, started: SyncRecoveryCapsuleEntity?) {
        val (manifest, owner) = selected
        val lanes = manifest.lanes.map { it.replicationLaneId }.sorted()
        check(owner.identity == "install:${manifest.rootHash}:${lanes.joinToString(",")}") {
            "SNAPSHOT_JOB_CONFLICT: unfinished install owner changed"
        }
        if (owner.phase.startsWith("INSTALL:")) {
            Json.decodeFromString<SyncInstallSource>(owner.phase.removePrefix("INSTALL:")).requirePeer(peer)
        }
        if (started != null) {
            val scope = SyncSnapshotInstallJournal.scope(started)
            scope.source?.requirePeer(peer)
            check(scope.installedLanes.sorted() == lanes && scope.rootHash == manifest.rootHash) {
                "SNAPSHOT_JOB_CONFLICT: unfinished install journal changed"
            }
        }
    }

    /** 已安装但尚未追平尾部时，仍由原 transport peer 和原交付义务约束激活。 */
    internal suspend fun requireStaged(peer: SyncSessionPeer, ready: SyncRecoveryCapsuleEntity): SyncSnapshotInstallJournal.Admission {
        val manifest = store.verifiedInput(peer.space, ready.targetSnapshotBundleId)
        val scope = SyncSnapshotInstallJournal.scope(ready)
        val lanes = manifest.lanes.map { it.replicationLaneId }.toSet()
        check(manifest.rootHash == scope.rootHash && lanes == scope.installedLanes.toSet()) {
            "SNAPSHOT_JOB_CONFLICT: staged Snapshot differs from Reader receipt"
        }
        val session = SyncPagedMergeSession(peer.space, peer.account, peer.negotiation.remoteDeviceId, peer.options.endpointId, lanes)
        val inbound = requireStagedAccess(peer, session, manifest)
        val author = checkNotNull(remote.trustedPeer(peer.space, manifest.authorDeviceId)) { "AUTH_REVOKED: staged author key is missing" }
        validation.verifyAuthor(manifest)
        // 清单和签名在事务外验证；事务内核对同一来源、验签密钥和当前授权，不重复扫描页面。
        return SyncSnapshotInstallJournal.Admission { bundle, installed ->
            check(bundle.createdByDeviceId == manifest.authorDeviceId && installed == lanes &&
                requireStagedAccess(peer, session, manifest) == inbound) {
                "SNAPSHOT_JOB_CONFLICT: staged Snapshot source changed before activation"
            }
            val current = remote.trustedPeer(peer.space, manifest.authorDeviceId)
            check(current?.status == "ACTIVE" && current.publicKeySpkiBase64 == author.publicKeySpkiBase64 &&
                auth.findActiveGrant(peer.space, manifest.authorDeviceId) != null) {
                "AUTH_REVOKED: staged Snapshot author changed before activation"
            }
        }
    }

    /** 确认实际传输方向，原端点、对端和已安装全部域在激活提交时仍可用。 */
    private suspend fun requireStagedAccess(
        peer: SyncSessionPeer,
        session: SyncPagedMergeSession,
        manifest: SyncPagedSnapshotManifest,
    ): Boolean {
        session.requireBinding(database)
        val inbound = requireInstallSource(session, manifest) != null
        check(remote.trustedPeer(peer.space, session.peerDeviceId)?.status == "ACTIVE" && auth.findActiveGrant(peer.space, session.peerDeviceId) != null) {
            "AUTH_REVOKED: staged Snapshot peer is no longer active"
        }
        val policy = localPolicy.read(peer.space)
        check(session.lanes.all { it in peer.capabilities.replicationLanes && policy.enabled(it) && peer.localPolicy.enabled(it) }) {
            "LANE_POLICY_BLOCKED: staged Snapshot lane is unavailable"
        }
        return inbound
    }

    /** 同一身份重新领取时更新代次，旧账户的 fence 不能被新绑定接管。 */
    private fun requireFence(fence: SyncSnapshotSpaceOwner.InstallFence, account: Int, owner: SyncSnapshotSpaceOwner.Record) {
        check(fence.accountId == account && owner.identity == "install:${fence.rootHash}:${fence.scope}" &&
            owner.generation == fence.generation) { "SNAPSHOT_JOB_CONFLICT: install fence account, root or scope changed" }
    }

    /** 被动安装依赖原传输 journal；本机 preview 依赖原会话的持久交付承诺。 */
    private suspend fun requireInstallSource(session: SyncPagedMergeSession, manifest: SyncPagedSnapshotManifest): SyncPagedSnapshotJournal.Stage? {
        val stage = receiveJournal.find(manifest.snapshotBundleId)
        if (stage != null) {
            check(stage.space == session.space && stage.peer == session.peerDeviceId &&
                stage.manifestJson == store.find(manifest.snapshotBundleId)?.manifestJson) {
                "SNAPSHOT_JOB_CONFLICT: original install transport source changed"
            }
            return stage
        }
        check(manifest.authorDeviceId == database.syncRuntimeDao().findDeviceIdentity()?.deviceId) {
            "SNAPSHOT_JOB_CONFLICT: original install transport source is missing"
        }
        deliveries.requireInstallSession(session, manifest)
        return null
    }
}
