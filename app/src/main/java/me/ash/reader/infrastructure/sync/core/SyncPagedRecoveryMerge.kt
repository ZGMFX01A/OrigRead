package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 两个完整分页视图在持久索引中合并，正文、全部候选和实际 Blob 引用从不汇总为 lane 数组。 */
class SyncPagedRecoveryMerge @Inject constructor(
    private val database: AndroidDatabase,
    private val store: SyncPagedSnapshotStore,
    private val keys: SyncDeviceSigningKeyStore,
) {
    @Inject lateinit var validation: SyncPagedInstallValidation
    @Inject lateinit var entities: SyncPagedRecoveryEntities
    @Inject lateinit var blobs: SyncPagedRecoveryBlobs
    @Inject lateinit var writers: SyncSnapshotPageWriterFactory
    @Inject lateinit var graph: SyncPagedRecoveryGraph
    @Inject lateinit var aliasDeletes: SyncPagedRecoveryAliasDeletes
    @Inject lateinit var owners: SyncSnapshotSpaceOwner
    @Inject lateinit var deliveries: SyncPagedMergeDelivery
    data class Options(val local: SyncPagedSnapshotManifest, val target: SyncPagedSnapshotManifest, val now: Long)
    internal data class OwnerContext(val session: SyncPagedMergeSession, val fixedIdentity: String? = null)
    internal data class FixedInput(val options: Options, val owner: OwnerContext)
    private data class Output(val bundleId: String, val writer: SyncSnapshotPageWriter)

    /** 私有不可变输出先构造；只有按当前 authority 复核成功后才原子发布 Reader 目录。 */
    internal suspend fun merge(options: Options, owner: OwnerContext): SyncPagedSnapshotManifest {
        requireSession(options, owner.session)
        val identity = ownerIdentity(options, owner.session)
        val bundleId = SyncPagedMergeOwnerIdentityCodec.BUNDLE_PREFIX + mergeIdentity(options)
        val fixed = owner.fixedIdentity ?: SyncPagedMergeOwnerIdentityCodec.encode(identity)
        return owners.run(SyncSnapshotSpaceOwner.Input(options.local.syncSpaceId, fixed, "MERGE")) {
            check(!database.inTransaction()) { "Snapshot merge must not inherit a Reader transaction" }
            requireSameScope(options)
            store.lifecycle.protectInputs(bundleId, setOf(options.local.snapshotBundleId, options.target.snapshotBundleId))
            val lease = store.lifecycle.hold(bundleId)
            try {
                database.syncProjectionMutex.withLock {
                    SyncSnapshotTrace.suspendPhase("merge.verify_local", options.local.snapshotBundleId) {
                        validation.verifyWithinProjectionBarrier(options.local)
                    }
                    SyncSnapshotTrace.suspendPhase("merge.verify_target", options.target.snapshotBundleId) {
                        validation.verifyWithinProjectionBarrier(options.target)
                    }
                }
                // 不把 CPU/私有库写入放在 Reader 事务中；该同步构建没有挂起点或 Reader 访问。
                val manifest = SyncSnapshotTrace.suspendPhase("merge.detached_build", bundleId) {
                    withContext(Dispatchers.Default) { build(options, bundleId) }
                }
                publish(options, manifest, identity)
            } finally {
                store.lifecycle.release(bundleId, lease)
            }
        }
    }

    /** 恢复的两个根必须仍属于当前 account、签名作者和完整协商域。 */
    private suspend fun requireSession(options: Options, session: SyncPagedMergeSession) {
        val local = options.local
        val target = options.target
        val binding = database.syncRuntimeDao().findBinding(session.accountId)
        check(session.space == local.syncSpaceId && session.space == target.syncSpaceId &&
            binding?.syncSpaceId == session.space && database.syncRuntimeDao().findBindingBySpace(session.space)?.localAccountId == session.accountId) {
            "SPACE_MISMATCH: paged merge account binding changed"
        }
        val lanes = local.lanes.map { it.replicationLaneId }.toSet()
        check(lanes == session.lanes && target.lanes.map { it.replicationLaneId }.toSet() == session.lanes) {
            "LANE_POLICY_BLOCKED: paged merge scope changed"
        }
        val device = checkNotNull(database.syncRuntimeDao().findDeviceIdentity()) { "Sync Device Identity is not initialized" }
        val source = database.syncGenesisDao().findBundle(local.sourceSnapshotBundleId)
        check(local.authorDeviceId == device.deviceId && source?.syncSpaceId == session.space &&
            source.createdByDeviceId == device.deviceId) {
            "SNAPSHOT_JOB_CONFLICT: local merge root no longer belongs to this device and space"
        }
    }

    /** 本轮恢复身份记录完整根 pair 和传输 session，所有新 owner 都能冷启动还原输入。 */
    private fun ownerIdentity(options: Options, session: SyncPagedMergeSession) = SyncPagedMergeOwnerIdentity(
        space = session.space,
        localBundleId = options.local.snapshotBundleId,
        localRootHash = options.local.rootHash,
        targetBundleId = options.target.snapshotBundleId,
        targetRootHash = options.target.rootHash,
        accountId = session.accountId,
        peerDeviceId = session.peerDeviceId,
        endpointId = session.endpointId,
        lanes = session.lanes.sorted(),
        pipelineRevision = PIPELINE_REVISION,
    )

    /** 兼容曾把 phase 改写为 CANCEL_REQUESTED 的旧控制记录，按持久身份区分业务作业。 */
    internal fun pendingInput(record: SyncSnapshotSpaceOwner.Record?, session: SyncPagedMergeSession): FixedInput? {
        if (record == null || record.state == "COMPLETED" || !record.identity.startsWith("merge:")) return null
        check(record.space == session.space) { "SPACE_MISMATCH: paused merge belongs to another space" }
        val encoded = SyncPagedMergeOwnerIdentityCodec.decode(record.identity)
        val options = if (encoded == null) pendingLegacy(record, session) else pendingEncoded(encoded, session)
        requireSameScope(options)
        return FixedInput(options, OwnerContext(session, record.identity))
    }

    /** 领取身份后、写入 job_input 前崩溃时可从 owner 还原双根；已有依赖则必须精确匹配。 */
    private fun pendingEncoded(identity: SyncPagedMergeOwnerIdentity, session: SyncPagedMergeSession): Options {
        identity.requireSession(session)
        val local = store.verifiedInput(session.space, identity.localBundleId)
        val target = store.verifiedInput(session.space, identity.targetBundleId)
        val options = Options(local, target, System.currentTimeMillis())
        check(ownerIdentity(options, session) == identity) { "SNAPSHOT_JOB_CONFLICT: original merge roots changed" }
        val jobId = SyncPagedMergeOwnerIdentityCodec.BUNDLE_PREFIX + mergeIdentity(options)
        val saved = store.lifecycle.inputs(jobId).toSet()
        check(saved.isEmpty() || saved == setOf(identity.localBundleId, identity.targetBundleId)) {
            "SNAPSHOT_JOB_CONFLICT: original merge job_input differs from owner"
        }
        return options
    }

    /** 旧摘要不含连接身份，只能按原双根、作者和有序摘要确定哪一份是当前对端签出的输入。 */
    private fun pendingLegacy(record: SyncSnapshotSpaceOwner.Record, session: SyncPagedMergeSession): Options {
        val job = checkNotNull(SyncPagedMergeOwnerIdentityCodec.legacyJobBundleId(record.identity)) {
            "SNAPSHOT_JOB_CONFLICT: invalid legacy merge identity"
        }
        val inputs = store.lifecycle.inputs(job).map { store.verifiedInput(session.space, it) }
        val target = inputs.singleOrNull { it.authorDeviceId == session.peerDeviceId }
        val local = inputs.singleOrNull { it.authorDeviceId != session.peerDeviceId }
        check(target != null && local != null) { "REBASE_UNSAFE: missing original signed merge inputs" }
        val options = Options(local, target, System.currentTimeMillis())
        check("merge:" + mergeIdentity(options) == record.identity) {
            "REBASE_UNSAFE: legacy merge roots do not match its owner identity"
        }
        return options
    }

    /** 权威变化时退出写事务重准备，完整字段校验不占用 Reader 写事务。 */
    private suspend fun publish(
        options: Options,
        manifest: SyncPagedSnapshotManifest,
        identity: SyncPagedMergeOwnerIdentity,
    ): SyncPagedSnapshotManifest {
        repeat(SNAPSHOT_PUBLICATION_ATTEMPTS) {
            SyncSnapshotCancellation.checkpoint()
            try {
                val inputs = listOf(options.local, options.target, manifest)
                database.syncProjectionMutex.withLock {
                    for (input in inputs) validation.verifyWithinProjectionBarrier(input)
                    database.withTransaction {
                        for (input in inputs) validation.verifyWithinDatabaseTransaction(input)
                        check(database.syncRuntimeDao().findBindingBySpace(identity.space)?.localAccountId == identity.accountId) {
                            "SPACE_MISMATCH: merge account changed during construction"
                        }
                        deliveries.record(identity, manifest)
                    }
                }
                return manifest
            } catch (error: IllegalStateException) {
                // 仅修订竞争重试，签名、授权、取消和存储失败继续暴露。
                if (!snapshotRevisionConflict(error)) throw error
            }
        }
        return snapshotNeedsStableInput()
    }

    /** 工作索引仅私有可见，所有业务合并成功后输出字节页并原子发布清单。 */
    private fun build(options: Options, bundleId: String): SyncPagedSnapshotManifest {
        val index = SyncPagedRecoveryIndex(options.local.snapshotBundleId, options.target.snapshotBundleId, "$bundleId:index",
            options.local.lanes.map { it.replicationLaneId })
        val existing = store.find(bundleId)
        if (existing?.state == "VERIFIED") {
            // 进程也可能在页发布成功、工作索引清理前退出。
            val manifest = store.verifiedInput(options.local.syncSpaceId, bundleId)
            store.discardCapture(index.workId)
            return manifest
        }
        if (store.find(index.workId) == null) {
            store.database.beginTransaction()
            try {
                store.beginCapture(SyncPagedSnapshotStore.Capture(index.workId, options.local.syncSpaceId, options.now))
                store.database.setTransactionSuccessful()
            } finally {
                // 初始化只创建私有工作身份，不包含字段合并或正文转换。
                store.database.endTransaction()
            }
        }
        SyncSnapshotTrace.phase("merge.entities", bundleId) { entities.merge(index) }
        SyncSnapshotTrace.phase("merge.shared", bundleId) { copySharedRecords(index) }
        SyncSnapshotTrace.phase("merge.alias_deletes", bundleId) { aliasDeletes.reconcile(index) }
        SyncSnapshotTrace.phase("merge.graph", bundleId) { graph.reconcile(index) }
        SyncSnapshotTrace.phase("merge.blobs", bundleId) { blobs.merge(index) }
        SyncSnapshotCancellation.checkpoint()
        // 恢复保留输出记录和复制断点；重写的完整页面必须通过既有摘要相等检查。
        if (existing == null) store.beginCapture(SyncPagedSnapshotStore.Capture(bundleId, options.local.syncSpaceId, options.now))
        else check(existing.state == "CAPTURING") { "SNAPSHOT_CONFLICT: recovery output is not a private capture" }
        val writer = writers.create(bundleId)
        SyncSnapshotTrace.phase("merge.write_pages", bundleId) {
            SyncSnapshotOutputRecords.write(SyncSnapshotOutputRecords.Options(store = store, index = index, outputBundleId = bundleId, writer = writer))
        }
        val fixed = options.copy(now = store.captureTime(index.workId))
        val manifest = SyncSnapshotTrace.phase("merge.finish_pages", bundleId) { finish(fixed, Output(bundleId, writer)) }
        SyncSnapshotTrace.phase("merge.publish_pages", bundleId) { store.publish(manifest, options.now) }
        store.discardCapture(index.workId)
        return manifest
    }

    /** 本机 CORE/AUTH 不引入未经本机账本验证的新权限，Genesis 观察及别名边取并集。 */
    private fun copySharedRecords(index: SyncPagedRecoveryIndex) {
        val buffered = SyncBufferedSnapshotCapture(store)
        for (lane in index.lanes) {
            // 共享副本只使用 AUTH/CORE；其他 lane 的正文与候选已由实体合并负责。
            val shared = if (lane == "AUTH" || lane == "CORE_META")
                store.records(SyncPagedSnapshotStore.RecordFilter(index.localId, lane)) else emptySequence()
            for (record in shared) {
                if (lane == "AUTH" || (lane == "CORE_META" && record.kind !in setOf("ALIAS_EDGE", "GENESIS", "TOMBSTONE"))) {
                    buffered.writeRecord(index.workId, lane, record)
                }
            }
            for (id in listOf(index.localId, index.targetId)) {
                val observations = store.records(SyncPagedSnapshotStore.RecordFilter(id, lane, "GENESIS"))
                val aliases = store.records(SyncPagedSnapshotStore.RecordFilter(id, lane, "ALIAS_EDGE"))
                for (record in observations + aliases) buffered.writeRecord(index.workId, lane, record)
            }
        }
        buffered.flush()
    }

    /** 合并前缀都由某个完整输入支配，不凭页面数或最大操作号制造连续知识。 */
    private fun finish(options: Options, output: Output): SyncPagedSnapshotManifest {
        val local = options.local
        val target = options.target
        val coverage = local.lanes.associate { descriptor ->
            val lane = descriptor.replicationLaneId
            lane to (local.coverage[lane].orEmpty().keys + target.coverage[lane].orEmpty().keys).associateWith { actor ->
                maxOf(local.coverage[lane]?.get(actor) ?: 0L, target.coverage[lane]?.get(actor) ?: 0L)
            }
        }
        val lanes = output.writer.finish(coverage.mapValues { (lane, actors) -> SyncGenesisCodec.encodeFrontiers(mapOf(lane to actors)) })
        // 策略与选定域沿用本地已验证捕获，具体内容只影响 bundle/root，不影响同策略后继回收。
        val unsigned = local.copy(snapshotBundleId = output.bundleId,
            capturedAt = options.now, coverage = coverage, lanes = lanes, authStabilityCheckpoint = null, coverageCommitment = null,
            rootHash = "", authorSignature = "")
        val rooted = unsigned.copy(rootHash = SyncPagedSnapshotWire.rootHash(unsigned))
        return rooted.copy(authorSignature = keys.signBase64(rooted.authorDeviceId, SyncPagedSnapshotWire.signingMaterial(rooted).toByteArray(Charsets.UTF_8)))
    }

    /** 根身份绑定两个固定输入和完整选定范围，重复重试只恢复同一个已验证输出。 */
    private fun mergeIdentity(options: Options): String = SyncGenesisCodec.hashCanonicalJson(buildJsonObject {
        put("localRootHash", options.local.rootHash); put("targetRootHash", options.target.rootHash)
        put("pipelineRevision", PIPELINE_REVISION)
        put("lanes", JsonArray(options.local.lanes.map { it.replicationLaneId }.sorted().map(::JsonPrimitive)))
    }.toString())

    /** 每个选定域必须在两侧同时存在，缺失不能被解释成空库。 */
    private fun requireSameScope(options: Options) {
        check(options.local.syncSpaceId == options.target.syncSpaceId && options.local.snapshotClass == SyncSnapshotClass.WORKING.name &&
            options.local.lanes.map { it.replicationLaneId }.toSet() == options.target.lanes.map { it.replicationLaneId }.toSet()) {
            "REBASE_UNSAFE: paged recovery requires both inputs for every selected lane"
        }
    }

    companion object {
        /** 派生表示与批次恢复算法版本，旧私有索引不能被新流水线接管。 */
        internal const val PIPELINE_REVISION = 3
    }
}
