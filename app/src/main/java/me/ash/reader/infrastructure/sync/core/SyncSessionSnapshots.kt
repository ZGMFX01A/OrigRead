package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.Json
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 基线和历史回退返回本机安装 ID；发布稳定基线返回对端已提交 ID，二者不能混用。 */
internal interface SyncSnapshotExchange {
    suspend fun baseline(lanes: Set<String>): String?
    suspend fun rewind(lanes: Set<String>): String?
    suspend fun publishGc(working: String, lanes: Set<String>, checkpoint: String): String
}

/** 恢复和激活以本机安装 journal 为准，不以对外发布状态替代。 */
class SyncSessionSnapshots @Inject constructor(
    private val database: AndroidDatabase,
    private val installer: AndroidSnapshotInstallService,
    private val paged: SyncPagedSessionSnapshots,
) {
    @Inject lateinit var pagedRecovery: SyncPagedInstallRecovery
    @Inject internal lateinit var legacySources: SyncLegacyPublication.Sources
    @Inject lateinit var remote: SyncRemoteApplyCoordinator
    @Inject lateinit var owners: SyncSnapshotSpaceOwner
    @Inject lateinit var auth: AndroidSyncAuthLedgerService
    @Inject lateinit var policy: SyncLocalLanePolicy

    internal class Links(
        val blobs: SyncSnapshotBlobs,
        val auth: SyncSessionAuthority,
        val push: SyncLogPush,
        val progress: SyncSessionProgressLog,
        val tailReady: suspend () -> Boolean,
    )

    /** 恢复格式由实际持久作业决定；当前连接没有原始身份时不能替它拉尾日志。 */
    internal suspend fun resume(peer: SyncSessionPeer, capture: SyncLocalCapture): String? {
        val owner = owners.current(peer.space)
        val pendingPaged = owners.installFence(peer.space) != null ||
            (owner != null && owner.state != "COMPLETED" && owner.identity.startsWith("install:"))
        if (pendingPaged) {
            check(peer.paged) { "SNAPSHOT_JOB_CONFLICT: unfinished paged installation requires its original connection" }
        }
        val started = SyncSnapshotInstallJournal.readStarted(database, peer.space)
        if (started != null) {
            if (!peer.paged) return resumeWire(peer, capture, started).snapshotBundleId
            requireSource(peer, started)
            return checkNotNull(pagedRecovery.resume(peer)).snapshotBundleId
        }
        if (peer.paged) pagedRecovery.resume(peer)?.let { return it.snapshotBundleId }
        val binding = database.syncRuntimeDao().findBindingBySpace(peer.space)
        if (binding?.lifecycleState != SyncSpaceLifecycleState.STAGING.name) return null
        return staged(peer).bundle.snapshotBundleId
    }

    private data class Staged(
        val ready: SyncRecoveryCapsuleEntity,
        val bundle: SyncSnapshotBundleEntity,
        val admission: SyncSnapshotInstallJournal.Admission,
    )

    /** 不得把被动接收、主动合并或云端安装产生的 STAGING 交给另一条连接。 */
    private suspend fun staged(peer: SyncSessionPeer, view: SyncRemoteWindow? = null): Staged {
        val ready = checkNotNull(SyncSnapshotInstallJournal.read(database, peer.space)) {
            "SNAPSHOT_JOB_CONFLICT: staging has no completed installation"
        }
        val bundle = requireSource(peer, ready)
        val admission = if (peer.paged) {
            pagedRecovery.requireStaged(peer, ready)
        } else {
            val current = view ?: SyncRemoteWindow(peer).also { it.refresh() }
            legacyAdmission(peer, current).also {
                it.requireAllowed(bundle, SyncSnapshotInstallJournal.scope(ready).installedLanes.toSet())
            }
        }
        return Staged(ready, bundle, admission)
    }

    /** 旧 journal 没有连接字段时，只接受原分页接收、交付记录或同根的流式来源。 */
    private suspend fun requireSource(peer: SyncSessionPeer, record: SyncRecoveryCapsuleEntity): SyncSnapshotBundleEntity {
        val scope = SyncSnapshotInstallJournal.scope(record)
        val bundle = checkNotNull(database.syncGenesisDao().findBundle(record.targetSnapshotBundleId)) {
            "REBASE_UNSAFE: unfinished Snapshot manifest is missing"
        }
        check(bundle.syncSpaceId == peer.space && bundle.rootHash == scope.rootHash &&
            (bundle.schemaVersion == PAGED_SNAPSHOT_FORMAT) == peer.paged) {
            "SNAPSHOT_JOB_CONFLICT: unfinished Snapshot space, root or format differs"
        }
        val source = scope.source
        if (source != null) source.requirePeer(peer)
        else if (!peer.paged) requireLegacySource(peer, bundle)
        return bundle
    }

    /** 历史单包作者与传输服务器不同；当前唯一端点也可能是原端点被移除后的替代者。 */
    private suspend fun requireLegacySource(peer: SyncSessionPeer, bundle: SyncSnapshotBundleEntity) {
        val stream = checkNotNull(database.syncGenesisDao().findStreamStage(peer.space, bundle.snapshotBundleId)) {
            "SNAPSHOT_JOB_CONFLICT: cannot establish original legacy Snapshot endpoint"
        }
        val manifest = Json.decodeFromString(SyncSnapshotStreamManifestWire.serializer(), stream.manifestJson)
        check(stream.state == "READY" && stream.transportPeerDeviceId == peer.negotiation.remoteDeviceId &&
            SyncSnapshotWireCodec.toInternalBundle(manifest) == bundle) {
            "SNAPSHOT_JOB_CONFLICT: legacy Snapshot stream source or root changed"
        }
    }

    /** 云服务只承载传输。用清单作者查当前授权，并同时检查协商范围和事务内最新的本机暂停策略。 */
    private fun legacyAdmission(peer: SyncSessionPeer, view: SyncRemoteWindow) =
        SyncSnapshotInstallJournal.Admission { bundle, lanes ->
            requireBinding(peer)
            val author = bundle.createdByDeviceId
            check(bundle.syncSpaceId == peer.space && remote.trustedPeer(peer.space, author)?.status == "ACTIVE" &&
                auth.findActiveGrant(peer.space, author) != null) {
                "AUTH_REVOKED: legacy Snapshot author is not active"
            }
            val current = policy.read(peer.space)
            check(view.lanes.containsAll(lanes) && lanes.all { current.enabled(it) }) {
                "LANE_POLICY_BLOCKED: legacy Snapshot scope is no longer available"
            }
        }

    /** 单包重入只接受原范围与根，重新读取的 journal 必须仍为同一任务。 */
    private suspend fun resumeWire(
        peer: SyncSessionPeer,
        capture: SyncLocalCapture,
        attempt: SyncRecoveryCapsuleEntity,
    ): AndroidSnapshotInstallResult {
        val bundle = requireSource(peer, attempt)
        val lanes = SyncSnapshotInstallJournal.scope(attempt).installedLanes.toSet()
        val view = SyncRemoteWindow(peer)
        view.refresh()
        val admission = legacyAdmission(peer, view)
        admission.requireAllowed(bundle, lanes)
        capture.preserve(peer.space, peer.limit, peer.now)
        val shards = database.syncGenesisDao().listShards(bundle.snapshotBundleId)
        check(SyncSnapshotInstallJournal.readStarted(database, peer.space) == attempt && requireSource(peer, attempt) == bundle) {
            "SNAPSHOT_JOB_CONFLICT: legacy Snapshot installation changed"
        }
        admission.requireAllowed(bundle, lanes)
        return SyncSnapshotInstallJournal.withSource(SyncInstallSource.outbound(peer), admission) {
            installer.install(SnapshotInstallTarget(peer.account, peer.now, lanes), bundle, shards)
        }
    }

    /** 分页固定协商域；每次传输复核配对公钥、当前授权和实时政策。 */
    internal fun open(peer: SyncSessionPeer, view: SyncRemoteWindow, links: Links): SyncSnapshotExchange {
        if (!peer.paged) return legacy(peer, view, links)
        val lanes = view.lanes
        val authorize: suspend () -> Unit = { links.auth.authorize(lanes, view) }
        val context = SyncPagedSessionSnapshots.Context(
            session = peer.session,
            now = peer.now,
            authorize = authorize,
            fetchBlobs = { index -> links.blobs.fetchPaged(index, authorize) },
            uploadBlobs = { index -> links.blobs.upload(index, authorize) },
            identity = SyncPagedMergeSession(peer.space, peer.account, peer.negotiation.remoteDeviceId, peer.options.endpointId, lanes),
            refreshCoverage = { links.push.refresh(); Unit },
            tailReady = links.tailReady,
        )
        return SyncPagedExchange(paged, context, SyncPagedExchange.Input(peer, links, lanes))
    }

    /** Cloud 连接独占流式暂存和恢复发布入口。 */
    private fun legacy(peer: SyncSessionPeer, view: SyncRemoteWindow, links: Links): SyncLegacyBaselineRecovery {
        val staging = SyncStreamStaging(peer, database.syncGenesisDao(), links.blobs)
        val input = SyncLegacyBaselineRecovery.Input(
            remote = remote, installer = installer, staging = staging, blobs = links.blobs, progress = links.progress,
            admission = legacyAdmission(peer, view),
        )
        val output = SyncLegacyPublication.Output(links.blobs, links.push, links.auth) { target, lanes ->
            requireBinding(peer)
            links.auth.authorize(lanes, view)
            if (target != null) input.admission.requireAllowed(target, lanes)
        }
        return SyncLegacyBaselineRecovery(peer, input, SyncLegacyPublication(peer, legacySources, output))
    }

    /** 尾部检查完成后仍由安装器在事务中复核 journal 与绑定。 */
    internal suspend fun activate(peer: SyncSessionPeer, view: SyncRemoteWindow, installed: String) {
        val publish: suspend () -> Unit = {
            val binding = database.syncRuntimeDao().findBindingBySpace(peer.space)
            val prepared = if (binding?.lifecycleState == SyncSpaceLifecycleState.STAGING.name) staged(peer, view) else null
            val admission = SyncSnapshotInstallJournal.Admission { bundle, lanes ->
                check(prepared != null && prepared.bundle == bundle && installed == bundle.snapshotBundleId &&
                    SyncSnapshotInstallJournal.read(database, peer.space) == prepared.ready) {
                    "SNAPSHOT_JOB_CONFLICT: staged installation changed before activation"
                }
                check(view.lanes.containsAll(lanes)) { "LANE_POLICY_BLOCKED: original installation scope is no longer available" }
                prepared.admission.requireAllowed(bundle, lanes)
            }
            SyncSnapshotInstallJournal.withSource(SyncInstallSource.outbound(peer), admission) {
                installer.activateAfterTail(SnapshotActivation(peer.account, peer.now, view.paused), installed)
            }
        }
        // 仅在最终短事务重新排队；网络拉取过程不阻塞同一空间的其他安装。
        if (peer.paged) owners.afterPending(peer.space, publish) else publish()
    }

    /** 长时间网络等待后不得使用已迁移到其他账户的空间绑定。 */
    internal suspend fun requireBinding(peer: SyncSessionPeer) {
        check(database.syncRuntimeDao().findBindingBySpace(peer.space)?.localAccountId == peer.account) {
            "REBASE_UNSAFE: Sync Space account binding changed"
        }
    }
}

/** LAN 对端的分页消费期覆盖安装、尾部、延迟正文和本轮 GC 发布。 */
internal class SyncPagedExchange(
    private val paged: SyncPagedSessionSnapshots,
    private val context: SyncPagedSessionSnapshots.Context,
    private val input: Input,
) : SyncSnapshotExchange {
    class Input(val peer: SyncSessionPeer, val links: SyncSessionSnapshots.Links, val lanes: Set<String>)

    /** 零前缀不能证明已观察过 Genesis，首次发现时要合并并回送完整视图。 */
    suspend fun observe(canFinishTail: suspend () -> Boolean): SyncPagedSessionSnapshots.Observation? {
        val resumed = paged.resumeMerge(context)
        // 原义务收口后仍要观察远端新头；不可用旧回执跳过前缀和待应用检查。
        val initial = paged.latest(context, input.lanes)
            ?: return resumed?.let { SyncPagedSessionSnapshots.Observation(mergeRequired = false, staged = it) }
        val result = paged.observe(context, input.peer.account, initial)
        if (!result.mergeRequired) return result
        // 未见基线可能正是待应用聊天日志所缺的父实体。有缺口时立刻合并，不依赖后续 FULL 投递。
        if ((result.staged != null || result.arriving) && canFinishTail()) return result
        return SyncPagedSessionSnapshots.Observation(mergeRequired = false, staged = merge(initial))
    }

    /** 远端不存在对应目标时恢复本机历史，仍需本机尾部激活。 */
    override suspend fun baseline(lanes: Set<String>): String {
        requireScope(lanes)
        paged.resumeMerge(context)
        val target = paged.latest(context, lanes) ?: return rewind(lanes)
        return merge(target)
    }

    /** 双侧都有库时按固定范围合并、安装，再推送相同视图。 */
    private suspend fun merge(target: SyncPagedSnapshotManifest): String {
        input.links.progress.report("SYNCING_SNAPSHOT")
        val baseline = SyncPagedSessionSnapshots.Baseline(input.peer.account, input.peer.space, input.lanes, target = target)
        val merged = paged.mergeLocal(context, baseline)
        val installed = paged.install(context, baseline, merged)
        paged.publishMerge(context, merged, target)
        return installed
    }

    /** 即使需要 OWNER 晋升对外变体，返回值也始终是本机 preview。 */
    override suspend fun rewind(lanes: Set<String>): String {
        requireScope(lanes)
        return paged.recover(context, SyncPagedSessionSnapshots.Recovery(
            baseline = SyncPagedSessionSnapshots.Baseline(input.peer.account, input.peer.space, lanes),
            pushOperations = input.links.push::push,
            retained = input.links.push::refresh,
            accept = { id, coverage -> input.links.auth.accept(id, coverage, context.authorize) },
        ))
    }

    /** 恢复前沿必须与授权回调覆盖的完整范围相同。 */
    private fun requireScope(lanes: Set<String>) {
        check(lanes == input.lanes) { "LANE_POLICY_BLOCKED: selected paged scope changed during transfer" }
    }

    /** 晋升固定变体后等待远端真实 commit。 */
    override suspend fun publishGc(working: String, lanes: Set<String>, checkpoint: String): String {
        check(input.lanes.containsAll(lanes)) { "LANE_POLICY_BLOCKED: GC scope exceeds paged session" }
        val id = paged.promoteGc(working, lanes, checkpoint to context.now)
        return paged.push(context, SyncPagedSnapshotExport.Scope(id, lanes))
    }

    /** 消费尚未发送或下载的清单引用，包含最后一次维护新增内容。 */
    suspend fun flush() = paged.flushLazyBlobs(context)

    /** 所有终态都归还本轮的消费租约。 */
    fun release() = paged.release(context)
}
