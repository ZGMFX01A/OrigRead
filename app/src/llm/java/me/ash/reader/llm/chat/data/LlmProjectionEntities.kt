package me.ash.reader.llm.chat.data

import javax.inject.Inject
import kotlin.enums.enumEntries
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import me.ash.reader.infrastructure.sync.core.SyncApplyDeferredException
import me.ash.reader.infrastructure.sync.core.SyncFrozenSourceContext
import me.ash.reader.infrastructure.sync.core.SyncMutationType
import me.ash.reader.infrastructure.sync.identity.SyncCanonicalIdentity
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.llm.runtime.LlmContextType
import me.ash.reader.llm.runtime.LlmExecutionTask
import me.ash.reader.llm.search.WebSearchRequestStatus

/** 快照与增量共用实体和关系写端；事务及回执由调用方统一控制。 */
internal class LlmProjectionEntities @Inject constructor(
    private val chat: LlmChatDatabase,
    private val index: LlmProjectionIndex,
    private val smallFieldUpdate: LlmSmallFieldUpdate,
) {
    private val chatDatabase get() = SyncFrozenSourceContext.database(chat, "chat")

    /** 只认领存在真实写端的类型，避免扩展宣称支持但无法落库。 */
    private val writers: Map<String, suspend (LlmProjectionRecord) -> Unit> = mapOf(
        SyncEntityType.CONVERSATION.wireName to ::applyConversation,
        SyncEntityType.CONVERSATION_ARTICLE.wireName to ::applyConversationArticle,
        SyncEntityType.MESSAGE.wireName to ::applyMessage,
        SyncEntityType.TOOL_CALL.wireName to ::applyToolCall,
        SyncEntityType.CONTEXT_REF.wireName to ::applyContextRef,
        SyncEntityType.EVIDENCE_BLOCK.wireName to ::applyEvidenceBlock,
        SyncEntityType.CITATION_REF.wireName to ::applyCitationRef,
        SyncEntityType.CITATION_ANNOTATION.wireName to ::applyCitationAnnotation,
        SyncEntityType.CITATION_ANNOTATION_REF.wireName to ::applyCitationAnnotationRef,
    )

    fun owns(type: String): Boolean = type in writers

    /** 仅在已打开的 Chat 事务中调用，关系写入和身份更新同成同败。 */
    suspend fun write(record: LlmProjectionRecord) {
        val writer = writers[record.subject.entityType]
            ?: throw SyncApplyDeferredException("Unsupported AI_HISTORY Snapshot entity")
        writer(record)
    }

    /** 会话字段增量不覆盖历史正文；完整状态按本机主键更新或插入。 */
    private suspend fun applyConversation(record: LlmProjectionRecord) {
        val (operation, payload) = record
        val localId = index.ensureOwnerMapping(operation).localId
        val dao = chatDatabase.chatDao()
        if (operation.operationType == SyncMutationType.FIELD_SET.name) {
            smallFieldUpdate.apply(LlmSmallFieldUpdate.Options("conversation", localId, payload))
            return
        }
        operation.requireStateMutation()
        val incoming = LlmConversationEntity(
            id = localId,
            title = payload.string("title") ?: "New chat",
            providerId = payload.string("providerId"),
            model = payload.string("model"),
            skillId = payload.string("skillId"),
            articleId = record.articleId(payload.string("articleSyncId")),
            articleTitle = payload.string("articleTitle"),
            articleLink = payload.string("articleLink"),
            createdAt = payload.long("createdAt") ?: System.currentTimeMillis(),
            updatedAt = payload.long("updatedAt") ?: System.currentTimeMillis(),
        )
        if (!snapshotRowExists("llm_conversations", localId)) {
            dao.insertConversation(incoming)
        } else {
            dao.updateConversation(incoming)
        }
    }

    /** 小字段只更新历史可见性；完整消息同时恢复模型、搜索与统计信息。 */
    private suspend fun applyMessage(record: LlmProjectionRecord) {
        val (operation, payload) = record
        val localId = index.ensureOwnerMapping(operation).localId
        val dao = chatDatabase.chatDao()
        if (operation.operationType == SyncMutationType.FIELD_SET.name) {
            smallFieldUpdate.apply(LlmSmallFieldUpdate.Options("message", localId, payload))
            return
        }
        operation.requireStateMutation()
        val conversationId =
            index.requireParent(operation.syncSpaceId, SyncEntityType.CONVERSATION, payload.string("conversationSyncId"))
        val incoming = LlmMessageEntity(
            id = localId,
            conversationId = conversationId,
            role = enumValue(payload.string("role"), LlmChatRole.ASSISTANT),
            content = payload.string("content").orEmpty(),
            requestTask = enumValueOrNull<LlmExecutionTask>(payload.string("requestTask")),
            reasoning = payload.string("reasoning"),
            status = enumValue(payload.string("status"), LlmMessageStatus.COMPLETE),
            errorMessage = payload.string("errorMessage"),
            historyActive = payload.boolean("historyActive") ?: true,
            webSearchStatus = enumValueOrNull<WebSearchRequestStatus>(payload.string("webSearchStatus")),
            webSearchQuery = payload.string("webSearchQuery"),
            webSearchProviderName = payload.string("webSearchProviderName"),
            webSearchErrorMessage = payload.string("webSearchErrorMessage"),
            promptTokens = payload.int("promptTokens"),
            completionTokens = payload.int("completionTokens"),
            durationMs = payload.long("durationMs"),
            tokenUsageEstimated = payload.boolean("tokenUsageEstimated") ?: false,
            createdAt = payload.long("createdAt") ?: System.currentTimeMillis(),
            updatedAt = payload.long("updatedAt") ?: System.currentTimeMillis(),
        )
        if (!snapshotRowExists("llm_messages", localId)) {
            dao.insertMessage(incoming)
        } else {
            dao.updateMessage(incoming)
        }
    }

    /** 工具调用必须同时绑定会话和助手消息，结果来自已验证正文。 */
    private suspend fun applyToolCall(record: LlmProjectionRecord) {
        val (operation, payload) = record
        operation.requireStateMutation()
        val localId = index.ensureOwnerMapping(operation).localId
        val dao = chatDatabase.chatDao()
        val incoming = LlmToolCallEntity(
            id = localId,
            conversationId = index.requireParent(operation.syncSpaceId, SyncEntityType.CONVERSATION, payload.string("conversationSyncId")),
            assistantMessageId = index.requireParent(operation.syncSpaceId, SyncEntityType.MESSAGE, payload.string("assistantMessageSyncId")),
            providerCallId = payload.string("providerCallId") ?: localId,
            toolId = payload.string("toolId").orEmpty(),
            toolName = payload.string("toolName"),
            toolSourceId = payload.string("toolSourceId"),
            apiName = payload.string("apiName").orEmpty(),
            argumentsJson = payload.string("argumentsJson") ?: "{}",
            status = enumValue(payload.string("status"), LlmToolCallStatus.ERROR),
            resultContent = payload.string("resultContent"),
            errorMessage = payload.string("errorMessage"),
            createdAt = payload.long("createdAt") ?: System.currentTimeMillis(),
            updatedAt = payload.long("updatedAt") ?: System.currentTimeMillis(),
        )
        if (!snapshotRowExists("llm_tool_calls", localId)) {
            dao.insertToolCalls(listOf(incoming))
        } else {
            dao.updateToolCall(incoming)
        }
    }

    /** 上下文依赖真实助手消息，跨库文章只使用事务外解析结果。 */
    private suspend fun applyContextRef(record: LlmProjectionRecord) {
        val (operation, payload) = record
        operation.requireStateMutation()
        val localId = index.ensureOwnerMapping(operation).localId
        val dao = chatDatabase.chatDao()
        val incoming = LlmContextRefEntity(
            id = localId,
            conversationId = index.requireParent(operation.syncSpaceId, SyncEntityType.CONVERSATION, payload.string("conversationSyncId")),
            assistantMessageId = index.requireParent(operation.syncSpaceId, SyncEntityType.MESSAGE, payload.string("assistantMessageSyncId")),
            contextId = payload.string("contextId") ?: localId,
            type = enumValue(payload.string("type"), LlmContextType.MANUAL),
            title = payload.string("title"),
            sourceId = payload.string("sourceId"),
            articleId = record.articleId(payload.string("articleSyncId")),
            sourceUrl = payload.string("sourceUrl"),
            contentSnapshot = payload.string("contentSnapshot").orEmpty(),
            promptContentSnapshot = payload.string("promptContentSnapshot"),
            contentSha256 = payload.string("contentSha256").orEmpty(),
            priority = payload.int("priority") ?: 0,
            includedInPrompt = payload.boolean("includedInPrompt") ?: false,
            truncatedInPrompt = payload.boolean("truncatedInPrompt") ?: false,
            citationIndex = payload.int("citationIndex"),
            createdAt = payload.long("createdAt") ?: System.currentTimeMillis(),
        )
        if (!snapshotRowExists("llm_context_refs", localId)) {
            dao.insertContextRefs(listOf(incoming))
        } else {
            dao.updateContextRef(incoming)
        }
    }

    /** 证据块挂到已恢复的上下文，保留版本和冻结定位器。 */
    private suspend fun applyEvidenceBlock(record: LlmProjectionRecord) {
        val (operation, payload) = record
        operation.requireStateMutation()
        val localId = index.ensureOwnerMapping(operation).localId
        val dao = chatDatabase.chatDao()
        val incoming = LlmEvidenceBlockEntity(
            id = localId,
            contextRefId = index.requireParent(operation.syncSpaceId, SyncEntityType.CONTEXT_REF, payload.string("contextRefSyncId")),
            stableLocatorKey = payload.string("stableLocatorKey") ?: localId,
            kind = enumValue(payload.string("kind"), LlmEvidenceBlockKind.PARAGRAPH),
            ordinal = payload.int("ordinal") ?: 0,
            textSnapshot = payload.string("textSnapshot").orEmpty(),
            normalizedSha256 = payload.string("normalizedSha256").orEmpty(),
            locator = materializeLocator(record, payload["locator"] as? JsonObject ?: JsonObject(emptyMap())),
            schemaVersion = payload.int("schemaVersion") ?: LLM_EVIDENCE_SCHEMA_VERSION,
            createdAt = payload.long("createdAt") ?: System.currentTimeMillis(),
        )
        if (!snapshotRowExists("llm_evidence_blocks", localId)) {
            dao.insertEvidenceBlocks(listOf(incoming))
        } else {
            dao.updateEvidenceBlock(incoming)
        }
    }

    /** 引用依赖完整实体，允许正文按已登记的引用后到。 */
    private suspend fun applyCitationRef(record: LlmProjectionRecord) {
        val (operation, payload) = record
        operation.requireStateMutation()
        val localId = index.ensureOwnerMapping(operation).localId
        val dao = chatDatabase.chatDao()
        // 旧版本未声明引用种类时指向上下文；显式给出的未知种类不能改指其他目标。
        val kind = payload.string("targetKind") ?: LlmCitationTargetKind.CONTEXT_REF.name
        val targetKind = LlmCitationTargetKind.entries.firstOrNull { it.name == kind }
            ?: throw SyncApplyDeferredException("Unsupported citation target: $kind")
        val space = operation.syncSpaceId
        val evidenceBlockId = if (targetKind == LlmCitationTargetKind.EVIDENCE_BLOCK) {
            index.requireParent(space, SyncEntityType.EVIDENCE_BLOCK, payload.string("evidenceBlockSyncId"))
        } else null
        val incoming = LlmCitationRefEntity(
            id = localId,
            conversationId = index.requireParent(space, SyncEntityType.CONVERSATION, payload.string("conversationSyncId")),
            assistantMessageId = index.requireParent(space, SyncEntityType.MESSAGE, payload.string("assistantMessageSyncId")),
            contextRefId = index.requireParent(space, SyncEntityType.CONTEXT_REF, payload.string("contextRefSyncId")),
            evidenceBlockId = evidenceBlockId,
            targetKind = targetKind,
            protocolId = payload.string("protocolId") ?: localId,
            displayOrder = payload.int("displayOrder"),
            quoteSnapshot = payload.string("quoteSnapshot").orEmpty(),
            sourceUrl = payload.string("sourceUrl"),
            locatorSnapshot =
                (payload["locator"] as? JsonObject)?.let {
                    materializeLocator(record, it)
                },
            schemaVersion = payload.int("schemaVersion") ?: LLM_CITATION_SCHEMA_VERSION,
            createdAt = payload.long("createdAt") ?: System.currentTimeMillis(),
        )
        if (!snapshotRowExists("llm_citation_refs", localId)) {
            dao.insertCitationRefs(listOf(incoming))
        } else {
            dao.updateCitationRef(incoming)
        }
    }

    /** 还原净化后 Markdown 中标记的插入位置和出现顺序。 */
    private suspend fun applyCitationAnnotation(record: LlmProjectionRecord) {
        val (operation, payload) = record
        operation.requireStateMutation()
        val localId = index.ensureOwnerMapping(operation).localId
        val dao = chatDatabase.chatDao()
        val incoming = LlmCitationAnnotationEntity(
            id = localId,
            conversationId = index.requireParent(operation.syncSpaceId, SyncEntityType.CONVERSATION, payload.string("conversationSyncId")),
            assistantMessageId = index.requireParent(operation.syncSpaceId, SyncEntityType.MESSAGE, payload.string("assistantMessageSyncId")),
            canonicalInsertionOffset = payload.int("canonicalInsertionOffset") ?: 0,
            occurrenceOrdinal = payload.int("occurrenceOrdinal") ?: 0,
            schemaVersion = payload.int("schemaVersion") ?: LLM_CITATION_ANNOTATION_SCHEMA_VERSION,
            createdAt = payload.long("createdAt") ?: System.currentTimeMillis(),
        )
        if (!snapshotRowExists("llm_citation_annotations", localId)) {
            dao.insertCitationAnnotations(listOf(incoming))
        } else {
            dao.updateCitationAnnotation(incoming)
        }
    }

    /** 用会话和文章两端的本地主键恢复关系，原文由附件提供。 */
    private suspend fun applyConversationArticle(record: LlmProjectionRecord) {
        val (operation, payload) = record
        operation.requireStateMutation()
        val conversationId =
            index.requireParent(operation.syncSpaceId, SyncEntityType.CONVERSATION, payload.string("conversationSyncId"))
        val articleId = record.requireArticleId(payload.string("articleSyncId"))
        index.ensureOwnerMapping(
            operation,
            SyncCanonicalIdentity.relationLocalId(
                SyncEntityType.CONVERSATION_ARTICLE,
                conversationId,
                articleId,
            ),
        )
        chatDatabase.chatDao().insertConversationArticles(
            listOf(
                LlmConversationArticleEntity(
                    conversationId = conversationId,
                    articleId = articleId,
                    title = payload.string("title").orEmpty(),
                    link = payload.string("link"),
                    originalContent = payload.string("originalContent").orEmpty(),
                    summary = payload.string("summary"),
                    position = payload.int("position") ?: 0,
                    createdAt = payload.long("createdAt") ?: System.currentTimeMillis(),
                )
            )
        )
    }

    /** 注释与引用都已落盘才能按原来的展示顺序建立关联。 */
    private suspend fun applyCitationAnnotationRef(record: LlmProjectionRecord) {
        val (operation, payload) = record
        operation.requireStateMutation()
        val annotationId = index.requireParent(operation.syncSpaceId, SyncEntityType.CITATION_ANNOTATION, payload.string("annotationSyncId"))
        val citationRefId = index.requireParent(operation.syncSpaceId, SyncEntityType.CITATION_REF, payload.string("citationRefSyncId"))
        index.ensureOwnerMapping(
            operation,
            SyncCanonicalIdentity.relationLocalId(
                SyncEntityType.CITATION_ANNOTATION_REF,
                annotationId,
                citationRefId,
            ),
        )
        chatDatabase.chatDao().insertCitationAnnotationRefReplace(
            LlmCitationAnnotationRefEntity(
                annotationId = annotationId,
                citationRefId = citationRefId,
                refOrdinal = payload.int("refOrdinal") ?: 0,
            )
        )
    }

    /** 定位器中的工具和文章可选；前者属于 Chat，后者沿用本条记录的 Reader 映射。 */
    private suspend fun materializeLocator(
        record: LlmProjectionRecord,
        value: JsonObject,
    ): LlmEvidenceLocatorV1 =
        LlmEvidenceLocatorV1(
            version = value.int("version") ?: INITIAL_LOCATOR_VERSION,
            sourceKind = enumValue(value.string("sourceKind"), LlmEvidenceSourceKind.ARTICLE),
            stableLocatorKey = value.string("stableLocatorKey"),
            blockIndex = value.int("blockIndex"),
            headingPath =
                (value["headingPath"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
            articleId = record.articleId(value.string("articleSyncId")),
            sourceUrl = value.string("sourceUrl"),
            toolCallId = index.toolCallId(record.subject.syncSpaceId, value.string("toolCallSyncId")),
            toolId = value.string("toolId"),
            toolName = value.string("toolName"),
            toolSourceId = value.string("toolSourceId"),
            normalizedHash = value.string("normalizedHash").orEmpty(),
        )

    /** 表名全部来自本类静态调用；存在性检查不读回可能巨大的消息、工具结果或 Evidence 文本。 */
    private fun snapshotRowExists(table: String, id: String): Boolean =
        chatDatabase.openHelper.writableDatabase.query("SELECT 1 FROM $table WHERE id=?", arrayOf(id)).use { it.moveToFirst() }

    private companion object {
        /** 老版定位器缺少版本字段时按首版格式还原。 */
        const val INITIAL_LOCATOR_VERSION = 1
    }
}

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.long(key: String): Long? =
    (this[key] as? JsonPrimitive)?.longOrNull

private fun JsonObject.boolean(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull

/** 兼容历史载荷中未识别的枚举，沿用各业务字段原有的枚举约定。 */
private inline fun <reified T : Enum<T>> enumValue(value: String?, fallback: T): T =
    enumValueOrNull<T>(value) ?: fallback

/** 旧记录的非必填枚举无法识别时不推断新任务类型。 */
private inline fun <reified T : Enum<T>> enumValueOrNull(value: String?): T? =
    value?.let { name -> enumEntries<T>().firstOrNull { it.name == name } }
