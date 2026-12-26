package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncCanonicalIdentity
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** 只在 Reader 当前小批事务内复用映射和归属；不读取现有文章正文。 */
class SyncPagedArticleRestore @Inject constructor(
    private val database: AndroidDatabase,
    private val identities: SyncPagedEntityIdentity,
) {
    data class Target(val accountId: Int, val space: String, val now: Long)
    private data class FeedKey(val id: String, val generation: Long)
    private class Input(val value: JsonObject) {
        val id = value.getValue("entitySyncId").jsonPrimitive.content
        val fields = value.getValue("fields").jsonObject
        val feed = FeedKey(text("feedSyncId"), fields.getValue("feedGeneration").jsonPrimitive.long)

        fun text(name: String) = fields.getValue(name).jsonPrimitive.content
        fun optional(name: String) = fields[name]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
        /** 阅读状态按业务表的整数布尔列绑定。 */
        fun flag(name: String) = if (fields.getValue(name).jsonPrimitive.boolean) 1 else 0
    }
    private data class Row(val input: Input, val feedId: String, val articleId: String)

    /** 先核对父代次及业务归属，按输入顺序决定每个身份对应的本地行，再写共享列。 */
    suspend fun restore(target: Target, batch: List<SyncSnapshotRecord>) {
        SyncSnapshotCancellation.checkpoint()
        val inputs = batch.map { Input(it.value) }
        val parents = resolveFeeds(target, inputs)
        val rows = resolveArticles(target, inputs, parents)
        val existing = ownedIds(target.accountId, "article", rows.map { it.articleId }.distinct()).toMutableSet()
        for (row in rows) {
            SyncSnapshotCancellation.checkpoint()
            // 同批的别名或下一代可能复用刚插入的行，之后只能更新共享字段。
            write(target.accountId, row, insert = existing.add(row.articleId))
        }
    }

    /** 只按同代直接映射命中；缺失或异代时仍按正式别名图寻找同代 Feed。 */
    private suspend fun resolveFeeds(target: Target, inputs: List<Input>): Map<FeedKey, SyncIdentityMappingEntity> {
        val feeds = inputs.associateBy { it.feed }
        val ids = feeds.keys.map { it.id }.distinct()
        val known = database.syncInboxDao().mappedAliases(target.space, "feed", ids).associateBy { it.syncId }
        val parents = feeds.mapValues { (key, input) ->
            SyncSnapshotCancellation.checkpoint()
            known[key.id]?.takeIf { it.generation == key.generation }
                ?: identities.parent(SyncPagedEntityIdentity.Parent(target.space, input.fields, "feed"))
        }
        val localIds = parents.values.map { it.localId }.distinct()
        if (ownedIds(target.accountId, "feed", localIds).size != localIds.size) {
            throw SnapshotDependencyMissingError("Snapshot article has no materialized Feed")
        }
        return parents
    }

    /** 有别名的 ID 按原顺序即时落库，保证后续成员能看到前面的映射；独立 ID 才合并写入。 */
    private suspend fun resolveArticles(
        target: Target,
        inputs: List<Input>,
        parents: Map<FeedKey, SyncIdentityMappingEntity>,
    ): List<Row> {
        val ids = inputs.map { it.id }.distinct()
        val inbox = database.syncInboxDao()
        val aliased = database.articleAliasIds(target.space, ids)
        val known = inbox.mappedAliases(target.space, "article", ids).associateBy { it.syncId }
        val pending = mutableMapOf<String, SyncIdentityMappingEntity>()
        val rows = inputs.map { input ->
            SyncSnapshotCancellation.checkpoint()
            val parent = parents.getValue(input.feed)
            val existing = pending[input.id] ?: known[input.id]
            val candidate = if (existing == null) SyncCanonicalIdentity.articleCandidateKey(parent.canonicalKey, input.text("url")) else null
            val options = SyncPagedEntityIdentity.Options(target.space, input.value, target.now, canonicalKey = candidate)
            val mapping = if (input.id in aliased) identities.materialize(options)
                else identities.direct(options, existing).also { pending[input.id] = it }
            Row(input, parent.localId, mapping.localId)
        }
        val (updates, inserts) = pending.values.partition { it.syncId in known }
        if (inserts.isNotEmpty()) inbox.insertLocalMappings(inserts)
        if (updates.isNotEmpty()) database.syncIdentityMappingDao().updateAll(updates)
        return rows
    }

    /** 仅查本地主键与账户，不能用账户过滤把跨账户冲突误判为新文章。 */
    private fun ownedIds(account: Int, table: String, ids: List<String>): Set<String> {
        val placeholders = ids.joinToString(",") { "?" }
        val sql = "SELECT id,accountId FROM $table WHERE id IN ($placeholders)"
        return database.openHelper.writableDatabase.query(sql, ids.toTypedArray()).use { cursor ->
            buildSet {
                while (cursor.moveToNext()) {
                    check(cursor.getInt(1) == account) { "Snapshot entity belongs to another account" }
                    add(cursor.getString(0))
                }
            }
        }
    }

    /** 新建与更新绑定相同的共享字段，保留设备私有的 updateAt 和 fullContent。 */
    private fun write(account: Int, row: Row, insert: Boolean) {
        val input = row.input
        val sql = if (insert) """INSERT INTO article(date,title,author,rawDescription,shortDescription,img,
            link,feedId,isUnread,isStarred,isReadLater,id,accountId) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)"""
        else """UPDATE article SET date=?,title=?,author=?,rawDescription=?,shortDescription=?,img=?,link=?,feedId=?,
            isUnread=?,isStarred=?,isReadLater=? WHERE id=? AND accountId=?"""
        database.openHelper.writableDatabase.execSQL(sql, arrayOf(input.fields.getValue("publishedAt").jsonPrimitive.long,
            input.text("title"), input.optional("author"), input.text("contentHtml"), input.text("description"),
            input.optional("imageUrl"), input.text("url"), row.feedId, input.flag("isUnread"), input.flag("isStarred"),
            input.flag("isReadLater"), row.articleId, account))
    }
}
