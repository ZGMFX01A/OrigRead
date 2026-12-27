package me.ash.reader.llm.chat.data

import java.util.UUID
import javax.inject.Inject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.core.AndroidSyncAliasResolver
import me.ash.reader.infrastructure.sync.core.ReaderEntityKey
import me.ash.reader.infrastructure.sync.core.SyncApplyDeferredException
import me.ash.reader.infrastructure.sync.core.SyncFrozenSourceContext
import me.ash.reader.infrastructure.sync.core.SyncGenesisProjectionEntity
import me.ash.reader.infrastructure.sync.core.SyncLocalRecoverySnapshotRequiredException
import me.ash.reader.infrastructure.sync.core.SyncMutationType
import me.ash.reader.infrastructure.sync.core.SyncOperationCanonicalizer
import me.ash.reader.infrastructure.sync.core.SyncPagedProjectionEntity
import me.ash.reader.infrastructure.sync.core.SyncPagedSnapshotRecordKeys
import me.ash.reader.infrastructure.sync.core.SyncPagedSnapshotStore
import me.ash.reader.infrastructure.sync.core.SyncProjectionDeletion
import me.ash.reader.infrastructure.sync.core.SyncProjectionResume
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** Reader 外键随本次投影一起交给 Chat，不能在 Chat 写事务内回查 Reader。 */
internal data class LlmProjectionRecord(
    val subject: LlmProjectionSubject,
    val payload: JsonObject,
    private val articleIds: Map<String, String?>,
) {
    /** 旧消息和定位器允许文章缺失；实际附件关系则必须有可解析的文章。 */
    fun articleId(syncId: String?): String? = if (syncId.isNullOrBlank()) null else articleIds[syncId]

    /** 强关系不能把缺少的目标写成空文章。 */
    fun requireArticleId(syncId: String?): String = articleId(syncId)
        ?: throw SyncApplyDeferredException("Missing ${SyncEntityType.ARTICLE.wireName} mapping $syncId")
}

/** 在应用前核对跨库删除和本机代次，在写入时维护同步身份与真实父行。 */
internal class LlmProjectionIndex @Inject constructor(
    private val reader: AndroidDatabase,
    private val chat: LlmChatDatabase,
    private val rows: LlmCascadeRows,
) {
    private val readerDatabase get() = SyncFrozenSourceContext.database(reader)
    private val chatDatabase get() = SyncFrozenSourceContext.database(chat, "chat")

    @Inject lateinit var articles: LlmProjectionArticles

    /** 首装和待写记录不允许覆盖本机新代，已提交前缀仅认同源安装中真实提交的后继。 */
    suspend fun validateSnapshot(space: String, entity: SyncGenesisProjectionEntity, resume: SyncProjectionResume?) {
        val subject = LlmProjectionSubject.snapshot(space, entity)
        val local = ownerGeneration(subject) ?: return
        if (local <= entity.generation) return
        if (resume != null && committedSuccessor(resume, subject.copy(entityGeneration = local), entity)) return
        validateSnapshotOwner(subject, local)
    }

    /** Chat 后继可能领先 Reader 游标；旧记录可能因删除胜出而未写入，后继仍必须有真实的物化回执。 */
    private suspend fun committedSuccessor(
        resume: SyncProjectionResume,
        subject: LlmProjectionSubject,
        entity: SyncGenesisProjectionEntity,
    ): Boolean {
        val root = resume.manifest
        if (root.syncSpaceId != subject.syncSpaceId) return false
        val key = resume.successor(entity, subject.entityGeneration) ?: return false
        val journal = chatDatabase.syncApplyJournalDao()
        val previous = journal.find(receiptId(root.snapshotBundleId, root.rootHash, resume.recordKey))
        val older = subject.copy(entityGeneration = entity.generation)
        if (!previousHandled(previous, older)) return false
        val successor = journal.find(receiptId(root.snapshotBundleId, root.rootHash, key))
        return successor?.materialized == true && matches(successor, subject)
    }

    /** 有回执必须精确匹配；无回执只接受真实删除证据，不能用后继映射本身推断旧代已删除。 */
    private suspend fun previousHandled(receipt: LlmSyncApplyJournalEntity?, older: LlmProjectionSubject): Boolean {
        if (receipt != null) return matches(receipt, older)
        if (deletedInReader(older)) return true
        return older.operationType == SyncMutationType.RELATION_SET.name && deletedInChat(older)
    }

    /** 同一实体的旧收据会被后继重置，仍须按空间、类型、同步身份和代次精确匹配。 */
    private fun matches(receipt: LlmSyncApplyJournalEntity?, subject: LlmProjectionSubject): Boolean =
        receipt != null && receipt.syncSpaceId == subject.syncSpaceId && receipt.entityType == subject.entityType &&
            receipt.entitySyncId == subject.entitySyncId && receipt.entityGeneration == subject.entityGeneration &&
            receipt.operationJson == "{}"

    /** 回执键沿用已发布的三段身份，恢复校验和实际提交不得各自推导。 */
    private fun receiptId(bundle: String, root: String, key: String): String =
        "snapshot-paged:" + SyncOperationCanonicalizer.sha256Hex("$bundle\n$root\n$key")

    /** 回执只认当前 bundle、根摘要与记录键，不伪造签名操作。 */
    fun snapshotReceipt(page: SyncPagedProjectionEntity): LlmSyncApplyJournalEntity {
        val id = receiptId(page.bundleId, page.rootHash, page.recordKey)
        val entity = page.entity
        return LlmSyncApplyJournalEntity(
            operationId = id, syncSpaceId = page.space, entityType = entity.entityType,
            entitySyncId = entity.entitySyncId, entityGeneration = entity.generation, operationJson = "{}",
        )
    }

    /** 快照不能静默跳过本机独有的新代；必须在过滤旧删除前先向安装流程报告。 */
    private fun validateSnapshotOwner(subject: LlmProjectionSubject, generation: Long?) {
        if (generation != null && subject.entityGeneration < generation) {
            throw SyncLocalRecoverySnapshotRequiredException(
                "LOCAL_RECOVERY_REQUIRED: Snapshot ${subject.entityType}/${subject.entitySyncId} generation " +
                    "${subject.entityGeneration} is behind local generation $generation"
            )
        }
    }

    /** 本机映射在业务删除后仍保留，快照校验与关系换代都依赖这份记录。 */
    private suspend fun ownerGeneration(subject: LlmProjectionSubject): Long? =
        chatDatabase.syncIdentityMappingDao().findBySyncId(
            subject.syncSpaceId, subject.entityType, subject.entitySyncId,
        )?.generation

    /** 映射可能来自同一清单中先写入的新代，也可能是本地独有的数据；后者仍须先恢复。 */
    suspend fun validateSnapshotTombstone(deletion: SyncProjectionDeletion) {
        val existing = chatDatabase.syncIdentityMappingDao()
            .findBySyncId(deletion.space, deletion.type, deletion.id) ?: return
        if (!deletion.covers(existing.generation)) {
            throw SyncLocalRecoverySnapshotRequiredException(
                "LOCAL_RECOVERY_REQUIRED: Snapshot tombstone ${deletion.type}/${deletion.id} generation " +
                    "${deletion.generation} is behind local generation ${existing.generation}"
            )
        }
    }

    /** 两种快照与增量都要先判断删除，再登记正文引用、义务和完成回执。 */
    suspend fun deleted(subject: LlmProjectionSubject, snapshot: Boolean = false): Boolean {
        val relation = subject.operationType == SyncMutationType.RELATION_SET.name
        val owner = if (snapshot || relation) ownerGeneration(subject) else null
        if (snapshot) validateSnapshotOwner(subject, owner)
        if (deletedInReader(subject)) return true
        // 两种 Chat 删除均以已有映射为前提；新关系不必检索历史日记。
        if (!relation || owner == null) return false
        if (subject.entityGeneration < owner) return true
        return deletedInChat(subject)
    }

    /** 首次安装和断点预检都只采信同一空间、类型及身份下覆盖当前代次的 Reader 墓碑。 */
    private suspend fun deletedInReader(subject: LlmProjectionSubject): Boolean {
        val tombstone = readerDatabase.syncInboxDao().findTombstone(
            subject.syncSpaceId, subject.entityType, subject.entitySyncId,
        ) ?: return false
        return subject.entityGeneration <= tombstone.entityGeneration
    }

    /** 本机删除先查带实体索引的草稿；只有无法判定的历史关系才需要核对远端回执。 */
    private suspend fun deletedInChat(subject: LlmProjectionSubject): Boolean {
        val source = chatDatabase.syncIdentitySourceDao()
        val local = source.lastLocalDeletion(
            subject.syncSpaceId, subject.entityType, subject.entitySyncId,
        )
        if (local != null && subject.entityGeneration <= local) return true
        val receipt = source.journalDeletions(
            subject.syncSpaceId, subject.entityType, listOf(subject.entitySyncId),
        ).singleOrNull() ?: return false
        return subject.entityGeneration <= receipt.generation
    }

    /** 关系可指定组合本地主键，普通实体首次写入才分配 UUID；换代保留原主键。 */
    suspend fun ensureOwnerMapping(
        operation: LlmProjectionSubject,
        preferredLocalId: String? = null,
    ): SyncIdentityMappingEntity {
        val dao = chatDatabase.syncIdentityMappingDao()
        val existing =
            dao.findBySyncId(operation.syncSpaceId, operation.entityType, operation.entitySyncId)
        if (existing != null) {
            if (operation.entityGeneration < existing.generation) {
                throw SyncApplyDeferredException("Stale AI_HISTORY generation")
            }
            if (operation.entityGeneration > existing.generation) {
                val updated =
                    existing.copy(
                        generation = operation.entityGeneration,
                        updatedAt = System.currentTimeMillis(),
                    )
                dao.update(updated)
                return updated
            }
            return existing
        }
        val now = System.currentTimeMillis()
        return SyncIdentityMappingEntity(
            syncSpaceId = operation.syncSpaceId,
            entityType = operation.entityType,
            localId = preferredLocalId ?: UUID.randomUUID().toString(),
            syncId = operation.entitySyncId,
            generation = operation.entityGeneration,
            createdAt = now,
            updatedAt = now,
        ).also { dao.insert(it) }
    }

    /** 同库外键必须等父行落盘，不能仅凭身份映射提前写入。 */
    fun requireParent(space: String, type: SyncEntityType, syncId: String?): String =
        rows.requireLocalId(space, type, syncId)

    /** 历史定位器可以引用尚未恢复的工具；映射存在时沿用本地主键。 */
    suspend fun toolCallId(space: String, syncId: String?): String? {
        if (syncId.isNullOrBlank()) return null
        return chatDatabase.syncIdentityMappingDao()
            .findBySyncId(space, SyncEntityType.TOOL_CALL.wireName, syncId)?.localId
    }

    /** 在打开 Chat 事务前一次解析所有 Reader 引用，包括嵌套的 Evidence 定位器。 */
    suspend fun prepare(subject: LlmProjectionSubject, payload: JsonObject, page: SyncPagedProjectionEntity?): LlmProjectionRecord {
        val ids = buildSet<String> { collectArticleIds(payload) }
        val mappings = ids.associateWith { id -> articles.localId(subject.syncSpaceId, id, page) }
        return LlmProjectionRecord(subject, payload, mappings)
    }

    /** 只收集文章身份字段，不把用户文本里的本地 ID 当成引用。 */
    private fun MutableSet<String>.collectArticleIds(value: JsonElement) {
        when (value) {
            is JsonObject -> value.forEach { (key, child) ->
                if (key == "articleSyncId") (child as? JsonPrimitive)?.contentOrNull?.let { add(it) }
                collectArticleIds(child)
            }
            is JsonArray -> value.forEach { collectArticleIds(it) }
            else -> Unit
        }
    }
}

/** 文章属于 Reader。Chat 的消息代次和附件关系代次都不能代替目标文章的代次。 */
internal class LlmProjectionArticles @Inject constructor(
    private val reader: AndroidDatabase,
    private val aliases: AndroidSyncAliasResolver,
    private val pages: SyncPagedSnapshotStore,
) {
    private val database get() = SyncFrozenSourceContext.database(reader)

    /** 分页安装按本包的文章代次解析；旧包或历史附件没有文章记录时仍保留原有直接身份。 */
    suspend fun localId(space: String, id: String, page: SyncPagedProjectionEntity?): String? {
        val generation = page?.let { articleGeneration(it.bundleId, id) }
        val mapping = if (generation == null) historical(space, id)
            else aliases.resolveMapping(ReaderEntityKey(space, SyncEntityType.ARTICLE.wireName, id, generation))
        if (mapping == null) return null
        return mapping.localId.takeIf { belongsToSpace(mapping, id) }
    }

    /** 只从已准入包的 ARTICLE_STATE 实体索引取得存活代次，不读取正文、墓碑或历史字段版本。 */
    private fun articleGeneration(bundle: String, id: String): Long? {
        val filter = SyncPagedSnapshotStore.RecordFilter(
            bundleId = bundle, lane = "ARTICLE_STATE", kind = "ENTITY", entityType = "article", entitySyncId = id,
        )
        val input = SyncPagedSnapshotRecordKeys.Read(pages.database, filter)
        return SyncPagedSnapshotRecordKeys.read(input).maxOfOrNull { it.generation }
    }

    /** 历史载荷不含文章代次。只有别名图能唯一确定代次时才借用同代的物理身份。 */
    private suspend fun historical(space: String, id: String): SyncIdentityMappingEntity? {
        val type = SyncEntityType.ARTICLE.wireName
        database.syncIdentityMappingDao().findBySyncId(space, type, id)?.let { return it }
        val generation = database.syncInboxDao().aliasMembers(space, type, listOf(id))
            .map { it.generation }.distinct().singleOrNull() ?: return null
        return aliases.resolveMapping(ReaderEntityKey(space, type, id, generation))
    }

    /** 已清理原文的历史附件允许保留直接身份；借用别名行时必须验证真实文章所属账户。 */
    private fun belongsToSpace(mapping: SyncIdentityMappingEntity, requestedId: String): Boolean {
        val sql = """SELECT b.syncSpaceId FROM article a
            LEFT JOIN sync_local_space_binding b ON b.localAccountId=a.accountId WHERE a.id=?"""
        return database.openHelper.readableDatabase.query(sql, arrayOf(mapping.localId)).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) == mapping.syncSpaceId else mapping.syncId == requestedId
        }
    }
}
