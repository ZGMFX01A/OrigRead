package me.ash.reader.infrastructure.sync.core

import java.util.UUID
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.model.feed.SourceType
import me.ash.reader.domain.model.group.Group
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncCanonicalIdentity
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** 分组、订阅与关系写入共用本机身份，普通编辑不刷新初次绑定的候选键。 */
internal class ReaderSubscriptionProjection(
    private val database: AndroidDatabase,
    private val registers: ReaderFieldRegisters,
    private val identities: ReaderIdentityRows,
) {
    /** 已存在的组只更新名称，只有 UPSERT 可以在缺行时建组。 */
    suspend fun group(operation: SyncOperationEntity, target: ReaderIdentityRows.Target) {
        val changes = operation.readerFields()
        require(changes.keys == setOf("name")) { "Group payload requires only the name field" }
        require(changes.getValue("name").jsonPrimitive.isString) { "Group name must be a string" }
        val existing = groupRow(target)
        requireExisting(operation, existing != null)
        val patch = registers.merge(operation, changes) { existing?.let { JsonPrimitive(it.name) } }
        val name = groupName(patch)
        if (existing != null) {
            database.groupDao().update(existing.copy(name = name))
            return
        }
        val id = target.mapping?.localId ?: UUID.randomUUID().toString()
        database.groupDao().insertAll(listOf(Group(id, name, target.account)))
        if (target.mapping == null) identities.insert(patch.entity, id)
    }

    /** 普通订阅更新和 RELATION_SET 均先定位旧父关系，再整体裁决。 */
    suspend fun feed(operation: SyncOperationEntity, target: ReaderIdentityRows.Target) {
        val changes = operation.readerFields()
        val existing = feedRow(target)
        requireExisting(operation, existing != null)
        requireFeedFields(changes)
        val oldGroup = existing?.takeIf { "groupSyncId" in changes }?.let {
            database.syncIdentityMappingDao().findByLocalId(operation.syncSpaceId, "group", it.groupId)
        }
        val patch = registers.merge(operation, changes) { field -> existing?.let { baseline(it, field, oldGroup) } }
        project(target, existing, patch)
    }

    /** 撤销不重建订阅或分组，按原来的字段转换写回合法替代值。 */
    suspend fun restore(target: ReaderIdentityRows.Target, patch: ReaderPatch) {
        if (patch.entity.type == "group") {
            val group = groupRow(target) ?: throw SyncRebaseUnsafeException("REBASE_UNSAFE: missing Group row")
            database.groupDao().update(group.copy(name = groupName(patch)))
            return
        }
        if ("groupGeneration" in patch.values) return
        requireFeedFields(patch.values)
        val feed = feedRow(target) ?: throw SyncRebaseUnsafeException("REBASE_UNSAFE: missing Feed row")
        project(target, feed, patch)
    }

    /** 仅旧版新建载荷完全没有组引用时才需要本地默认组。 */
    private suspend fun groupId(account: Int, existing: Feed?, patch: ReaderPatch): String? {
        if ("groupSyncId" in patch.values) {
            return identities.group(patch.entity.space, registers.parent(patch, "group"), account) ?: existing?.groupId
        }
        return existing?.groupId ?: database.groupDao().queryAll(account).firstOrNull()?.id
            ?: throw SyncApplyDeferredException("No local group available to attach feed")
    }

    /** 先解析胜出组再决定能否插入，编辑已绑定订阅时不改历史候选键。 */
    private suspend fun project(target: ReaderIdentityRows.Target, existing: Feed?, patch: ReaderPatch) {
        val group = groupId(target.account, existing, patch) ?: return
        if (existing != null) {
            val updated = update(existing, group, patch)
            if (updated != existing) database.feedDao().updateAll(listOf(updated))
            return
        }
        if ("sourceType" !in patch.values) throw SyncApplyDeferredException("Missing Feed sourceType")
        val id = target.mapping?.localId ?: "${target.account}$${UUID.randomUUID()}"
        val initial = Feed(id = id, name = "Feed", url = "about:blank", groupId = group, accountId = target.account)
        val created = update(initial, group, patch)
        database.feedDao().insertAll(listOf(created))
        if (target.mapping == null) {
            identities.insert(patch.entity, id, SyncCanonicalIdentity.feedCandidateKey(created.sourceType, created.url))
        }
    }

    /** 业务表只反映最终胜者，显式清空的图标与缺失字段含义不同。 */
    private fun update(previous: Feed, group: String, patch: ReaderPatch): Feed = previous.copy(
        name = patch.text("name")?.takeIf(String::isNotBlank) ?: previous.name,
        url = patch.text("url")?.takeIf(String::isNotBlank) ?: previous.url,
        icon = patch.values["icon"].feedIcon(previous.icon),
        groupId = group,
        sourceType = patch.text("sourceType")?.let(::sourceType) ?: previous.sourceType,
        isNotification = patch.flag("isNotification") ?: previous.isNotification,
        isFullContent = patch.flag("isFullContent") ?: previous.isFullContent,
        isBrowser = patch.flag("isBrowser") ?: previous.isBrowser,
    )

    /** 旧关系基线同时保存原组身份和代次。 */
    private fun baseline(feed: Feed, field: String, group: SyncIdentityMappingEntity?): JsonElement? = when (field) {
        "name" -> JsonPrimitive(feed.name)
        "url" -> JsonPrimitive(feed.url)
        "icon" -> JsonPrimitive(feed.icon)
        "sourceType" -> JsonPrimitive(feed.sourceType.name.lowercase())
        "isNotification" -> JsonPrimitive(feed.isNotification)
        "isFullContent" -> JsonPrimitive(feed.isFullContent)
        "isBrowser" -> JsonPrimitive(feed.isBrowser)
        "groupSyncId" -> group?.let { JsonPrimitive(it.syncId) }
        "groupGeneration" -> group?.let { JsonPrimitive(it.generation) }
        else -> error("Unknown Feed field $field")
    }

    /** 不支持的字段或孤立代次不能写成已成功应用。 */
    private fun requireFeedFields(changes: Map<String, JsonElement>) {
        val unknown = changes.keys.firstOrNull { it !in FEED_FIELDS }
        if (unknown != null) throw SyncApplyDeferredException("Feed field projection unavailable: $unknown")
        if ("groupGeneration" in changes && "groupSyncId" !in changes) {
            throw SyncApplyDeferredException("Feed groupGeneration requires groupSyncId")
        }
        changes["icon"].feedIcon(null)
    }

    private fun sourceType(value: String): SourceType =
        readerSourceType(value)
            ?: throw SyncApplyDeferredException("Unsupported Feed sourceType: $value")

    private fun groupName(patch: ReaderPatch): String =
        requireNotNull(patch.values["name"]?.jsonPrimitive?.takeIf { it.isString }?.content) { "Invalid group name" }

    /** 非创建类更新要等到原始实体到达。 */
    private fun requireExisting(operation: SyncOperationEntity, exists: Boolean) {
        if (!exists && operation.operationType != SyncMutationType.UPSERT.name) {
            throw SyncApplyDeferredException("Missing ${operation.entityType} row for update")
        }
    }

    /** 身份映射不能将远端改名写入其他账号。 */
    private suspend fun groupRow(target: ReaderIdentityRows.Target): Group? {
        val group = target.mapping?.let { database.groupDao().queryById(it.localId) } ?: return null
        check(group.accountId == target.account) { "Group belongs to another account" }
        return group
    }

    /** 关系和普通更新使用相同的账号隔离。 */
    private suspend fun feedRow(target: ReaderIdentityRows.Target): Feed? {
        val feed = target.mapping?.let { database.feedDao().queryById(it.localId) } ?: return null
        check(feed.accountId == target.account) { "Feed belongs to another account" }
        return feed
    }

    private companion object {
        /** Feed 可投影的协议字段，旧版名称在载荷边界归一。 */
        val FEED_FIELDS = setOf("name", "url", "icon", "sourceType", "isNotification", "isFullContent", "isBrowser",
            "groupSyncId", "groupGeneration")
    }
}

/** 枚举只在物化业务行时解释首尾空格与大小写，原始签名字段仍按原文保存。 */
internal fun readerSourceType(wire: String): SourceType? =
    SourceType.entries.firstOrNull { it.name.equals(wire.trim(), ignoreCase = true) }
