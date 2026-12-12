package me.ash.reader.llm.chat.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.ash.reader.llm.search.WebSearchRequestStatus

@Dao
/** LLM Chat Room 数据访问接口。 */
interface LlmChatDao {
    /** 只观察当前文章的会话，避免把 OrigRead 退化成全局 LLM 客户端。 */
    @Query(
        "SELECT * FROM llm_conversations WHERE article_id = :articleId " +
            "ORDER BY updated_at DESC"
    )
    fun observeConversations(articleId: String): Flow<List<LlmConversationEntity>>

    /** 按创建时间观察指定会话消息。 */
    @Query(
        "SELECT * FROM llm_messages WHERE conversation_id = :conversationId " +
            "ORDER BY created_at ASC, id ASC"
    )
    fun observeMessages(conversationId: String): Flow<List<LlmMessageEntity>>

    /**
     * Message + CitationRef + canonical Annotation 必须在同一个 Room transaction snapshot 中读取。
     * 这样 terminal finalize 后 UI 不会先看到 canonical message、下一帧才看到 refs/annotations。
     */
    @Transaction
    @Query(
        "SELECT * FROM llm_messages WHERE conversation_id = :conversationId " +
            "ORDER BY created_at ASC, id ASC"
    )
    fun observeMessageCitationPresentation(
        conversationId: String,
    ): Flow<List<LlmMessageCitationPresentation>>

    /** 观察当前会话 Tool Call，用于 Pending 审批卡片与历史恢复。 */
    @Query(
        "SELECT * FROM llm_tool_calls WHERE conversation_id = :conversationId " +
            "ORDER BY created_at ASC, id ASC"
    )
    fun observeToolCalls(conversationId: String): Flow<List<LlmToolCallEntity>>

    /** 观察当前会话全部 ContextRef；P6 来源 UI 按 assistant 消息分组展示。 */
    @Query(
        "SELECT * FROM llm_context_refs WHERE conversation_id = :conversationId " +
            "ORDER BY created_at ASC, id ASC"
    )
    fun observeContextRefs(conversationId: String): Flow<List<LlmContextRefEntity>>

    /** 观察当前会话全部 message-scoped CitationRef；UI 必须再按 assistantMessageId 分组。 */
    @Query(
        "SELECT * FROM llm_citation_refs WHERE conversation_id = :conversationId " +
            "ORDER BY created_at ASC, assistant_message_id ASC, " +
            "CASE WHEN display_order IS NULL THEN 2147483647 ELSE display_order END ASC, id ASC"
    )
    fun observeCitationRefs(conversationId: String): Flow<List<LlmCitationRefEntity>>

    /** 观察会话内全部 canonical Citation occurrence；Room relation 会同时恢复来源 refs。 */
    @Transaction
    @Query(
        "SELECT * FROM llm_citation_annotations WHERE conversation_id = :conversationId " +
            "ORDER BY assistant_message_id ASC, occurrence_ordinal ASC, id ASC"
    )
    fun observeCitationAnnotations(
        conversationId: String,
    ): Flow<List<LlmCitationAnnotationWithRefs>>

    /**
     * 恢复文章自己的默认 Citation Layer：先锁定最近活动 Conversation，再只在该会话中选择
     * 最近一条仍属于活动历史分支、已完成且确实拥有 CitationRef 的 Assistant Message。
     * 不能跨到旧 Conversation 找“有引用的回答”，否则普通重开文章会恢复错误的会话层。
     */
    @Query(
        "SELECT m.* FROM llm_messages m " +
            "WHERE m.conversation_id = (" +
            "SELECT c.id FROM llm_conversations c WHERE c.article_id = :articleId " +
            "ORDER BY c.updated_at DESC, c.created_at DESC, c.id DESC LIMIT 1" +
            ") " +
            "AND m.role = 'ASSISTANT' " +
            "AND m.history_active = 1 " +
            "AND m.status = 'COMPLETE' " +
            "AND EXISTS (" +
            "SELECT 1 FROM llm_citation_refs r " +
            "WHERE r.assistant_message_id = m.id AND r.conversation_id = m.conversation_id" +
            ") " +
            "ORDER BY m.created_at DESC, m.updated_at DESC, m.id DESC LIMIT 1"
    )
    fun observeLatestRestorableCitationAssistant(articleId: String): Flow<LlmMessageEntity?>

    /** 查询指定会话。 */
    @Query("SELECT * FROM llm_conversations WHERE id = :conversationId LIMIT 1")
    suspend fun getConversation(conversationId: String): LlmConversationEntity?

    /** 一次性读取指定会话完整历史。 */
    @Query(
        "SELECT * FROM llm_messages WHERE conversation_id = :conversationId " +
            "ORDER BY created_at ASC, id ASC"
    )
    suspend fun getMessages(conversationId: String): List<LlmMessageEntity>

    /** 一次性读取完整 Tool Call 历史，用于重建 assistant tool_calls / tool result。 */
    @Query(
        "SELECT * FROM llm_tool_calls WHERE conversation_id = :conversationId " +
            "ORDER BY created_at ASC, id ASC"
    )
    suspend fun getToolCalls(conversationId: String): List<LlmToolCallEntity>

    @Query("SELECT * FROM llm_messages WHERE id = :messageId LIMIT 1")
    suspend fun getMessageById(messageId: String): LlmMessageEntity?

    @Query("SELECT * FROM llm_tool_calls WHERE id = :toolCallId LIMIT 1")
    suspend fun getToolCallById(toolCallId: String): LlmToolCallEntity?

    @Query("SELECT * FROM llm_messages WHERE status = :status ORDER BY created_at ASC, id ASC")
    suspend fun getMessagesByStatus(status: LlmMessageStatus): List<LlmMessageEntity>

    @Query("SELECT * FROM llm_tool_calls WHERE status = :status ORDER BY created_at ASC, id ASC")
    suspend fun getToolCallsByStatus(status: LlmToolCallStatus): List<LlmToolCallEntity>

    /** 读取某一次 Assistant 请求保存的精确 Context 快照。 */
    @Query(
        "SELECT * FROM llm_context_refs WHERE assistant_message_id = :assistantMessageId " +
            "ORDER BY priority DESC, created_at ASC, id ASC"
    )
    suspend fun getContextRefsForAssistant(assistantMessageId: String): List<LlmContextRefEntity>

    @Query(
        "SELECT * FROM llm_evidence_blocks WHERE context_ref_id = :contextRefId " +
            "ORDER BY ordinal ASC, id ASC"
    )
    suspend fun getEvidenceBlocksForContextRef(contextRefId: String): List<LlmEvidenceBlockEntity>

    @Query("SELECT * FROM llm_context_refs WHERE id = :contextRefId LIMIT 1")
    suspend fun getContextRefById(contextRefId: String): LlmContextRefEntity?

    @Query("SELECT * FROM llm_evidence_blocks WHERE id = :evidenceBlockId LIMIT 1")
    suspend fun getEvidenceBlockById(evidenceBlockId: String): LlmEvidenceBlockEntity?

    @Query(
        "SELECT * FROM llm_citation_refs WHERE assistant_message_id = :assistantMessageId " +
            "ORDER BY CASE WHEN display_order IS NULL THEN 2147483647 ELSE display_order END ASC, " +
            "protocol_id ASC, id ASC"
    )
    suspend fun getCitationRefsForAssistant(assistantMessageId: String): List<LlmCitationRefEntity>

    @Query("SELECT * FROM llm_citation_refs WHERE id = :citationRefId LIMIT 1")
    suspend fun getCitationRefById(citationRefId: String): LlmCitationRefEntity?

    @Query("SELECT * FROM llm_citation_refs WHERE context_ref_id=:contextRefId")
    suspend fun getCitationRefsForContext(contextRefId: String): List<LlmCitationRefEntity>

    @Query("SELECT * FROM llm_citation_refs WHERE evidence_block_id=:evidenceBlockId")
    suspend fun getCitationRefsForEvidence(evidenceBlockId: String): List<LlmCitationRefEntity>

    @Query("SELECT * FROM llm_citation_annotations WHERE id = :annotationId LIMIT 1")
    suspend fun getCitationAnnotationById(annotationId: String): LlmCitationAnnotationEntity?

    @Query("SELECT * FROM llm_conversation_articles ORDER BY conversation_id, article_id")
    suspend fun getAllConversationArticles(): List<LlmConversationArticleEntity>

    @Query("SELECT * FROM llm_citation_annotation_refs ORDER BY annotation_id, ref_ordinal, citation_ref_id")
    suspend fun getAllCitationAnnotationRefs(): List<LlmCitationAnnotationRefEntity>

    /** 读取 canonical occurrence 及其来源；UI 编号按 occurrenceOrdinal 现算。 */
    @Transaction
    @Query(
        "SELECT * FROM llm_citation_annotations WHERE assistant_message_id = :assistantMessageId " +
            "ORDER BY occurrence_ordinal ASC, id ASC"
    )
    suspend fun getCitationAnnotationsForAssistant(
        assistantMessageId: String,
    ): List<LlmCitationAnnotationWithRefs>

    /** 按用户附加顺序恢复当前会话仍处于活动状态的相关文章。 */
    @Query(
        "SELECT * FROM llm_conversation_articles WHERE conversation_id = :conversationId " +
            "ORDER BY position ASC, created_at ASC, article_id ASC"
    )
    suspend fun getConversationArticles(conversationId: String): List<LlmConversationArticleEntity>

    /** 插入会话；UUID 冲突直接失败，禁止覆盖历史会话。 */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertConversation(conversation: LlmConversationEntity)

    /** 更新会话元数据。 */
    @Update
    suspend fun updateConversation(conversation: LlmConversationEntity)

    @Query("UPDATE llm_conversations SET title = :title, updated_at = MAX(updated_at, :updatedAt) WHERE id = :id")
    suspend fun renameConversation(id: String, title: String, updatedAt: Long)

    @Query("UPDATE llm_conversations SET provider_id = :providerId, model = :model, skill_id = :skillId, updated_at = MAX(updated_at, :updatedAt) WHERE id = :id")
    suspend fun updateConversationRuntime(id: String, providerId: String?, model: String?, skillId: String?, updatedAt: Long)

    @Query("UPDATE llm_conversations SET updated_at = MAX(updated_at, :updatedAt) WHERE id = :id")
    suspend fun touchConversation(id: String, updatedAt: Long)

    /** 删除会话并触发消息外键级联删除。 */
    @Delete
    suspend fun deleteConversation(conversation: LlmConversationEntity)

    /** 插入消息；UUID 冲突直接失败。 */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMessage(message: LlmMessageEntity)

    /** 更新消息正文、reasoning、状态或错误信息。 */
    @Update
    suspend fun updateMessage(message: LlmMessageEntity)

    @Update
    suspend fun updateContextRef(contextRef: LlmContextRefEntity)

    @Update
    suspend fun updateEvidenceBlock(evidenceBlock: LlmEvidenceBlockEntity)

    @Update
    suspend fun updateCitationRef(citationRef: LlmCitationRefEntity)

    @Update
    suspend fun updateCitationAnnotation(annotation: LlmCitationAnnotationEntity)
    /** 只写调用者改变的列，不重放旧快照中的开关、搜索状态或正文。 */
    @Query(
        "UPDATE llm_messages SET content = CASE WHEN :setContent THEN :content ELSE content END, " +
        "reasoning = CASE WHEN :setReasoning THEN :reasoning ELSE reasoning END, " +
        "status = CASE WHEN :setStatus THEN :status ELSE status END, " +
        "error_message = CASE WHEN :setErrorMessage THEN :errorMessage ELSE error_message END, " +
        "web_search_status = CASE WHEN :setWebSearchStatus THEN :webSearchStatus ELSE web_search_status END, " +
        "web_search_query = CASE WHEN :setWebSearchQuery THEN :webSearchQuery ELSE web_search_query END, " +
        "web_search_provider_name = CASE WHEN :setWebSearchProviderName THEN :webSearchProviderName ELSE web_search_provider_name END, " +
        "web_search_error_message = CASE WHEN :setWebSearchErrorMessage THEN :webSearchErrorMessage ELSE web_search_error_message END, " +
        "prompt_tokens = CASE WHEN :setPromptTokens THEN :promptTokens ELSE prompt_tokens END, " +
        "completion_tokens = CASE WHEN :setCompletionTokens THEN :completionTokens ELSE completion_tokens END, " +
        "duration_ms = CASE WHEN :setDurationMs THEN :durationMs ELSE duration_ms END, " +
        "token_usage_estimated = CASE WHEN :setTokenUsageEstimated THEN :tokenUsageEstimated ELSE token_usage_estimated END, " +
        "updated_at = MAX(updated_at, " +
        ":updatedAt) WHERE id = :id"
    )
    suspend fun patchMessage(
        id: String, updatedAt: Long,
        content: String, setContent: Boolean,
        reasoning: String?, setReasoning: Boolean,
        status: LlmMessageStatus, setStatus: Boolean,
        errorMessage: String?, setErrorMessage: Boolean,
        webSearchStatus: WebSearchRequestStatus?, setWebSearchStatus: Boolean,
        webSearchQuery: String?, setWebSearchQuery: Boolean,
        webSearchProviderName: String?, setWebSearchProviderName: Boolean,
        webSearchErrorMessage: String?, setWebSearchErrorMessage: Boolean,
        promptTokens: Int?, setPromptTokens: Boolean,
        completionTokens: Int?, setCompletionTokens: Boolean,
        durationMs: Long?, setDurationMs: Boolean,
        tokenUsageEstimated: Boolean, setTokenUsageEstimated: Boolean,
    )

    @Query(
        "UPDATE llm_messages SET web_search_status = :status, " +
        "web_search_provider_name = :providerName, " +
        "web_search_error_message = :errorMessage, " +
        "updated_at = MAX(updated_at, " +
        ":updatedAt) WHERE id = :id"
    )
    suspend fun updateWebSearchState(id: String, status: WebSearchRequestStatus?, providerName: String?, errorMessage: String?, updatedAt: Long)

    @Query(
        "UPDATE llm_messages SET content = :content, " +
        "reasoning = :reasoning, " +
        "status = :status, " +
        "error_message = :errorMessage, " +
        "prompt_tokens = :promptTokens, " +
        "completion_tokens = :completionTokens, " +
        "duration_ms = :durationMs, " +
        "token_usage_estimated = :tokenUsageEstimated, " +
        "updated_at = MAX(updated_at, " +
        ":updatedAt) WHERE id = :id"
    )
    suspend fun updateGenerationState(id: String, content: String, reasoning: String?, status: LlmMessageStatus, errorMessage: String?, promptTokens: Int?, completionTokens: Int?, durationMs: Long?, tokenUsageEstimated: Boolean, updatedAt: Long)

    /**
     * Search 终态与当次已取得的 Search ContextRef 必须原子提交。
     *
     * 否则 Search Provider 已成功返回后，若用户立即 Stop 或进程在 Runtime prepare 前退出，
     * 可能留下 SUCCESS 但没有任何结果快照的半状态。
     */
    @Transaction
    suspend fun updateMessageAndReplaceContextRefs(
        message: LlmMessageEntity,
        contextRefs: List<LlmContextRefEntity>,
    ) {
        updateWebSearchState(message.id, message.webSearchStatus, message.webSearchProviderName, message.webSearchErrorMessage, message.updatedAt)
        deleteContextRefsForAssistant(message.id)
        deleteOrphanCitationAnnotationsForAssistant(message.id)
        if (contextRefs.isNotEmpty()) insertContextRefs(contextRefs)
    }

    /**
     * Regenerate 只切换 Provider 历史分支，不删除旧 Assistant；旧 ContextRef/ToolCall 继续可审计。
     */
    @Query(
        "UPDATE llm_messages SET history_active = :active, updated_at = :updatedAt " +
            "WHERE id IN (:messageIds)"
    )
    suspend fun setMessagesHistoryActive(
        messageIds: List<String>,
        active: Boolean,
        updatedAt: Long,
    ): Int

    /** Provider 同一轮可能返回多个 Tool Call，批量落库。 */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertToolCalls(toolCalls: List<LlmToolCallEntity>)

    /** 一次请求的 ContextRef 批量落库；由 replaceContextRefsForAssistant 保证先清旧记录。 */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertContextRefs(contextRefs: List<LlmContextRefEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertEvidenceBlocks(evidenceBlocks: List<LlmEvidenceBlockEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCitationRefs(citationRefs: List<LlmCitationRefEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCitationAnnotations(annotations: List<LlmCitationAnnotationEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCitationAnnotationRefs(refs: List<LlmCitationAnnotationRefEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCitationAnnotationRefReplace(ref: LlmCitationAnnotationRefEntity)

    /** 同一会话每篇文章只保留一个活动快照；replace 前会由事务统一删除旧集合。 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertConversationArticles(articles: List<LlmConversationArticleEntity>)

    @Query("DELETE FROM llm_conversation_articles WHERE conversation_id = :conversationId")
    suspend fun deleteConversationArticles(conversationId: String)

    /** 一次性替换整个活动附件集合，避免崩溃后恢复出旧/新附件混合状态。 */
    @Transaction
    suspend fun replaceConversationArticles(
        conversationId: String,
        articles: List<LlmConversationArticleEntity>,
    ) {
        deleteConversationArticles(conversationId)
        if (articles.isNotEmpty()) insertConversationArticles(articles)
    }

    @Query("DELETE FROM llm_context_refs WHERE assistant_message_id = :assistantMessageId")
    suspend fun deleteContextRefsForAssistant(assistantMessageId: String)

    @Query("DELETE FROM llm_context_refs WHERE id = :contextRefId")
    suspend fun deleteContextRefById(contextRefId: String)

    @Query("DELETE FROM llm_evidence_blocks WHERE id = :evidenceBlockId")
    suspend fun deleteEvidenceBlockById(evidenceBlockId: String)

    @Query("DELETE FROM llm_citation_refs WHERE id = :citationRefId")
    suspend fun deleteCitationRefById(citationRefId: String)

    @Query("DELETE FROM llm_citation_annotations WHERE id = :annotationId")
    suspend fun deleteCitationAnnotationById(annotationId: String)

    @Query("DELETE FROM llm_tool_calls WHERE id = :toolCallId")
    suspend fun deleteToolCallById(toolCallId: String)

    @Query(
        "DELETE FROM llm_conversation_articles WHERE conversation_id = :conversationId AND article_id = :articleId"
    )
    suspend fun deleteConversationArticle(conversationId: String, articleId: String)

    @Query(
        "DELETE FROM llm_citation_annotation_refs WHERE annotation_id = :annotationId AND citation_ref_id = :citationRefId"
    )
    suspend fun deleteCitationAnnotationRef(annotationId: String, citationRefId: String)

    /**
     * 同一 Assistant placeholder 在真正发请求前可能重新 prepare；ContextRef 必须原子替换，避免崩溃后留下半套来源。
     */
    @Transaction
    suspend fun replaceContextRefsForAssistant(
        assistantMessageId: String,
        contextRefs: List<LlmContextRefEntity>,
    ) {
        deleteContextRefsForAssistant(assistantMessageId)
        deleteOrphanCitationAnnotationsForAssistant(assistantMessageId)
        if (contextRefs.isNotEmpty()) insertContextRefs(contextRefs)
    }

    @Transaction
    suspend fun replaceContextRefsAndEvidenceForAssistant(
        assistantMessageId: String,
        contextRefs: List<LlmContextRefEntity>,
        evidenceBlocks: List<LlmEvidenceBlockEntity>,
    ) {
        deleteContextRefsForAssistant(assistantMessageId)
        deleteOrphanCitationAnnotationsForAssistant(assistantMessageId)
        if (contextRefs.isNotEmpty()) insertContextRefs(contextRefs)
        if (evidenceBlocks.isNotEmpty()) insertEvidenceBlocks(evidenceBlocks)
    }

    @Query("DELETE FROM llm_evidence_blocks WHERE context_ref_id = :contextRefId")
    suspend fun deleteEvidenceBlocksForContextRef(contextRefId: String)

    @Transaction
    suspend fun replaceEvidenceBlocksForContextRef(
        contextRefId: String,
        evidenceBlocks: List<LlmEvidenceBlockEntity>,
    ) {
        val assistantMessageId = getAssistantMessageIdForContextRef(contextRefId)
        deleteEvidenceBlocksForContextRef(contextRefId)
        if (assistantMessageId != null) {
            deleteOrphanCitationAnnotationsForAssistant(assistantMessageId)
        }
        if (evidenceBlocks.isNotEmpty()) insertEvidenceBlocks(evidenceBlocks)
    }

    @Query("SELECT assistant_message_id FROM llm_context_refs WHERE id = :contextRefId LIMIT 1")
    suspend fun getAssistantMessageIdForContextRef(contextRefId: String): String?

    /**
     * CitationRef 删除会级联清掉 junction row，但 Annotation 本身属于 Assistant message，
     * 因此不会随 Evidence/ContextRef 自动删除。只清理已经没有任何来源的 occurrence；多来源
     * occurrence 若仍有其他有效 CitationRef 则必须保留。
     */
    @Query(
        "DELETE FROM llm_citation_annotations " +
            "WHERE assistant_message_id = :assistantMessageId " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM llm_citation_annotation_refs ar " +
            "WHERE ar.annotation_id = llm_citation_annotations.id)"
    )
    suspend fun deleteOrphanCitationAnnotationsForAssistant(assistantMessageId: String)

    @Query("DELETE FROM llm_citation_refs WHERE assistant_message_id = :assistantMessageId")
    suspend fun deleteCitationRefsForAssistant(assistantMessageId: String)

    @Query("DELETE FROM llm_citation_annotations WHERE assistant_message_id = :assistantMessageId")
    suspend fun deleteCitationAnnotationsForAssistant(assistantMessageId: String)

    @Transaction
    suspend fun replaceCitationRefsForAssistant(
        assistantMessageId: String,
        citationRefs: List<LlmCitationRefEntity>,
    ) {
        deleteCitationRefsForAssistant(assistantMessageId)
        deleteOrphanCitationAnnotationsForAssistant(assistantMessageId)
        if (citationRefs.isNotEmpty()) insertCitationRefs(citationRefs)
    }

    /**
     * 原子提交 Assistant 终态与 Citation canonical layer。
     *
     * 删除 annotation 在前可避免旧 occurrence 短暂引用即将替换的 CitationRef；所有写入仍处于同一
     * Room transaction，观察者只会看到完整新状态。
     */
    @Transaction
    suspend fun finalizeAssistantCitationState(
        message: LlmMessageEntity,
        citationRefs: List<LlmCitationRefEntity>,
        annotations: List<LlmCitationAnnotationEntity>,
        annotationRefs: List<LlmCitationAnnotationRefEntity>,
    ) {
        updateGenerationState(message.id, message.content, message.reasoning, message.status, message.errorMessage, message.promptTokens, message.completionTokens, message.durationMs, message.tokenUsageEstimated, message.updatedAt)
        deleteCitationAnnotationsForAssistant(message.id)
        deleteCitationRefsForAssistant(message.id)
        if (citationRefs.isNotEmpty()) insertCitationRefs(citationRefs)
        if (annotations.isNotEmpty()) insertCitationAnnotations(annotations)
        if (annotationRefs.isNotEmpty()) insertCitationAnnotationRefs(annotationRefs)
    }

    /** 更新单个 Tool Call 的审批/执行结果。 */
    @Update
    suspend fun updateToolCall(toolCall: LlmToolCallEntity)

    /** 删除指定消息。 */
    @Query("DELETE FROM llm_messages WHERE id = :messageId")
    suspend fun deleteMessage(messageId: String)

    /**
     * 应用进程异常退出时，Room 中可能残留 STREAMING 消息。
     * 下次进入 Chat 时统一收口为 STOPPED，避免历史记录永久显示“生成中”。
     */
    @Query(
        "UPDATE llm_messages SET status = :stoppedStatus, " +
            "web_search_status = CASE " +
            "WHEN web_search_status = :triggeredWebSearchStatus THEN :cancelledWebSearchStatus " +
            "ELSE web_search_status END, " +
            "updated_at = :updatedAt " +
            "WHERE status = :streamingStatus"
    )
    suspend fun recoverInterruptedMessages(
        streamingStatus: LlmMessageStatus,
        stoppedStatus: LlmMessageStatus,
        triggeredWebSearchStatus: WebSearchRequestStatus,
        cancelledWebSearchStatus: WebSearchRequestStatus,
        updatedAt: Long,
    ): Int

    /** RUNNING 外部调用在进程重启后结果未知，转 ERROR 而不是自动重放。 */
    @Query(
        "UPDATE llm_tool_calls SET status = :errorStatus, error_message = :message, updated_at = :updatedAt " +
            "WHERE status = :runningStatus"
    )
    suspend fun recoverInterruptedToolCalls(
        runningStatus: LlmToolCallStatus,
        errorStatus: LlmToolCallStatus,
        message: String,
        updatedAt: Long,
    ): Int
}
