package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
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
    @Inject lateinit var genesis: SyncGenesisSnapshotService
    @Inject lateinit var remote: SyncRemoteApplyCoordinator
    @Inject lateinit var owners: SyncSnapshotSpaceOwner

    internal class Links(
        val blobs: SyncSnapshotBlobs,
        val auth: SyncSessionAuthority,
        val push: SyncLogPush,
        val progress: SyncSessionProgressLog,
    )

    /** 先修复可能只完成 Reader 事务的安装，再允许消费 Inbox 或公布覆盖。 */
    internal suspend fun resume(peer: SyncSessionPeer, capture: SyncLocalCapture): String? {
        val result = when {
            peer.paged -> paged.resume(peer.account, peer.space, peer.now)
            peer.binding.lifecycleState == SyncSpaceLifecycleState.REBASE_PREPARE.name -> resumeWire(peer, capture)
            else -> null
        }
        if (result != null) return result.snapshotBundleId
        val binding = database.syncRuntimeDao().findBindingBySpace(peer.space)
        if (binding?.lifecycleState != SyncSpaceLifecycleState.STAGING.name) return null
        return SyncSnapshotInstallJournal.read(database, peer.space)?.targetSnapshotBundleId
    }

    /** 旧格式只允许按原始范围与根继续，不能套用本轮远端头。 */
    private suspend fun resumeWire(peer: SyncSessionPeer, capture: SyncLocalCapture): AndroidSnapshotInstallResult? {
        val attempt = SyncSnapshotInstallJournal.readStarted(database, peer.space) ?: return null
        val scope = SyncSnapshotInstallJournal.scope(attempt)
        val dao = database.syncGenesisDao()
        val bundle = checkNotNull(dao.findBundle(attempt.targetSnapshotBundleId)) { "Unfinished Snapshot manifest is missing" }
        check(bundle.syncSpaceId == peer.space && bundle.rootHash == scope.rootHash) {
            "Unfinished Snapshot manifest does not match its install journal"
        }
        capture.preserve(peer)
        return installer.install(peer.account, bundle, dao.listShards(bundle.snapshotBundleId), peer.now, scope.installedLanes.toSet())
    }

    /** 分页固定协商域；每次传输复核配对公钥、当前授权和实时政策。 */
    internal fun open(peer: SyncSessionPeer, view: SyncRemoteWindow, links: Links): SyncSnapshotExchange {
        if (!peer.paged) return legacy(peer, links)
        val lanes = view.lanes
        val context = SyncPagedSessionSnapshots.Context(
            session = peer.session,
            now = peer.now,
            authorize = { links.auth.authorize(lanes, view) },
            fetchBlobs = links.blobs::fetchPaged,
            uploadBlobs = links.blobs::upload,
        )
        return SyncPagedExchange(paged, context, SyncPagedExchange.Input(peer, links, lanes))
    }

    /** Cloud 连接独占流式暂存和恢复发布入口。 */
    private fun legacy(peer: SyncSessionPeer, links: Links): SyncLegacyBaselineRecovery {
        val staging = SyncStreamStaging(peer, database.syncGenesisDao(), links.blobs)
        val input = SyncLegacyBaselineRecovery.Input(
            remote = remote, installer = installer, staging = staging, blobs = links.blobs, progress = links.progress,
        )
        val output = SyncLegacyPublication.Output(links.blobs, links.push, links.auth)
        return SyncLegacyBaselineRecovery(peer, input, SyncLegacyPublication(peer, genesis, output))
    }

    /** 尾部检查完成后仍由安装器在事务中复核 journal 与绑定。 */
    internal suspend fun activate(peer: SyncSessionPeer, view: SyncRemoteWindow, installed: String) {
        val publish: suspend () -> Unit = {
            installer.activateAfterTail(peer.account, installed, peer.now, view.paused)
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
        val initial = paged.latest(context, input.lanes) ?: return null
        val result = paged.observe(context, input.peer.account, initial)
        if (!result.mergeRequired) return result
        // 未见基线可能正是待应用聊天日志所缺的父实体。有缺口时立刻合并，不依赖后续 FULL 投递。
        if (result.staged != null && canFinishTail()) return result
        return SyncPagedSessionSnapshots.Observation(mergeRequired = false, staged = merge(initial))
    }

    /** 远端不存在对应目标时恢复本机历史，仍需本机尾部激活。 */
    override suspend fun baseline(lanes: Set<String>): String {
        requireScope(lanes)
        val target = paged.latest(context, lanes) ?: return rewind(lanes)
        return merge(target)
    }

    /** 双侧都有库时按固定范围合并、安装，再推送相同视图。 */
    private suspend fun merge(target: SyncPagedSnapshotManifest): String {
        input.links.progress.report("SYNCING_SNAPSHOT")
        val baseline = SyncPagedSessionSnapshots.Baseline(input.peer.account, input.peer.space, input.lanes, target = target)
        val merged = paged.mergeLocal(context, baseline)
        val installed = paged.install(context, baseline, merged)
        paged.push(context, SyncPagedSnapshotExport.Scope(merged.snapshotBundleId, input.lanes))
        return installed
    }

    /** 即使需要 OWNER 晋升对外变体，返回值也始终是本机 preview。 */
    override suspend fun rewind(lanes: Set<String>): String {
        requireScope(lanes)
        return paged.recover(context, SyncPagedSessionSnapshots.Recovery(
            baseline = SyncPagedSessionSnapshots.Baseline(input.peer.account, input.peer.space, lanes),
            pushOperations = input.links.push::push,
            retained = input.links.push::refresh,
            accept = input.links.auth::accept,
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
