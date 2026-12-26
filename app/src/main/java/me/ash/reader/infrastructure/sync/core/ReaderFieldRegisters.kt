package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 同一实体的本次胜者。只携带变化字段，JSON null 表示清空，缺键表示保留原值。 */
internal class ReaderPatch(
    val entity: ReaderEntityKey,
    val values: Map<String, JsonElement>,
    val tokens: Map<String, String>,
    val origins: Map<String, ReaderEntityKey> = emptyMap(),
) {
    /** 非空文本不允许把 JSON null 误写为字符串 "null"。 */
    fun text(field: String): String? = values[field]?.let {
        requireNotNull(it.jsonPrimitive.contentOrNull) { "Missing ${entity.type} $field" }
    }

    /** 缺少字段不能清空现有图标、作者或图片。 */
    fun nullable(field: String, previous: String?): String? =
        if (field in values) values.getValue(field).jsonPrimitive.contentOrNull else previous

    /** 只允许缺键保留旧值，错误值必须进入撤销失败路径。 */
    fun flag(field: String): Boolean? = values[field]?.let {
        requireNotNull((it as? JsonPrimitive)?.booleanOrNull) { "Invalid ${entity.type} flag $field" }
    }
}

/** 字段裁决和回滚共用一套基线编码、实体代次和关系来源。事务归 Inbox 或快照 tail 所有。 */
internal class ReaderFieldRegisters(
    private val database: AndroidDatabase,
    private val rows: SyncFieldStateRows,
    private val retained: SyncRetainedFieldMerge,
) {
    private val sharedBaseline = ReaderSharedBaseline(database)

    /** 首次覆盖捕获真实业务旧值；临时授权覆盖 Genesis 时额外保留该版本的原始 token。 */
    suspend fun merge(
        operation: SyncOperationEntity,
        changes: Map<String, JsonElement>,
        baseline: suspend (String) -> JsonElement? = { null },
    ): ReaderPatch {
        if (changes.isEmpty()) throw SyncApplyDeferredException("Empty ${operation.entityType} mutation has no repair")
        val entity = ReaderEntityKey(operation)
        val current = rows.current(entity, changes.keys)
        val active = retained.component(entity, changes.keys)
        val provisional = (active.size > 1 || current.values.any { it.sourceOperationId == null }) &&
            database.syncInboxDao().findAuthorizationState(operation.operationId) == "PROVISIONAL_AUTHORIZED"
        val scope = Scope(entity, if (provisional) active else emptyList())
        for (field in changes.keys) {
            val prior = current[field]
            if (prior != null && (!provisional || prior.sourceOperationId != null)) continue
            val original = predecessor(field, prior, baseline) ?: continue
            capture(entity, field, sharedOriginal(field, original, scope))
        }
        val winners = retained.resolve(operation, changes, current)
        val patch = ReaderPatch(entity, winners.mapValues { Json.parseToJsonElement(it.value.valueJson) },
            winners.mapValues { it.value.token })
        return retained.shared(patch, active)
    }

    /** 共享行可能已被另一身份临时改写，带版本的前任只读取寄存器本身。 */
    private suspend fun predecessor(
        field: String,
        prior: SyncFieldVersionEntity?,
        businessValue: suspend (String) -> JsonElement?,
    ): ReaderRollbackBaseline? {
        if (prior != null) return ReaderRollbackBaseline(prior.valueJson, prior.versionToken)
        return businessValue(field)?.let { ReaderRollbackBaseline(it.toString(), null) }
    }

    private data class Scope(val entity: ReaderEntityKey, val active: List<ReaderEntityKey>)

    /** 没有独立寄存器时，别名初次捕获和历史回滚都取同一物理行最早的基线，不复制另一个身份的 token。 */
    private suspend fun sharedOriginal(field: String, previous: ReaderRollbackBaseline, scope: Scope): ReaderRollbackBaseline {
        if (previous.token != null) return previous
        val owner = sharedBaseline.firstOwner(scope.entity, field, scope.active)
        if (owner == scope.entity) return previous
        val first = baseline(owner, field) ?: throw SyncRebaseUnsafeException("REBASE_UNSAFE: missing shared baseline")
        return first.confirmed(rows, owner.candidates(field)).copy(token = null)
    }

    /** 因父引用过期被移除的过滤规则，再次收到稀疏更新时只从同代寄存器补齐未改字段。 */
    fun complete(patch: ReaderPatch, fields: Set<String>): ReaderPatch {
        val missing = fields - patch.values.keys
        if (missing.isEmpty()) return patch
        val previous = rows.current(patch.entity, missing)
        return ReaderPatch(patch.entity,
            patch.values + previous.mapValues { Json.parseToJsonElement(it.value.valueJson) },
            patch.tokens + previous.mapValues { it.value.versionToken })
    }

    /** 父 ID 和代次必须同源。旧协议缺代次时绝不挪用另一操作的代次。 */
    suspend fun parent(patch: ReaderPatch, type: String): ReaderParent {
        val idField = "${type}SyncId"
        val generationField = "${type}Generation"
        val id = patch.text(idField)?.takeIf(String::isNotBlank)
            ?: throw SyncApplyDeferredException("Missing $idField")
        val token = patch.tokens[idField]
        val origin = patch.origins[idField] ?: patch.entity
        val generation = when {
            token == null -> baseline(patch.entity, generationField)
                ?.confirmed(rows, patch.entity.candidates(generationField))?.value
            token == patch.tokens[generationField] -> patch.values[generationField]
            else -> rows.findPaired(origin.candidates(generationField), token)?.let { Json.parseToJsonElement(it.valueJson) }
        }
        return ReaderParent(id, generation.readerGeneration(generationField))
    }

    /** 历史完整时重裁候选，否则恢复覆盖前基线。业务写和寄存器更新受同一调用方事务保护。 */
    suspend fun rollback(scope: SyncFieldStateRows.Candidates, revoked: Set<String>, project: suspend (ReaderPatch) -> Unit) {
        val field = scope.field
        // 旧候选可在删除重建后保留，只有同代次的现行寄存器才受影响。
        val current = rows.find(field)?.takeIf { it.entityGeneration == scope.generation } ?: return
        val entity = ReaderEntityKey(current)
        val winner = retained.replacement(current, revoked)
        val active = retained.component(entity, setOf(field.fieldId))
        val original = restoreBaseline(Scope(entity, active), field.fieldId, winner)
        val value = winner?.let { Json.parseToJsonElement(it.valueJson) } ?: original?.value
            ?: throw SyncRebaseUnsafeException("REBASE_UNSAFE: historical field baseline is unavailable")
        // 基线关系的代次也必须来自基线，不能读仍指向被拒来源的 ID 寄存器。
        val tokens = if (winner == null) emptyMap() else mapOf(field.fieldId to winner.versionToken)
        val restoredPatch = ReaderPatch(entity, mapOf(field.fieldId to value), tokens)
        project(retained.shared(restoredPatch, active, revoked))
        restoreVersion(current, winner, original)
    }

    /** 旧库即使有幸存胜者也须核对基线，否则快照仍会把错误旧值导出为独立候选。 */
    private suspend fun restoreBaseline(
        scope: Scope,
        field: String,
        winner: SyncFieldVersionEntity?,
    ): ReaderRollbackBaseline? {
        val entity = scope.entity
        val stored = baseline(entity, field) ?: return null
        val original = if (stored.token == null) sharedOriginal(field, stored, scope)
            else stored.confirmed(rows, entity.candidates(field), winner)
        if (stored == original) return stored
        // 后写别名可能记下前一次临时操作的值。原位修复，防止快照把它再导出成 Genesis 候选。
        val row = original.row(entity, field)
        if (database.syncInboxDao().updateRollbackBaseline(row) != 1) {
            throw SyncRebaseUnsafeException("REBASE_UNSAFE: rollback baseline disappeared during restoration")
        }
        return original
    }

    /** 恢复各逻辑身份自己的版本，绝不把共享行胜者写回其他身份。 */
    private suspend fun restoreVersion(current: SyncFieldVersionEntity, winner: SyncFieldVersionEntity?, original: ReaderRollbackBaseline?) {
        val dao = database.syncInboxDao()
        val restored = winner ?: original?.token?.let {
            current.copy(valueJson = original.valueJson, versionToken = it,
                sourceOperationId = null, causalContextJson = null, logicalClock = null)
        }
        if (restored == null) {
            dao.deleteFieldVersion(current.syncSpaceId, current.entityType, current.entitySyncId, current.fieldId)
        } else dao.upsertFieldVersion(restored.copy(updatedAt = System.currentTimeMillis()))
    }

    /** 普通基线只记首次写入；有身份前任时同时持久化该 token 和原始字段值。 */
    private suspend fun capture(entity: ReaderEntityKey, field: String, previous: ReaderRollbackBaseline) {
        val row = previous.row(entity, field)
        val dao = database.syncInboxDao()
        if (previous.token == null) dao.insertRollbackBaselineIgnore(row) else dao.upsertRollbackBaseline(row)
    }

    private suspend fun baseline(entity: ReaderEntityKey, field: String): ReaderRollbackBaseline? =
        database.syncInboxDao().findRollbackBaseline(entity.space, entity.type, entity.id, entity.generation, field)
            ?.let { ReaderRollbackBaseline.decode(it.valueJson) }
}

/** 原始寄存器值与来源是同一个事实；没有版本的本机旧值才允许使用共享行基线。 */
internal data class ReaderRollbackBaseline(val valueJson: String, val token: String?) {
    val value: JsonElement get() = Json.parseToJsonElement(valueJson)

    /** 旧库 V2 可能误配共享行的值。只信同一精确候选，不能拿另一胜者或同源代次字段代替。 */
    fun confirmed(
        rows: SyncFieldStateRows,
        scope: SyncFieldStateRows.Candidates,
        winner: SyncFieldVersionEntity? = null,
    ): ReaderRollbackBaseline {
        if (token == null) return this
        val exact = if (winner != null && winner.versionToken == token && ReaderEntityKey(winner).candidates(winner.fieldId) == scope)
            winner.valueJson else rows.exactValue(scope, token)
        return if (exact == null || exact == valueJson) this else copy(valueJson = exact)
    }

    fun row(entity: ReaderEntityKey, field: String) = SyncFieldRollbackBaselineEntity(
        entity.space, entity.type, entity.id, entity.generation, field, encoded(),
    )

    /** 保留 V2 包装和前任 token；修复不可降级为无版本基线。 */
    fun encoded(): String {
        if (token == null) return valueJson
        return JsonObject(mapOf(BASELINE_V2 to JsonPrimitive(true), "valueJson" to JsonPrimitive(valueJson),
            "versionToken" to JsonPrimitive(token))).toString()
    }

    companion object {
        /** V2 标记区分可恢复版本的包装与普通业务 JSON。 */
        private const val BASELINE_V2 = "__syncRollbackBaselineV2"

        /** 旧版基线直接存 JSON；V2 的 token 和值缺一不可。 */
        fun decode(raw: String): ReaderRollbackBaseline {
            val value = Json.parseToJsonElement(raw)
            if (value !is JsonObject || value[BASELINE_V2]?.jsonPrimitive?.booleanOrNull != true) {
                return ReaderRollbackBaseline(raw, null)
            }
            val token = requireNotNull(value["versionToken"]?.jsonPrimitive?.contentOrNull)
            SyncVersionToken.source(token)
            return ReaderRollbackBaseline(requireNotNull(value["valueJson"]?.jsonPrimitive?.contentOrNull), token)
        }
    }
}

internal data class ReaderParent(val id: String, val generation: Long?)

/** 只有未提供代次才按旧协议处理；错误代次不能降级为零代。 */
internal fun JsonElement?.readerGeneration(field: String): Long? {
    if (this == null || this == JsonNull) return null
    return jsonPrimitive.longOrNull?.takeIf { it >= 0L }
        ?: throw SyncApplyDeferredException("Invalid $field")
}
