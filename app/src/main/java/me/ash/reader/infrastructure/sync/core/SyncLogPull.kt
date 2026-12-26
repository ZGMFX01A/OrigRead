package me.ash.reader.infrastructure.sync.core

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json

/** 对端游标只属于指定空间和端点；验签后写入，历史回退时只废弃该端点的游标。 */
internal class SyncPullCursor(private val dao: SyncPeerCursorDao, private val peer: SyncSessionPeer) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val endpoint = peer.options.endpointId
    private var current: SyncCursorWire? = null
    private var recoveries = 0

    /** 损坏的本地游标不能被静默当作从未同步。 */
    suspend fun load() {
        val row = endpoint?.let { dao.findCursor(it) } ?: return
        if (row.syncSpaceId == peer.space) current = row.cursorJson?.let { json.decodeFromString(SyncCursorWire.serializer(), it) }
    }

    /** 仅将请求层明确返回的历史错误转交恢复；安装与应用异常不走重试路径。 */
    suspend fun request(ranges: List<SyncRangeWire>): Reply {
        return try {
            Reply.Page(peer.session.requestOperations(ranges, current))
        } catch (failure: Exception) {
            // 取消优先；未识别的传输错误保留原异常。
            if (failure is CancellationException) throw failure
            val message = failure.message.orEmpty()
            when {
                "BASELINE_REQUIRED" in message -> Reply.Baseline
                "SERVER_HISTORY_REWIND" in message || "CURSOR_REWIND" in message -> Reply.Rewind
                else -> throw failure
            }
        }
    }

    /** 两种恢复共享原有进度预算，避免相同历史缺口导致无限回环。 */
    suspend fun rewind() {
        check(++recoveries <= MAX_RECOVERIES) { "Sync recovery made no progress" }
        current = null
        endpoint?.let { dao.deleteCursor(it) }
    }

    /** 无游标端点仅使用会话内状态。 */
    suspend fun advance(cursor: SyncCursorWire?) {
        current = cursor
        if (endpoint == null || cursor == null) return
        val value = json.encodeToString(SyncCursorWire.serializer(), cursor)
        dao.saveCursor(SyncPeerCursorEntity(endpoint, peer.space, value, peer.now))
    }

    sealed interface Reply {
        /** 已收到的日志页仍须校验范围和认证。 */
        data class Page(val page: SyncOperationPage) : Reply
        /** 对端缺少历史，必须先恢复基线。 */
        data object Baseline : Reply
        /** 服务端历史回退，先反向补齐本地日志。 */
        data object Rewind : Reply
    }

    companion object {
        /** 沿用原协议无进展恢复预算。 */
        private const val MAX_RECOVERIES = 2
    }
}

/** 固定远端目标，严格按接收、游标、ACK、应用、覆盖上报的顺序消费。 */
internal class SyncLogPull(
    private val peer: SyncSessionPeer,
    private val view: SyncRemoteWindow,
    private val input: Input,
) {
    class Input(
        val cursor: SyncPullCursor,
        val remote: SyncRemoteApplyCoordinator,
        val inbox: SyncSessionInbox,
        val blobs: SyncOperationBlobs,
        val authority: SyncSessionAuthority,
        val progress: SyncSessionProgressLog,
    )

    /** 冻结本轮 retained 上界。快照覆盖可独立要求基线，不能对空范围发请求。 */
    suspend fun pull(recover: suspend (Boolean) -> SyncCoverage) {
        input.cursor.load()
        input.inbox.fetchPending(peer, view, input.blobs)
        apply()
        var target = view.coverage.retained
        repeat(SYNC_SESSION_BATCHES) {
            val before = input.remote.coverage(peer.space).received
            val ranges = missingRanges(view.scoped(target), before, peer.limit)
            val reply = when {
                ranges.isNotEmpty() -> input.cursor.request(ranges)
                !coverageDominates(before, view.scoped(view.coverage.snapshot)) -> SyncPullCursor.Reply.Baseline
                else -> return
            }
            if (reply is SyncPullCursor.Reply.Page) {
                receive(reply.page, ranges, before)
            } else {
                // 共享配置尚受保护时保留原游标和原根，不能用临时日志域发起新基线。
                if (peer.options.sharedConfigDeferred) return
                input.cursor.rewind()
                // 仅在明确更换历史后替换固定目标，普通日志页不能让本轮追逐移动中的头。
                target = recover(reply == SyncPullCursor.Reply.Baseline)
            }
        }
        input.progress.deferRemainder()
    }

    /** 已验签、持久化的页面才可推进游标和 ACK；应用状态另行报告。 */
    private suspend fun receive(page: SyncOperationPage, ranges: List<SyncRangeWire>, before: SyncCoverage) {
        check(page.operations.isNotEmpty()) { "Remote retained coverage contains unavailable operations" }
        check(page.operations.all { op -> valid(op, ranges) }) { "Operation page is outside the requested space, lane or range" }
        input.progress.downloaded(page)
        input.progress.report("SYNCING_OPERATIONS")
        val ingest = input.remote.ingest(page.operations, peer.now)
        check(ingest.rejected.all { it.rejectionDigest != null }) { "Operation page contains invalid or unauthenticated data" }
        input.progress.rejected(ingest.rejected)
        input.cursor.advance(page.serverCursor)
        // 仅发送真实连续覆盖和已验签的拒绝摘要，不能以已应用进度代替已收到进度。
        peer.session.acknowledgeReceived(input.remote.coverage(peer.space).received, ingest.rejected.mapNotNull { it.rejectionDigest })
        input.blobs.fetch(input.inbox.accepted(page))
        apply()
        input.progress.report("SYNCING_OPERATIONS")
        val after = input.remote.coverage(peer.space)
        peer.session.reportAppliedCoverage(after.applied)
        peer.session.reportRetainedCoverage(after.retained)
        check(after.received != before) { "Sync pull made no contiguous coverage progress" }
    }

    /** 校验空间、actor 和域，序号同时受请求区间上下界限制。 */
    private fun valid(op: SyncOperationEnvelope, ranges: List<SyncRangeWire>) =
        op.syncSpaceId == peer.space && ranges.any { range ->
            range.actorIncarnationId == op.actorIncarnationId && range.replicationLaneId == op.replicationLaneId &&
                op.sequence in range.fromSequence..range.toSequence
        }

    /** 新稳定证明可能使之前等待授权的业务可应用。 */
    suspend fun apply() {
        input.authority.checkpoint()
        input.inbox.project(peer, view.policy, input.progress)
    }
}

/** 每条 actor 链都需满足右侧连续前缀。 */
internal fun coverageDominates(
    left: SyncCoverage,
    right: SyncCoverage,
): Boolean =
    right.all { (lane, actors) ->
        actors.all { (actor, prefix) ->
            (left[lane]?.get(actor) ?: 0L) >= prefix
        }
    }

/** 在协商页大小内截取各条缺失的连续日志区间。 */
internal fun missingRanges(
    remoteCoverage: SyncCoverage,
    localCoverage: SyncCoverage,
    limit: Int,
): List<SyncRangeWire> {
    require(limit > 0)
    val ranges = mutableListOf<SyncRangeWire>()
    var remaining = limit.toLong()
    remoteCoverage.forEach { (lane, actors) ->
        actors.forEach { (actor, remotePrefix) ->
            val localPrefix = localCoverage[lane]?.get(actor) ?: 0L
            if (remotePrefix > localPrefix && remaining > 0L) {
                val count = minOf(remotePrefix - localPrefix, remaining)
                ranges +=
                    SyncRangeWire(
                        actorIncarnationId = actor,
                        replicationLaneId = lane,
                        fromSequence = localPrefix + 1L,
                        toSequence = localPrefix + count,
                    )
                remaining -= count
            }
        }
    }
    return ranges
}
