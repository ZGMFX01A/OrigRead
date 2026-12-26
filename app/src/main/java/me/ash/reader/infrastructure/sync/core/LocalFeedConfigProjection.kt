package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** 配置身份使用逻辑 Feed ID，仓库按本机行存储。只有物化结果改变时才产生新的本机操作。 */
class LocalFeedConfigProjection @Inject constructor(
    private val database: AndroidDatabase,
    private val fields: SyncFieldStateRows,
    private val resolver: SyncPagedFieldResolver,
) {
    @Inject lateinit var rows: SyncSnapshotSqlRows

    internal data class Scope(
        val space: String, val feeds: Map<String, SyncIdentityMappingEntity>, val aliases: LocalAliases,
    )
    private data class Register(val identity: SyncIdentityMappingEntity, val payload: JsonObject)

    /** 单条编辑和按账户对账都在本次写入屏障内解析同代别名。 */
    internal suspend fun scope(space: String, feeds: Map<String, SyncIdentityMappingEntity>): Scope =
        Scope(space, feeds, database.syncInboxDao().localAliases(space, feeds.values.map { it.localKey() }))

    /** 对账只取当前代且仍存活的配置。超长规则值按字节分段，不让 CursorWindow 持有整个文档。 */
    internal suspend fun active(space: String, type: SyncEntityType): Map<SyncIdentityMappingEntity, JsonElement> {
        val field = ReaderProjectionFields.atomic(type.wireName)
        val sql = database.openHelper.writableDatabase
        return database.syncInboxDao().activeConfigVersions(space, type.wireName, field).associate { row ->
            val raw = row.value ?: rows.readRow(SyncSnapshotSqlRows.Row(sql, "sync_field_version", row.versionRow),
                listOf("valueJson")).getValue("valueJson").jsonPrimitive.content
            row.identity to Json.parseToJsonElement(raw)
        }
    }

    /** 投影只在多身份共享一行时联合裁决，不把其他逻辑配置的值或 token 写回本寄存器。 */
    internal suspend fun reconcile(scope: Scope, type: SyncEntityType, actual: Map<String, JsonObject>): ConfigEdits {
        val registers = active(scope.space, type).map { (mapping, value) ->
            Register(mapping, value.jsonObject)
        }.associateBy { it.identity.localId }
        val edits = MutableEdits()
        val components = scope.feeds.values.groupBy { scope.aliases.representative(it.localKey()) }
        for (targets in components.values) {
            val feed = targets.first()
            val owners = scope.aliases.members(feed).mapNotNull(registers::get).filter { matchesParent(it, feed) }
            val expected = winner(type, owners)?.let { LocalConfigValues.projected(type, it) }
            val present = targets.filter { it.localId in actual }
            if (present.isEmpty() && expected != null) owners.mapTo(edits.removed) { it.identity.localId }
            for (target in present) {
                val value = actual.getValue(target.localId)
                if (value != expected) edits.update(target, value, target.syncId !in registers)
            }
        }
        return ConfigEdits(type, edits.changed, edits.removed, edits.created)
    }

    /** 同一组件只有所有物理槽均缺席才删除逻辑身份；一个空槽不能抹掉另一槽的有效配置。 */
    private class MutableEdits {
        val changed = linkedMapOf<String, JsonElement>()
        val removed = linkedSetOf<String>()
        val created = linkedSetOf<String>()

        /** 变化值保留本机选择的父身份，只有新映射需要复活检查。 */
        fun update(feed: SyncIdentityMappingEntity, value: JsonObject, isNew: Boolean) {
            changed[feed.syncId] = LocalConfigValues.attached(feed, value)
            if (isNew) created.add(feed.syncId)
        }
    }

    /** 旧格式缺代次仅可命中直接零代父映射，与 ReaderIdentityRows 的父引用规则一致。 */
    private fun matchesParent(register: Register, feed: SyncIdentityMappingEntity): Boolean {
        val payload = register.payload
        check(payload.getValue("feedSyncId").jsonPrimitive.content == register.identity.localId) {
            "CONFIG mapping does not match Feed identity"
        }
        val generation = payload["feedGeneration"].readerGeneration("feedGeneration")
        return if (generation == null) feed.generation == 0L && feed.syncId == register.identity.localId
            else generation == feed.generation
    }

    /** 单次编辑只检查目标 Feed 的配置身份。显式清空共享槽位时同步删除同代存活配置。 */
    internal suspend fun edit(scope: Scope, delta: ConfigDelta): ConfigEdits {
        val (type, before, after) = delta
        val changes = after.filter { (id, value) -> before[id] != value }.map { (id, value) ->
            val feed = scope.feeds.getValue(id)
            feed.syncId to LocalConfigValues.attached(feed, value.jsonObject)
        }.toMap()
        val removed = linkedSetOf<String>()
        for (id in before.keys - after.keys) {
            val feed = scope.feeds.getValue(id)
            val members = scope.aliases.members(feed)
            if (members.size == 1) removed.add(feed.syncId)
            else removed.addAll(activeMembers(feed, type, members))
        }
        return ConfigEdits(type, changes, removed, changes.keys)
    }

    /** 没有现存寄存器时仍须像单身份删除一样发布物理配置的删除。 */
    private suspend fun activeMembers(
        feed: SyncIdentityMappingEntity, type: SyncEntityType, members: Set<String>,
    ): Set<String> {
        val field = ReaderProjectionFields.atomic(type.wireName)
        val inbox = database.syncInboxDao()
        return members.chunked(LOCAL_MUTATION_KEYS).flatMap { inbox.mappedRows(feed.syncSpaceId, type.wireName, it) }
            .mapNotNull { row ->
                val owner = row.identity
                if (row.deletedGeneration != null && row.deletedGeneration >= owner.generation) return@mapNotNull null
                val current = fields.find(SyncFieldStateRows.Field(feed.syncSpaceId, type.wireName, owner.syncId, field))
                if (current?.entityGeneration != owner.generation) return@mapNotNull null
                val content = Json.parseToJsonElement(current.valueJson).jsonObject
                owner.localId.takeIf { matchesParent(Register(owner, content), feed) }
            }.toSet().ifEmpty { setOf(feed.syncId) }
    }

    /** 与增量投影使用同一批候选及因果裁决规则，不能按映射遍历顺序挑选。 */
    private fun winner(type: SyncEntityType, owners: List<Register>): JsonObject? {
        if (owners.size < 2) return owners.singleOrNull()?.payload
        val field = ReaderProjectionFields.atomic(type.wireName)
        val scopes = owners.map { (owner, _) ->
            ReaderEntityKey(owner.syncSpaceId, type.wireName, owner.syncId, owner.generation).candidates(field)
        }
        val selected = resolver.resolveRecords(field, { scopes.asSequence().flatMap(fields::candidates) })
        return Json.parseToJsonElement(selected.value.getValue("valueJson").jsonPrimitive.content).jsonObject
    }
}
