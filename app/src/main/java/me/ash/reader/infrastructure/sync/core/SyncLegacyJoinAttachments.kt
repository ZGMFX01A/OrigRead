package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.db.LocalConfigStateEntity

/** 旧入组签名只在 fields 内冻结了正文；日志已确认时不再进入普通推送范围。 */
@Singleton
class SyncLegacyJoinAttachments @Inject constructor(
    private val database: AndroidDatabase,
    private val business: AndroidSyncBusinessApplier,
    private val builder: ReaderOperationBuilder,
) {
    @Inject lateinit var keys: SyncDeviceSigningKeyStore
    @Inject lateinit var authority: SyncOperationAuthority
    @Inject lateinit var policies: SyncLocalLanePolicy
    // 同一副本和历史即使由多个端点发起，也只允许一轮探测；其它副本可独立传输。
    private val repairs = SyncPeerSessions()

    /** 主动会话只补该副本明确收齐的日志；被动 LAN 公告只恢复本机正式引用。 */
    internal class Destination(val peer: SyncSessionPeer, val epoch: String?, val blobs: SyncOperationBlobs)
    private data class Chain(val space: String, val device: String, val actor: String, val end: Long) {
        val key = SyncMaintenanceSchedule.joinKey(space)
        /** 空目标表示本机，不与任何对端共享进度。 */
        fun cursor(to: Destination?) =
            Json.encodeToString(listOf(device, actor, to?.peer?.negotiation?.remoteDeviceId, to?.epoch))
    }

    /** 只从 Chat 入组回执取上界；普通账号和其他作者的中继日志不会触发正文扫描。 */
    internal suspend fun restore(space: String, bounds: Map<String, Long>, to: Destination? = null) {
        val authors = business.legacyChatBounds(space)
        if (authors.isEmpty()) return
        val runtime = database.syncRuntimeDao()
        val device = checkNotNull(runtime.findDeviceIdentity()).deviceId
        if (to != null) check(to.peer.negotiation.localDeviceId == device) { "Local Sync identity changed" }
        for ((actor, throughSequence) in authors) {
            val end = minOf(throughSequence, bounds[actor] ?: continue)
            val writer = runtime.findActor(actor) ?: continue
            if (writer.syncSpaceId != space || writer.deviceId != device) continue
            if (database.syncIntegrityDao().isolation(space, actor) != null) continue
            val chain = Chain(space, device, actor, end)
            val scope = Json.encodeToString(listOf(space, chain.cursor(to)))
            repairs.run(scope) { scan(chain, to) }
        }
    }

    /** 使用 actor/lane/sequence 索引逐页读取签名候选；断线只从上次逐件确认的位置继续。 */
    private suspend fun scan(chain: Chain, to: Destination?) {
        val cursor = chain.cursor(to)
        var after = positions(chain.key)[cursor] ?: 0L
        while (after < chain.end) {
            val page = database.syncOperationDao().signedRange(SimpleSQLiteQuery(CANDIDATES, arrayOf(
                chain.space, chain.device, chain.actor, after, chain.end, to?.peer?.limit ?: LAN_OPERATION_BATCH,
            )))
            if (page.isEmpty()) return advance(chain.key, cursor, chain.end)
            for (op in page) {
                recover(op, to)
                after = op.sequence
                advance(chain.key, cursor, after)
            }
        }
    }

    /** 原件先验签，再在写锁内复核同一 Dot 和授权。只补冻结字段，不拿旧活库的外层索引代写正文。 */
    private suspend fun recover(op: SyncOperationEntity, to: Destination?) {
        val fields = op.legacyJoinFields() ?: return
        val inner = SyncBlobPayloadCodec.references(fields)
        if (inner.isEmpty()) return
        val wire = SyncOperationWireCodec.toWire(op)
        val key = keys.publicKeySpkiBase64(op.authorDeviceId)
        check(SyncOperationWireCodec.verify(wire, key, keys)) { "AUTH_FAILED: invalid local join signature" }
        val refs = business.operationReferences(wire).filter { it in inner }
        check(refs.isNotEmpty() && refs.all { it.manifest.durability == SyncBlobDurability.SYNC_DURABLE }) {
            "Invalid join body durability"
        }
        database.withTransaction {
            authorize(op, key)
            builder.retainJoin(op, refs)
        }
        // 不能跨网络持有 Reader 写锁。每个分块前再次检查原授权、隔离状态和本机策略。
        to?.blobs?.restoreJoin(op, refs) { authorize(op, key) }
    }

    /** 当前可写身份不能替代旧签名的授权；本机历史与中继和隔离记录严格分离。 */
    private suspend fun authorize(op: SyncOperationEntity, key: String) {
        val space = op.syncSpaceId
        check(database.syncOperationDao().findById(op.operationId) == op) { "Join operation changed during recovery" }
        check(database.syncInboxDao().findState(op.operationId) != "REJECTED") { "Join operation was rejected" }
        check(database.syncIntegrityDao().isolation(space, op.actorIncarnationId) == null) { "Join actor is isolated" }
        authority.requireAuthor(op)
        val history = authority.history(space)
        val issued = history.originalGrant(op).identityKey()?.second
        check(issued == null || issued == key) { "AUTH_FAILED: join author key differs from original grant" }
        check(history.activeGrant(op.authorDeviceId) != null && history.decide(op).rejection == null) {
            "AUTH_REVOKED: join author or operation is no longer admitted"
        }
        check(policies.read(space).enabled(op.replicationLaneId)) { "LANE_POLICY_BLOCKED: join lane paused" }
    }

    /** 同一空间多个端点并发提交时在 Room 事务内合并，旧轮次不能回退已完成的位置。 */
    private suspend fun advance(key: String, cursor: String, sequence: Long) = database.withTransaction {
        val current = positions(key)
        if ((current[cursor] ?: 0L) >= sequence) return@withTransaction
        val value = Json.encodeToString(current + (cursor to sequence))
        database.localConfigStateDao().write(LocalConfigStateEntity(key, value))
    }

    /** 损坏的进度不能按从未补查处理。 */
    private suspend fun positions(key: String): Map<String, Long> {
        val value = database.localConfigStateDao().read(key) ?: return emptyMap()
        return Json.decodeFromString(value)
    }

    private companion object {
        /** 仅提取旧版入组的候选签名；字段、用途和内外冲突仍由 Chat 正式解码器判断。 */
        const val CANDIDATES = """SELECT op.* FROM sync_operation_log op INDEXED BY index_sync_operation_log_actor_lane_sequence
            WHERE op.syncSpaceId=? AND op.authorDeviceId=? AND op.actorIncarnationId=?
              AND op.replicationLaneId='AI_HISTORY' AND op.sequence>? AND op.sequence<=?
              AND op.buildStatus='SIGNED' AND op.operationType='UPSERT'
              AND op.schemaVersion=$JOIN_SCHEMA AND op.payloadSchemaVersion=$JOIN_SCHEMA
              AND instr(op.payloadJson, '"fields":{')>0 AND instr(op.payloadJson, '"blobRefs":[')>0
              AND NOT EXISTS (SELECT 1 FROM sync_inbox_operation i WHERE i.operationId=op.operationId AND i.state='REJECTED')
              AND NOT EXISTS (SELECT 1 FROM sync_genesis_operation_coverage g WHERE g.operationId=op.operationId)
            ORDER BY op.sequence LIMIT ?"""
    }
}
