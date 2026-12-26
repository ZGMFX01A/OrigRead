package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 仅在一个冻结组件内解释共享业务行。临时字段与正文都不能借另一个身份的物化值作为自己的来源。 */
internal class ReaderAliasSnapshot(
    private val database: AndroidDatabase,
    private val rows: SyncFieldStateRows,
    private val snapshots: Map<ReaderEntityKey, SyncFrozenFieldHistory.Snapshot>,
) {
    private val shared = ReaderSharedBaseline(database)
    private val members = snapshots.keys.toList()
    // 每个可撤销字段只核实一次组件内是否存在真实来源，避免别名之间两两扫描。
    private val ownedStates = ReaderFieldPayload.provisionalFields(members.first().type).filter { field ->
        snapshots.values.any { it.current(field) != null }
    }

    /** 其他身份有寄存器时，缺少本身份事实的可撤销字段由安装侧的组件裁决补齐。 */
    suspend fun fields(owner: ReaderEntityKey, physical: JsonObject): JsonObject {
        val fields = physical.toMutableMap()
        for (field in ownedStates) {
            val value = current(owner, field) ?: predecessor(owner, field)
            if (value == null) fields.remove(field) else fields[field] = value
        }
        if (owner.type == "article" && "fullContentHash" in physical) {
            fields["fullContentHash"] = body(owner)
        }
        return JsonObject(fields)
    }

    /** 不能把证据不全的操作值改用本次 Genesis 背书。 */
    private fun current(owner: ReaderEntityKey, field: String): JsonElement? {
        val version = snapshots.getValue(owner).current(field) ?: return null
        val token = version.getValue("versionToken").jsonPrimitive.content
        if (SyncVersionToken.source(token) == SyncVersionSource.OPERATION) {
            check(version.getValue("causalContextJson") != JsonNull && version.getValue("logicalClock") != JsonNull) {
                "REBASE_UNSAFE: incomplete alias field evidence ${owner.type}/$field"
            }
        }
        return Json.parseToJsonElement(version.getValue("valueJson").jsonPrimitive.content)
    }

    /** 无寄存器的身份只能继承同一物理行第一次真实覆盖前的值，不能拿临时胜者反推前任。 */
    private suspend fun predecessor(owner: ReaderEntityKey, field: String): JsonElement? {
        val first = shared.firstOwner(owner, field, members)
        val row = database.syncInboxDao().findRollbackBaseline(first.space, first.type, first.id, first.generation, field)
            ?: return null
        return ReaderRollbackBaseline.decode(row.valueJson).confirmed(rows, first.candidates(field)).value
    }

    /** 正文所在业务行可共享，但引用属于确切身份及代次。旧版只有引用时也必须有唯一指向。 */
    private suspend fun body(owner: ReaderEntityKey): JsonElement {
        val references = database.syncBlobDao().listReferencesForOwner(
            owner.space, SyncReplicationLane.ARTICLE_STATE.wireName, owner.type, owner.id, owner.generation,
        )
        val hashes = references.filter { it.referenceKind == SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND }
            .mapTo(mutableSetOf()) { it.hash }
        val selected = current(owner, SYNC_ARTICLE_FULL_CONTENT_FIELD)
        if (selected == null) return if (hashes.isEmpty()) JsonNull else JsonPrimitive(hashes.single())
        if (selected == JsonNull) return JsonNull
        check(selected.jsonPrimitive.contentOrNull in hashes) { "REBASE_UNSAFE: Article winner has no matching owner reference" }
        return selected
    }
}
