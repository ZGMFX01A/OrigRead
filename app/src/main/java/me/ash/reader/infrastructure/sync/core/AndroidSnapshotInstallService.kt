package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import me.ash.reader.infrastructure.db.AndroidDatabase

class SnapshotCorruptedError(message: String) : IllegalStateException(message)

class SnapshotDependencyMissingError(message: String) : IllegalStateException(message)

class SyncRebaseUnsafeException(message: String) : IllegalStateException(message)

/** 只有新安装预检允许转入本机恢复；证据仅用于同一份原始目标，不能重签或改写原包。 */
class SyncLocalRecoverySnapshotRequiredException internal constructor(
    message: String?,
    internal val verified: VerifiedRecoveryFields,
    cause: Throwable?,
) : IllegalStateException(message, cause) {
    constructor(message: String) : this(message, VerifiedRecoveryFields(), null)
}

data class AndroidSnapshotInstallResult(
    val snapshotBundleId: String,
    val syncSpaceId: String,
    val materializedEntities: Int,
    val rebasedLanes: List<String>,
)

/** 本轮安装目标；未显式选择域的本地安装沿用完整清单。 */
data class SnapshotInstallTarget(
    val accountId: Int,
    val now: Long = System.currentTimeMillis(),
    val selectedLanes: Set<String>? = null,
)

/** 本机待发布的尾部检查范围，暂停域不阻塞其他域完成。 */
data class SnapshotActivation(
    val accountId: Int,
    val now: Long = System.currentTimeMillis(),
    val pausedLanes: List<String> = emptyList(),
)

/** 与分页安装一致，批量仅控制构建及签名事务大小，preserve 会穷尽全部待处理数据。 */
private const val LOCAL_CAPTURE_BATCH = 500

/** 单包返回值按实际依赖顺序列出提交过的域，不采用传输或字母排序。 */
private val LEGACY_INSTALL_ORDER = listOf(
    SyncReplicationLane.CORE_META, SyncReplicationLane.AUTH, SyncReplicationLane.LIBRARY,
    SyncReplicationLane.ARTICLE_STATE, SyncReplicationLane.CONFIG, SyncReplicationLane.AI_HISTORY,
).map { it.wireName }

/** 安装事务与跨库断点的唯一所有者。分页路径只共享最终的尾部激活条件。 */
@Singleton
class AndroidSnapshotInstallService @Inject constructor(
    private val database: AndroidDatabase,
    private val trust: SyncLegacySnapshotTrust,
    private val rebase: SyncLegacyRebase,
) {
    @Inject lateinit var capture: SyncLocalCapture
    @Inject lateinit var reader: SyncLegacyReader
    @Inject lateinit var projections: SyncLegacyProjections
    @Inject lateinit var pages: SyncPagedSnapshotStore
    @Inject lateinit var pagedInstaller: SyncPagedSnapshotInstaller

    /** 已完整验证的分页索引直接进入安装，LAN 调用方不得还原旧整包。 */
    suspend fun installPaged(options: SyncPagedSnapshotInstaller.Options): AndroidSnapshotInstallResult = pagedInstaller.install(options)

    /** 单包和流式入口分别验证原始签名，不通过互相转换重建签名材料。 */
    suspend fun installWire(target: SnapshotInstallTarget, wire: SyncSnapshotBundleWire, author: SyncPeerKey) =
        verified("snapshot") { installFromSource(target, trust.verify(wire, author)) }

    /** 流式来源仅持有清单与暂存区读取器。 */
    suspend fun installStream(target: SnapshotInstallTarget, input: SnapshotStreamInput) =
        verified("streamed snapshot") { installFromSource(target, trust.verify(input)) }

    /** 仅反向合并需要完整旧包。按原始签名顺序重新组装并验证暂存区，避免二次取得远端快照。 */
    internal suspend fun recoveryTarget(input: SnapshotStreamInput): SyncSnapshotBundleWire {
        val shards = input.manifest.shardDescriptors.map { input.load(it.replicationLaneId) }
        val wire = SyncSnapshotWireCodec.fromStreamManifest(input.manifest, shards)
        trust.verify(wire, input.author)
        return wire
    }

    /** 显式保留本地恢复、损坏及取消信号，使上层按原快照执行恢复而非改走新快照。 */
    private suspend fun verified(label: String, install: suspend () -> AndroidSnapshotInstallResult): AndroidSnapshotInstallResult {
        try {
            return install()
        } catch (error: Exception) {
            // 来源格式损坏仍走旧协议错误；本机恢复及取消信号必须由会话层处理。
            when (error) {
                is SnapshotCorruptedError, is SyncRebaseUnsafeException,
                is SyncLocalRecoverySnapshotRequiredException, is CancellationException -> throw error
                else -> throw SyncRebaseUnsafeException("REBASE_UNSAFE: $label manifest is incomplete: ${error.message}").apply {
                    initCause(error)
                }
            }
        }
    }

    /** 本机重入使用已持久化的原始包，仍复核分片和根摘要。 */
    suspend fun install(target: SnapshotInstallTarget, bundle: SyncSnapshotBundleEntity, shards: List<SyncSnapshotShardEntity>) =
        installFromSource(target, trust.local(bundle, shards))

    /** 主库和扩展库不能共用 Room 事务。先持久化 STARTED，待业务、扩展和本机尾部全部完成后再发 READY。 */
    private suspend fun installFromSource(target: SnapshotInstallTarget, input: LegacySnapshotInput): AndroidSnapshotInstallResult {
        // 与 Reader、Chat 的本机 mutation 使用同一屏障，预检、尾部捕获和 STARTED 之间没有业务写缝隙。
        val installation = database.syncProjectionMutex.withLock {
            val binding = database.syncRuntimeDao().findBinding(target.accountId)
                ?: error("Local account ${target.accountId} has no sync space binding")
            val scope = LegacyInstallScope(input, target, binding)
            scope.verify()
            if (alreadyStaged(scope)) {
                return AndroidSnapshotInstallResult(scope.bundle.snapshotBundleId, scope.space, 0, scope.lanes.toList())
            }
            begin(scope)
        }
        return finish(installation)
    }

    private data class Installation(val scope: LegacyInstallScope, val tail: LegacyTail, val plan: LegacyProjectionPlan?)

    /** 已持久化的断点只能按原根恢复，不能再从部分覆盖的业务库反向发布一份新快照。 */
    private suspend fun begin(scope: LegacyInstallScope): Installation {
        val attempt = started(scope)
        SyncSnapshotInstallJournal.requireAdmission(scope.bundle, scope.lanes)
        val evidence = if (attempt?.reason == "SNAPSHOT_BASELINE_READY") null else projections.evidence(scope)
        try {
            // 已构建的 Outbox 不再是 PENDING，但对应日志可能仍待签名。与重入相同，保全必须早于读取尾部。
            if (attempt == null) capture.preserve(scope.space, LOCAL_CAPTURE_BATCH, scope.now)
            val local = LegacyLocalHistory(
                database.syncOperationDao().listRecoveryWithState(scope.space), projections.pending(scope.space),
            )
            val plan = evidence?.let { projections.prepare(scope, local, it) }
            val tail = rebase.prepare(scope, attempt, local)
            if (attempt == null) stage(scope, tail.previous)
            return Installation(scope, tail, plan)
        } catch (failure: SyncLocalRecoverySnapshotRequiredException) {
            // 只有全新安装的预检失败才允许反向发布。
            if (attempt == null && SyncSnapshotInstallJournal.readStarted(database, scope.space) == null) {
                throw SyncLocalRecoverySnapshotRequiredException(failure.message, checkNotNull(evidence).recoveredFields(), failure)
            }
            throw unfinished(failure)
        }
    }

    /** Reader、聊天和本机尾部依次提交；已完成的基线不能在尾部重试时覆盖已提交的操作。 */
    private suspend fun finish(installation: Installation): AndroidSnapshotInstallResult {
        val (scope, tail, plan) = installation
        try {
            val count = if (plan == null) 0 else materialize(scope, plan)
            // 新一次安装同根时也要重放，回执只在同一个已提交基线的重入中有效。
            val ready = checkNotNull(started(scope))
            check(ready.reason == "SNAPSHOT_BASELINE_READY") { "Snapshot baseline is not committed" }
            tail.replay(scope) { operation -> replayOperation(scope, operation, ready.createdAt) }
            database.syncProjectionMutex.withLock { publish(scope, tail.previous) }
            return AndroidSnapshotInstallResult(
                scope.bundle.snapshotBundleId, scope.space, count, LEGACY_INSTALL_ORDER.filter { it in scope.lanes },
            )
        } catch (failure: SyncLocalRecoverySnapshotRequiredException) {
            // 业务写入已经开始，只允许保留原安装继续恢复。
            throw unfinished(failure)
        }
    }

    /** 防止已开始安装的错误信号被上层误当成可以捕获全新基线的预检结果。 */
    private fun unfinished(failure: Exception) =
        SyncRebaseUnsafeException("REBASE_UNSAFE: unfinished Snapshot requires its original recovery input").apply { initCause(failure) }

    /** Reader 基线与 Chat 分库提交，两者完成才记录基线就绪。 */
    private suspend fun materialize(scope: LegacyInstallScope, plan: LegacyProjectionPlan): Int = database.syncProjectionMutex.withLock {
        val count = runInTransaction {
            SyncSnapshotInstallJournal.requireAdmission(scope.bundle, scope.lanes)
            plan.evidence.revalidate(database.syncInboxDao())
            reader.materialize(scope, plan, rebase)
        }
        val external = plan.materialize(scope)
        runInTransaction {
            SyncSnapshotInstallJournal.requireAdmission(scope.bundle, scope.lanes)
            val chat = SyncReplicationLane.AI_HISTORY.wireName
            if (chat in scope.lanes) {
                plan.evidence.complete(database.syncInboxDao(), setOf(chat))
                rebase.baseline(scope, setOf(chat))
            }
            SyncSnapshotInstallJournal.baselineReady(database, scope.bundle, scope.now)
        }
        count + external
    }

    /** 跨库操作先依赖 Chat 真回执，再由 Reader 确认；本库操作与完成位原子提交。 */
    private suspend fun replayOperation(scope: LegacyInstallScope, operation: SyncOperationEntity, baselineAt: Long) =
        database.syncProjectionMutex.withLock {
            val id = operation.operationId
            val key = "${scope.bundle.snapshotBundleId}\n${scope.bundle.rootHash}\n$baselineAt\n$id"
            val receipt = "snapshot-tail:" + SyncOperationCanonicalizer.sha256Hex(key)
            requireReplayAllowed(scope, id)
            val inbox = database.syncInboxDao()
            if (inbox.findApplyJournal(receipt)?.state == "COMMITTED") return@withLock
            val external = reader.applier.hasExternalProjection(operation.entityType)
            if (external) {
                check(!database.inTransaction()) { "Reader transaction cannot wait for Chat tail projection" }
                reader.applier.projectVerifiedOperation(database, operation)
            }
            runInTransaction {
                requireReplayAllowed(scope, id)
                if (!external) reader.applier.projectVerifiedOperation(database, operation)
                inbox.upsertApplyJournal(SyncApplyJournalEntity(
                    operationId = receipt, syncSpaceId = scope.space, state = "COMMITTED",
                    startedAt = scope.now, completedAt = scope.now,
                ))
            }
        }

    /** 授权可能在捕获和实际投影之间被撤回；不能使用旧队列覆盖已回滚的值。 */
    private suspend fun requireReplayAllowed(scope: LegacyInstallScope, id: String) {
        SyncSnapshotInstallJournal.requireAdmission(scope.bundle, scope.lanes)
        val inbox = database.syncInboxDao()
        check(inbox.findState(id) != "REJECTED" && inbox.findAuthorizationState(id) != "REVOKED") {
            "AUTH_REVOKED: retained Snapshot tail was rejected after recovery capture"
        }
    }

    /** READY 仅能复用相同根、且已安装范围包含本次请求的回执。 */
    private suspend fun alreadyStaged(scope: LegacyInstallScope): Boolean {
        if (scope.binding.lifecycleState != SyncSpaceLifecycleState.STAGING.name) return false
        val ready = SyncSnapshotInstallJournal.read(database, scope.space) ?: return false
        if (ready.targetSnapshotBundleId != scope.bundle.snapshotBundleId) return false
        val stored = database.syncGenesisDao().findBundle(scope.bundle.snapshotBundleId)
        val installed = SyncSnapshotInstallJournal.scope(ready)
        return stored?.rootHash == scope.bundle.rootHash && installed.rootHash == scope.bundle.rootHash &&
            installed.installedLanes.containsAll(scope.lanes)
    }

    /** 未完成安装必须按原根和原范围重试，禁止用超集覆盖仍待完成的跨库事务。 */
    private suspend fun started(scope: LegacyInstallScope): SyncRecoveryCapsuleEntity? {
        val record = SyncSnapshotInstallJournal.readStarted(database, scope.space) ?: return null
        val previous = SyncSnapshotInstallJournal.scope(record)
        check(record.targetSnapshotBundleId == scope.bundle.snapshotBundleId && previous.rootHash == scope.bundle.rootHash &&
            previous.installedLanes.toSet() == scope.lanes) {
            "REBASE_UNSAFE: finish the persisted Snapshot install scope before changing the baseline"
        }
        return record
    }

    /** 在可能写入配置或聊天之前，先独立持久化原包与恢复见证。后续事务无需重复写入全部分片。 */
    private suspend fun stage(scope: LegacyInstallScope, previous: SyncCoverageVector) = runInTransaction {
        SyncSnapshotInstallJournal.requireAdmission(scope.bundle, scope.lanes)
        val dao = database.syncGenesisDao()
        dao.upsertBundle(scope.bundle)
        scope.manifestLanes.forEach { dao.upsertShard(scope.input.load(it)) }
        SyncSnapshotInstallJournal.Target(scope.bundle, scope.lanes, scope.now).start(database, pages, previous)
        database.syncRuntimeDao().upsertBinding(
            scope.binding.copy(lifecycleState = SyncSpaceLifecycleState.REBASE_PREPARE.name, updatedAt = scope.now),
        )
    }

    /** 本机恢复完成后仍要等待会话尾部；不能在这里发布 ACTIVE。 */
    private suspend fun publish(scope: LegacyInstallScope, previous: SyncCoverageVector) = runInTransaction {
        SyncSnapshotInstallJournal.requireAdmission(scope.bundle, scope.lanes)
        rebase.finish(scope, previous)
        SyncSnapshotInstallJournal.Target(scope.bundle, scope.lanes, scope.now).record(database)
        database.syncRuntimeDao().upsertBinding(
            scope.binding.copy(lifecycleState = SyncSpaceLifecycleState.STAGING.name, updatedAt = scope.now),
        )
    }

    /** 尾部拉取期间可能被另一安装替换。绑定、完成回执、待应用日志和 ACTIVE 必须在同一事务核对并发布。 */
    suspend fun activateAfterTail(target: SnapshotActivation, snapshotBundleId: String): Unit = runInTransaction {
        val (localAccountId, now, pausedLanes) = target
        val binding = database.syncRuntimeDao().findBinding(localAccountId)
            ?: error("Local account $localAccountId has no sync space binding")
        check(binding.lifecycleState == SyncSpaceLifecycleState.STAGING.name) {
            "SNAPSHOT_JOB_CONFLICT: installation is not waiting for tail activation"
        }
        val bundle = database.syncGenesisDao().findBundle(snapshotBundleId)
            ?: error("Staged Snapshot $snapshotBundleId was not found")
        check(bundle.syncSpaceId == binding.syncSpaceId) { "Staged Snapshot belongs to another Sync Space" }
        val ready = SyncSnapshotInstallJournal.read(database, binding.syncSpaceId)
        val scope = ready?.let(SyncSnapshotInstallJournal::scope)
        check(ready?.targetSnapshotBundleId == snapshotBundleId &&
            scope?.rootHash == bundle.rootHash) {
            "SNAPSHOT_JOB_CONFLICT: staged Snapshot changed during tail replay"
        }
        SyncSnapshotInstallJournal.requireAdmission(bundle, checkNotNull(scope).installedLanes.toSet())
        val pending = if (pausedLanes.isEmpty()) database.syncInboxDao().listPending(binding.syncSpaceId, 1)
            else database.syncInboxDao().listPendingAllowed(binding.syncSpaceId, pausedLanes, 1)
        check(pending.isEmpty()) { "Snapshot Tail still has unapplied operations" }
        database.syncRuntimeDao().upsertBinding(binding.copy(
            lifecycleState = SyncSpaceLifecycleState.ACTIVE.name, genesisSessionId = null, updatedAt = now,
        ))
    }

    internal var transactionRunner: (suspend (suspend () -> Unit) -> Unit)? = null

    /** 生产路径始终通过 Room 提交；断点测试在同一事务边界注入中断。 */
    private suspend fun <T> runInTransaction(block: suspend () -> T): T {
        val runner = transactionRunner ?: return database.withTransaction { block() }
        var result: Result<T>? = null
        runner { result = Result.success(block()) }
        return checkNotNull(result).getOrThrow()
    }
}
