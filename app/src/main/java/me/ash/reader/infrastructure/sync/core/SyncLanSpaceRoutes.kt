package me.ash.reader.infrastructure.sync.core

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import javax.inject.Inject
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 已验签的业务请求。路径段与查询按签名原始目标解析，不改写路径。 */
internal data class LanSpaceCall(
    val space: String, val peer: String, val segments: List<String>, val query: String?, val request: SyncHttpRequest,
) {
    val method get() = request.method
    val action get() = segments.getOrNull(4)
}

/** 按域分派，日志、快照和附件各自拥有原有提交边界。 */
class SyncLanSpaceRoutes @Inject constructor(
    private val database: AndroidDatabase,
    private val remoteApply: SyncRemoteApplyCoordinator,
    private val authLedgerService: AndroidSyncAuthLedgerService,
) {
    @Inject lateinit var snapshots: SyncLanSnapshotRoutes
    @Inject lateinit var blobs: SyncLanBlobRoutes
    @Inject lateinit var policies: SyncLocalLanePolicy
    @Inject lateinit var legacyJoin: SyncLegacyJoinAttachments

    /** 同一批次只读取本域需要的报文，正文 GET 不会先转换为字符串。 */
    internal suspend fun handle(call: LanSpaceCall): LanHttpResponse {
        return when (call.segments.getOrNull(3)) {
            "operations" -> operations(call)
            "auth" -> authorization(call)
            "snapshots" -> snapshots.handle(call)
            "blobs" -> {
                val hash = call.action ?: return missing()
                blobs.handle(LanBlobTarget(call.space, call.peer, hash), call.segments.getOrNull(5), call.request)
            }
            else -> control(call)
        }
    }

    /** 协商、向量和覆盖回报具有固定请求方法，不接受跨方法复用。 */
    private suspend fun control(call: LanSpaceCall) = when (call.method to call.segments.getOrNull(3)) {
        "POST" to "session" -> negotiate(call)
        "GET" to "state" -> state(call.space)
        "POST" to "coverage" -> SyncLanCoverage(database).report(call)
        else -> missing()
    }

    /** 公告可拉取历史之前恢复本机作者的旧签名引用；Blob GET 仍只接受正式的结构化授权。 */
    private suspend fun state(space: String): LanHttpResponse {
        val state = SyncLanRelay(database, space, ::policy).state()
        val lane = SyncReplicationLane.AI_HISTORY.wireName
        val retained = state.coverage.retained[lane]
        if (state.policyByLane.enabled(lane) && !retained.isNullOrEmpty()) legacyJoin.restore(space, retained)
        return lanJson(200, state)
    }

    /** 兼容号也必须出现在已验签的请求体中，不能只依靠请求头。 */
    private suspend fun negotiate(call: LanSpaceCall): LanHttpResponse {
        val version = SyncStrictJson.parse(call.request.body).jsonObject["syncCompatibilityVersion"]?.jsonPrimitive
        requireSyncCompatibility(version?.takeUnless { it.isString }?.intOrNull)
        val device = checkNotNull(database.syncRuntimeDao().findDeviceIdentity()) { "Sync Device Identity is not initialized" }
        val caps = SyncPeerCapabilities(
            syncCompatibilityVersion = SYNC_COMPATIBILITY_VERSION, streamingSnapshots = true, pagedSnapshots = true,
            snapshotCommitJobsV1 = true, snapshotJobCancelV1 = true, blobRangeRequests = true,
            authStabilityCheckpoints = true, blobUploadReservations = true,
        )
        return lanJson(200, SyncSessionNegotiation(
            syncSpaceId = call.space, localDeviceId = call.peer, remoteDeviceId = device.deviceId, capabilities = caps,
        ))
    }

    /** AUTH GET 和 POST 始终返回同一签发次序的完整账本。 */
    private suspend fun authorization(call: LanSpaceCall): LanHttpResponse {
        if (call.action != "ledger") return missing()
        val page = when (call.method) {
            "GET" -> authLedgerService.getAuthLedger(call.space)
            "POST" -> authLedgerService.appendAuthObjects(call.space, decodeLanAuthBatch(call.request.body))
            else -> return missing()
        }
        return lanJson(200, page)
    }

    /** 日志读取保留 URI 中的范围，接收使用已验签的原始 JSON。 */
    private suspend fun operations(call: LanSpaceCall) = when (call.method) {
        "GET" -> requestOperations(call.space, call.query)
        "POST" -> pushOperations(call.space, call.request.body)
        else -> missing()
    }

    private fun missing() = LanHttpResponse(404, "application/json", "{}")

    /** 默认域策略来自本端支持的通道，暂停、清除等覆盖由用户配置决定。 */
    private suspend fun policy(space: String): Map<String, String> =
        SyncReplicationLane.entries.associate { it.wireName to "ENABLED" } + policies.read(space)

    @Serializable
    private data class OperationBatch(val operations: List<SyncOperationEnvelope>)

    /** 基线缺口按已有协议通知对端先恢复，不能把缺页混在成功响应中。 */
    private suspend fun requestOperations(syncSpaceId: String, query: String?): LanHttpResponse {
        val rangesJson = query.orEmpty().split('&')
            .firstOrNull { it.startsWith("ranges=") }
            ?.substringAfter('=')
            ?.let { URLDecoder.decode(it, StandardCharsets.UTF_8.name()) }
            ?: error("Missing operation ranges")
        val ranges = lanWire.decodeFromString(ListSerializer(SyncRangeWire.serializer()), rangesJson)
        return when (val reply = SyncLanRelay(database, syncSpaceId, ::policy).read(ranges)) {
            SyncLanRelay.Reply.BaselineRequired ->
                lanJson(409, LanHttpError("BASELINE_REQUIRED", "Install the accepted snapshot before requesting its tail"))
            is SyncLanRelay.Reply.Page -> lanJson(200, reply.value)
        }
    }

    /** 先按空间和域划分整批，再由接收事务验签；回执中的操作 ID 不能跨类别重复。 */
    private suspend fun pushOperations(syncSpaceId: String, body: String): LanHttpResponse {
        val request = lanWire.decodeFromJsonElement(OperationBatch.serializer(), SyncStrictJson.parse(body))
        require(request.operations.size <= LAN_OPERATION_BATCH) { "Too many operations" }
        val localPolicy = policy(syncSpaceId)
        val batch = SyncLanOperationBatch(request.operations, syncSpaceId, localPolicy)
        val result = remoteApply.ingest(batch.admitted)
        authLedgerService.issueStabilityCheckpoint(syncSpaceId)
        while (true) {
            val applied = remoteApply.applyPendingWithBusinessApplier(
                SyncProjectionRequest(space = syncSpaceId, limit = LAN_OPERATION_BATCH, policy = localPolicy),
            )
            check(applied.failedOperationIds.isEmpty()) {
                "Sync business application failed: ${applied.failedOperationIds}"
            }
            if (applied.appliedOperationIds.isEmpty()) break
        }
        return lanJson(200, batch.response(result, database.syncInboxDao().listCoverage(syncSpaceId).toCoverageVector()))
    }
}

/** 批量、单件和早期数组三种真实格式按外层形状分派，解析失败不能作为空批成功。 */
internal fun decodeLanAuthBatch(body: String): List<SyncAuthProtocolObject> {
    val payload = SyncStrictJson.parse(body)
    val list = ListSerializer(SyncAuthProtocolObject.serializer())
    if (payload is JsonArray) return lanWire.decodeFromJsonElement(list, payload)
    require(payload is JsonObject) { "AUTH_FAILED: expected an AUTH batch" }
    val objects = payload["objects"]?.let { lanWire.decodeFromJsonElement(list, it) }
    val single = payload["object"]?.takeUnless { it is kotlinx.serialization.json.JsonNull }
    if (!objects.isNullOrEmpty()) return objects
    if (single != null) return listOf(lanWire.decodeFromJsonElement(SyncAuthProtocolObject.serializer(), single))
    return requireNotNull(objects) { "AUTH_FAILED: missing AUTH objects" }
}
