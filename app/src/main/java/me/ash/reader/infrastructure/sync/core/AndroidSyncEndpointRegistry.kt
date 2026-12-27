package me.ash.reader.infrastructure.sync.core

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.room.withTransaction
import java.net.URI
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 前台、手动及 WorkManager 共用端点配置、准入和批次汇总。 */
@Singleton
class AndroidSyncEndpointRegistry @Inject constructor(
    private val database: AndroidDatabase,
    private val connections: SyncOutboundConnections,
    @ApplicationContext context: Context,
) {
    private val lanPreference = SyncLanPreference(context)
    @Inject lateinit var coordinator: AndroidSyncSessionCoordinator
    @Inject lateinit var feedScopedConfigReconciler: SyncFeedScopedConfigReconciler
    @Inject lateinit var genesisSnapshotService: SyncGenesisSnapshotService
    @Inject lateinit var runHistoryRecovery: SyncRunHistoryRecovery
    @Inject lateinit var snapshotOwners: SyncSnapshotSpaceOwner
    @Inject lateinit var snapshotJobs: SyncSnapshotJobs
    private val admission = SyncOutboundAdmission()
    private val lanSessions = SyncLanSessions { lanPreference.requested }

    /** 入站执行器由监听端受理，出站由票据持有。空间和持久端点都不能证明当前任务归属。 */
    suspend fun pauseLanSnapshots() {
        val shutdown = lanSessions.pause()
        withSyncRelease({ shutdown.stopAndJoin() }) {
            val inbound = snapshotJobs.cancelLanSubmissions()
            withSyncRelease({ inbound.joinAll() }) { pauseRemote(shutdown.sessions) }
        }
    }

    /** 先用仍有效的认证连接暂停已提交的远端作业，网络失败或调用方取消也要释放本地执行器。 */
    private suspend fun pauseRemote(sessions: List<AndroidSyncHttpEndpointSession>) {
        var failure: Exception? = null
        for (session in sessions) {
            try { session.requestSnapshotPause() }
            catch (error: Exception) {
                // 离线远端不能确认取消，继续通知其余会话，最后显式报告失败。
                if (error is CancellationException) throw error
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }

    suspend fun list(): List<AndroidSyncEndpointConfig> =
        database.syncEndpointDao().listAll().map { it.toConfig() }

    /** 账户、空间与传输类型在 Room 查询中限定，后台启停或变更端点时自动刷新。 */
    internal fun observeCloudEndpoints(accountId: Int, space: String): Flow<List<AndroidSyncEndpointConfig>> =
        database.syncEndpointDao().observeCloudEndpoints(accountId, space)
            .distinctUntilChanged()
            .map { rows -> rows.map { it.toConfig() } }

    suspend fun listRunHistory(syncSpaceId: String, limit: Int = 100): List<SyncRunHistoryEntity> {
        runHistoryRecovery.ensureRecovered()
        return database.syncRunHistoryDao().listForSpace(syncSpaceId, limit.coerceIn(1, HISTORY_RETENTION))
    }

    /** 观察前沿用历史恢复边界，LAN 关闭时也能正确结束上个进程的 RUNNING 记录。 */
    fun observeRunHistory(syncSpaceId: String, limit: Int): Flow<List<SyncRunHistoryEntity>> = flow {
        runHistoryRecovery.ensureRecovered()
        emitAll(database.syncRunHistoryDao().observeForSpace(syncSpaceId, limit.coerceIn(1, HISTORY_RETENTION)))
    }

    /** 端点键分配与写入同一事务，跨空间配对不得清除原端点的游标。 */
    suspend fun save(config: AndroidSyncEndpointConfig, now: Long = System.currentTimeMillis()) =
        save(config, now, localAccountId = null)

    /** 设置写入同时复核账户绑定；旧页面不能借新空间重用原端点主键。 */
    suspend fun saveForAccount(
        config: AndroidSyncEndpointConfig,
        localAccountId: Int,
        now: Long = System.currentTimeMillis(),
    ) = save(config, now, localAccountId)

    /** 在同一事务分配 LAN 身份及校验设置端点归属，换址后再重置原连接游标。 */
    private suspend fun save(config: AndroidSyncEndpointConfig, now: Long, localAccountId: Int?) {
        require(config.syncSpaceId.isNotBlank()) { "syncSpaceId must not be blank" }
        val transport = config.transport.trim().ifBlank { "CLOUD" }.uppercase()
        val normalizedUrl = normalizeBaseUrl(config.baseUrl, transport)
        database.withTransaction {
            if (localAccountId != null) {
                check(database.syncRuntimeDao().findBinding(localAccountId)?.syncSpaceId == config.syncSpaceId) {
                    "Sync endpoint does not belong to the account's bound space"
                }
            }
            val records = database.syncEndpointDao().listAll()
            val device = if (transport == "LAN") lanDeviceId(config.syncSpaceId, config.endpointId) else null
            val id = if (device == null) config.endpointId else SyncLanEndpointKey(config.syncSpaceId, device).resolve(records)
            val existing = records.firstOrNull { it.endpointId == id }
            check(existing == null || existing.syncSpaceId == config.syncSpaceId) {
                "Sync endpoint belongs to another space"
            }
            if (
                existing != null &&
                (existing.baseUrl != normalizedUrl ||
                    existing.transport != transport)
            ) {
                database.syncPeerCursorDao().deleteCursor(id)
            }
            database.syncEndpointDao().upsert(
                SyncEndpointEntity(
                    endpointId = id,
                    syncSpaceId = config.syncSpaceId,
                    baseUrl = normalizedUrl,
                    accessToken = config.accessToken,
                    transport = transport,
                    enabled = config.enabled,
                    createdAt = existing?.createdAt ?: now,
                    updatedAt = now,
                )
            )
        }
    }

    suspend fun remove(endpointId: String): Boolean =
        database.withTransaction {
            database.syncPeerCursorDao().deleteCursor(endpointId)
            database.syncEndpointDao().delete(endpointId) > 0
        }

    /** 事务内复核页面原绑定；只有实际删除了该空间的云端点才清理对应游标。 */
    internal suspend fun removeForAccount(endpointId: String, scope: AndroidSyncSettingsScope): Boolean =
        database.withTransaction {
            val space = requireNotNull(scope.syncSpaceId) { "No Sync Space is bound to the local account" }
            if (database.syncRuntimeDao().findBinding(scope.localAccountId)?.syncSpaceId != space) return@withTransaction false
            if (database.syncEndpointDao().deleteCloudEndpoint(endpointId, space) == 0) return@withTransaction false
            database.syncPeerCursorDao().deleteCursor(endpointId)
            true
        }

    /** 手动请求和可能携带新写入的 WorkManager 轮次必须取得自己的固定目标。 */
    suspend fun syncAll(
        maxOperations: Int = DEFAULT_OPERATIONS,
        onProgress: suspend (SyncSessionProgress) -> Unit = {},
    ): AndroidSyncRunSummary = syncMatching(Round(maxOperations, onProgress, periodicLan = false))

    /** 重连扫描不代表新写入，可以等待同一配置正在执行的结果。 */
    suspend fun syncLan(): AndroidSyncRunSummary = syncMatching(Round(DEFAULT_OPERATIONS, {}, periodicLan = true))

    /** 一轮顺序遍历时同空间只捕获一次；不同调用之间不能共享旧的准备结果。 */
    private inner class Round(
        val maxOperations: Int,
        val onProgress: suspend (SyncSessionProgress) -> Unit,
        val periodicLan: Boolean,
    ) {
        private val prepared = mutableMapOf<String, Result<Unit>>()
        private val configDeferred = mutableMapOf<String, Boolean>()

        /** 同轮准备和后续日志使用同一决定；解除围栏后下一轮重新读取，不修改本机政策。 */
        fun deferSharedConfig(space: String): Boolean =
            configDeferred.getOrPut(space) { snapshotOwners.hasOtherFence(space) }

        /** 围栏解除前不能缓存失败；同一轮后续端点只复用真正执行过的准备。 */
        suspend fun prepare(space: String) {
            prepared.getOrPut(space) { prepareSpace(space, deferSharedConfig(space)) }.getOrThrow()
        }
    }

    /** 恢复先于新历史；逐端点汇总，避免保留所有会话的操作 ID 列表。 */
    private suspend fun syncMatching(round: Round): AndroidSyncRunSummary {
        runHistoryRecovery.ensureRecovered()
        val endpoints = selectedTargets(round)
        val failed = mutableListOf<String>()
        var moreWork = false
        var pending = false
        for (target in endpoints) {
            val attempt = suspend {
                admission.run(target, round.periodicLan) { publish -> syncEndpoint(target, round, publish) }
            }
            val result = if (target.lan == null) attempt() else target.lan.run(attempt)
            if (result == null) failed += target.endpoint.endpointId
            moreWork = moreWork || result?.status == "MORE_WORK"
            pending = pending || result?.maintenanceStatus == "AUTH_STABILITY_PENDING"
        }
        // 先让本轮可连接的空间恢复未完成安装。
        maintainOfflineSpaces(endpoints.map { it.endpoint.syncSpaceId }.toSet())
        if (endpoints.isNotEmpty()) database.syncRunHistoryDao().pruneKeepingNewest(HISTORY_RETENTION)
        return AndroidSyncRunSummary(
            attempted = endpoints.size,
            succeeded = endpoints.size - failed.size,
            failedEndpointIds = failed,
            moreWork = moreWork,
            authStabilityPending = pending,
        )
    }

    /** 单轮的 LAN 端点共享同一开关代次；手动和 Worker 仍可在关闭 LAN 后同步云端。 */
    private suspend fun selectedTargets(round: Round): List<SyncOutboundTarget> {
        val ticket = lanSessions.ticket()
        return database.syncEndpointDao().listEnabled().mapNotNull { endpoint ->
            when {
                endpoint.transport.trim().equals("LAN", true) -> ticket?.let { SyncOutboundTarget(endpoint, it) }
                round.periodicLan -> null
                else -> SyncOutboundTarget(endpoint, null)
            }
        }
    }

    /** 无端点的绑定仍需本地回收；有端点的空间留到取得执行权后再维护。 */
    private suspend fun maintainOfflineSpaces(scheduled: Set<String>) {
        val sql = database.openHelper.writableDatabase
        val spaces = sql.query("SELECT syncSpaceId FROM sync_local_space_binding", emptyArray()).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        // 仅暂停仍受安装围栏保护的空间，不能因离线账户未恢复而冻结其他账户的维护。
        for (space in spaces - scheduled) {
            if (snapshotOwners.installFence(space) == null) coordinator.maintainLocal(space)
        }
    }

    /** 获准执行后才读取当前端点、准备空间、建连；终态和释放都在同一准入区间。 */
    private suspend fun syncEndpoint(
        queued: SyncOutboundTarget,
        round: Round,
        publish: (SyncOutboundTarget) -> Unit,
    ): AndroidSyncSessionRunResult? {
        val journal = SyncRunJournal(database.syncRunHistoryDao(), queued.endpoint)
        return journal.record {
            val current = currentEndpoint(queued.endpoint)
            val target = queued.copy(endpoint = current)
            publish(target)
            val deviceId = checkNotNull(database.syncRuntimeDao().findDeviceIdentity()?.deviceId) {
                "Sync Device Identity is not initialized"
            }
            target.lan?.checkCurrent()
            // 正常入组须在建连前捕获本地基线；中断的安装则必须先由原连接接管。
            val fenced = snapshotOwners.installFence(current.syncSpaceId) != null
            if (!fenced) round.prepare(current.syncSpaceId)
            journal.connecting()
            // 长时间捕获期间可能换址或停用；不把变更后的配置结果发布给原配置等待者。
            check(database.syncEndpointDao().findEnabled(current.endpointId)?.connectionConfig() == target.key.config) {
                "Sync endpoint changed during preparation"
            }
            connections.run(target, deviceId) { session ->
                // 只在当前连接作用域内协商，进度落盘与前台回调都属于本次真实执行。
                coordinator.run(
                    syncSpaceId = current.syncSpaceId,
                    session = session,
                    options = SyncSessionOptions(
                        maxOperations = round.maxOperations,
                        endpointId = current.endpointId,
                        automaticMaintenance = true,
                        prepareAfterRecovery = if (fenced) round::prepare else null,
                        sharedConfigDeferred = round.deferSharedConfig(current.syncSpaceId),
                        onProgress = { journal.report(it, round.onProgress) },
                    ),
                )
            }
        }
    }

    /** 排队期间可能发生地址更新、用户停用或移除，不使用排队前的地址和凭据。 */
    private suspend fun currentEndpoint(queued: SyncEndpointEntity): SyncEndpointEntity {
        val current = database.syncEndpointDao().findEnabled(queued.endpointId)
        check(current != null && current.syncSpaceId == queued.syncSpaceId && current.transport == queued.transport) {
            "Sync endpoint was removed, disabled or reassigned"
        }
        val transport = current.transport.trim().uppercase()
        check(transport != "LAN" || lanPreference.requested) { "LAN sync is disabled" }
        val url = normalizeBaseUrl(current.baseUrl, transport)
        if (url != current.baseUrl) save(current.toConfig().copy(baseUrl = url))
        return current.copy(baseUrl = url, transport = transport)
    }

    /** 不发送旧空间 Operation；全域固定视图捕获后才允许目标空间反熵。 */
    private suspend fun prepareSpace(space: String, sharedConfigDeferred: Boolean): Result<Unit> = try {
        coordinator.maintainLocal(space)
        val binding = database.syncRuntimeDao().findBindingBySpace(space)
        if (binding?.genesisSessionId?.startsWith("join-") == true) {
            genesisSnapshotService.runPaged(
                SyncGenesisSnapshotService.PagedRunOptions(binding.localAccountId, space, binding.genesisSessionId),
            )
        }
        // Feed 孤儿清理会读写共享规则；其他空间的安装未完成时，留到下一轮连同外部 CONFIG 对账。
        if (!sharedConfigDeferred) feedScopedConfigReconciler.reconcile(space)
        Result.success(Unit)
    } catch (failure: Exception) {
        // 同空间端点共享本轮准备失败的原始原因，但取消必须终止整轮。
        if (failure is CancellationException) throw failure
        Result.failure(failure)
    }

    private companion object {
        /** 原有单次反熵操作预算。 */
        const val DEFAULT_OPERATIONS = 500
        /** 历史表保留的最近运行数量。 */
        const val HISTORY_RETENTION = 500
    }

    private fun normalizeBaseUrl(value: String, transport: String): String {
        if (transport == "CLOUD") return SyncCloudAddress.normalize(value)
        var trimmed = value.trim().trimEnd('/')
        val uri = runCatching { URI(trimmed) }.getOrElse { error("Invalid Sync endpoint URL") }
        require(uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("http", ignoreCase = true)) {
            "Sync endpoint URL must use http or https"
        }
        require(!uri.host.isNullOrBlank()) { "Sync endpoint URL must include a host" }
        require(uri.userInfo == null) { "Sync endpoint URL must not contain credentials" }
        if (transport == "LAN" && uri.scheme.equals("http", ignoreCase = true)) {
            require(uri.port in 1..65_534) {
                "Legacy LAN endpoint must have an explicit bootstrap port below 65535 before TLS migration"
            }
            val authorityStart = trimmed.indexOf("://") + 3
            val authorityEnd = trimmed.indexOfAny(charArrayOf('/', '?', '#'), authorityStart)
                .let { if (it < 0) trimmed.length else it }
            val authority = trimmed.substring(authorityStart, authorityEnd)
            val migratedAuthority = authority.replace(Regex(":(\\d+)$")) {
                ":${uri.port + 1}"
            }
            require(migratedAuthority != authority) { "Legacy LAN endpoint port could not be upgraded to TLS" }
            trimmed = "https://$migratedAuthority${trimmed.substring(authorityEnd)}"
        }
        return trimmed
    }

}
