package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonPrimitive
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.core.SyncPagedMergeDelivery.Stage

/** 正文只适配真实拥有者索引，不构造虚假的旧格式 lane。 */
data class SyncSnapshotBlobIndex(val replicationLaneId: String, val blobManifestIndexJson: String, val blobReferenceIndexJson: String) {
    companion object {
        /** 旧非 LAN 接口的正文索引保持原来的显式契约。 */
        fun fromShard(shard: SyncSnapshotShardWire) = SyncSnapshotBlobIndex(shard.replicationLaneId,
            shard.blobManifestIndexJson ?: "[]", shard.blobReferenceIndexJson ?: "[]")
    }
}

/** 正式 LAN 会话调度完整分页、业务 Blob、因果合并和不可变 Recovery 晋升。 */
class SyncPagedSessionSnapshots @Inject constructor(
    private val database: AndroidDatabase,
    private val store: SyncPagedSnapshotStore,
    private val transfer: SyncPagedSnapshotTransfer,
) {
    @Inject lateinit var genesis: SyncGenesisSnapshotService
    @Inject lateinit var exporter: SyncPagedSnapshotExport
    @Inject lateinit var installer: SyncPagedSnapshotInstaller
    @Inject lateinit var validation: SyncPagedInstallValidation
    @Inject lateinit var merger: SyncPagedRecoveryMerge
    @Inject lateinit var promotion: SyncPagedSnapshotPromotion
    @Inject lateinit var runtime: SyncRuntimeCoordinator
    @Inject lateinit var owners: SyncSnapshotSpaceOwner
    @Inject lateinit var deliveries: SyncPagedMergeDelivery
    @Inject lateinit var receiveJournal: SyncPagedSnapshotJournal
    @Inject lateinit var jobs: SyncSnapshotJobs
    @Inject lateinit var auth: AndroidSyncAuthLedgerService
    @Inject lateinit var remote: SyncRemoteApplyCoordinator
    @Inject lateinit var localPolicy: SyncLocalLanePolicy
    data class Context(
        val session: SyncEndpointSession,
        val now: Long,
        val authorize: suspend () -> Unit,
        val fetchBlobs: suspend (SyncSnapshotBlobIndex) -> Unit,
        val uploadBlobs: suspend (SyncSnapshotBlobIndex) -> Unit,
        val identity: SyncPagedMergeSession,
        val refreshCoverage: suspend () -> Unit,
        val tailReady: suspend () -> Boolean,
    ) {
        // 队列归属单次 Peer 会话，失败时随 Context 释放，不跨并发会话共享可变状态。
        internal val lazyDownloads = linkedMapOf<String, SyncPagedSnapshotManifest>()
        internal val lazyUploads = linkedMapOf<String, SyncPagedSnapshotManifest>()
        internal val leases = linkedMapOf<String, String>()
        internal val mergeDeliveries = linkedMapOf<String, SyncPagedMergeDelivery.Pending>()
        internal var recoveryPrepared = false
        // 只表示本轮传输取得真实进展，绝不推进收件或已应用回执。
        internal var arriving: String? = null
    }
    data class Baseline(val accountId: Int, val space: String, val lanes: Set<String>, val target: SyncPagedSnapshotManifest? = null)
    data class Recovery(val baseline: Baseline, val pushOperations: suspend () -> Unit,
        val retained: suspend () -> SyncCoverage, val accept: suspend (String, SyncCoverage?) -> SyncAuthProtocolObject)

    /** 回收与本空间的捕获、安装和合并串行，不用一个空间的保护清单清理其他空间。 */
    suspend fun collectUnused(space: String, now: Long) = owners.afterPending(space) {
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
        val protected = database.openHelper.writableDatabase.query(
            "SELECT targetSnapshotBundleId FROM sync_recovery_capsule WHERE syncSpaceId=?", arrayOf(space),
        ).use { cursor -> mutableSetOf<String>().apply { while (cursor.moveToNext()) add(cursor.getString(0)) } }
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

    /** 作者先验签，再收缺页，完整索引通过后按实际拥有者读取正文。 */
    suspend fun latest(context: Context, lanes: Set<String>): SyncPagedSnapshotManifest? {
        requireCurrentSession(context, lanes)
        context.authorize()
        val manifest = context.session.getLatestPagedSnapshot("WORKING", lanes.toList())
            ?: context.session.getLatestPagedSnapshot("GC_BASELINE", lanes.toList()) ?: return null
        requireTargetPeer(context.identity, manifest)
        validation.verifyAuthor(manifest)
        hold(context, manifest.snapshotBundleId)
        owners.afterPending(manifest.syncSpaceId) {
            val protected = deliveries.protectedRoots(manifest.syncSpaceId).toMutableSet()
            owners.current(manifest.syncSpaceId)?.takeIf { it.state != "COMPLETED" }?.let { owner ->
                SyncPagedMergeOwnerIdentityCodec.decode(owner.identity)?.let { protected.add(it.targetBundleId) }
            }
            store.lifecycle.supersedeDownloads(manifest, protected)
        }
        val variant = if (manifest.snapshotClass == SyncSnapshotClass.WORKING.name)
            promotion.variantId(manifest, SyncSnapshotClass.GC_BASELINE.name) else null
        val before = variant?.let { receiveJournal.promotion(manifest, it) }
        transfer.receive(SyncPagedSnapshotTransfer.Options(manifest, context.session, context.authorize, context.now))
        verifyForSession(manifest)
        context.lazyDownloads[manifest.snapshotBundleId] = manifest
        for (index in blobIndexes(manifest, articles = false)) {
            context.authorize()
            context.fetchBlobs(index)
        }
        context.arriving = null
        val inbound = variant?.let { receiveJournal.promotion(manifest, it) }
        if (inbound != null) {
            // 不能在持有空间锁时等提交。作业尚未受理时，只有新清单或新增页能让出一次合并机会。
            jobs.awaitCommit(inbound.input)
            if (receiveJournal.advanced(before, inbound)) {
                context.arriving = manifest.snapshotBundleId
            }
        }
        return manifest
    }

    /** 页面 commit 是真实业务安装，不能用发送页计数冒充完成。 */
    suspend fun push(context: Context, scope: SyncPagedSnapshotExport.Scope): String {
        requireCurrentSession(context, scope.selectedLanes ?: context.identity.lanes, exact = false)
        context.authorize()
        val manifest = exporter.manifest(scope)
        requireCurrentSession(context, manifest.lanes.map { it.replicationLaneId }.toSet(), exact = false)
        hold(context, manifest.snapshotBundleId)
        verifyForSession(manifest)
        // 延迟队列保存清单身份，不在元数据阶段反复查找所有文章引用。
        if (manifest.lanes.any { it.replicationLaneId == SyncReplicationLane.ARTICLE_STATE.wireName }) {
            context.lazyUploads[manifest.snapshotBundleId] = manifest
        }
        for (index in blobIndexes(manifest, articles = false)) {
            context.authorize()
            context.uploadBlobs(index)
        }
        transfer.push(SyncPagedSnapshotTransfer.Options(manifest, context.session, context.authorize, context.now))
        return manifest.snapshotBundleId
    }

    /** 网络收发已完成后单独固定 AUTH；验证结束即释放屏障，正文传输不占用此锁。 */
    private suspend fun verifyForSession(manifest: SyncPagedSnapshotManifest) = database.syncProjectionMutex.withLock {
        validation.verifyWithinProjectionBarrier(manifest)
    }

    /** 每个 Peer 使用自己的队列；正文引用仍从持久索引逐条读取。 */
    suspend fun flushLazyBlobs(context: Context) {
        for (manifest in context.lazyUploads.values) {
            requireCurrentSession(context, manifest.lanes.map { it.replicationLaneId }.toSet(), exact = false)
            for (index in blobIndexes(manifest, articles = true)) {
                context.authorize()
                context.uploadBlobs(index)
            }
        }
        for (manifest in context.lazyDownloads.values) {
            requireCurrentSession(context, manifest.lanes.map { it.replicationLaneId }.toSet())
            for (index in blobIndexes(manifest, articles = true)) {
                context.authorize()
                context.fetchBlobs(index)
            }
        }
        if (context.mergeDeliveries.isNotEmpty()) {
            context.refreshCoverage()
            context.authorize()
            requireCurrentSession(context, context.identity.lanes)
            if (!context.tailReady()) return
        }
        // 没有合并时也真实消费过原根；只在所有引用成功后交还主动拉取的预算。
        for (bundle in context.lazyDownloads.keys) store.lifecycle.finishDownload(bundle)
        for (delivery in context.mergeDeliveries.values) {
            deliveries.completed(delivery, context.lazyUploads.keys, context.lazyDownloads.keys)
        }
        context.mergeDeliveries.clear()
        context.lazyUploads.clear()
        context.lazyDownloads.clear()
    }

    private data class Installation(val manifest: SyncPagedSnapshotManifest, val owner: SyncSnapshotSpaceOwner.Record)

    /** 选根后可能长时间等待网络，安装器领取代次时必须原子比对原 owner，不得覆盖后来的新安装。 */
    internal suspend fun resume(peer: SyncSessionPeer): AndroidSnapshotInstallResult? {
        val selected = owners.afterPending(peer.space) { pendingInstall(peer) } ?: return null
        val manifest = selected.manifest
        val view = SyncRemoteWindow(peer)
        view.refresh()
        val session = SyncPagedMergeSession(peer.space, peer.account, peer.negotiation.remoteDeviceId, peer.options.endpointId, view.lanes)
        val scope = manifest.lanes.map { it.replicationLaneId }.toSet()
        requireBinding(session)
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
        requireBinding(session)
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

    internal data class Observation(val mergeRequired: Boolean, val staged: String? = null, val arriving: Boolean = false)

    /** 接收页期间可能已有同空间安装在建索引。等其退出再判断，不能拿旧 CORE 观察触发一次全库合并。 */
    internal suspend fun observe(context: Context, account: Int, target: SyncPagedSnapshotManifest): Observation =
        owners.afterPending(target.syncSpaceId) {
            // 此处仅读取本地授权和策略；网络收发、合并和捕获均在准入锁外进行。
            context.authorize()
            val binding = database.syncRuntimeDao().findBinding(account)
            check(binding != null && binding.syncSpaceId == target.syncSpaceId) {
                "REBASE_UNSAFE: account changed during Snapshot observation"
            }
            check(binding.lifecycleState != SyncSpaceLifecycleState.REBASE_PREPARE.name) {
                "SNAPSHOT_JOB_CONFLICT: incomplete installation must resume before observing Genesis"
            }
            val staged = if (binding.lifecycleState == SyncSpaceLifecycleState.STAGING.name) {
                SyncSnapshotInstallJournal.read(database, target.syncSpaceId)?.targetSnapshotBundleId
            } else null
            // CORE 已到而 FULL 尚未入队时，忠实保留未见域，不能用 CORE 回执推断已观察全部域。
            Observation(mergeRequired = hasUnobservedGenesis(target), staged = staged,
                arriving = context.arriving == target.snapshotBundleId)
        }

    /** Genesis 可以具有零前缀，是否已经观察必须读取轻量基线身份。 */
    private suspend fun hasUnobservedGenesis(manifest: SyncPagedSnapshotManifest): Boolean {
        val observed = runtime.observedGenesisBaselines(manifest.syncSpaceId)
        return manifest.lanes.any { lane -> store.records(SyncPagedSnapshotStore.RecordFilter(manifest.snapshotBundleId,
            lane.replicationLaneId, "GENESIS")).any {
            it.value.getValue("genesisBaselineId").jsonPrimitive.content !in observed[lane.replicationLaneId].orEmpty()
        } }
    }

    /** 两侧已有库都进入完整固定视图，保留因果候选、删除见证与 Genesis 观察。 */
    suspend fun mergeLocal(context: Context, input: Baseline): SyncPagedSnapshotManifest {
        requireCurrentSession(context, input.lanes)
        context.authorize()
        check(input.accountId == context.identity.accountId && input.space == context.identity.space) {
            "SPACE_MISMATCH: paged merge account or space changed"
        }
        check(merger.pendingInput(owners.current(input.space), context.identity) == null) {
            "SNAPSHOT_JOB_CONFLICT: resume original merge before capturing another root"
        }
        input.target?.let { requireTargetPeer(context.identity, it) }
        val cut = genesis.runPaged(SyncGenesisSnapshotService.PagedRunOptions(input.accountId, input.space, now = context.now))
        hold(context, cut.snapshotBundleId)
        input.target?.let { hold(context, it.snapshotBundleId) }
        val local = exporter.manifest(SyncPagedSnapshotExport.Scope(cut.snapshotBundleId, input.lanes))
        return input.target?.let { target ->
            merger.merge(SyncPagedRecoveryMerge.Options(local, target, context.now), SyncPagedRecoveryMerge.OwnerContext(context.identity))
        } ?: local
    }

    /** 安装调用真实跨库 journal，调用方仍需完成现有 STAGING tail 激活。 */
    suspend fun install(context: Context, input: Baseline, manifest: SyncPagedSnapshotManifest): String {
        requireCurrentSession(context, input.lanes)
        check(input.accountId == context.identity.accountId && input.space == context.identity.space &&
            manifest.syncSpaceId == input.space && manifest.lanes.map { it.replicationLaneId }.toSet() == input.lanes) {
            "LANE_POLICY_BLOCKED: paged install scope or account changed"
        }
        hold(context, manifest.snapshotBundleId)
        context.authorize()
        val source = SyncInstallSource(account = input.accountId, peer = context.identity.peerDeviceId,
            endpoint = context.identity.endpointId, paged = true, inbound = false)
        return installer.install(SyncPagedSnapshotInstaller.Options(
            accountId = input.accountId, manifest = manifest, now = context.now, source = source,
        )).snapshotBundleId
    }

    /** 先恢复持久 owner 的原双根，再重放未完成的安装、发布和正文交付。 */
    internal suspend fun resumeMerge(context: Context): String? {
        if (context.recoveryPrepared) return null
        val identity = context.identity
        requireCurrentSession(context, identity.lanes)
        context.authorize()
        val record = owners.afterPending(identity.space) { owners.current(identity.space) }
        merger.pendingInput(record, identity)?.let { fixed ->
            context.authorize()
            requireTargetPeer(identity, fixed.options.target)
            merger.merge(fixed.options.copy(now = context.now), fixed.owner)
        }
        var installed: String? = null
        val deliveriesToResume = deliveries.pending(identity)
        for (pending in deliveriesToResume) {
            installed = resumeDelivery(context, pending) ?: installed
        }
        // 重连若真正提交了远端安装，下一次拉取前必须换掉提交前的 retained/received。
        if (deliveriesToResume.any { it.stage != Stage.MERGE_PUBLISHED }) context.refreshCoverage()
        context.recoveryPrepared = true
        return installed
    }

    /** 正常路径与断线恢复使用同一份持久交付承诺。 */
    suspend fun publishMerge(context: Context, preview: SyncPagedSnapshotManifest, target: SyncPagedSnapshotManifest) {
        val pending = deliveries.pending(context.identity).single { it.preview.snapshotBundleId == preview.snapshotBundleId }
        check(pending.preview == preview && pending.target == target && pending.stage != Stage.MERGE_PREVIEW) {
            "SNAPSHOT_JOB_CONFLICT: merge publication changed or was not installed"
        }
        publishDelivery(context, pending)
    }

    /** 新安装可替换空间 READY；旧义务只补未完成的阶段，不能回装已消费的旧根。 */
    private suspend fun resumeDelivery(context: Context, pending: SyncPagedMergeDelivery.Pending): String? {
        requireTargetPeer(context.identity, pending.target)
        context.authorize()
        hold(context, pending.preview.snapshotBundleId)
        hold(context, pending.target.snapshotBundleId)
        validation.verifyAuthor(pending.local)
        verifyForSession(pending.preview)
        verifyForSession(pending.target)
        val installed = if (pending.stage == Stage.MERGE_PREVIEW) {
            val baseline = Baseline(context.identity.accountId, context.identity.space, context.identity.lanes, pending.target)
            install(context, baseline, pending.preview)
        } else null
        publishDelivery(context, pending)
        return installed
    }

    /** 只有真实 commit 后才跳过重发；发布后的延迟正文仍需双向消费。 */
    private suspend fun publishDelivery(context: Context, pending: SyncPagedMergeDelivery.Pending) {
        val preview = pending.preview
        context.lazyUploads[preview.snapshotBundleId] = preview
        context.lazyDownloads[pending.target.snapshotBundleId] = pending.target
        if (pending.stage != Stage.MERGE_PUBLISHED) {
            push(context, SyncPagedSnapshotExport.Scope(preview.snapshotBundleId, context.identity.lanes))
            deliveries.published(pending)
        }
        context.mergeDeliveries[pending.capsuleId] = pending.copy(stage = Stage.MERGE_PUBLISHED)
    }

    /** 只有稳定 GC 可以在协商范围内另行收窄，并由签名清单绑定实际域。 */
    private suspend fun requireCurrentSession(context: Context, lanes: Set<String>, exact: Boolean = true) {
        requireBinding(context.identity)
        check(if (exact) lanes == context.identity.lanes else context.identity.lanes.containsAll(lanes)) {
            "LANE_POLICY_BLOCKED: paged session scope changed"
        }
    }

    /** 长时间同步后须复核账户双向绑定、端点启用状态以及 LAN 设备归属。 */
    private suspend fun requireBinding(identity: SyncPagedMergeSession) {
        val runtime = database.syncRuntimeDao()
        check(runtime.findBinding(identity.accountId)?.syncSpaceId == identity.space &&
            runtime.findBindingBySpace(identity.space)?.localAccountId == identity.accountId) {
            "SPACE_MISMATCH: paged session binding changed"
        }
        if (identity.endpointId != null) identity.requireEndpoint(database.syncEndpointDao())
    }

    /** 主动拉取的 latest 只导出对端自己签发的根，没有被动 PUT 的 receive journal。 */
    private fun requireTargetPeer(session: SyncPagedMergeSession, manifest: SyncPagedSnapshotManifest) {
        check(manifest.syncSpaceId == session.space && manifest.authorDeviceId == session.peerDeviceId) {
            "SNAPSHOT_JOB_CONFLICT: original merge target belongs to another peer or space"
        }
        check(manifest.lanes.map { it.replicationLaneId }.toSet() == session.lanes) {
            "LANE_POLICY_BLOCKED: original merge target scope changed"
        }
    }

    /** 操作已全部保留时直接发送；真实历史缺口才由 OWNER 接受最终不可变身份。 */
    suspend fun recover(context: Context, input: Recovery): String {
        val preview = mergeLocal(context, input.baseline)
        // 本机安装的是 preview；对外晋升的变体身份不能用来激活本机 journal。
        val installed = install(context, input.baseline, preview)
        input.pushOperations()
        if (coverageDominates(input.retained(), preview.coverage)) {
            push(context, SyncPagedSnapshotExport.Scope(preview.snapshotBundleId, input.baseline.lanes))
            return installed
        }
        val id = promotion.variantId(preview, SyncSnapshotClass.BOOTSTRAP_RECOVERY.name)
        val acceptance = input.accept(id, input.baseline.target?.coverage)
        val recovery = promotion.promote(SyncPagedSnapshotPromotion.Options(preview,
            SyncSnapshotClass.BOOTSTRAP_RECOVERY.name, acceptance.authObjectId, context.now))
        push(context, SyncPagedSnapshotExport.Scope(recovery.snapshotBundleId, input.baseline.lanes))
        context.authorize()
        context.session.acceptRecoverySnapshot(recovery.snapshotBundleId, acceptance)
        return installed
    }

    /** GC 晋升同样使用固定 scope 和新 ID，失败必须显式暴露。 */
    suspend fun promoteGc(bundleId: String, lanes: Set<String>, checkpoint: Pair<String, Long>): String {
        val source = exporter.manifest(SyncPagedSnapshotExport.Scope(bundleId, lanes))
        return promotion.promote(SyncPagedSnapshotPromotion.Options(source, SyncSnapshotClass.GC_BASELINE.name,
            checkpoint.first, checkpoint.second)).snapshotBundleId
    }

    /** finally 释放本轮全部消费根；失败队列不会遗留给其他会话。 */
    fun release(context: Context) {
        var failure: Exception? = null
        for ((bundle, owner) in context.leases) {
            try {
                store.lifecycle.release(bundle, owner)
            } catch (error: Exception) {
                // 一个根释放失败也要尝试归还其他租约，保留首个失败和后续原因。
                val primary = failure ?: error
                if (primary !== error) primary.addSuppressed(error)
                failure = primary
            }
        }
        context.leases.clear()
        context.mergeDeliveries.clear()
        context.lazyDownloads.clear()
        context.lazyUploads.clear()
        failure?.let { throw it }
    }

    /** 每个根的租约覆盖页面、安装、合并以及延迟正文消费。 */
    private fun hold(context: Context, bundle: String) {
        context.leases.getOrPut(bundle) { store.lifecycle.hold(bundle) }
    }

    /** 每个拥有者单独沿用正文的授权接口，内存与当前记录有关而不与总库大小有关。 */
    private fun blobIndexes(manifest: SyncPagedSnapshotManifest, articles: Boolean): Sequence<SyncSnapshotBlobIndex> = sequence {
        for (lane in manifest.lanes) {
            if ((lane.replicationLaneId == SyncReplicationLane.ARTICLE_STATE.wireName) != articles) continue
            for (reference in store.records(SyncPagedSnapshotStore.RecordFilter(manifest.snapshotBundleId, lane.replicationLaneId, "BLOB_REFERENCE"))) {
                val hash = reference.value.getValue("hash").jsonPrimitive.content
                val blob = checkNotNull(store.records(SyncPagedSnapshotStore.RecordFilter(manifest.snapshotBundleId,
                    lane.replicationLaneId, "BLOB_MANIFEST", blobHash = hash)).firstOrNull()) { "SNAPSHOT_CORRUPTED: Blob reference lacks manifest" }
                yield(SyncSnapshotBlobIndex(lane.replicationLaneId, JsonArray(listOf(blob.value)).toString(), JsonArray(listOf(reference.value)).toString()))
            }
        }
    }
}
