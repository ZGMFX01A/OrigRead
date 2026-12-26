package me.ash.reader.llm.chat.data

import androidx.room.Dao
import androidx.room.Query

data class LlmSyncConversationIdentityRow(
    val id: String,
    val articleId: String?,
)

data class LlmSyncConversationArticleIdentityRow(
    val conversationId: String,
    val articleId: String,
)

data class LlmSyncContextRefIdentityRow(
    val id: String,
    val articleId: String?,
)

data class LlmSyncAnnotationRefIdentityRow(
    val annotationId: String,
    val citationRefId: String,
)

data class LlmSyncDeletedRelation(val entitySyncId: String, val generation: Long)

/** 同步身份扫描和关系变更只获取标识及代次，不加载消息或正文内容。 */
@Dao
interface LlmSyncIdentitySourceDao {
    /** Outbox 可按实体索引点查；在写事务内也能观察到同一批次先前分配的删除。 */
    @Query("""SELECT MAX(entityGeneration) FROM sync_outbox
        WHERE syncSpaceId=:space AND entityType=:type AND entitySyncId=:id AND mutationType='GLOBAL_DELETE'""")
    suspend fun lastLocalDeletion(space: String, type: String, id: String): Long?

    /**
     * Chat 删除回执可能领先 Reader。按空间、类型、身份批量查索引，仅返回删除代次。
     * operationJson 是本机规范编码的信封，嵌套 JSON 在字符串内转义；只匹配顶层完整的操作类型。
     * 快照删除没有伪造的信封，沿用独立的删除回执命名空间。
     */
    @Query("""SELECT entitySyncId, MAX(entityGeneration) AS generation FROM llm_sync_apply_journal
        WHERE syncSpaceId=:space AND entityType=:type AND entitySyncId IN (:ids)
          AND (operationId LIKE 'snapshot-delete:%' OR instr(operationJson, '"operationType":"GLOBAL_DELETE"')>0)
        GROUP BY entitySyncId""")
    suspend fun journalDeletions(space: String, type: String, ids: List<String>): List<LlmSyncDeletedRelation>

    /** 按原附件顺序计算删除集，避免仅为比较 ID 解码原文。 */
    @Query("""SELECT article_id FROM llm_conversation_articles WHERE conversation_id=:conversation
        ORDER BY position, created_at, article_id""")
    suspend fun articleIds(conversation: String): List<String>

    @Query("SELECT id, article_id AS articleId FROM llm_conversations ORDER BY id")
    suspend fun conversations(): List<LlmSyncConversationIdentityRow>

    @Query(
        """
        SELECT conversation_id AS conversationId, article_id AS articleId
        FROM llm_conversation_articles
        ORDER BY conversation_id, article_id
        """
    )
    suspend fun conversationArticles(): List<LlmSyncConversationArticleIdentityRow>

    @Query("SELECT id FROM llm_messages ORDER BY id")
    suspend fun messageIds(): List<String>

    @Query("SELECT id FROM llm_tool_calls ORDER BY id")
    suspend fun toolCallIds(): List<String>

    @Query("SELECT id, article_id AS articleId FROM llm_context_refs ORDER BY id")
    suspend fun contextRefs(): List<LlmSyncContextRefIdentityRow>

    @Query("SELECT id FROM llm_evidence_blocks ORDER BY id")
    suspend fun evidenceBlockIds(): List<String>

    @Query("SELECT id FROM llm_citation_refs ORDER BY id")
    suspend fun citationRefIds(): List<String>

    @Query("SELECT id FROM llm_citation_annotations ORDER BY id")
    suspend fun citationAnnotationIds(): List<String>

    @Query(
        """
        SELECT annotation_id AS annotationId, citation_ref_id AS citationRefId
        FROM llm_citation_annotation_refs
        ORDER BY annotation_id, citation_ref_id
        """
    )
    suspend fun citationAnnotationRefs(): List<LlmSyncAnnotationRefIdentityRow>

    @Query("SELECT * FROM llm_conversations ORDER BY created_at, id")
    suspend fun allConversations(): List<LlmConversationEntity>

    @Query("SELECT * FROM llm_conversation_articles ORDER BY conversation_id, position, article_id")
    suspend fun allConversationArticles(): List<LlmConversationArticleEntity>

    @Query("SELECT * FROM llm_messages ORDER BY conversation_id, created_at, id")
    suspend fun allMessages(): List<LlmMessageEntity>

    @Query("SELECT * FROM llm_tool_calls ORDER BY conversation_id, created_at, id")
    suspend fun allToolCalls(): List<LlmToolCallEntity>

    @Query("SELECT * FROM llm_context_refs ORDER BY conversation_id, created_at, id")
    suspend fun allContextRefs(): List<LlmContextRefEntity>

    @Query("SELECT * FROM llm_evidence_blocks ORDER BY context_ref_id, ordinal, id")
    suspend fun allEvidenceBlocks(): List<LlmEvidenceBlockEntity>

    @Query("SELECT * FROM llm_citation_refs ORDER BY conversation_id, assistant_message_id, protocol_id, id")
    suspend fun allCitationRefs(): List<LlmCitationRefEntity>

    @Query("SELECT * FROM llm_citation_annotations ORDER BY conversation_id, assistant_message_id, occurrence_ordinal, id")
    suspend fun allCitationAnnotations(): List<LlmCitationAnnotationEntity>

    @Query("SELECT * FROM llm_citation_annotation_refs ORDER BY annotation_id, ref_ordinal, citation_ref_id")
    suspend fun allCitationAnnotationRefs(): List<LlmCitationAnnotationRefEntity>
}
