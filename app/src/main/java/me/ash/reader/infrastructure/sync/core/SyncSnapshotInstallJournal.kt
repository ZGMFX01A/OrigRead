package me.ash.reader.infrastructure.sync.core

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import me.ash.reader.infrastructure.db.AndroidDatabase

@Serializable
data class SyncSnapshotInstalledScope(
    val rootHash: String,
    val installedLanes: List<String>,
    val source: SyncInstallSource? = null,
)

/** 本地安装身份不进入协议。被动接收只绑定认证设备；主动连接还需匹配原端点。 */
@Serializable
data class SyncInstallSource(val account: Int, val peer: String, val endpoint: String?, val paged: Boolean, val inbound: Boolean) {
    /** 不能用其他连接的 retained、策略或回执接管未完成安装。 */
    internal fun requirePeer(session: SyncSessionPeer) {
        check(account == session.account && peer == session.negotiation.remoteDeviceId && paged == session.paged &&
            (inbound || endpoint == session.options.endpointId)) {
            "SNAPSHOT_JOB_CONFLICT: unfinished installation belongs to another account, peer, endpoint or format"
        }
    }

    companion object {
        /** 出站连接将协商身份固定到本地安装回执，不记录密钥和地址。 */
        internal fun outbound(peer: SyncSessionPeer) = SyncInstallSource(
            account = peer.account, peer = peer.negotiation.remoteDeviceId, endpoint = peer.options.endpointId,
            paged = peer.paged, inbound = false,
        )
    }
}

/** Local-only install completion marker, committed with the binding's STAGING transition. */
object SyncSnapshotInstallJournal {
    /** 单包安装和两种格式的最终激活都在事务内重读授权与本机策略，不等待网络。 */
    internal fun interface Admission {
        suspend fun requireAllowed(bundle: SyncSnapshotBundleEntity, lanes: Set<String>)
    }

    /** Room 切换事务线程时一起传播来源，避免给旧单包、流式和分页安装器增加彼此的网络依赖。 */
    private class Source(val value: SyncInstallSource, val admission: Admission?) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Source>
    }

    /** 仅本次安装的 STARTED 与 READY 继承同一传输来源。 */
    internal suspend fun <T> withSource(source: SyncInstallSource, admission: Admission?, action: suspend () -> T): T =
        withContext(Source(source, admission)) { action() }

    /** 本地直接安装没有网络会话；凡是会话内的发布事务都必须持有准入检查。 */
    internal suspend fun requireAdmission(bundle: SyncSnapshotBundleEntity, lanes: Set<String>) {
        val source = currentCoroutineContext()[Source] ?: return
        checkNotNull(source.admission).requireAllowed(bundle, lanes)
    }

    /** 已提交前缀的跨库证据仅属于原安装来源，本机安装也不能接管远端任务。 */
    internal suspend fun sameSource(record: SyncRecoveryCapsuleEntity): Boolean =
        scope(record).source == currentCoroutineContext()[Source]?.value

    /** 旧安装记录没有 source 字段，继续按原格式读取。 */
    private suspend fun encodeScope(bundle: SyncSnapshotBundleEntity, lanes: Set<String>): String =
        Json.encodeToString(SyncSnapshotInstalledScope(bundle.rootHash, lanes.sorted(), currentCoroutineContext()[Source]?.value))

    suspend fun readStarted(database: AndroidDatabase, space: String): SyncRecoveryCapsuleEntity? =
        database.syncGenesisDao().findRecoveryCapsule(space, "snapshot-install:$space")
            ?.takeIf { it.reason in setOf("SNAPSHOT_INSTALL_STARTED", "SNAPSHOT_BASELINE_READY") }

    suspend fun read(database: AndroidDatabase, space: String): SyncRecoveryCapsuleEntity? =
        database.syncGenesisDao().findRecoveryCapsule(space, "snapshot-install:$space")
            ?.takeIf { it.reason == "SNAPSHOT_INSTALL_READY" }

    fun scope(record: SyncRecoveryCapsuleEntity): SyncSnapshotInstalledScope =
        Json.decodeFromString(record.recoveryStateJson)

    /** 与 Reader baseline 同事务提交，尾部失败后的重试不得再次覆盖已重放的业务状态。 */
    suspend fun baselineReady(database: AndroidDatabase, bundle: SyncSnapshotBundleEntity, now: Long) {
        val started = checkNotNull(readStarted(database, bundle.syncSpaceId))
        check(started.targetSnapshotBundleId == bundle.snapshotBundleId) { "Snapshot installation journal changed" }
        database.syncGenesisDao().upsertRecoveryCapsule(started.copy(reason = "SNAPSHOT_BASELINE_READY", createdAt = now))
    }

    /** 同一根在固定的已安装域内从 STARTED 转到 READY，两种快照格式共用这个提交入口。 */
    internal class Target(val bundle: SyncSnapshotBundleEntity, val lanes: Set<String>, val now: Long) {
        /** 先保存旧根的轻量知识再交接安装槽；仅真实的当前安装继续占用页面。 */
        suspend fun start(database: AndroidDatabase, pages: SyncPagedSnapshotStore, coverage: SyncCoverageVector) {
            val dao = database.syncGenesisDao()
            read(database, bundle.syncSpaceId)?.let { SyncGenesisObservations.archive(dao, it, pages) }
            dao.upsertRecoveryCapsule(receipt("SNAPSHOT_INSTALL_STARTED", Json.encodeToString(coverage)))
        }

        /** 与 STAGING 在同一事务提交，覆盖度已经转入业务进度。 */
        suspend fun record(database: AndroidDatabase) {
            database.syncGenesisDao().upsertRecoveryCapsule(receipt("SNAPSHOT_INSTALL_READY", "{}"))
        }

        private suspend fun receipt(reason: String, coverage: String) = SyncRecoveryCapsuleEntity(
            capsuleId = "snapshot-install:${bundle.syncSpaceId}", syncSpaceId = bundle.syncSpaceId,
            targetSnapshotBundleId = bundle.snapshotBundleId, coverageJson = coverage,
            operationIdsJson = "[]", pendingOutboxIdsJson = "[]", recoveryStateJson = encodeScope(bundle, lanes),
            reason = reason, createdAt = now,
        )
    }
}
