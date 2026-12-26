package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 完整验证的记录索引直接安装，Reader 与 Chat/CONFIG 的跨库进度由持久 journal 管理。 */
class SyncPagedSnapshotInstaller @Inject constructor(
    private val database: AndroidDatabase,
    private val store: SyncPagedSnapshotStore,
    private val coordinator: SyncRuntimeCoordinator,
) {
    @Inject lateinit var validation: SyncPagedInstallValidation
    @Inject lateinit var identities: SyncPagedEntityIdentity
    @Inject lateinit var reader: SyncPagedReaderRestore
    @Inject lateinit var articles: SyncPagedArticleRestore
    @Inject lateinit var fields: SyncPagedFieldRestore
    @Inject lateinit var metadata: SyncPagedMetadataRestore
    @Inject lateinit var config: SyncPagedConfigRestore
    @Inject lateinit var coverage: SyncPagedInstallCoverage
    @Inject lateinit var tail: SyncPagedSnapshotTail
    @Inject lateinit var extensions: Set<@JvmSuppressWildcards SyncBusinessProjectionExtension>
    @Inject lateinit var aliasProjection: SyncPagedAliasProjection
    @Inject lateinit var batches: SyncSnapshotReaderBatches
    @Inject lateinit var operationEvidence: SyncPagedOperationEvidence
    @Inject lateinit var sourceCompletion: SyncSnapshotSourceCompletion
    @Inject lateinit var owners: SyncSnapshotSpaceOwner
    @Inject lateinit var deliveries: SyncPagedMergeDelivery
    @Inject lateinit var policy: SyncLocalLanePolicy
    @Inject lateinit var journal: SyncPagedSnapshotJournal
    @Inject lateinit var localBlobs: SyncLocalBlobStore
    @Inject lateinit var capture: SyncLocalCapture
    data class Options(
        val accountId: Int,
        val manifest: SyncPagedSnapshotManifest,
        val now: Long,
        val source: SyncInstallSource? = null,
        val expected: SyncSnapshotSpaceOwner.Record? = null,
    )
    private val json = Json { encodeDefaults = true }

    /** 与本地 mutation 串行；重试同一 READY baseline 不把 ACTIVE 降回 STAGING。 */
    suspend fun install(options: Options): AndroidSnapshotInstallResult =
        SyncSnapshotTrace.suspendPhase("install.projection_barrier", options.manifest.snapshotBundleId) {
            val manifest = options.manifest
            val scope = manifest.lanes.map { it.replicationLaneId }.sorted().joinToString(",")
            val source = options.source
            val phase = if (source == null) "INSTALL" else "INSTALL:" + json.encodeToString(source)
            val input = SyncSnapshotSpaceOwner.Input(space = manifest.syncSpaceId, identity = "install:${manifest.rootHash}:$scope",
                phase = phase, expected = options.expected)
            owners.run(input) {
                val action: suspend () -> AndroidSnapshotInstallResult = {
                    coordinator.withSnapshotInstallBarrier(options.accountId) { binding -> installLocked(options, binding) }
                }
                if (source == null) action() else SyncSnapshotInstallJournal.withSource(source, null, action)
            }
        }

    /** 网络等待和排队都可能跨越撤销、改绑与暂停；实际接管、开始写入和最终提交都重读本机权威。 */
    private suspend fun requireAdmission(options: Options) {
        val source = options.source ?: return
        val manifest = options.manifest
        val space = manifest.syncSpaceId
        val lanes = manifest.lanes.map { it.replicationLaneId }.toSet()
        check(source.account == options.accountId && database.syncRuntimeDao().findBindingBySpace(space)?.localAccountId == source.account) {
            "SPACE_MISMATCH: Snapshot account changed"
        }
        check(validation.remote.trustedPeer(space, source.peer) != null && validation.auth.findActiveGrant(space, source.peer) != null) {
            "AUTH_REVOKED: Snapshot transport peer is no longer active"
        }
        val current = policy.read(space)
        check(lanes.all { current.enabled(it) }) { "LANE_POLICY_BLOCKED: Snapshot lane was disabled during installation" }
        if (source.inbound) {
            val stage = journal.find(manifest.snapshotBundleId)
            check(stage?.peer == source.peer && stage.space == space && stage.manifestJson == store.find(manifest.snapshotBundleId)?.manifestJson) {
                "SNAPSHOT_JOB_CONFLICT: original receive journal changed"
            }
        } else {
            val session = SyncPagedMergeSession(space, source.account, source.peer, source.endpoint, lanes)
            session.requireEndpoint(database.syncEndpointDao())
            deliveries.requireInstallSession(session, manifest)
        }
    }

    /** Recovery 副本与 STARTED journal 先落盘，再执行可重入的跨库安装。 */
    private suspend fun installLocked(options: Options, binding: SyncLocalSpaceBindingEntity): AndroidSnapshotInstallResult {
        val manifest = options.manifest
        requireAdmission(options)
        check(binding.syncSpaceId == manifest.syncSpaceId) { "Snapshot belongs to another Sync Space" }
        SyncSnapshotTrace.suspendPhase("install.verify", manifest.snapshotBundleId) { validation.verifyWithinProjectionBarrier(manifest) }
        val bundle = bundle(manifest)
        val lanes = manifest.lanes.map { it.replicationLaneId }.toSet()
        if (ready(binding, bundle, lanes)) {
            reserveBodies(manifest)
            owners.fence(options.accountId, manifest)
            drainWriters()
            requireBodies(manifest)
            requireAdmission(options)
            owners.releaseFence(manifest)
            store.lifecycle.completed(manifest.snapshotBundleId)
            return result(manifest, 0)
        }
        val started = SyncSnapshotTrace.suspendPhase("install.validate_entities", manifest.snapshotBundleId) { validateEntities(manifest) }
        reserveBodies(manifest)
        coverage.requireRecoverable(manifest, coverage.current(manifest.syncSpaceId))
        owners.fence(options.accountId, manifest)
        drainWriters()
        val recovery = prepareTail(options, started)
        database.withTransaction {
            requireAdmission(options)
            if (started == null) {
                database.syncGenesisDao().upsertBundle(bundle)
                SyncSnapshotInstallJournal.Target(bundle, lanes, options.now).start(database, store, recovery.previous)
                database.syncRuntimeDao().upsertBinding(binding.copy(lifecycleState = "REBASE_PREPARE", updatedAt = options.now))
            }
        }
        val count = if (started?.reason == "SNAPSHOT_BASELINE_READY") 0 else
            SyncSnapshotTrace.suspendPhase("install.records", manifest.snapshotBundleId) { installRecords(options) }
        SyncSnapshotTrace.suspendPhase("install.replay_tail", manifest.snapshotBundleId) { tail.replay(recovery) }
        requireBodies(manifest)
        publishCompleted(options, binding, recovery.previous)
        owners.releaseFence(manifest)
        store.lifecycle.completed(manifest.snapshotBundleId)
        return result(manifest, count)
    }

    /** 首装逐代预检。只有同根、同范围的未完成安装可沿用各 Reader 阶段已原子提交的前缀。 */
    internal suspend fun validateEntities(manifest: SyncPagedSnapshotManifest): SyncRecoveryCapsuleEntity? {
        val started = SyncSnapshotInstallJournal.readStarted(database, manifest.syncSpaceId)
        requireSameStarted(started, manifest, manifest.lanes.map { it.replicationLaneId }.toSet())
        val committed = if (started == null) emptyMap() else READER_TYPES.associateWith { type ->
            batches.progress(SyncSnapshotReaderBatches.Phase(manifest, "entity:$type"))
        }
        val extensionProgress = extensionProgress(started, manifest)
        val keys = ArrayList<SyncSnapshotFieldIdentity>(SyncSnapshotReaderBatches.BATCH_ROWS)
        for (record in store.records(SyncPagedSnapshotStore.RecordFilter(manifest.snapshotBundleId, kind = "ENTITY"))) {
            val type = record.value.getValue("entityType").jsonPrimitive.content
            if (SyncSnapshotRecordLane.entityLane(type) == "AI_HISTORY") {
                validateExtension(manifest, record, extensionProgress[type])
                continue
            }
            // 同批的后一代可能已推进本地映射；已提交的早期代次不会再次写入。
            if (!batches.pending(record.key, committed[type])) continue
            // 仅保留轻量身份，不把超大文章与同批其他正文同时留在内存。
            keys.add(SyncSnapshotFieldIdentity(type, record.value.getValue("entitySyncId").jsonPrimitive.content,
                record.value.getValue("generation").jsonPrimitive.long))
            if (keys.size == SyncSnapshotReaderBatches.BATCH_ROWS) {
                identities.validate(manifest.syncSpaceId, keys)
                keys.clear()
            }
        }
        if (keys.isNotEmpty()) identities.validate(manifest.syncSpaceId, keys)
        check(manifest.lanes.none { it.replicationLaneId == "ARTICLE_STATE" } || manifest.lanes.any { it.replicationLaneId == "LIBRARY" }) {
            "SNAPSHOT_DEPENDENCY_MISSING: ARTICLE_STATE requires LIBRARY"
        }
        return started
    }

    /** Chat 回执可能领先 Reader 游标。只有同一来源的未完成安装可核实已跳过的旧代。 */
    private suspend fun extensionProgress(
        started: SyncRecoveryCapsuleEntity?,
        manifest: SyncPagedSnapshotManifest,
    ): Map<String, SyncSnapshotInstallProgress?> {
        if (started == null || !SyncSnapshotInstallJournal.sameSource(started)) return emptyMap()
        if (manifest.lanes.none { it.replicationLaneId == SyncReplicationLane.AI_HISTORY.wireName }) return emptyMap()
        return ENTITY_ORDER.filterNot { it in READER_TYPES }.associateWith { type ->
            batches.progress(SyncSnapshotReaderBatches.Phase(manifest, "entity:$type"))
        }
    }

    /** 游标只能证明旧记录不会再写入；是否已由当前根的后继取代，须由所属库的事务回执证明。 */
    private suspend fun validateExtension(
        manifest: SyncPagedSnapshotManifest,
        record: SyncSnapshotRecord,
        progress: SyncSnapshotInstallProgress?,
    ) {
        val entity = projection(record)
        val extension = checkNotNull(extensions.firstOrNull { it.owns(entity.entityType) }) {
            "REBASE_UNSAFE: Edition cannot materialize AI_HISTORY entity"
        }
        val resume = if (batches.pending(record.key, progress)) null else SyncProjectionResume(manifest, record.key, store)
        extension.validateSnapshotEntity(manifest.syncSpaceId, entity, resume)
    }

    /** 所有记录完整验证后按父优先安装；Reader 只持有当前小批次。 */
    private suspend fun installRecords(options: Options): Int {
        val manifest = options.manifest
        operationEvidence.stageSources(manifest, options.now)
        for (lane in manifest.lanes) metadata.restoreBlobs(SyncPagedMetadataRestore.Options(manifest, lane.replicationLaneId, options.now))
        metadata.restoreAliasGraph(SyncPagedMetadataRestore.Options(manifest, "CORE_META", options.now))
        var count = 0
        for (type in ENTITY_ORDER) {
            SyncSnapshotTrace.suspendPhase("install.entity.$type", manifest.snapshotBundleId) {
                count += installEntities(options, type)
            }
        }
        for (lane in manifest.lanes) SyncSnapshotTrace.suspendPhase("install.fields.${lane.replicationLaneId}", manifest.snapshotBundleId) {
            fields.restore(SyncPagedFieldRestore.Options(manifest, lane.replicationLaneId, options.now))
        }
        for (type in DELETE_ORDER) for (lane in manifest.lanes) metadata.restoreTombstones(
            SyncPagedMetadataRestore.Options(manifest, lane.replicationLaneId, options.now), type)
        metadata.restoreAliases(SyncPagedMetadataRestore.Options(manifest, "CORE_META", options.now))
        if (manifest.lanes.any { it.replicationLaneId == "CONFIG" }) config.restore(SyncPagedConfigRestore.Options(manifest.syncSpaceId, manifest.snapshotBundleId, options.now))
        database.withTransaction { SyncSnapshotInstallJournal.baselineReady(database, bundle(manifest), options.now) }
        return count
    }

    /** 投影在事务外完成。首次安装若每个投影都没有正文，省去第二遍实体和别名读取。 */
    private suspend fun installEntities(options: Options, type: String): Int {
        val manifest = options.manifest
        val filter = SyncPagedSnapshotStore.RecordFilter(manifest.snapshotBundleId, kind = "ENTITY", entityType = type)
        val phase = if (type == "article") {
            SyncSnapshotReaderBatches.Phase(manifest, "entity:$type", aliasProjection.articles(manifest, database))
        } else SyncSnapshotReaderBatches.Phase(manifest, "entity:$type") {
            aliasProjection.project(SyncPagedAliasProjection.Options(manifest, it))
        }
        var count = 0
        if (type !in READER_TYPES) {
            batches.crossDatabase(phase, store.records(filter)) { record ->
                materializeExtension(options, record)
                count++
            }
            return count
        }
        var hasAttachment = false
        val previous = batches.apply(phase, store.records(filter)) { batch ->
            materializeReader(options, type, batch)
            count += batch.size
            if (type == "article" && !hasAttachment) hasAttachment = batch.any { reader.attachmentHash(it.value) != null }
        }
        // 文件不随 Reader 游标提交，断点重入必须重新检查已跳过的业务行。
        if (type == "article" && (previous != null || hasAttachment)) materializeArticleAttachments(options)
        return count
    }

    /** 只预约启用 AI 域中未在磁盘存在的正文，单个 hash 被多处引用也只计一次。 */
    private fun reserveBodies(manifest: SyncPagedSnapshotManifest) {
        store.lifecycle.budget.reserve(manifest.snapshotBundleId,
            manifest.lanes.sumOf { it.pageHashes.size.toLong() * SNAPSHOT_PAGE_BYTES })
        val seen = mutableSetOf<String>()
        var missing = 0L
        val filter = SyncPagedSnapshotStore.RecordFilter(manifest.snapshotBundleId, "AI_HISTORY", "BLOB_MANIFEST")
        for (record in store.records(filter)) {
            val hash = record.value.getValue("hash").jsonPrimitive.content
            val bytes = record.value.getValue("totalBytes").jsonPrimitive.long
            if (seen.add(hash) && localBlobs.getBlobFile(hash)?.length() != bytes) missing += bytes
        }
        store.lifecycle.budget.bodies(manifest.snapshotBundleId, missing)
    }

    /** 修订变化只重做事务外证明；短发布事务失败回滚后重新准备，不在写连接内扫描。 */
    private suspend fun publishCompleted(options: Options, binding: SyncLocalSpaceBindingEntity, previous: SyncCoverageVector) {
        val manifest = options.manifest
        repeat(SNAPSHOT_PUBLICATION_ATTEMPTS) {
            SyncSnapshotCancellation.checkpoint()
            try {
                validation.verifyWithinProjectionBarrier(manifest)
                sourceCompletion.complete(SyncSnapshotSourceCompletion.Publication(manifest, options.now, validation))
                database.withTransaction {
                    requireAdmission(options)
                    validation.verifyWithinDatabaseTransaction(manifest)
                    val currentBinding = checkNotNull(database.syncRuntimeDao().findBinding(options.accountId))
                    check(currentBinding.syncSpaceId == binding.syncSpaceId) { "SPACE_MISMATCH: install binding changed" }
                    coverage.finish(SyncPagedInstallCoverage.Finish(manifest, previous, options.now))
                    SyncSnapshotInstallJournal.Target(bundle(manifest), manifest.lanes.map { it.replicationLaneId }.toSet(), options.now).record(database)
                    // 后继安装可以替换空间 READY，因此在同一事务保留本次 preview 的独立交付回执。
                    deliveries.installed(manifest)
                    database.syncRuntimeDao().upsertBinding(currentBinding.copy(lifecycleState = "STAGING", updatedAt = options.now))
                }
                return
            } catch (error: IllegalStateException) {
                // 仅当前权威修订竞争可重准备；签名、权限和持久化错误照常失败。
                if (!snapshotRevisionConflict(error)) throw error
            }
        }
        snapshotNeedsStableInput()
    }

    /** 围栏已拒绝新写入，按库依次等先前 writer 退出；Reader 写事务不会等待 Chat。 */
    private suspend fun drainWriters() {
        database.withTransaction { Unit }
        for (extension in extensions) extension.drainSnapshotWriters()
    }

    /** 文件读取和 Reader 缓存写入在业务批次事务退出后执行，不占用写连接等待磁盘。 */
    private suspend fun materializeArticleAttachments(options: Options) {
        val root = SyncPagedEntityIdentity.ArticleRoot(options.manifest, store, options.accountId)
        val filter = SyncPagedSnapshotStore.RecordFilter(options.manifest.snapshotBundleId, kind = "ENTITY", entityType = "article")
        for (record in store.records(filter)) {
            SyncSnapshotCancellation.checkpoint()
            // 原 ENTITY 可能仍含较早哈希；断点重入也必须按同一根的字段证据重建最终正文。
            val selected = aliasProjection.articleAttachment(SyncPagedAliasProjection.Options(options.manifest, record))
            val input = SyncPagedReaderRestore.Options(options.accountId, options.manifest.syncSpaceId, selected.value, options.now)
            reader.materializeAttachment(input, root)
        }
    }

    /** 全部跨库 receipt 完成仍须逐正文核对当前 winner、长度和摘要。 */
    private suspend fun requireBodies(manifest: SyncPagedSnapshotManifest) {
        if (manifest.lanes.none { it.replicationLaneId == "AI_HISTORY" }) return
        for (extension in extensions) extension.requirePagedBodies(manifest.syncSpaceId, manifest.snapshotBundleId)
    }

    /** Reader 批次与恢复游标同事务提交；同一批次只含同类实体。 */
    private suspend fun materializeReader(options: Options, type: String, batch: List<SyncSnapshotRecord>) {
        val space = options.manifest.syncSpaceId
        if (type == "article") {
            articles.restore(SyncPagedArticleRestore.Target(options.accountId, space, options.now), batch)
            return
        }
        for (record in batch) {
            SyncSnapshotCancellation.checkpoint()
            reader.materialize(SyncPagedReaderRestore.Options(options.accountId, space, record.value, options.now))
        }
    }

    /** Edition 投影携带当前 bundle/root 身份，跨库完成记录不能由页面顺序推断。 */
    private suspend fun materializeExtension(options: Options, record: SyncSnapshotRecord) {
        val entity = projection(record)
        val extension = checkNotNull(extensions.firstOrNull { it.owns(entity.entityType) })
        check(extension.materializePagedEntity(SyncPagedProjectionEntity(options.manifest.syncSpaceId,
            options.manifest.snapshotBundleId, options.manifest.rootHash, record.key, entity, options.now))) {
            "REBASE_UNSAFE: Edition did not materialize Snapshot entity"
        }
    }

    /** 围栏封住新增写入后保全合并期间的草稿。已开始物化的断点只复用原尾部，不能再从半成品捕获。 */
    internal suspend fun prepareTail(
        options: Options,
        started: SyncRecoveryCapsuleEntity?,
    ): SyncPagedSnapshotTail.Options {
        val manifest = options.manifest
        val space = manifest.syncSpaceId
        if (started == null) capture.preserve(space, TAIL_BATCH_SIZE, options.now)
        coverage.requireBuiltOutbox(space)
        check(extensions.none { it.hasPendingOutbox(space) }) { "REBASE_UNSAFE: build and sign Edition Outbox before installation" }
        val current = coverage.current(space)
        val previous = started?.let { coverage.merge(json.decodeFromString(it.coverageJson), current) } ?: current
        coverage.requireRecoverable(manifest, previous)
        val recovery = SyncPagedSnapshotTail.Options(manifest, previous)
        SyncSnapshotTrace.suspendPhase("install.prepare_tail", manifest.snapshotBundleId) { tail.prepare(recovery) }
        return recovery
    }

    /** READY 标志同时约束 root 和安装 scope；ACTIVE 重复请求只返回真实完成状态。 */
    private suspend fun ready(binding: SyncLocalSpaceBindingEntity, bundle: SyncSnapshotBundleEntity, lanes: Set<String>): Boolean {
        if (binding.lifecycleState !in setOf("STAGING", "ACTIVE")) return false
        val completed = SyncSnapshotInstallJournal.read(database, bundle.syncSpaceId) ?: return false
        val stored = database.syncGenesisDao().findBundle(bundle.snapshotBundleId) ?: return false
        val scope = SyncSnapshotInstallJournal.scope(completed)
        return completed.targetSnapshotBundleId == bundle.snapshotBundleId && stored.rootHash == bundle.rootHash &&
            scope.rootHash == bundle.rootHash && scope.installedLanes.toSet() == lanes
    }

    /** 已启动的 baseline 不允许中途改变 root 或 scope，恢复必须使用原来的不可变清单。 */
    private fun requireSameStarted(started: SyncRecoveryCapsuleEntity?, manifest: SyncPagedSnapshotManifest, lanes: Set<String>) {
        if (started == null) return
        val scope = SyncSnapshotInstallJournal.scope(started)
        check(started.targetSnapshotBundleId == manifest.snapshotBundleId && scope.rootHash == manifest.rootHash && scope.installedLanes.toSet() == lanes) {
            "REBASE_UNSAFE: finish persisted Snapshot installation before changing baseline"
        }
    }

    /** ENTITY 只转换当前记录为 Edition 的正式投影载荷。 */
    private fun projection(record: SyncSnapshotRecord): SyncGenesisProjectionEntity = SyncGenesisProjectionEntity(
        record.value.getValue("entityType").jsonPrimitive.content, record.value.getValue("entitySyncId").jsonPrimitive.content,
        record.value.getValue("generation").jsonPrimitive.long, record.value.getValue("fields").jsonObject.toString())

    /** 主库只保存逻辑 lane 清单，不创建伪造的整 lane shard。 */
    private fun bundle(manifest: SyncPagedSnapshotManifest): SyncSnapshotBundleEntity = SyncSnapshotBundleEntity(
        snapshotBundleId = manifest.snapshotBundleId, syncSpaceId = manifest.syncSpaceId, snapshotClass = manifest.snapshotClass,
        schemaVersion = manifest.formatVersion, snapshotEpoch = INITIAL_EPOCH, crossDbCutId = manifest.crossDbCutId,
        replicationPolicyHash = manifest.policyHash, requiredCoreShardIdsJson = json.encodeToString(manifest.requiredCoreShardIds),
        shardDescriptorsJson = json.encodeToString(manifest.lanes), authStabilityCheckpointId = manifest.authStabilityCheckpoint,
        rootHash = manifest.rootHash, createdByDeviceId = manifest.authorDeviceId, createdAt = manifest.capturedAt)

    private fun result(manifest: SyncPagedSnapshotManifest, count: Int): AndroidSnapshotInstallResult =
        AndroidSnapshotInstallResult(manifest.snapshotBundleId, manifest.syncSpaceId, count, manifest.lanes.map { it.replicationLaneId })

    companion object {
        /** 与 Genesis 尾部相同的本机构建批量，全部分页完成后才能开始物化。 */
        private const val TAIL_BATCH_SIZE = 500
        /** 分页 schema 使用初始逻辑 epoch，页面数和应用版本不参与 epoch。 */
        private const val INITIAL_EPOCH = 0L
        /** Reader 的直接业务投影类型，CONFIG 在外部仓库恢复阶段处理。 */
        private val READER_TYPES = setOf("group", "feed", "article")
        /** 所有依赖父实体先于子实体，CORE 只描述同步上下文而不覆写本机绑定。 */
        private val ENTITY_ORDER = listOf("group", "feed", "article", "conversation", "message", "tool_call", "context_ref",
            "evidence_block", "citation_ref", "citation_annotation", "conversation_article", "citation_annotation_ref")
        /** 删除按反向依赖执行，包含所有 CONFIG 摘要及别名边删除见证。 */
        private val DELETE_ORDER = ENTITY_ORDER.reversed() + listOf("filter_rule", "website_rule", "json_rule", "rsshub_settings",
            "website_parse_preference", "rsshub_subscription_source", "alias_edge")
    }
}
