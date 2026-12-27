package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 旧 Android 入组只使用 V1 UPSERT，外层可另附传输用 blobRefs。 */
internal const val JOIN_SCHEMA = 1

/** 缺少实际业务父行才可检查反序段，不能从诊断字符串判断缺失身份。 */
internal class SyncMissingParentException(message: String, val parent: SyncPagedEntityDependencies.Parent) :
    SyncApplyDeferredException(message)

/** Chat 负责将同一个依赖段的真实业务行和原件回执在本库一次提交。 */
interface SyncLegacyChatReceiver {
    suspend fun applyLegacyChat(operations: Flow<SyncOperationEntity>)

    /** 真实入组草稿与完成点同库提交；不能从接收的签名日志推断本机曾入组。 */
    suspend fun legacyChatBounds(space: String): List<SyncJoinAuthorBound>

    /** 只有 Chat 持有具体字段、用途与实体类型的配对契约。 */
    fun legacyChatReferences(type: String, payload: JsonObject): List<SyncPayloadBlobRefWire>
}

/** 只接受旧入组完整包装；外层引用不能用来补写内层字段。 */
internal fun SyncOperationEntity.legacyJoinFields(): JsonObject? {
    if (operationType != SyncMutationType.UPSERT.name || schemaVersion != JOIN_SCHEMA || payloadSchemaVersion != JOIN_SCHEMA) return null
    val supported = when (replicationLaneId) {
        "LIBRARY" -> entityType == "feed" || entityType == "group"
        "AI_HISTORY" -> entityType in CHAT_DEPENDENCIES
        else -> false
    }
    if (!supported) return null
    return ReaderFieldPayload.parse(payloadJson).legacyFields()
}

/** 旧入组使用 fields 整行包装，活库提供的传输索引仅可能出现在同层 blobRefs。 */
internal fun JsonObject.legacyFields(): JsonObject? {
    if (keys.any { it != "fields" && it != "blobRefs" }) return null
    return this["fields"] as? JsonObject
}

/** 旧版分配器先按实体键分配序号；只恢复精确父项所在的连续签名段，不改变通用投影顺序。 */
internal class SyncLegacyJoin(
    private val database: AndroidDatabase,
    private val authority: SyncOperationAuthority,
    private val request: SyncProjectionRequest,
) {
    private data class Entry(val id: String, val order: Int, val checkpoint: String)
    private val inbox = database.syncInboxDao()
    private val operations = database.syncOperationDao()
    private val space = request.space
    private val now = request.now

    /** 原事务回滚后重新取得写锁，不能依赖锁外读取的稳定证明、隔离状态或投影游标。 */
    suspend fun recover(row: SyncInboxPosition, error: SyncMissingParentException, handler: SyncRemoteApplyHandler): List<String>? {
        if (row.replicationLaneId != "LIBRARY" && row.replicationLaneId != "AI_HISTORY") return null
        return database.withTransaction {
            if (database.syncIntegrityDao().isolation(space, row.actorIncarnationId) != null) return@withTransaction null
            if (database.syncRuntimeDao().findBindingBySpace(space)?.lifecycleState == SyncSpaceLifecycleState.GENESIS_CAPTURING.name) {
                return@withTransaction null
            }
            if (row.sequence != SyncCoverageProgress.processed(database, row.scope(space, now)) + 1L) return@withTransaction null
            val head = operations.findById(row.operationId) ?: return@withTransaction null
            val entries = plan(head, error.parent) ?: return@withTransaction null
            project(entries, row.replicationLaneId, handler)
            // 业务物化全部完成后按原序写入真实回执，覆盖仍由原有连续扫描器推进。
            for (entry in entries) {
                check(inbox.markApplied(entry.id, now) == 1) { "Pending join operation changed: ${entry.id}" }
                inbox.upsertApplyJournal(SyncApplyJournalEntity(entry.id, space, "COMMITTED", now, now))
            }
            SyncCoverageProgress.advanceLocked(database, row.scope(space, now))
            entries.map { it.id }
        }
    }

    /** 按原作者顺序验证准入，遇到重复实体、拒绝、缺口或不稳定的中间记录即保留待办。 */
    private suspend fun plan(head: SyncOperationEntity, missing: SyncPagedEntityDependencies.Parent): List<Entry>? {
        if (laterParent(head, missing) == null) return null
        val history = authority.history(space)
        val seen = mutableSetOf<Pair<String, String>>()
        val entries = mutableListOf<Entry>()
        var through = head.sequence
        var sequence = head.sequence
        while (sequence <= through) {
            val op = operations.findByDot(head.actorIncarnationId, head.replicationLaneId, sequence) ?: return null
            if (!eligible(head, op)) return null
            if (!seen.add(op.entityType to op.entitySyncId)) return null
            authority.requireAuthor(op)
            val decision = history.decide(op)
            if (decision.rejection != null || decision.checkpoint == null) return null
            val end = dependencies(head, op, missing) ?: return null
            through = maxOf(through, end)
            entries.add(Entry(op.operationId, SyncPagedEntityDependencies.order.indexOf(op.entityType), decision.checkpoint))
            sequence++
        }
        return entries
    }

    /** 旧入组没有显式依赖，不允许越过其他作者、授权或任何其他变更。 */
    private suspend fun eligible(head: SyncOperationEntity, op: SyncOperationEntity): Boolean =
        op.syncSpaceId == space && op.authorDeviceId == head.authorDeviceId &&
            op.authGrantId == head.authGrantId && op.authEpoch == head.authEpoch &&
            op.buildStatus == SyncOperationBuildStatus.SIGNED.name && !op.authorSignature.isNullOrBlank() &&
            op.dependencyDotsJson == "[]" && inbox.findState(op.operationId) == "PENDING"

    /** 中间订阅或引用也可能依赖更后面的实体；仅从原件声明的父引用延展本段。 */
    private fun dependencies(head: SyncOperationEntity, op: SyncOperationEntity, missing: SyncPagedEntityDependencies.Parent): Long? {
        val fields = op.legacyJoinFields()?.takeIf { it.isNotEmpty() } ?: return null
        val parents = SyncPagedEntityDependencies.parents(op.entityType, fields).map { parent ->
            if (parent.type == "group" && parent.generation == null) parent.copy(generation = 0L) else parent
        }
        if (op.operationId == head.operationId && missing !in parents) return null
        var through = op.sequence
        for (parent in parents) {
            val next = laterParent(head, parent) ?: continue
            through = maxOf(through, next)
        }
        return through
    }

    /** 使用空间实体索引精确查找未来的父项。Chat 的旧父引用无代次，分组则必须同代。 */
    private fun laterParent(head: SyncOperationEntity, parent: SyncPagedEntityDependencies.Parent): Long? {
        // MIN 默认可能顺着作者序号查找，显式使用实体索引避免每个订阅重复扫描同一段日志。
        val sql = """SELECT MIN(sequence) FROM sync_operation_log
            INDEXED BY index_sync_operation_log_syncSpaceId_entityType_entitySyncId
            WHERE syncSpaceId=? AND entityType=? AND entitySyncId=? AND actorIncarnationId=?
              AND replicationLaneId=? AND sequence>? AND operationType='UPSERT'
              AND (? IS NULL OR entityGeneration=?)"""
        val args = arrayOf(space, parent.type, parent.id, head.actorIncarnationId, head.replicationLaneId,
            head.sequence, parent.generation, parent.generation)
        return database.openHelper.readableDatabase.query(sql, args).use {
            check(it.moveToFirst())
            if (it.isNull(0)) null else it.getLong(0)
        }
    }

    /** 计划只持有 ID；按外键顺序逐条读回原件，普通 Reader 不在内存聚集整个段的载荷。 */
    private suspend fun project(entries: List<Entry>, lane: String, handler: SyncRemoteApplyHandler) {
        val ordered = entries.sortedBy { it.order }
        for (entry in entries) {
            inbox.markAuthorizationStable(entry.id, entry.checkpoint)
            inbox.upsertApplyJournal(SyncApplyJournalEntity(entry.id, space, "STARTED", now))
        }
        if (lane == "LIBRARY") {
            for (entry in ordered) handler.apply(checkNotNull(operations.findById(entry.id)))
            return
        }
        val owner = handler as? SyncLegacyChatReceiver ?: throw SyncApplyDeferredException("AI_HISTORY join projection unavailable")
        owner.applyLegacyChat(ordered.asFlow().map { checkNotNull(operations.findById(it.id)) })
    }
}
