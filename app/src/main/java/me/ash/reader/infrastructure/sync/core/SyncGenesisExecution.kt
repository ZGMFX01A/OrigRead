package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import java.util.UUID
import javax.inject.Inject
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 同一账户只运行一个 Genesis 生命周期，两种格式共用真实切点、尾日志及失败回执。 */
class SyncGenesisExecution @Inject constructor(
    private val database: AndroidDatabase,
    private val coordinator: SyncRuntimeCoordinator,
    private val auth: AndroidSyncAuthLedgerService,
) {
    private val generation = SyncPeerSessions()
    @Inject lateinit var local: SyncLocalCapture
    @Inject lateinit var operationBuilder: ReaderOperationBuilder
    @Inject lateinit var extensions: Set<@JvmSuppressWildcards SyncBusinessProjectionExtension>
    @Inject lateinit var store: SyncPagedSnapshotStore
    @Inject lateinit var owners: SyncSnapshotSpaceOwner
    @Inject lateinit var frozenReaderFactory: SyncFrozenReaderFactory
    data class Capture(val accountId: Int, val session: SyncGenesisSessionEntity, val cut: SyncGenesisCut)
    enum class Source(val phase: String) {
        /** 原生分页从不可变双库切点构建，复制完成即释放写屏障。 */
        FROZEN("CAPTURE"),
        /** 已发布的 Cloud 单包和流格式直接读取活库，必须在屏障内完成分片持久化。 */
        LIVE("CAPTURE_LEGACY"),
    }

    data class Options(val accountId: Int, val space: String? = null, val sessionId: String = UUID.randomUUID().toString(),
        val now: Long = System.currentTimeMillis(), val source: Source = Source.FROZEN,
        val prepare: suspend (String) -> Unit = {},
        val capture: suspend (Capture) -> Unit = {}, val build: suspend (Capture) -> String)
    private data class Preparation(val cut: SyncGenesisCut, val bundleId: String, val alreadyActive: Boolean,
        val source: Capture? = null)

    private data class Claim(val session: String, val source: Source, val expected: SyncSnapshotSpaceOwner.Record?)

    /** 同一账户只允许一个任务选择断点。跨格式复用原有会话会把分页 ID 错交给单包导出器。 */
    suspend fun run(options: Options, recover: (Source) -> Options): SyncGenesisCutoverResult =
        generation.run(options.accountId.toString()) admitted@ {
            val space = coordinator.prepareSpace(options.accountId, options.space, options.now).syncSpaceId
            val binding = checkNotNull(database.syncRuntimeDao().findBinding(options.accountId))
            check(binding.syncSpaceId == space) { "Sync account or binding changed" }
            val pending = interrupted(binding, options)
            if (pending != null) {
                val selected = if (pending.source == options.source) options else recover(pending.source)
                val result = claim(selected, space, pending)
                if (pending.source == options.source && result != null) return@admitted result
            }
            val fresh = Claim(options.sessionId, options.source, null)
            checkNotNull(claim(options, space, fresh))
        }

    /** 控制库先于绑定进入捕获，也可能晚于 ACTIVE 写完结算；两种空窗都按原代次重领。 */
    private suspend fun interrupted(binding: SyncLocalSpaceBindingEntity, options: Options): Claim? {
        val record = owners.current(binding.syncSpaceId)?.takeIf {
            it.state in setOf("PAUSED", "FAILED") && it.identity.startsWith(CAPTURE_PREFIX)
        }
        val claimed = record?.identity?.removePrefix(CAPTURE_PREFIX)
        val sessionId = binding.genesisSessionId ?: claimed ?: return null
        check(claimed == null || claimed == sessionId) { "SNAPSHOT_JOB_CONFLICT: binding and capture owner differ" }
        val session = database.syncGenesisDao().findSession(sessionId)
        check(session == null || session.syncSpaceId == binding.syncSpaceId) {
            "SPACE_MISMATCH: Interrupted session does not belong to the current space"
        }
        val source = record?.let { owner -> Source.entries.single { it.phase == owner.phase } }
            ?: recoverFormat(sessionId, session, options.source)
        return Claim(sessionId, source, record)
    }

    /** 老版本没有记录捕获类型。已绑定的包、入组任务和分页存储依次提供原始格式。 */
    private suspend fun recoverFormat(id: String, session: SyncGenesisSessionEntity?, requested: Source): Source =
        when {
            session?.snapshotBundleId?.startsWith("genesis:paged:") == true -> Source.FROZEN
            session?.snapshotBundleId != null -> Source.LIVE
            id.startsWith("join-") -> Source.FROZEN
            session?.crossDbCutId == null -> requested
            store.find("genesis:paged:${session.genesisBaselineId}") != null -> Source.FROZEN
            else -> Source.LIVE
        }

    /** 只结清已完成会话的剩余资源，不把它再置为 CAPTURING；原 owner 退出后才能开始新请求。 */
    private suspend fun claim(options: Options, space: String, claim: Claim): SyncGenesisCutoverResult? {
        val input = SyncSnapshotSpaceOwner.Input(space = space, identity = CAPTURE_PREFIX + claim.session,
            phase = claim.source.phase, expected = claim.expected)
        return owners.run(input) {
            val previous = database.syncGenesisDao().findSession(claim.session)
            if (previous?.state == SyncGenesisStage.ACTIVE.name && claim.expected != null) {
                if (claim.source == Source.FROZEN) store.lifecycle.completed(checkNotNull(previous.snapshotBundleId))
                return@run null
            }
            execute(options.copy(sessionId = claim.session), space)
        }
    }

    /** 同一账户的冻结/发布由单个生成任务拥有，不占用网络会话的全局锁。 */
    private suspend fun execute(options: Options, space: String): SyncGenesisCutoverResult {
        try {
            val binding = database.syncRuntimeDao().findBinding(options.accountId)
            check(binding?.syncSpaceId == space) { "Sync account or binding changed" }
            check(binding.genesisSessionId == null || binding.genesisSessionId == options.sessionId) {
                "SNAPSHOT_CONFLICT: Genesis session changed during admission"
            }
            auth.ensureLocalSpaceRoot(space, options.now)
            val retained = recoverSource(options)
            // 先建立可恢复会话与 mutation 捕获 authority，再执行可能失败的文件准备。
            coordinator.beginGenesisCapture(options.accountId, options.sessionId, options.now)
            if (!retained) {
                options.prepare(space)
                // 长队列先在屏障外清空，锁内仅处理准备完成后新到的写入。
                local.preserve(space, TAIL_BATCH_SIZE, options.now)
            }
            val barrier = SyncRuntimeCoordinator.GenesisBarrier(options.accountId, options.now) {
                // prepare 期间可能又新增本机修改。最后一批入账、签名后才可取得联合切点。
                local.preserve(space, TAIL_BATCH_SIZE, options.now)
            }
            val preparation = coordinator.captureGenesisCutWithBarrier(barrier) { cut, session ->
                check(session.genesisSessionId == options.sessionId && cut.syncSpaceId == space) {
                    "SNAPSHOT_CONFLICT: Captured source changed before publication"
                }
                prepare(options, cut, session)
            }
            preparation.source?.let { source ->
                check(options.build(source) == preparation.bundleId) { "SNAPSHOT_CONFLICT: publication changed frozen identity" }
            }
            val tail = if (preparation.alreadyActive) 0 else activateTail(options, preparation)
            if (options.source == Source.FROZEN) store.lifecycle.completed(preparation.bundleId)
            val cut = preparation.cut
            return SyncGenesisCutoverResult(syncSpaceId = cut.syncSpaceId, genesisSessionId = cut.genesisSessionId,
                genesisBaselineId = cut.genesisBaselineId, crossDbCutId = cut.crossDbCutId,
                snapshotBundleId = preparation.bundleId, tailOperationsBuilt = tail)
        } catch (error: Throwable) {
            // journal 写入失败作为原始异常的附加错误暴露，不能伪装成已经记录完成。
            try { recordFailure(options, error) } catch (journalError: Throwable) { error.addSuppressed(journalError) }
            throw error
        }
    }

    /** 只有完整两库副本或已冻结的私有页能重用切点；活库中断后必须重取，不能借用旧前缀。 */
    private suspend fun recoverSource(options: Options): Boolean {
        val dao = database.syncGenesisDao()
        val session = dao.findSession(options.sessionId) ?: return false
        if (session.snapshotBundleId != null) return true
        val cut = session.crossDbCutId ?: return false
        val paged = options.source == Source.FROZEN
        val fixed = paged && hasFrozenSource(session.genesisBaselineId, cut)
        if (paged && !fixed) {
            // 作废切点后不可把旧批次进度混入新数据；仅清理尚未冻结的私有索引。
            store.discardCapture("genesis:paged:${session.genesisBaselineId}")
            SyncRawSnapshotFreeze.retire(database, cut)
            frozenReaderFactory.retire(cut)
            for (extension in extensions) extension.retireRawGenesis(cut)
        }
        val next = if (fixed) session.copy(state = SyncGenesisStage.CUT_CAPTURED.name)
            else session.copy(state = SyncGenesisStage.CAPTURING.name, crossDbCutId = null,
                cutFrontierJson = null, capturedAt = null)
        database.withTransaction { dao.upsertSession(next) }
        return fixed
    }

    /** 分页物化后不再依赖底层副本；尚未物化时，各库都必须保留同一切点。 */
    private suspend fun hasFrozenSource(baseline: String, cut: String): Boolean {
        val state = store.find("genesis:paged:$baseline")?.state
        if (state == "FROZEN" || state == "VERIFIED") return true
        return SyncRawSnapshotFreeze.complete(database, cut) && extensions.all { it.rawGenesisReady(cut) }
    }

    /** 扩展拥有自己的 writer frontier；真实 cut 更新后才允许构造任何格式的固定视图。 */
    private suspend fun prepare(options: Options, cut: SyncGenesisCut, session: SyncGenesisSessionEntity): Preparation {
        val effective = if (options.source == Source.LIVE) effectiveCut(cut) else frozenCut(cut)
        val updated = if (effective.laneFrontiers == cut.laneFrontiers) session else session.copy(
            cutFrontierJson = SyncGenesisCodec.encodeFrontiers(effective.laneFrontiers), updatedAt = options.now).also {
            database.withTransaction { database.syncGenesisDao().upsertSession(it) }
        }
        val active = updated.state == SyncGenesisStage.ACTIVE.name
        if (active) database.withTransaction {
            val binding = requireNotNull(database.syncRuntimeDao().findBinding(options.accountId))
            database.syncRuntimeDao().upsertBinding(binding.copy(lifecycleState = SyncSpaceLifecycleState.ACTIVE.name,
                genesisSessionId = null, updatedAt = options.now))
        }
        val existing = active || updated.state in setOf(SyncGenesisStage.SNAPSHOT_BUILT.name, SyncGenesisStage.TAIL_REPLAY.name)
        if (existing) return Preparation(effective, requireNotNull(updated.snapshotBundleId), active)
        val source = Capture(options.accountId, updated, effective)
        if (options.source == Source.LIVE) return Preparation(effective, options.build(source), false)
        options.capture(source)
        return Preparation(effective, "genesis:paged:${effective.genesisBaselineId}", false, source)
    }

    /** 已冻结或已验证的私有页不能借用重试期间新增的写者前缀。每次只读取一次状态。 */
    private suspend fun frozenCut(cut: SyncGenesisCut): SyncGenesisCut {
        val existing = store.find("genesis:paged:${cut.genesisBaselineId}")
        return when (existing?.state) {
            "VERIFIED" -> {
                val manifest = Json.decodeFromString<SyncPagedSnapshotManifest>(existing.manifestJson)
                cut.copy(laneFrontiers = manifest.coverage, capturedAt = manifest.capturedAt)
            }
            "FROZEN" -> cut.copy(laneFrontiers = SyncGenesisCodec.decodeFrontiers(existing.manifestJson))
            else -> effectiveCut(cut)
        }
    }

    /** 合并的都是连续 writer 前缀，不能拿页面数或物化行数冒充覆盖度。 */
    private suspend fun effectiveCut(cut: SyncGenesisCut): SyncGenesisCut {
        val actors = database.syncRuntimeDao().listActors(cut.syncSpaceId).map { it.actorIncarnationId }.toSet()
        val frontiers = cut.laneFrontiers.mapValues { (_, values) -> values.toMutableMap() }.toMutableMap()
        for (extension in extensions) {
            val owned = extension.genesisLaneFrontiers(syncSpaceId = cut.syncSpaceId, crossDbCutId = cut.crossDbCutId,
                actorIncarnationIds = actors, capturedAt = cut.capturedAt)
            for ((lane, values) in owned) {
                val target = frontiers.getOrPut(lane) { linkedMapOf() }
                for ((actor, sequence) in values) target[actor] = maxOf(target[actor] ?: 0L, sequence)
            }
        }
        return cut.copy(laneFrontiers = frontiers.mapValues { (_, values) -> values.toSortedMap() })
    }

    /** Tail 按固定批次生成，直到两库均无待构建 mutation 后才提交 ACTIVE。 */
    private suspend fun activateTail(options: Options, preparation: Preparation): Int {
        var total = 0
        coordinator.withGenesisBarrier(options.accountId) { session ->
            check(session.genesisSessionId == preparation.cut.genesisSessionId) {
                "SNAPSHOT_CONFLICT: Active session changed before tail replay"
            }
            database.withTransaction { database.syncGenesisDao().upsertSession(session.copy(
                state = SyncGenesisStage.TAIL_REPLAY.name, updatedAt = options.now)) }
            while (true) {
                var built = operationBuilder.buildPending(preparation.cut.syncSpaceId, TAIL_BATCH_SIZE, options.now)
                for (extension in extensions) built += extension.buildPendingOperations(preparation.cut.syncSpaceId, TAIL_BATCH_SIZE, options.now)
                total += built
                if (built == 0) break
            }
            database.withTransaction {
                check(database.syncOutboxDao().listPending(preparation.cut.syncSpaceId, SINGLE_PENDING_CHECK).isEmpty()) {
                    "Genesis tail replay left pending local mutations"
                }
                check(extensions.none { it.hasPendingOutbox(preparation.cut.syncSpaceId) }) { "Genesis tail replay left pending extension-owned mutations" }
                val binding = requireNotNull(database.syncRuntimeDao().findBinding(options.accountId))
                database.syncRuntimeDao().upsertBinding(binding.copy(lifecycleState = SyncSpaceLifecycleState.ACTIVE.name,
                    genesisSessionId = null, updatedAt = options.now))
                database.syncGenesisDao().upsertSession(session.copy(state = SyncGenesisStage.ACTIVE.name,
                    snapshotBundleId = session.snapshotBundleId ?: preparation.bundleId, updatedAt = options.now))
            }
        }
        return total
    }

    /** 失败属于当前绑定的真实会话，截断仅用于已有失败原因字段的展示长度。 */
    private suspend fun recordFailure(options: Options, error: Throwable) = database.withTransaction {
        val binding = database.syncRuntimeDao().findBinding(options.accountId) ?: return@withTransaction
        if (binding.genesisSessionId != options.sessionId) return@withTransaction
        val session = database.syncGenesisDao().findSession(options.sessionId) ?: return@withTransaction
        database.syncGenesisDao().upsertSession(session.copy(state = SyncGenesisStage.FAILED.name,
            failureReason = error.message?.take(FAILURE_REASON_LENGTH), updatedAt = options.now))
    }

    companion object {
        /** 控制库捕获身份由前缀和原 Genesis 会话 ID 组成。 */
        private const val CAPTURE_PREFIX = "capture:"
        /** 只限制一次构建批次，Tail 总量不设上限。 */
        private const val TAIL_BATCH_SIZE = 500
        /** 存在性检查只需读取一个轻量 Outbox 条目。 */
        private const val SINGLE_PENDING_CHECK = 1
        /** 沿用持久错误字段的最大展示长度。 */
        private const val FAILURE_REASON_LENGTH = 2_000
    }
}
