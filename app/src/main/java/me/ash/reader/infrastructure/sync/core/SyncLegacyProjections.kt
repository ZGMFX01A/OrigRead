package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncEntityType

/** 跨库投影按依赖顺序恢复。未知但有扩展负责的类型排在已知父子链之后。 */
private val CHAT_DEPENDENCIES = listOf(
    SyncEntityType.CONVERSATION, SyncEntityType.MESSAGE, SyncEntityType.TOOL_CALL, SyncEntityType.CONTEXT_REF,
    SyncEntityType.EVIDENCE_BLOCK, SyncEntityType.CITATION_REF, SyncEntityType.CITATION_ANNOTATION,
    SyncEntityType.CONVERSATION_ARTICLE, SyncEntityType.CITATION_ANNOTATION_REF,
).mapIndexed { index, type -> type.wireName to index }.toMap()

/** 预检与实际跨库提交共用同一批不可变实体、墓碑和存活代次见证。 */
internal class LegacyProjectionPlan(
    val deletions: Map<String, List<SyncTombstoneEntity>>,
    private val chat: Chat,
    val evidence: LegacyFieldEvidence,
) {
    class Chat(val entities: List<SyncGenesisProjectionEntity>, val owners: Map<String, SyncBusinessProjectionExtension>)
    private val entities = chat.entities
    private val owners = chat.owners
    private val generations = entities.associate { (it.entityType to it.entitySyncId) to it.generation }
    private val tombstones = deletions[SyncReplicationLane.AI_HISTORY.wireName].orEmpty()

    fun owned(type: String) = type in owners

    /** 墓碑代次与实际存活实体分开解释，汇总中的旧墓碑不能冒充复活见证。 */
    private fun deletion(row: SyncTombstoneEntity) = SyncProjectionDeletion(
        space = row.syncSpaceId, type = row.entityType, id = row.entitySyncId, generation = row.entityGeneration,
        liveGeneration = generations[row.entityType to row.entitySyncId],
    )

    /** 实体解码不能代替写端的操作校验；同名字段可能属于不支持的变更类型。 */
    fun requireOperationSupport() {
        for (op in evidence.pendingChatOperations()) owner(op.entityType).requireSnapshotOperation(op)
    }

    /** 破坏性写入前让扩展检查本机代次、父对象等前置条件。 */
    suspend fun validate(space: String) {
        entities.forEach { owner(it.entityType).validateSnapshotEntity(space, it, resume = null) }
        tombstones.forEach { owner(it.entityType).validateSnapshotTombstone(deletion(it)) }
    }

    /** 禁止在没有对应版本投影的设备上静默跳过聊天。 */
    private fun owner(type: String) = owners[type]
        ?: throw SyncRebaseUnsafeException("REBASE_UNSAFE: no installed projection can materialize $type")

    /** 主库提交之后先投影删除，再按父子顺序恢复聊天。失败保留 STARTED，禁止发布 STAGING。 */
    suspend fun materialize(scope: LegacyInstallScope): Int {
        for (row in tombstones) {
            val handled = owner(row.entityType).materializeSnapshotTombstone(deletion(row), row.versionToken, row.updatedAt)
            if (!handled) throw SyncRebaseUnsafeException(
                "REBASE_UNSAFE: projection declined Snapshot tombstone ${row.entityType}/${row.entitySyncId}",
            )
        }
        val order = compareBy<SyncGenesisProjectionEntity> { CHAT_DEPENDENCIES[it.entityType] ?: CHAT_DEPENDENCIES.size }
            .thenBy { it.entitySyncId }
        for (row in entities.sortedWith(order)) {
            if (!owner(row.entityType).materializeSnapshotEntity(scope.space, row, scope.now)) {
                throw SyncRebaseUnsafeException("REBASE_UNSAFE: projection declined Snapshot entity ${row.entityType}/${row.entitySyncId}")
            }
        }
        return entities.size
    }
}

/** 单包在主事务前统一确定扩展所有权及本机删除代次边界。 */
class SyncLegacyProjections @Inject constructor(
    private val database: AndroidDatabase,
    private val extensions: Set<@JvmSuppressWildcards SyncBusinessProjectionExtension>,
    private val authority: SyncLegacySourceAuthority,
) {
    /** 任何已安装扩展仍存在 Outbox 时都不能覆盖本机知识。 */
    internal suspend fun pending(space: String) = extensions.any { it.hasPendingOutbox(space) }

    /** 无论选择直接安装还是本机恢复，都以本次准入的账本切点核实字段作者。 */
    internal suspend fun evidence(scope: LegacyInstallScope): LegacyFieldEvidence {
        val history = database.syncAuthLedgerDao().list(scope.space).map { SyncAuthWireCodec.decode(it.authObjectJson) }
        return LegacyFieldEvidence(scope, authority, history)
    }

    /** 只保留删除见证和跨库所需的聊天字段，不将流式读取退化为内存整包。 */
    internal suspend fun prepare(
        scope: LegacyInstallScope, local: LegacyLocalHistory, evidence: LegacyFieldEvidence,
    ): LegacyProjectionPlan {
        val operations = local.rows.associateBy { (op, _) ->
            SyncOperationDot(op.actorIncarnationId, op.replicationLaneId, op.sequence)
        }
        val fields = LegacyFieldDecoder(scope.space, scope.now)
        val deletions = linkedMapOf<String, List<SyncTombstoneEntity>>()
        val entities = mutableListOf<SyncGenesisProjectionEntity>()
        val identities = LegacyInstallIdentities(database, scope)
        for (name in scope.lanes) {
            val lane = LegacySnapshotLane(scope.input.load(name))
            val candidates = fields.decode(lane)
            evidence.verify(lane, candidates, operations)
            identities.validate(lane)
            deletions[lane.lane] = lane.deletions(scope.now)
            if (lane.lane == SyncReplicationLane.AI_HISTORY.wireName) entities.addAll(lane.entities.map(::entity))
        }
        evidence.requireComplete(local, database.syncInboxDao())
        val types = deletions.values.flatten().map { it.entityType } + entities.map { it.entityType }
        val owners = types.toSet().mapNotNull { type ->
            extensions.firstOrNull { it.owns(type) }?.let { type to it }
        }.toMap()
        val plan = LegacyProjectionPlan(deletions, LegacyProjectionPlan.Chat(entities, owners), evidence)
        plan.requireOperationSupport()
        identities.requireCurrentGenerations()
        validateDeletes(identities, plan)
        plan.validate(scope.space)
        return plan
    }

    /** 非扩展实体按类型批读身份，不能覆盖本机更高代次。 */
    private suspend fun validateDeletes(identities: LegacyInstallIdentities, plan: LegacyProjectionPlan) {
        for (rows in plan.deletions.values) {
            for (row in rows) {
                if (!plan.owned(row.entityType)) identities.validateDeletion(row)
            }
        }
    }

    /** 聊天写端消费规范化业务字段，不直接传递体积更大的通用记录。 */
    private fun entity(row: JsonObject): SyncGenesisProjectionEntity {
        val fields = row["fields"]?.jsonObject ?: throw SnapshotCorruptedError("AI_HISTORY Snapshot entity has no fields")
        return SyncGenesisProjectionEntity(
            entityType = row.stringValue("entityType") ?: throw SnapshotCorruptedError("AI_HISTORY Snapshot entity has no entityType"),
            entitySyncId = row.stringValue("entitySyncId") ?: throw SnapshotCorruptedError("AI_HISTORY Snapshot entity has no entitySyncId"),
            generation = row.longValue("generation") ?: 0L,
            fieldsJson = SyncOperationCanonicalizer.canonicalJson(fields.toString()),
        )
    }
}
