package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.coroutines.sync.withLock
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
    @Inject lateinit var retention: SyncPagedSnapshotRetention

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

    /** 作者先验签，再收缺页，完整索引通过后按实际拥有者读取正文。 */
    suspend fun latest(context: Context, lanes: Set<String>): SyncPagedSnapshotManifest? {
        requireCurrentSession(context, lanes)
        context.authorize()
        val manifest = context.session.getLatestPagedSnapshot("WORKING", lanes.toList())
            ?: context.session.getLatestPagedSnapshot("GC_BASELINE", lanes.toList()) ?: return null
        requireTargetPeer(context.identity, manifest)
        validation.verifyAuthor(manifest)
        hold(context, manifest.snapshotBundleId)
        retention.supersede(manifest)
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
        context.identity.requireBinding(database)
        check(if (exact) lanes == context.identity.lanes else context.identity.lanes.containsAll(lanes)) {
            "LANE_POLICY_BLOCKED: paged session scope changed"
        }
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
