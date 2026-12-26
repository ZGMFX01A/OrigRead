package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** 共享一次真实日志和 Inbox 状态读取，快照内的来源核验与快照后的重放不能使用不同切面。 */
internal data class LegacyLocalHistory(val rows: List<SyncRecoveryOperation>, val externalPending: Boolean)

/** 旧包只含 Dot，不把快照作者当作字段作者；临时效果须关联真实已验签原操作及同身份前任。 */
internal class LegacyFieldEvidence(
    private val scope: LegacyInstallScope,
    private val authority: SyncLegacySourceAuthority,
    history: List<SyncAuthProtocolObject>,
) {
    private val stable = stablePrefixes(history)
    private val ownerOnly = history.singleOrNull { it.objectType == SyncAuthObjectType.SPACE_ROOT }?.ownerDeviceId ==
        scope.bundle.createdByDeviceId && history.all {
            it.objectType == SyncAuthObjectType.SPACE_ROOT || it.objectType == SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT
        }
    private val sources = mutableMapOf<String, SyncRecoveryOperation>()
    private val verified = mutableMapOf<String, Map<String, SyncFieldVersionEntity>>()
    private val predecessors = mutableListOf<SyncFieldRollbackBaselineEntity>()

    /** 每种业务字段都要排除已拒绝的真实来源，只有可撤销寄存器额外要求同代前任。 */
    suspend fun verify(
        lane: LegacySnapshotLane,
        rows: List<SyncFieldVersionEntity>,
        operations: Map<SyncOperationDot, SyncRecoveryOperation>,
    ) {
        val tokens = rows.groupBy { it.versionToken }
        for ((token, fields) in tokens) {
            if (SyncVersionToken.source(token) == SyncVersionSource.GENESIS) continue
            val dot = checkNotNull(SyncVersionToken.parseOperationDot(token)) { "SNAPSHOT_CORRUPTED: invalid field Dot" }
            val original = operations[dot] ?: continue
            if (original.inboxState == "PENDING") SyncProjectionRequirements.requireSupported(original.operation)
            authority.verify(original)
            verifyOriginal(fields, original, lane.tokenTable)
            sources[token] = original
            if (lane.tokenTable) verified[token] = fields.associateBy({ it.fieldId }, ::attach)
        }
        val groups = rows.groupBy({ ReaderEntityKey(it) to it.fieldId }, ::attach)
        requireProjectedWinners(lane, groups)
        for ((key, values) in groups) {
            val (confirmed, provisional) = values.partition(::confirmed)
            if (provisional.isEmpty()) continue
            if (key.second in ReaderFieldPayload.provisionalFields(key.first.type)) {
                check(confirmed.isNotEmpty()) { "REBASE_UNSAFE: provisional Snapshot field lacks predecessor evidence" }
                val previous = legacyFieldWinner(confirmed)
                predecessors += ReaderRollbackBaseline(previous.valueJson, previous.versionToken).row(key.first, key.second)
            }
            check(provisional.all { it.versionToken in sources }) {
                "REBASE_UNSAFE: provisional Snapshot field lacks original signed operation"
            }
        }
    }

    /** Reader 会从候选重建业务行；配置与聊天直接消费实体，待核销字段必须投影同代裁决结果而非某个败者。 */
    private fun requireProjectedWinners(
        lane: LegacySnapshotLane,
        groups: Map<Pair<ReaderEntityKey, String>, List<SyncFieldVersionEntity>>,
    ) {
        if (lane.lane != SyncReplicationLane.CONFIG.wireName && lane.lane != SyncReplicationLane.AI_HISTORY.wireName) return
        val pending = groups.filterValues { values -> values.any { sources[it.versionToken]?.inboxState == "PENDING" } }
        if (pending.isEmpty()) return
        val entities = lane.entities.groupBy {
            ReaderEntityKey(scope.space, it.getValue("entityType").jsonPrimitive.content,
                it.getValue("entitySyncId").jsonPrimitive.content, it.longValue("generation") ?: 0L)
        }
        for ((key, values) in pending) {
            val winner = SyncOperationCanonicalizer.canonicalJson(legacyFieldWinner(values).valueJson)
            val projected = entities[key.first].orEmpty()
            check(projected.isNotEmpty() && projected.all { it.matchesField(key.second, winner) }) {
                "REBASE_UNSAFE: pending Snapshot field differs from projected winner: ${key.first.id}/${key.second}"
            }
        }
    }

    /** 字段缺席与显式 null 不是同一业务值。 */
    private fun JsonObject.matchesField(name: String, expected: String): Boolean {
        val actual = get("fields")?.jsonObject?.get(name) ?: return false
        return SyncOperationCanonicalizer.canonicalValue(actual) == expected
    }

    /** 已确认候选只能来自该身份自己的 Genesis、稳定前缀，或无其他写入者的旧 OWNER 空间。 */
    private fun confirmed(row: SyncFieldVersionEntity): Boolean {
        val token = row.versionToken
        val lane = SyncSnapshotRecordLane.entityLane(row.entityType)
        if (SyncVersionToken.source(token) == SyncVersionSource.GENESIS) {
            val baseline = token.substringAfter('|').substringBefore('|')
            check(token == SyncVersionToken.genesis(
                SyncVersionToken.Genesis(baseline, lane), entitySyncId = row.entitySyncId, fieldId = row.fieldId,
            )) { "SNAPSHOT_CORRUPTED: Genesis field identity differs" }
            return true
        }
        val dot = checkNotNull(SyncVersionToken.parseOperationDot(token)) { "SNAPSHOT_CORRUPTED: invalid field Dot" }
        check(token == SyncVersionToken.operation(dot.actorIncarnationId, lane, dot.sequence) &&
            dot.replicationLaneId == lane && dot.sequence <= (scope.coverage[lane]?.get(dot.actorIncarnationId) ?: 0L)) {
            "SNAPSHOT_CORRUPTED: field operation exceeds signed coverage"
        }
        val local = sources[token]?.let { it.inboxState == null } == true
        return local || ownerOnly || dot.sequence <= (stable[lane to dot.actorIncarnationId] ?: 0L)
    }

    /** 预检完成后若需反向合并，保留已验签的旧表证据。列表的因果列始终来自原包。 */
    fun recoveredFields() = VerifiedRecoveryFields(verified.toMap())

    /** 只有同一实体代次、同一因果记录且值与签名载荷一致的候选才可认领操作。 */
    private fun verifyOriginal(rows: List<SyncFieldVersionEntity>, source: SyncRecoveryOperation, tokenTable: Boolean) {
        val op = source.operation
        val payload = ReaderFieldPayload.parse(op.payloadJson)
        // 只有 Feed 需要为旧键补充同义证据；Chat 关系的端点始终按原始签名核对。
        val evidence = if (op.entityType == "feed") {
            ReaderFieldPayload.evidence(ReaderEntityKey(op), op.operationType, payload)
        } else {
            ReaderFieldPayload.signed(op.operationType, payload)
        }
        for (row in rows) {
            check(ReaderEntityKey(op) == ReaderEntityKey(row)) { "SNAPSHOT_CORRUPTED: original operation names another entity" }
            check(tokenTable || row.logicalClock == op.logicalClock && row.causalContextJson == op.causalContextJson) {
                "SNAPSHOT_CORRUPTED: field causal metadata differs from original signed operation"
            }
            val value = evidence[row.fieldId]
            check(value != null && SyncOperationCanonicalizer.canonicalValue(value) == SyncOperationCanonicalizer.canonicalJson(row.valueJson)) {
                "SNAPSHOT_CORRUPTED: field value differs from original signed operation"
            }
        }
        if (source.inboxState != "PENDING") return
        if (op.entityType == "feed") {
            requireFeedEvidence(op, payload, rows)
            return
        }
        // 上面已逐值比对签名；这里核对全部原键，防止单个端点认领整条关系。
        val present = rows.mapTo(hashSetOf()) { it.fieldId }
        check(present == evidence.keys) { "REBASE_UNSAFE: pending Snapshot operation lacks complete field evidence" }
        if (op.replicationLaneId != SyncReplicationLane.AI_HISTORY.wireName) requireReaderFields(op, evidence)
    }

    /** 仅 Feed 将旧版标题和关系端点归一到产品寄存器，再核对覆盖的完整性。 */
    private fun requireFeedEvidence(op: SyncOperationEntity, payload: JsonObject, rows: List<SyncFieldVersionEntity>) {
        val fields = rows.associate { it.fieldId to legacySnapshotJson.parseToJsonElement(it.valueJson) }
        val normalized = ReaderFieldPayload.evidence(ReaderEntityKey(op), SyncMutationType.UPSERT.name, JsonObject(fields))
        val promised = ReaderFieldPayload.fields(ReaderEntityKey(op), op.operationType, payload)
        ReaderProjectionFields.feed(promised)
        check(promised.isNotEmpty() && promised.all { (name, value) -> normalized[name] == value }) {
            "REBASE_UNSAFE: pending Snapshot operation lacks complete field evidence"
        }
    }

    /** 已稳定的签名也不是字段支持证明。正文走附件投影，AI_HISTORY 则由实际扩展判定。 */
    private fun requireReaderFields(op: SyncOperationEntity, fields: Map<String, JsonElement>) {
        if (op.operationType == SyncMutationType.RELATION_SET.name) {
            throw SyncApplyDeferredException("Unsupported Reader relation: ${op.entityType}")
        }
        when (op.entityType) {
            "group" -> ReaderProjectionFields.group(fields)
            "article" -> {
                // 单包附件不能替原作者补签引用；正文与增量投影使用同一用途和哈希校验。
                fields[SYNC_ARTICLE_FULL_CONTENT_FIELD]?.let { SyncBlobPayloadCodec.articleBodyReference(op.payloadJson, it) }
                ReaderProjectionFields.article(fields - SYNC_ARTICLE_FULL_CONTENT_FIELD)
            }
            "filter_rule" -> ReaderProjectionFields.filter(fields)
            in legacyConfigTypes -> {
                val field = ReaderProjectionFields.atomic(op.entityType)
                if (fields.keys != setOf(field)) throw SyncApplyDeferredException("${op.entityType} requires $field")
            }
        }
    }

    /** 扩展核对每条待核销操作的实体与变更类型；不能用一份可解码的 ENTITY 替代检查。 */
    fun pendingChatOperations(): List<SyncOperationEntity> = sources.values.mapNotNull { (op, state) ->
        op.takeIf { state == "PENDING" && op.replicationLaneId == SyncReplicationLane.AI_HISTORY.wireName }
    }

    /** 所有将被快照前缀越过的待办都要有完整证据。缺证明时必须在写断点之前失败。 */
    suspend fun requireComplete(local: LegacyLocalHistory, inbox: SyncInboxDao) {
        val proved = sources.values.mapTo(mutableSetOf()) { it.operation.operationId }
        for ((operation, state) in local.rows) {
            if (state != "PENDING") continue
            val prefix = scope.coverage[operation.replicationLaneId]?.get(operation.actorIncarnationId) ?: 0L
            check(operation.sequence > prefix || operation.operationId in proved) {
                "REBASE_UNSAFE: Snapshot would skip pending operation ${operation.operationId}"
            }
        }
        requirePendingProofs(inbox, scope.lanes, proved)
        authority.decisions(scope.space, sources.values)
        authority.requireDependencies(scope, sources.values)
    }

    /** 老令牌表不携带时钟与上下文；只从同值、同代且已验签的原操作补齐，列表中显式冲突已在预检拒绝。 */
    fun attach(row: SyncFieldVersionEntity): SyncFieldVersionEntity {
        val source = sources[row.versionToken]?.operation ?: return row
        check(ReaderEntityKey(source) == ReaderEntityKey(row)) { "SNAPSHOT_CORRUPTED: Snapshot field source mismatch" }
        return row.copy(sourceOperationId = source.operationId, logicalClock = source.logicalClock,
            causalContextJson = source.causalContextJson)
    }

    /** 加锁重新读取实际授权切点；拒绝或撤销可能只体现在授权历史而尚未写入 PENDING 行。 */
    suspend fun revalidate(inbox: SyncInboxDao) {
        authority.decisions(scope.space, sources.values)
        for (source in sources.values) {
            if (source.inboxState != null) requireAdmitted(inbox, source.operation.operationId)
        }
    }

    /** 先确认真实来源及其所有字段，再与对应库的业务提交共同推进覆盖。 */
    suspend fun complete(inbox: SyncInboxDao, lanes: Set<String>) {
        val selected = sources.values.filter { it.operation.replicationLaneId in lanes }
        val checkpoints = authority.decisions(scope.space, selected)
        requirePendingProofs(inbox, lanes, checkpoints.keys)
        authority.requireDependencies(scope, selected)
        for (row in predecessors) {
            if (SyncSnapshotRecordLane.entityLane(row.entityType) in lanes) inbox.upsertRollbackBaseline(row)
        }
        for (source in selected) {
            if (source.inboxState == null) continue
            val id = source.operation.operationId
            val state = requireAdmitted(inbox, id)
            checkpoints[id]?.let { inbox.markAuthorizationStable(id, it) }
            val changed = inbox.markApplied(id, scope.now)
            check(state == "APPLIED" || changed == 1) { "REBASE_UNSAFE: pending Snapshot receipt changed" }
        }
    }

    /** Inbox 接收无需等待业务投影锁，写事务内还要拒绝预检后到达或缺日志的待办。 */
    private suspend fun requirePendingProofs(inbox: SyncInboxDao, lanes: Set<String>, proved: Set<String>) {
        val request = SyncProjectionRequest(space = scope.space)
        var after: SyncInboxPosition? = null
        while (true) {
            val batch = inbox.listPendingPage(request.pageAfter(after))
            if (batch.isEmpty()) return
            for (row in batch) {
                if (row.replicationLaneId !in lanes) continue
                val prefix = scope.coverage[row.replicationLaneId]?.get(row.actorIncarnationId) ?: 0L
                check(row.sequence > prefix || row.operationId in proved) {
                    "REBASE_UNSAFE: Snapshot would skip a pending Inbox row"
                }
            }
            after = batch.last()
        }
    }

    /** 当前状态和授权标志分别核对；待应用来源不能因失去原记录而被当作本机操作。 */
    private suspend fun requireAdmitted(inbox: SyncInboxDao, id: String): String {
        val state = inbox.findState(id)
        check((state == "PENDING" || state == "APPLIED") && inbox.findAuthorizationState(id) != "REVOKED") {
            "AUTH_REVOKED: Snapshot source no longer admitted"
        }
        return checkNotNull(state)
    }

    /** 只从本机已经验证的 OWNER 检查点提取每个域和作者的稳定上界。 */
    private fun stablePrefixes(history: List<SyncAuthProtocolObject>): Map<Pair<String, String>, Long> {
        val prefixes = mutableMapOf<Pair<String, String>, Long>()
        for (entry in history) {
            if (entry.objectType != SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT) continue
            val payload = ReaderFieldPayload.parse(entry.payloadJson)
            for ((lane, actors) in payload.getValue("acceptedPrefixByActorLane").jsonObject) {
                for ((actor, value) in actors.jsonObject) {
                    val key = lane to actor
                    prefixes[key] = maxOf(prefixes[key] ?: 0L, value.jsonPrimitive.long)
                }
            }
        }
        return prefixes
    }
}
