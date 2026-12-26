package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 已发布 V1 包可能早于凭据隔离，也可能含有合并时保留的远端历史。只检查本次导出的实体和候选。 */
internal object LegacyConfigExport {
    /** 旧字典仅保存版本 token，实际值在实体内；列表则独立保存每个候选的 valueJson。 */
    fun checkShard(row: SyncSnapshotShardEntity) {
        if (row.replicationLaneId !in SyncConfigExport.CONFIG_LANES) return
        val owners = entities(row.entityStateJson).groupBy({ it.first }, { it.second })
        if (row.fieldVersionStateJson.isBlank()) return
        val versions = SyncConfigExport.parse(row.fieldVersionStateJson)
        if (versions is JsonObject) return
        for (item in versions.jsonArray) {
            val version = item.jsonObject
            val type = version["entityType"]?.jsonPrimitive?.contentOrNull ?: owner(owners, version)
            SyncConfigExport.checkCandidate(type, version.getValue("fieldId").jsonPrimitive.content,
                version.getValue("valueJson").jsonPrimitive.content)
        }
    }

    /** 早期字段没有类型。只允许从同片同 ID 唯一确定，不能把订阅源猜成分组而漏检 URL。 */
    private fun owner(owners: Map<String, List<String>>, version: JsonObject): String {
        val id = version.getValue("entitySyncId").jsonPrimitive.content
        return checkNotNull(owners[id]?.distinct()?.singleOrNull()) { "CONFIG_INVALID: ambiguous legacy field owner" }
    }

    /** 兼容原生 groups/feeds、旧过滤规则和恢复合并后的通用实体数组。 */
    private fun entities(raw: String): Sequence<Pair<String, String>> = sequence {
        if (raw.isBlank()) return@sequence
        val state = SyncConfigExport.parse(raw)
        if (state is JsonObject) {
            yieldAll(library(state["groups"], "group"))
            yieldAll(library(state["feeds"], "feed"))
            for ((index, entry) in state["rules"]?.jsonArray.orEmpty().withIndex()) {
                SyncConfigExport.requireExportable("filter_rule", entry)
                val id = entry.jsonObject["id"]?.jsonPrimitive?.contentOrNull ?: "legacy-filter-rule-$index"
                yield(id to "filter_rule")
            }
        }
        val generic = if (state is JsonArray) state else state.jsonObject["entities"]?.jsonArray.orEmpty()
        for (item in generic) {
            val entity = item.jsonObject
            val type = entity.getValue("entityType").jsonPrimitive.content
            SyncConfigExport.requireExportable(type, entity.getValue("fields"))
            yield(entity.getValue("entitySyncId").jsonPrimitive.content to type)
        }
    }

    /** 原生订阅库使用 syncId，行本身就是字段集合。 */
    private fun library(rows: JsonElement?, type: String) = rows?.jsonArray.orEmpty().asSequence().map { row ->
        SyncConfigExport.requireExportable(type, row)
        row.jsonObject.getValue("syncId").jsonPrimitive.content to type
    }
}
