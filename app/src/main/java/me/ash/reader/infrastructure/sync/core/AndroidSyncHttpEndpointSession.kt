package me.ash.reader.infrastructure.sync.core

import android.util.Base64
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.utf8Size

/**
 * Android 端基于 HTTP(S) 的同步会话端点实现。
 *
 * 遵循 R11-R13 规范：
 * 1. 负责向远端 LAN Peer 或自建 Durable Cloud Server 发起对等同步；
 * 2. 携带发送方设备身份与 Token；当提供 [signingKeys] 时，自动为每个请求生成时间戳、防重放 Nonce 与 ECDSA P-256 数字签名；
 * 3. 业务不透明：仅传输操作日志与 AUTH ledger，不直接在传输层修改业务表。
 */
class AndroidSyncHttpEndpointSession(
    private val client: OkHttpClient,
    baseUrl: String,
    private val syncSpaceId: String,
    private val deviceId: String,
    private val accessToken: String? = null,
    private val signingKeys: SyncDeviceSigningKeyStore? = null,
    override val authenticatedLanPeer: SyncConfirmedIdentity? = null,
) : SyncEndpointSession {
    private val baseUrl = baseUrl.trimEnd('/')
    private var snapshotCommitJobsV1 = false
    private var snapshotJobCancelV1 = false
    @Volatile private var snapshotPauseRequested = false
    // 暂停封闭本会话的提交入口，所有调用方共享一次真实远程回执或同一失败。
    private val snapshotPauseResult = kotlinx.coroutines.CompletableDeferred<Unit>()
    private class Submission(val root: String, val id: String?) {
        val receipt = kotlinx.coroutines.CompletableDeferred<SyncSnapshotJobStatus>()
    }
    private val snapshotSubmissions = java.util.concurrent.ConcurrentHashMap<String, Submission>()
    private val snapshotSubmissionAdmission = Any()
    private val json =
        Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
            explicitNulls = true
        }

    /** 以本机支持的协议协商本次会话，提交和暂停能力分别由远端声明。 */
    override suspend fun negotiateProtocolAndCapabilities(): SyncSessionNegotiation {
        val negotiation = requestJson<SyncSessionNegotiation>(
            "POST",
            "/v1/spaces/${path(syncSpaceId)}/session",
            json.encodeToString(
                SessionRequest.serializer(),
                SessionRequest(deviceId = deviceId, protocolVersions = listOf(SYNC_PROTOCOL_VERSION)),
            ),
        )
        snapshotCommitJobsV1 = negotiation.capabilities.snapshotCommitJobsV1
        snapshotJobCancelV1 = negotiation.capabilities.snapshotJobCancelV1
        return negotiation
    }

    /** 拉取当前空间的授权历史，交由账本服务验证。 */
    override suspend fun getAuthLedger(): SyncAuthLedgerPage =
        requestJson<SyncAuthLedgerPage>(
            "GET",
            "/v1/spaces/${path(syncSpaceId)}/auth/ledger",
        )

    /** 提交已签发的 AUTH 对象，接收对端确认后的账本页。 */
    override suspend fun pushAuthObjects(objects: List<SyncAuthProtocolObject>): SyncAuthLedgerPage =
        requestJson<SyncAuthLedgerPage>(
            "POST",
            "/v1/spaces/${path(syncSpaceId)}/auth/ledger",
            json.encodeToString(AuthObjectsRequest.serializer(), AuthObjectsRequest(objects)),
        )

    /** 拉取对端各域覆盖向量，用于计算缺失区间。 */
    override suspend fun getRemoteStateVector(): SyncStateVectorResponse =
        requestJson<SyncStateVectorResponse>("GET", "/v1/spaces/${path(syncSpaceId)}/state")

    /** 保留区间和游标原有的 URL 编码顺序，签名覆盖完整查询串。 */
    override suspend fun requestOperations(ranges: List<SyncRangeWire>, cursor: SyncCursorWire?): SyncOperationPage {
        val rangeJson = json.encodeToString(ListSerializerHolder.ranges, ranges)
        val query = StringBuilder("?ranges=").append(URLEncoder.encode(rangeJson, StandardCharsets.UTF_8.name()))
        if (cursor != null) {
            query.append("&cursor=").append(
                URLEncoder.encode(json.encodeToString(SyncCursorWire.serializer(), cursor), StandardCharsets.UTF_8.name())
            )
        }
        return requestJson<SyncOperationPage>("GET", "/v1/spaces/${path(syncSpaceId)}/operations$query")
    }

    /** 按既有分批规则提交日志，每批独立解析服务端回执。 */
    override suspend fun pushOperations(batch: List<SyncOperationEnvelope>): SyncOperationBatchResult =
        pushHttpOperationBatches(batch, json) { body ->
            requestJson<SyncOperationBatchResult>("POST", "/v1/spaces/${path(syncSpaceId)}/operations", body)
        }

    override suspend fun getLatestSnapshot(snapshotClass: String?, lanes: List<String>): SyncSnapshotBundleWire? {
        val query = buildList {
            if (!snapshotClass.isNullOrBlank()) add("class=${URLEncoder.encode(snapshotClass, StandardCharsets.UTF_8.name())}")
            if (lanes.isNotEmpty()) add("lanes=${URLEncoder.encode(lanes.joinToString(","), StandardCharsets.UTF_8.name())}")
        }.joinToString("&").takeIf { it.isNotBlank() }?.let { "?$it" } ?: ""
        val body = requestText("GET", "/v1/spaces/${path(syncSpaceId)}/snapshots/latest$query")
        return if (body == "null") null else json.decodeFromString(SyncSnapshotBundleWire.serializer(), body)
    }

    override suspend fun pushSnapshot(snapshot: SyncSnapshotBundleWire) {
        // 单包限制按实际 UTF-8 字节计算，不能截断签名快照或影响 LAN 分页。
        val body = json.encodeToString(SyncSnapshotBundleWire.serializer(), snapshot)
        require(body.utf8Size() <= SyncHttpRequestReader.MAX_SNAPSHOT_BODY_BYTES) {
            "快照超过 v1 单包上限 64 MiB，无法上传。请先通过局域网同步大库。"
        }
        requestText("PUT", "/v1/spaces/${path(syncSpaceId)}/snapshots/${path(snapshot.snapshotBundleId)}", body)
    }

    override suspend fun getLatestSnapshotStreamManifest(
        snapshotClass: String?,
        lanes: List<String>,
    ): SyncSnapshotStreamManifestWire? {
        val query = buildList {
            if (!snapshotClass.isNullOrBlank()) {
                add("class=${URLEncoder.encode(snapshotClass, StandardCharsets.UTF_8.name())}")
            }
            if (lanes.isNotEmpty()) {
                add("lanes=${URLEncoder.encode(lanes.joinToString(","), StandardCharsets.UTF_8.name())}")
            }
        }.joinToString("&").takeIf { it.isNotBlank() }?.let { "?$it" } ?: ""
        val body =
            requestText(
                "GET",
                "/v1/spaces/${path(syncSpaceId)}/snapshots/latest/stream$query",
            )
        return if (body == "null") null
        else json.decodeFromString(SyncSnapshotStreamManifestWire.serializer(), body)
    }

    /** 分域读取指定来源快照的分片，避免混用不同清单。 */
    override suspend fun fetchSnapshotStreamShard(
        sourceSnapshotBundleId: String,
        lane: String,
    ): SyncSnapshotShardWire =
        requestJson<SyncSnapshotShardWire>(
            "GET",
            "/v1/spaces/${path(syncSpaceId)}/snapshots/${path(sourceSnapshotBundleId)}/shards/${path(lane)}",
        )

    override suspend fun pushSnapshotStreamManifest(manifest: SyncSnapshotStreamManifestWire) {
        requestText(
            "PUT",
            "/v1/spaces/${path(syncSpaceId)}/snapshots/${path(manifest.snapshotBundleId)}/stream/manifest",
            json.encodeToString(SyncSnapshotStreamManifestWire.serializer(), manifest),
        )
    }

    override suspend fun pushSnapshotStreamShard(
        snapshotBundleId: String,
        shard: SyncSnapshotShardWire,
    ) {
        requestText(
            "PUT",
            "/v1/spaces/${path(syncSpaceId)}/snapshots/${path(snapshotBundleId)}/stream/shards/${path(shard.replicationLaneId)}",
            json.encodeToString(SyncSnapshotShardWire.serializer(), shard),
        )
    }

    override suspend fun commitSnapshotStream(snapshotBundleId: String) {
        requestText(
            "POST",
            "/v1/spaces/${path(syncSpaceId)}/snapshots/${path(snapshotBundleId)}/stream/commit",
            "{}",
        )
    }

    /** LAN 只获取已签名页面索引，整个快照不进入单次 HTTP 正文。 */
    override suspend fun getLatestPagedSnapshot(snapshotClass: String?, lanes: List<String>): SyncPagedSnapshotManifest? {
        val query = buildList {
            snapshotClass?.let { add("class=${path(it)}") }
            if (lanes.isNotEmpty()) add("lanes=${path(lanes.joinToString(","))}")
        }.joinToString("&")
        val body = requestText("GET", "/v1/spaces/${path(syncSpaceId)}/snapshots/latest/pages?$query")
        return if (body == "null") null else json.decodeFromString(SyncPagedSnapshotManifest.serializer(), body)
    }

    /** 固定字节页可包含跨页记录，调用方不得把 lane 页合并成一个 JSON 对象。 */
    override suspend fun fetchSnapshotPage(snapshotBundleId: String, lane: String, pageIndex: Int): SyncSnapshotBytePage =
        requestJson<SyncSnapshotBytePage>(
            "GET",
            "/v1/spaces/${path(syncSpaceId)}/snapshots/${path(snapshotBundleId)}/pages/${path(lane)}/$pageIndex",
        )

    /** 接收端先绑定作者、Space 与页面摘要，随后只接受清单覆盖的页。 */
    override suspend fun pushPagedSnapshotManifest(manifest: SyncPagedSnapshotManifest) {
        requestText("PUT", "/v1/spaces/${path(syncSpaceId)}/snapshots/${path(manifest.snapshotBundleId)}/pages/manifest",
            json.encodeToString(SyncPagedSnapshotManifest.serializer(), manifest))
    }

    /** 页面持久化由快照专用存储负责，普通 Blob 预约保持其业务授权边界。 */
    override suspend fun pushSnapshotPage(snapshotBundleId: String, page: SyncSnapshotBytePage) {
        requestText("PUT", "/v1/spaces/${path(syncSpaceId)}/snapshots/${path(snapshotBundleId)}/pages/${path(page.replicationLaneId)}/${page.pageIndex}",
            json.encodeToString(SyncSnapshotBytePage.serializer(), page))
    }

    /** 完整摘要和跨页关联通过之后提交安装，失败保留页面用于续传。 */
    override suspend fun commitPagedSnapshot(snapshotBundleId: String, rootHash: String) {
        check(!snapshotPauseRequested) { "SNAPSHOT_JOB_PAUSED: user stopped Sync before submission" }
        val base = "/v1/spaces/${path(syncSpaceId)}/snapshots/${path(snapshotBundleId)}/pages"
        if (!snapshotCommitJobsV1) {
            requestText("POST", "$base/commit", "{}")
            return
        }
        val id = if (snapshotJobCancelV1) UUID.randomUUID().toString() else null
        val body = if (id == null) "{}" else json.encodeToString(
            SyncSnapshotSubmission.serializer(), SyncSnapshotSubmission(rootHash, id))
        val submission = Submission(rootHash, id)
        synchronized(snapshotSubmissionAdmission) {
            check(!snapshotPauseRequested) { "SNAPSHOT_JOB_PAUSED: user stopped Sync before submission" }
            snapshotSubmissions[snapshotBundleId] = submission
        }
        val initial = try {
            requestJson<SyncSnapshotJobStatus>("POST", "$base/commit?jobs=v1", body).also {
                submission.receipt.complete(it)
            }
        } catch (error: Throwable) {
            // 提交可能已受理，暂停方须用原请求标识查证，调用方仍收到原始失败。
            submission.receipt.completeExceptionally(error)
            throw error
        }
        val identity = initial.identity(snapshotBundleId, rootHash)
        if (snapshotPauseRequested) requestSnapshotPause()
        var status = initial
        while (status.state != "COMPLETED") {
            check(status.state in setOf("RUNNING", "CANCELLING")) { "SNAPSHOT_JOB_${status.state}: ${status.error ?: status.phase}" }
            delay(SNAPSHOT_JOB_POLL_MS)
            status = requestJson<SyncSnapshotJobStatus>("GET", "$base/job-status")
            check(status.identity(snapshotBundleId, rootHash) == identity) { "SNAPSHOT_JOB_CONFLICT: polled generation changed" }
        }
        snapshotSubmissions.remove(snapshotBundleId, submission)
    }

    /** 受理、轮询、暂停都必须属于最初已验签的清单，不能从返回的包名选择另一作业。 */
    private fun SyncSnapshotJobStatus.identity(bundle: String, root: String): SyncSnapshotJobIdentity {
        check(snapshotBundleId == bundle && rootHash == root && generation > 0) {
            "SNAPSHOT_JOB_CONFLICT: invalid Snapshot receipt"
        }
        return SyncSnapshotJobIdentity(rootHash, generation)
    }

    /** 显式用户暂停使用当前认证身份取消远端作业，网络断开不会隐式调用此入口。 */
    suspend fun requestSnapshotPause() {
        val submissions = synchronized(snapshotSubmissionAdmission) {
            if (snapshotPauseRequested) return@synchronized null
            snapshotPauseRequested = true
            snapshotSubmissions.entries.map { it.key to it.value }
        } ?: return snapshotPauseResult.await()
        try {
            for ((bundle, submission) in submissions) pauseSubmission(bundle, submission)
            snapshotPauseResult.complete(Unit)
        } catch (failure: Throwable) {
            // 让并发等待者也得到原取消、传输或归属错误，不再查询可能已换代的作业。
            snapshotPauseResult.completeExceptionally(failure)
            throw failure
        }
    }

    /** 以原始包路径和回执身份请求暂停，已完成的提交不再通知执行器。 */
    private suspend fun pauseSubmission(bundle: String, submission: Submission) {
        val base = "/v1/spaces/${path(syncSpaceId)}/snapshots/${path(bundle)}/pages"
        val initial = pauseReceipt(base, submission)
        val identity = initial.identity(bundle, submission.root)
        if (initial.state == "COMPLETED") return
        val body = json.encodeToString(SyncSnapshotJobIdentity.serializer(), identity)
        val status = requestJson<SyncSnapshotJobStatus>("POST", "$base/job-cancel", body)
        check(status.identity(bundle, submission.root) == identity && status.state != "RUNNING") {
            "SNAPSHOT_JOB_CONFLICT: cancelled executor identity changed"
        }
    }

    /** 旧接收端会忽略代次字段，不能向它发送可能误停后来者的请求。 */
    private suspend fun pauseReceipt(base: String, submission: Submission): SyncSnapshotJobStatus {
        val id = checkNotNull(submission.id) { "SNAPSHOT_JOB_UNSUPPORTED: peer cannot safely pause a Snapshot job" }
        return try {
            submission.receipt.await()
        } catch (failure: Exception) {
            // 只认原 POST 登记的执行器；查询到同根的后继代次不能证明原任务已暂停。
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val status = requestJson<SyncSnapshotJobStatus>("GET", "$base/job-status")
            if (status.submissionId != id) throw IllegalStateException(
                "SNAPSHOT_JOB_CONFLICT: missing receipt for the original submission", failure)
            status
        }
    }

    /** 页号由接收端验证实际持久化字节后返回，发送端不推测远端接收进度。 */
    override suspend fun getSnapshotPageStatus(snapshotBundleId: String): SyncSnapshotPageStatus =
        requestJson<SyncSnapshotPageStatus>(
            "GET",
            "/v1/spaces/${path(syncSpaceId)}/snapshots/${path(snapshotBundleId)}/pages/status",
        )

    override suspend fun acceptRecoverySnapshot(
        snapshotBundleId: String,
        acceptance: SyncAuthProtocolObject,
    ) {
        val body =
            kotlinx.serialization.json.buildJsonObject {
                put(
                    "acceptance",
                    json.encodeToJsonElement(SyncAuthProtocolObject.serializer(), acceptance),
                )
            }
        requestText(
            "POST",
            "/v1/spaces/${path(syncSpaceId)}/snapshots/${path(snapshotBundleId)}/accept",
            body.toString(),
        )
    }

    /** 已签名引用预约先于 status/PUT，接收端可在首次上传前验证 lane。 */
    override suspend fun reserveBlobUpload(reservation: SyncBlobUploadReservationWire) {
        requestText("POST", "/v1/spaces/${path(syncSpaceId)}/blobs/${path(reservation.manifest.hash)}/reserve",
            json.encodeToString(SyncBlobUploadReservationWire.serializer(), reservation))
    }

    override suspend fun getBlobStatus(hash: String): SyncBlobStatusWire? {
        val body = requestText("GET", "/v1/spaces/${path(syncSpaceId)}/blobs/${path(hash)}/status")
        return if (body == "null") null else json.decodeFromString(SyncBlobStatusWire.serializer(), body)
    }

    /** 按原始范围请求 Blob，GET 签名使用空正文。 */
    override suspend fun fetchBlob(hash: String, offset: Long, length: Long?): SyncBlobChunkWire {
        val requestPath = "/v1/spaces/${path(syncSpaceId)}/blobs/${path(hash)}"
        val builder = Request.Builder().url("$baseUrl$requestPath")
        if (length == null) {
            builder.header("Range", "bytes=$offset-")
        } else {
            builder.header("Range", "bytes=$offset-${offset + length - 1}")
        }
        builder.applyAuthHeaders("GET", requestPath, ByteArray(0))
        val request = builder.get().build()

        return withContext(Dispatchers.IO) {
            client.consumeSyncResponse(request) { response ->
                requireSyncHttpSuccess(response, "Sync Blob fetch failed")
                val bytes = response.body?.bytes() ?: ByteArray(0)
                val effectiveOffset = response.header("x-sync-offset")?.toLongOrNull() ?: offset
                val total = response.header("x-sync-total-bytes")?.toLongOrNull() ?: effectiveOffset + bytes.size
                SyncBlobChunkWire(hash, effectiveOffset, total, Base64.encodeToString(bytes, Base64.NO_WRAP), effectiveOffset + bytes.size >= total)
            }
        }
    }

    /** 签入实际上传的二进制字节，最后一块必须收到匹配的持久化回执。 */
    override suspend fun pushBlob(chunk: SyncBlobChunkWire): SyncBlobPersistedAckWire? {
        val bytes = Base64.decode(chunk.bytesBase64, Base64.DEFAULT)
        val requestPath = "/v1/spaces/${path(syncSpaceId)}/blobs/${path(chunk.hash)}"
        val builder = Request.Builder()
            .url("$baseUrl$requestPath")
            .header("content-type", "application/octet-stream")
            .header("x-sync-offset", chunk.offset.toString())
            .header("x-sync-total-bytes", chunk.totalBytes.toString())
            .header("x-sync-final", chunk.isFinal.toString())
            .header("x-sync-restart", chunk.restart.toString())
            .put(bytes.toRequestBody("application/octet-stream".toMediaType()))

        builder.applyAuthHeaders("PUT", requestPath, bytes)
        val request = builder.build()
        return withContext(Dispatchers.IO) {
            client.consumeSyncResponse(request) { response ->
                requireSyncHttpSuccess(response, "Sync Blob push failed")
                if (!chunk.isFinal) {
                    require(response.code == 204) {
                        "Non-final Blob chunk must return HTTP 204, got ${response.code}"
                    }
                    return@consumeSyncResponse null
                }
                require(response.code != 204) { "Final Blob chunk requires BlobPersistedAck" }
                val body = response.body?.string().orEmpty()
                require(body.isNotBlank()) { "BlobPersistedAck response is empty" }
                val ack = json.decodeFromString(SyncBlobPersistedAckWire.serializer(), body)
                require(
                    ack.syncSpaceId == syncSpaceId &&
                        ack.hash == chunk.hash &&
                        ack.totalBytes == chunk.totalBytes &&
                        ack.replicaId.isNotBlank() &&
                        ack.persistedAt > 0L
                ) { "BlobPersistedAck does not match the uploaded Blob" }
                ack
            }
        }
    }

    override suspend fun acknowledgeReceived(received: SyncCoverage, rejectedDigests: List<String>) {
        requestText(
            "POST",
            "/v1/spaces/${path(syncSpaceId)}/coverage/received",
            json.encodeToString(CoverageRequest.serializer(), CoverageRequest(received, rejectedDigests)),
        )
    }

    override suspend fun reportAppliedCoverage(applied: SyncCoverage) {
        requestText(
            "POST",
            "/v1/spaces/${path(syncSpaceId)}/coverage/applied",
            json.encodeToString(CoverageOnly.serializer(), CoverageOnly(applied)),
        )
    }

    override suspend fun reportRetainedCoverage(retained: SyncCoverage) {
        requestText(
            "POST",
            "/v1/spaces/${path(syncSpaceId)}/coverage/retained",
            json.encodeToString(CoverageOnly.serializer(), CoverageOnly(retained)),
        )
    }

    override suspend fun close() = Unit

    /** 按调用处声明的响应类型解码，仍由严格解析器先检查远端 JSON。 */
    private suspend inline fun <reified T> requestJson(method: String, path: String, body: String? = null): T =
        json.decodeFromJsonElement<T>(SyncStrictJson.parse(requestText(method, path, body)))

    /** 文本按 UTF-8 生成正文承诺，签名使用含查询参数的原始相对路径。 */
    private suspend fun requestText(method: String, path: String, body: String? = null): String {
        val bodyBytes = body?.toByteArray(StandardCharsets.UTF_8) ?: ByteArray(0)
        val builder = Request.Builder().url("$baseUrl$path")
        if (body != null) {
            builder.method(method, body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        } else {
            builder.method(method, null)
        }
        builder.applyAuthHeaders(method, path, bodyBytes)
        val request = builder.build()
        return execute(request)
    }

    private suspend fun execute(request: Request): String =
        withContext(Dispatchers.IO) {
            client.consumeSyncResponse(request) { response ->
                val content = response.body?.string().orEmpty()
                check(response.isSuccessful) { "Sync endpoint failed: HTTP ${response.code} ${content.take(300)}" }
                content
            }
        }

    /**
     * 为 HTTP 请求追加认证与签名头。
     * 当配置了 [signingKeys] 时，生成时间戳、防重放 Nonce 与规范签名，防止冒名与重放。
     */
    private fun Request.Builder.applyAuthHeaders(
        method: String,
        path: String,
        bodyBytes: ByteArray,
    ) {
        header("accept", "application/json")
        header(SYNC_COMPATIBILITY_HEADER, SYNC_COMPATIBILITY_VERSION.toString())
        header(SyncHttpAuthCanonicalizer.HEADER_DEVICE_ID, deviceId)
        if (!accessToken.isNullOrBlank()) {
            header("authorization", "Bearer $accessToken")
        }

        if (signingKeys != null) {
            val signed = SyncHttpSigningHeaders(
                timestamp = System.currentTimeMillis().toString(),
                nonce = UUID.randomUUID().toString(),
                bodySha256 = SyncHttpAuthCanonicalizer.sha256Hex(bodyBytes),
            )
            val material = SyncHttpAuthCanonicalizer.canonicalSigningMaterial(method, path, signed)
                .toByteArray(StandardCharsets.UTF_8)
            val signature = signingKeys.signBase64(deviceId, material)
            header(SyncHttpAuthCanonicalizer.HEADER_TIMESTAMP, signed.timestamp)
            header("x-sync-body-sha256", signed.bodySha256)
            header(SyncHttpAuthCanonicalizer.HEADER_NONCE, signed.nonce)
            header(SyncHttpAuthCanonicalizer.HEADER_SIGNATURE, signature)
        }
    }

    /** 与桌面端一致，快照 ID 中合法的冒号直接签名，不依赖代理是否保留 %3A。 */
    private fun path(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("%3A", ":")

    @Serializable
    private data class SessionRequest(val deviceId: String, val protocolVersions: List<Int>,
        val syncCompatibilityVersion: Int = SYNC_COMPATIBILITY_VERSION)

    @Serializable
    private data class AuthObjectsRequest(val objects: List<SyncAuthProtocolObject>)

    @Serializable
    private data class CoverageRequest(val received: SyncCoverage, val rejectedDigests: List<String>)

    @Serializable
    private data class CoverageOnly(val coverage: SyncCoverage)

    private object ListSerializerHolder {
        val ranges = kotlinx.serialization.builtins.ListSerializer(SyncRangeWire.serializer())
    }

    companion object {
        /** 每次控制请求仍使用现有 HTTP 超时，只在请求之间等待作业进度。 */
        private const val SNAPSHOT_JOB_POLL_MS = 1_500L
    }
}
