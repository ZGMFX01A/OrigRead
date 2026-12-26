package me.ash.reader.llm.chat.data

import androidx.room.withTransaction
import javax.inject.Inject
import javax.inject.Singleton
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.GenesisIdentityBackfillReport
import me.ash.reader.infrastructure.sync.identity.SyncCanonicalIdentity
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.sync.identity.SyncIdentityBackfillSupport
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity
import me.ash.reader.infrastructure.sync.identity.SyncIdentitySeed
import me.ash.reader.infrastructure.sync.identity.SyncIdentityTypeBackfillResult

/** Android 独立 Chat DB 的 Genesis identity scan，并通过主 Reader DB 解析文章引用。 */
@Singleton
class LlmGenesisIdentityBackfill @Inject constructor(
    private val readerDatabase: AndroidDatabase,
    private val chatDatabase: LlmChatDatabase,
) {
    /** 文章归 Reader 所有。先完成引用端点，再独立提交 Chat 映射，不嵌套两个库的事务。 */
    suspend fun backfill(syncSpaceId: String, now: Long = System.currentTimeMillis()): GenesisIdentityBackfillReport {
        require(syncSpaceId.isNotBlank()) { "syncSpaceId must not be blank" }
        val source = chatDatabase.syncIdentitySourceDao()
        val conversations = source.conversations()
        val links = source.conversationArticles()
        val contexts = source.contextRefs()
        val articles = buildSet {
            conversations.mapNotNullTo(this) { it.articleId }
            links.mapTo(this) { it.articleId }
            contexts.mapNotNullTo(this) { it.articleId }
        }
        val reader = readerDatabase.withTransaction {
            SyncIdentityBackfillSupport.ensureSpace(readerDatabase.syncSpaceDao(), syncSpaceId, now)
            val identities = SyncIdentityBackfillSupport(readerDatabase.syncIdentityMappingDao(), syncSpaceId, now)
            // 即使本机已清理正文，历史引用仍保留原始文章身份。
            identities.fill(SyncEntityType.ARTICLE) { articles.map { SyncIdentitySeed(it) } }
        }
        val ids = linkedMapOf(
            SyncEntityType.CONVERSATION to conversations.map { it.id },
            SyncEntityType.MESSAGE to source.messageIds(),
            SyncEntityType.TOOL_CALL to source.toolCallIds(),
            SyncEntityType.CONTEXT_REF to contexts.map { it.id },
            SyncEntityType.EVIDENCE_BLOCK to source.evidenceBlockIds(),
            SyncEntityType.CITATION_REF to source.citationRefIds(),
            SyncEntityType.CITATION_ANNOTATION to source.citationAnnotationIds(),
        )
        val annotations = source.citationAnnotationRefs()
        val chat = chatDatabase.withTransaction {
            val batch = SyncIdentityBackfillSupport(chatDatabase.syncIdentityMappingDao(), syncSpaceId, now)
            // 非关系端点只保留统计，避免整轮持有每一条历史消息的完整映射。
            val reports = mutableListOf<SyncIdentityTypeBackfillResult>()
            val roots = mutableMapOf<SyncEntityType, Map<String, SyncIdentityMappingEntity>>()
            for ((type, local) in ids) {
                val result = batch.fill(type) { local.map(::uuidSeed) }
                reports += result.report
                if (type in RELATION_ENDPOINTS) roots[type] = result.rows
            }
            val articleRelations = Relation(SyncEntityType.CONVERSATION_ARTICLE,
                roots.getValue(SyncEntityType.CONVERSATION), reader.rows)
            val references = Relation(SyncEntityType.CITATION_ANNOTATION_REF,
                roots.getValue(SyncEntityType.CITATION_ANNOTATION), roots.getValue(SyncEntityType.CITATION_REF))
            reports + listOf(
                batch.fill(articleRelations.type) { links.map { articleRelations.seed(it.conversationId, it.articleId) } }.report,
                batch.fill(references.type) { annotations.map { references.seed(it.annotationId, it.citationRefId) } }.report,
            )
        }
        return GenesisIdentityBackfillReport(syncSpaceId, listOf(reader.report) + chat)
    }

    /** 关系方向按协议固定，源和目标使用各自的真实同步 ID，不能用本地键拼跨设备身份。 */
    private class Relation(
        val type: SyncEntityType,
        private val left: Map<String, SyncIdentityMappingEntity>,
        private val right: Map<String, SyncIdentityMappingEntity>,
    ) {
        /** 关系的本地复合键与跨设备复合键采用相同的端点顺序。 */
        fun seed(from: String, to: String): SyncIdentitySeed {
            val source = requireNotNull(left[from]) { "Missing ${type.wireName} source Sync ID for localId=$from" }
            val target = requireNotNull(right[to]) { "Missing ${type.wireName} target Sync ID for localId=$to" }
            return SyncIdentitySeed(
                localId = SyncCanonicalIdentity.relationLocalId(type, from, to),
                preferredSyncId = SyncCanonicalIdentity.relationSyncId(type, source.syncId, target.syncId),
            )
        }
    }

    private companion object {
        /** 必须等这些父身份落库后才能构造引用及标注关系。 */
        val RELATION_ENDPOINTS = setOf(SyncEntityType.CONVERSATION, SyncEntityType.CITATION_ANNOTATION, SyncEntityType.CITATION_REF)
    }

    private fun uuidSeed(localId: String) = SyncIdentitySeed(localId, preferredSyncId = SyncCanonicalIdentity.adoptUuidOrNull(localId))
}
