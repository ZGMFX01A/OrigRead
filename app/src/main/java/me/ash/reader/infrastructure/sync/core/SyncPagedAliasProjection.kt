package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 多个逻辑身份共享业务行时，按全部因果候选物化，不能由实体安装顺序决定值。 */
class SyncPagedAliasProjection @Inject constructor(
    private val store: SyncPagedSnapshotStore,
    private val aliases: AndroidSyncAliasResolver,
    private val index: SyncSnapshotFieldIndex,
) {
    data class Options(val space: String, val bundle: String, val record: SyncSnapshotRecord) {
        constructor(manifest: SyncPagedSnapshotManifest, record: SyncSnapshotRecord) : this(manifest.syncSpaceId, manifest.snapshotBundleId, record)
    }

    /** 投影器仅供本次安装的有序文章流使用，不跨根或调用缓存别名及字段。 */
    internal fun articles(
        manifest: SyncPagedSnapshotManifest,
        database: AndroidDatabase,
    ): suspend (SyncSnapshotRecord) -> SyncSnapshotRecord {
        val window = SyncPagedArticleWindow(store, database, manifest)
        val filter = SyncPagedSnapshotStore.RecordFilter(manifest.snapshotBundleId, SyncReplicationLane.ARTICLE_STATE.wireName,
            kind = "FIELD_VERSION", entityType = "article")
        return { record ->
            val rows = window.independent(record.key)
            if (rows == null) project(Options(manifest, record))
            else projectSingle(record, index.winners(filter, rows), "article")
        }
    }

    /** 只读取当前别名组件及字段；独立身份、原始候选和 token 不发生改写。 */
    suspend fun project(options: Options): SyncSnapshotRecord {
        val value = options.record.value
        val type = value.getValue("entityType").jsonPrimitive.content
        val id = value.getValue("entitySyncId").jsonPrimitive.content
        val generation = value.getValue("generation").jsonPrimitive.long
        val members = aliases.componentMembers(ReaderEntityKey(options.space, type, id, generation))
        val filter = SyncPagedSnapshotStore.RecordFilter(options.bundle,
            SyncSnapshotRecordLane.entityLane(type), entityType = type, generation = generation)
        if (members.size == 1 && id in members) {
            return projectSingle(options.record, index.winners(filter.copy(kind = "FIELD_VERSION", entitySyncId = id)), type)
        }
        val fields = linkedMapOf<String, kotlinx.serialization.json.JsonElement>()
        for (member in members.sorted()) {
            val entity = store.records(filter.copy(kind = "ENTITY", entitySyncId = member)).firstOrNull()
            if (entity != null) fields.putAll(entity.value.getValue("fields").jsonObject)
        }
        for (name in fields.keys.toList()) {
            val winner = index.aliasWinner(filter, members, name) ?: continue
            fields[name] = Json.parseToJsonElement(winner.value.getValue("valueJson").jsonPrimitive.content)
        }
        return options.record.copy(value = JsonObject(value + ("fields" to JsonObject(fields))))
    }

    /** 文件阶段只重算正文寄存器；别名组件缺少正文版本时仍沿用实体阶段的相同合并顺序。 */
    suspend fun articleAttachment(options: Options): SyncSnapshotRecord {
        val value = options.record.value
        val id = value.getValue("entitySyncId").jsonPrimitive.content
        val generation = value.getValue("generation").jsonPrimitive.long
        val members = aliases.componentMembers(ReaderEntityKey(options.space, "article", id, generation))
        if (members.size != 1 || id !in members) return project(options)
        val filter = SyncPagedSnapshotStore.RecordFilter(options.bundle, SyncReplicationLane.ARTICLE_STATE.wireName,
            entityType = "article", generation = generation)
        val winner = index.aliasWinner(filter, members, "fullContentHash") ?: return options.record
        val hash = Json.parseToJsonElement(winner.value.getValue("valueJson").jsonPrimitive.content)
        val fields = JsonObject(value.getValue("fields").jsonObject + ("fullContentHash" to hash))
        return options.record.copy(value = JsonObject(value + ("fields" to fields)))
    }

    /** 独立身份批读同一实体的所有胜者，仍逐字段核对业务投影，不直接相信实体内的初始值。 */
    private fun projectSingle(record: SyncSnapshotRecord, winners: Sequence<SyncSnapshotRecord>, type: String): SyncSnapshotRecord {
        val fields = record.value.getValue("fields").jsonObject.toMutableMap()
        val remaining = fields.keys.toMutableSet()
        for (winner in winners) {
            val field = winner.value.getValue("fieldId").jsonPrimitive.content
            val name = if (type == "article" && field == SYNC_ARTICLE_FULL_CONTENT_FIELD) "fullContentHash" else field
            if (!remaining.remove(name) && !(type == "article" && field == SYNC_ARTICLE_FULL_CONTENT_FIELD)) continue
            fields[name] = Json.parseToJsonElement(winner.value.getValue("valueJson").jsonPrimitive.content)
        }
        check(remaining.all { type == "article" && it == "fullContentHash" }) { "SNAPSHOT_CORRUPTED: field has no causally maximal candidate" }
        return record.copy(value = JsonObject(record.value + ("fields" to JsonObject(fields))))
    }
}
