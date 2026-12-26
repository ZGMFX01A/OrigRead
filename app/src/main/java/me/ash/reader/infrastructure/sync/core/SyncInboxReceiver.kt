package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 以单条操作为提交单位。Reader 日志、Inbox、拒绝证据和四种连续前缀必须共同生效。 */
class SyncInboxReceiver @Inject constructor(
    private val database: AndroidDatabase,
    private val decoder: SyncVerifiedOperationDecoder,
    private val authority: SyncOperationAuthority,
) {
    /** 快照字段必须重建可追溯的操作来源；普通重放不能越过已安装的稳定基线重新排队。 */
    internal enum class Origin { LOG, SNAPSHOT }

    private data class Prepared(
        val operation: SyncOperationEntity,
        val peer: SyncPeerKey,
        val encoded: String,
        val origin: Origin,
    )
    private sealed interface Receipt {
        /** 首次提交的待应用操作。 */
        data object Accepted : Receipt
        /** 内容和身份均一致的重放。 */
        data object Duplicate : Receipt
        /** 已持久拒绝带 digest；非法输入不产生可 ACK 的 digest。 */
        data class Rejected(val value: SyncRejectedOperation) : Receipt
    }

    /** 只有事务返回后才汇总；重复消息不能覆盖首次接受，真实冲突优先于普通回执。 */
    internal suspend fun ingest(batch: List<SyncOperationEnvelope>, now: Long, origin: Origin = Origin.LOG): SyncIngestResult {
        val receipts = linkedMapOf<String, Receipt>()
        for (envelope in batch) {
            val receipt = receive(envelope, now, origin)
            val id = envelope.operationId
            if (receipt is Receipt.Rejected || id !in receipts) receipts[id] = receipt
        }
        val space = batch.firstOrNull()?.syncSpaceId
        val coverage = if (space == null) SyncCoverageVector() else database.syncInboxDao().listCoverage(space).toCoverageVector()
        return SyncIngestResult(
            acceptedOperationIds = receipts.filterValues { it == Receipt.Accepted }.keys.toList(),
            duplicateOperationIds = receipts.filterValues { it == Receipt.Duplicate }.keys.toList(),
            rejected = receipts.values.filterIsInstance<Receipt.Rejected>().map { it.value },
            coverage = coverage,
        )
    }

    /** 大载荷验签不占 Reader 写锁，只有明确的协议错误能转换为拒绝。 */
    private suspend fun receive(envelope: SyncOperationEnvelope, now: Long, origin: Origin): Receipt = try {
        val peer = authority.peer(envelope, authority.history(envelope.syncSpaceId))
        val operation = decoder.decode(envelope, peer.publicKeySpkiBase64, now)
        val prepared = Prepared(operation = operation, peer = peer, encoded = SyncOperationWireCodec.encode(envelope), origin = origin)
        database.withTransaction { commit(envelope, prepared) }
    } catch (failure: SyncInputRefusal) {
        // 输入无效或授权不成立。存储错误、取消及程序错误均保持原始异常。
        reject(envelope.operationId, failure.code, checkNotNull(failure.message))
    }

    /** 写锁内重新解析当前授权，避免验签期间的换钥、撤销或同 Dot 竞争越过检查。 */
    private suspend fun commit(envelope: SyncOperationEnvelope, input: Prepared): Receipt {
        val op = input.operation
        val history = authority.history(op.syncSpaceId)
        val peer = authority.peer(envelope, history)
        if (peer.publicKeySpkiBase64 != input.peer.publicKeySpkiBase64) {
            throw SyncInputRefusal("AUTH_FAILED", "AUTH_FAILED: author key changed during ingestion")
        }
        authority.conflict(op, peer, op.createdAt)?.let { return reject(op.operationId, "DOT_COLLISION", it) }
        authority.requireAuthor(op)
        // 原始授权、稳定检查点和撤销切点统一由本事务内的账本裁定，不再用当前名册二次判定历史操作。
        val rejection = history.decide(op).rejection
        if (input.origin == Origin.LOG && rejection == null && coveredByBaseline(op)) return Receipt.Duplicate
        insertOperation(op)
        val inserted = database.syncInboxDao().insertIgnore(pending(input))
        val receipt = when {
            inserted == NOT_INSERTED -> duplicate(op)
            rejection != null -> persistRejection(op, rejection, peer.authEpoch)
            else -> Receipt.Accepted
        }
        // 旧版本可能在写入 Inbox 后中断。按真实连续记录推进，不从收到的序号推测覆盖。
        SyncCoverageProgress.advanceLocked(database, SyncCoverageProgress.Scope(
            space = op.syncSpaceId, lane = op.replicationLaneId, actor = op.actorIncarnationId, now = op.createdAt,
        ))
        return receipt
    }

    /** 稳定压缩会移除 Inbox 和日志；只认已安装或压缩的前缀，不用单纯已收到的序号跳过投影。 */
    private suspend fun coveredByBaseline(op: SyncOperationEntity): Boolean {
        val coverage = database.syncInboxDao().findCoverage(op.syncSpaceId, op.replicationLaneId, op.actorIncarnationId)
            ?: return false
        return op.sequence <= maxOf(coverage.snapshotPrefix, coverage.stableGcPrefix)
    }

    /** 只允许完全相同的已签名载荷重放。接收时间和本地构建状态不属于签名字段。 */
    private suspend fun insertOperation(op: SyncOperationEntity) {
        val dao = database.syncOperationDao()
        if (dao.insertIgnore(op) != NOT_INSERTED) return
        val existing = dao.findById(op.operationId)
            ?: dao.findByDot(op.actorIncarnationId, op.replicationLaneId, op.sequence)
            ?: error("Operation insert ignored without a corresponding persistent row: ${op.operationId}")
        if (existing.authorSignature == null || SyncOperationWireCodec.toWire(existing) != SyncOperationWireCodec.toWire(op)) {
            throw SyncInputRefusal("DOT_COLLISION", "DOT_COLLISION at ${op.actorIncarnationId}/${op.replicationLaneId}/${op.sequence}")
        }
    }

    /** 其他唯一约束冲突不能冒充同一操作的重复回执。 */
    private suspend fun duplicate(op: SyncOperationEntity): Receipt {
        checkNotNull(database.syncInboxDao().findState(op.operationId)) { "Inbox insert ignored without the same operation" }
        return Receipt.Duplicate
    }

    /** 必须实际写入拒绝摘要，否则不能对外声称此 Dot 已处理。 */
    private suspend fun persistRejection(op: SyncOperationEntity, code: String, epoch: Long): Receipt {
        val digest = "rejected:${op.operationId}:$epoch:$code"
        check(database.syncInboxDao().markRejected(op.operationId, code, digest, op.createdAt) == 1) {
            "Inbox rejection did not update the pending operation"
        }
        return Receipt.Rejected(SyncRejectedOperation(operationId = op.operationId, code = code,
            message = "Operation is outside the accepted AUTH coverage", rejectionDigest = digest))
    }

    private fun reject(id: String, code: String, message: String): Receipt =
        Receipt.Rejected(SyncRejectedOperation(operationId = id, code = code, message = message))

    /** 使用原始签名信封保存待处理操作，后续验证及恢复不能从业务字段反推。 */
    private fun pending(input: Prepared): SyncInboxOperationEntity = with(input.operation) {
        SyncInboxOperationEntity(operationId = operationId, syncSpaceId = syncSpaceId,
            actorIncarnationId = actorIncarnationId, replicationLaneId = replicationLaneId, sequence = sequence,
            state = "PENDING", operationJson = input.encoded, receivedAt = createdAt)
    }

    private companion object {
        /** Room 的 IGNORE 语句未插入新行时返回此值。 */
        const val NOT_INSERTED = -1L
    }
}
