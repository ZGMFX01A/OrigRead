package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 沿用原会话预算：持续写入或积压返回 MORE_WORK，禁止把固定目标扩展到无限远。 */
internal const val SYNC_SESSION_BATCHES = 20
/** 既有主动端操作页上限；实际还要取对端上限的较小值。 */
private const val DEFAULT_OPERATION_BATCH = 500
/** 主动端按最多 1 MiB 分块处理正文。 */
private const val LOCAL_BLOB_CHUNK = 1_048_576
/** 元数据与授权是所有协议共有的必选域。 */
private val requiredLanes = setOf(SyncReplicationLane.CORE_META.wireName, SyncReplicationLane.AUTH.wireName)

data class SyncSessionOptions(
    val endpointId: String? = null,
    val maxOperations: Int = DEFAULT_OPERATION_BATCH,
    val now: Long = System.currentTimeMillis(),
    val localPolicyByLane: Map<String, String> = emptyMap(),
    val applyHandler: SyncRemoteApplyHandler? = null,
    val allowStableGc: Boolean = false,
    val automaticMaintenance: Boolean = false,
    /** 注册表的单轮空间准备：有持久安装围栏时由恢复完成的连接执行。 */
    val prepareAfterRecovery: (suspend (String) -> Unit)? = null,
    /** 其他账户正在安装，当前轮只延期涉及共享配置的工作，不改本机偏好或原快照范围。 */
    val sharedConfigDeferred: Boolean = false,
    val onProgress: suspend (SyncSessionProgress) -> Unit = {},
)

/** 协商后冻结连接身份、账户与批量边界；不保存日志、快照、进度或授权状态。 */
internal class SyncSessionPeer(
    val session: SyncEndpointSession,
    val negotiation: SyncSessionNegotiation,
    val binding: SyncLocalSpaceBindingEntity,
    val options: SyncSessionOptions,
    val localPolicy: Map<String, String>,
) {
    val space = negotiation.syncSpaceId
    val account = binding.localAccountId
    val capabilities = negotiation.capabilities
    val paged = capabilities.syncCompatibilityVersion != null
    val limit = minOf(options.maxOperations, capabilities.maxOperationBatch)
    val chunk = minOf(LOCAL_BLOB_CHUNK, capabilities.maxBlobChunkBytes)
    val now = options.now
    /** 日志临时范围与固定根的协商范围分离，避免恢复时把临时限制写入快照交付义务。 */
    val logPolicy = if (options.sharedConfigDeferred) localPolicy + (SyncReplicationLane.CONFIG.wireName to "PAUSED") else localPolicy
}

/** 协商完成且空间和设备匹配，才允许交换 AUTH。 */
class SyncSessionHandshake @Inject constructor(
    private val database: AndroidDatabase,
    private val policies: SyncLocalLanePolicy,
    private val ledger: AndroidSyncAuthLedgerService,
) {
    /** 绑定检查在网络前；能力和身份检查在导入信任前。 */
    internal suspend fun open(space: String, session: SyncEndpointSession, options: SyncSessionOptions): SyncSessionPeer {
        require(space.isNotBlank()) { "Sync Space ID must not be blank" }
        require(options.maxOperations > 0) { "maxOperations must be positive" }
        val binding = database.syncRuntimeDao().findBindingBySpace(space)
            ?: error("Sync Space has no local account binding")
        check(database.accountDao().queryById(binding.localAccountId)?.type?.id == AccountType.Local.id) {
            "R10 Phase A only supports Local Account"
        }
        val local = policies.read(space) + options.localPolicyByLane
        for (lane in requiredLanes) check(local.enabled(lane)) { "Required Sync core lane cannot be disabled by local policy: $lane" }
        options.onProgress(SyncSessionProgress(stage = "NEGOTIATING"))
        // 真实端点回显的身份必须与当前账户和 LAN 配对记录一致。
        val handshake = session.negotiateProtocolAndCapabilities()
        val pairedDevice = lanDeviceId(space, options.endpointId)
        verifyIdentity(handshake, space, pairedDevice)
        verifyCapabilities(handshake.capabilities, pairedDevice != null)
        options.onProgress(SyncSessionProgress(stage = "AUTHORIZING", remoteDeviceId = handshake.remoteDeviceId))
        return SyncSessionPeer(session = session, negotiation = handshake, binding = binding, options = options, localPolicy = local)
    }

    /** 每次协议执行独立持有凭据交换入口，分页传输使用实时策略。 */
    internal fun authority(peer: SyncSessionPeer, remote: SyncRemoteApplyCoordinator) =
        SyncSessionAuthority(peer, ledger, SyncSessionAuthority.Access(remote, policies))

    /** Cloud 没有 LAN 配对 ID，仍须检查回显、空间和对端非本机。 */
    private suspend fun verifyIdentity(result: SyncSessionNegotiation, space: String, pairedDevice: String?) {
        check(result.syncSpaceId == space) { "Sync session negotiated a different Sync Space" }
        val device = checkNotNull(database.syncRuntimeDao().findDeviceIdentity()?.deviceId) {
            "Sync Device Identity is not initialized"
        }
        check(result.localDeviceId == device) { "Sync session reflected a different local device identity" }
        check(result.remoteDeviceId.isNotBlank() && result.remoteDeviceId != device) {
            "Sync session negotiated an invalid remote device identity"
        }
        if (pairedDevice != null) check(result.remoteDeviceId == pairedDevice) {
            "LAN endpoint identity does not match the negotiated remote device"
        }
    }

    /** LAN 必须分页；旧 Cloud 不因缺少内部兼容号被拒绝。 */
    private fun verifyCapabilities(caps: SyncPeerCapabilities, lan: Boolean) {
        if (lan || caps.syncCompatibilityVersion != null) {
            requireSyncCompatibility(caps.syncCompatibilityVersion)
            check(caps.pagedSnapshots) { "SNAPSHOT_INCOMPATIBLE: LAN requires paged Snapshot support" }
        }
        check(SYNC_PROTOCOL_VERSION in caps.protocolVersions) { "Unsupported sync protocol" }
        for (lane in requiredLanes) check(lane in caps.replicationLanes) {
            "Remote endpoint does not support required Sync core lane: $lane"
        }
        check(caps.maxOperationBatch > 0) { "Invalid remote operation batch limit" }
        check(caps.maxBlobChunkBytes > 0) { "Invalid remote Blob chunk limit" }
    }
}

/** AUTH 对账和 OWNER 证明签发的唯一入口，日志回执不能用作稳定证明。 */
internal class SyncSessionAuthority(
    private val peer: SyncSessionPeer,
    private val ledger: AndroidSyncAuthLedgerService,
    private val access: Access,
) {
    class Access(val remote: SyncRemoteApplyCoordinator, val policies: SyncLocalLanePolicy)

    /** 导入对端授权后再发布本机账本，回包同样走正式验证及持久化。 */
    suspend fun exchange() {
        val remote = peer.session.getAuthLedger()
        ledger.appendAuthObjects(peer.space, remote.objects, peer.now)
        val local = ledger.getAuthLedger(peer.space)
        if (local.objects.isNotEmpty()) {
            val received = peer.session.pushAuthObjects(local.objects)
            ledger.appendAuthObjects(peer.space, received.objects, peer.now)
        }
    }

    /** 只在签发了新证明时立即交换；无新证明不代表既有 checkpoint 失效。 */
    suspend fun checkpoint(): String? {
        val issued = ledger.issueStabilityCheckpoint(peer.space, peer.now) ?: return null
        exchange()
        return issued.authObjectId
    }

    /** 维护允许复用已持久化的授权证明。 */
    suspend fun stableId() = checkpoint() ?: ledger.getAuthLedger(peer.space).authStabilityCheckpointId

    /** 本机是否可晋升 OWNER 稳定基线取决于当前账本。 */
    suspend fun isOwner() = ledger.findActiveGrant(peer.space, peer.negotiation.localDeviceId)?.isOwner == true

    /** 接受历史缺口必须绑定恢复变体及其已核实的外部覆盖。 */
    suspend fun accept(id: String, coverage: SyncCoverage?): SyncAuthProtocolObject {
        val issued = ledger.issueStabilityCheckpoint(peer.space, peer.now, id, coverage)
            ?: throw SyncRebaseUnsafeException("REBASE_UNSAFE: current device is not OWNER for Recovery acceptance")
        exchange()
        return issued
    }

    /** 分页按固定范围复核，延迟操作附件按实际拥有者复核，不能借用另一条队列的许可。 */
    suspend fun authorize(lanes: Set<String>, view: SyncRemoteWindow) {
        if (peer.paged) {
            val id = peer.negotiation.remoteDeviceId
            check(access.remote.trustedPeer(peer.space, id) != null && ledger.findActiveGrant(peer.space, id) != null) {
                "AUTH_REVOKED: LAN peer is not active"
            }
        }
        val current = access.policies.read(peer.space)
        check(lanes.all { current.enabled(it) && view.policy.enabled(it) }) {
            "LANE_POLICY_BLOCKED: selected scope changed during transfer"
        }
    }
}

/** 当前对端历史与生效域；刷新原子替换视图，固定拉取目标由消费方另存。 */
internal class SyncRemoteWindow(
    private val peer: SyncSessionPeer,
    private val localPolicy: Map<String, String> = peer.localPolicy,
) {
    private lateinit var state: SyncStateVectorResponse
    val policy get() = state.policyByLane
    val lanes get() = peer.capabilities.replicationLanes.filter { policy.enabled(it) }.toSet()
    val paused get() = policy.filterValues { it != "ENABLED" }.keys.toList()
    val coverage get() = state.coverage

    /** 每次取远端向量都叠加本地暂停项与对端不支持的域。 */
    suspend fun refresh() {
        val remote = peer.session.getRemoteStateVector()
        val policy = remote.policyByLane.toMutableMap()
        for (lane in requiredLanes) check(policy.enabled(lane)) { "Remote endpoint disabled required Sync core lane: $lane" }
        policy.putAll(localPolicy.filterValues { it != "ENABLED" })
        for (lane in SyncReplicationLane.entries) {
            if (lane.wireName !in peer.capabilities.replicationLanes) policy[lane.wireName] = "PAUSED"
        }
        state = remote.copy(policyByLane = policy)
    }

    /** 比较覆盖时只使用本轮允许复制的域。 */
    fun scoped(value: SyncCoverage) = value.filterKeys { policy.enabled(it) }
}

/** 未显式声明策略的域按协议默认启用。 */
internal fun Map<String, String>.enabled(lane: String): Boolean = this[lane] == null || this[lane] == "ENABLED"
