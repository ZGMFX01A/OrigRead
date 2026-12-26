package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncCanonicalIdentity

/** 安装 Reader 订阅层级；文章业务行由批次安装器写入，附件在事务外物化。 */
class SyncPagedReaderRestore @Inject constructor(
    private val database: AndroidDatabase,
    private val identities: SyncPagedEntityIdentity,
    private val applier: AndroidSyncBusinessApplier,
) {
    data class Options(val accountId: Int, val space: String, val value: JsonObject, val now: Long)

    /** 父实体由外层按 group/feed/article 顺序安装。 */
    suspend fun materialize(options: Options) {
        when (options.value.getValue("entityType").jsonPrimitive.content) {
            "group" -> group(options)
            "feed" -> feed(options)
            else -> error("SNAPSHOT_CORRUPTED: unsupported Reader entity")
        }
    }

    /** Group 没有设备私有字段，保留本地身份后覆盖共享名称。 */
    private suspend fun group(options: Options) {
        val fields = options.value.getValue("fields").jsonObject
        val mapping = identities.materialize(SyncPagedEntityIdentity.Options(options.space, options.value, options.now))
        checkAccount(options, "group", mapping.localId)
        val sql = database.openHelper.writableDatabase
        sql.execSQL("INSERT OR IGNORE INTO \"group\"(id,name,accountId) VALUES(?,?,?)",
            arrayOf(mapping.localId, text(fields, "name"), options.accountId))
        sql.execSQL("UPDATE \"group\" SET name=? WHERE id=? AND accountId=?",
            arrayOf(text(fields, "name"), mapping.localId, options.accountId))
    }

    /** Feed 的父代次和 URL 共同决定 canonical 身份，设备本地抓取状态不被覆盖。 */
    private suspend fun feed(options: Options) {
        val fields = options.value.getValue("fields").jsonObject
        val parent = identities.parent(SyncPagedEntityIdentity.Parent(options.space, fields, "group"))
        val sourceType = readerSourceType(text(fields, "sourceType"))
            ?: throw SnapshotCorruptedError("Unsupported Feed sourceType")
        val mapping = identities.materialize(SyncPagedEntityIdentity.Options(options.space, options.value, options.now,
            canonicalKey = SyncCanonicalIdentity.feedCandidateKey(sourceType, text(fields, "url"))))
        checkAccount(options, "feed", mapping.localId)
        val sql = database.openHelper.writableDatabase
        sql.execSQL("""INSERT OR IGNORE INTO feed(id,name,url,groupId,accountId,isNotification,isFullContent,isBrowser,sourceType)
            VALUES(?,?,?,?,?,?,?,?,?)""", arrayOf(mapping.localId, text(fields, "name"), text(fields, "url"),
            parent.localId, options.accountId, bool(fields, "isNotification"), bool(fields, "isFullContent"), bool(fields, "isBrowser"), sourceType.name))
        sql.execSQL("UPDATE feed SET name=?,url=?,groupId=?,icon=?,isNotification=?,isFullContent=?,isBrowser=?,sourceType=? WHERE id=? AND accountId=?",
            arrayOf(text(fields, "name"), text(fields, "url"), parent.localId, nullableText(fields, "icon"),
                bool(fields, "isNotification"), bool(fields, "isFullContent"), bool(fields, "isBrowser"), sourceType.name, mapping.localId, options.accountId))
    }

    /** 只依据别名及因果裁决后的正文哈希决定是否需要文件阶段。 */
    internal fun attachmentHash(value: JsonObject): String? = nullableText(value.getValue("fields").jsonObject, "fullContentHash")

    /** 文章大正文属于文件阶段，禁止继承 Reader 写事务。 */
    suspend fun materializeAttachment(options: Options, root: SyncPagedEntityIdentity.ArticleRoot? = null) {
        check(!database.inTransaction()) { "Snapshot article attachment cannot inherit Reader transaction" }
        val hash = attachmentHash(options.value) ?: return
        val id = options.value.getValue("entitySyncId").jsonPrimitive.content
        // 分页实体事务已经结束；从确认当前身份、驱逐状态到写缓存必须与本机清理串行。
        database.syncProjectionMutex.withLock {
            val generation = options.value.getValue("generation").jsonPrimitive.long
            val mapping = identities.attachment(ReaderEntityKey(options.space, "article", id, generation), root)
                ?: return@withLock
            applier.materializeSnapshotArticleFullContent(AndroidSyncBusinessApplier.ArticleAttachment(
                syncSpaceId = options.space, entitySyncId = mapping.syncId, generation = mapping.generation,
                localAccountId = options.accountId, localArticleId = mapping.localId, hash = hash,
            ))
        }
    }

    /** 只读取 accountId 校验归属，不读取可能超过 CursorWindow 的正文。 */
    private fun checkAccount(options: Options, table: String, id: String) {
        database.openHelper.writableDatabase.query("SELECT accountId FROM \"$table\" WHERE id=?", arrayOf(id)).use {
            check(!it.moveToFirst() || it.getInt(0) == options.accountId) { "Snapshot entity belongs to another account" }
        }
    }

    private fun text(fields: JsonObject, name: String): String = fields.getValue(name).jsonPrimitive.content
    private fun nullableText(fields: JsonObject, name: String): String? = fields[name]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
    private fun bool(fields: JsonObject, name: String): Int = if (fields.getValue(name).jsonPrimitive.boolean) 1 else 0
}
