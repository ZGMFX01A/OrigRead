package me.ash.reader.llm.chat.data

import javax.inject.Inject
import me.ash.reader.infrastructure.sync.core.SyncBlobPayloadCodec
import me.ash.reader.infrastructure.sync.core.SyncFrozenSourceContext
import me.ash.reader.infrastructure.sync.core.SyncGenesisProjectionEntity
import me.ash.reader.infrastructure.sync.core.SyncLocalBlobStore
import me.ash.reader.infrastructure.sync.core.SyncOperationCanonicalizer
import me.ash.reader.infrastructure.sync.core.SyncProjectionGenesisStream
import me.ash.reader.infrastructure.sync.identity.SyncCanonicalIdentity
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.llm.chat.data.LlmProjectionAttachments.Capture
import me.ash.reader.llm.chat.data.LlmProjectionAttachments.Verification

/** 单包与分页各自选取稳定记录，共用身份解析、附件登记和规范化。 */
internal class LlmProjectionGenesis @Inject constructor(
    private val chat: LlmChatDatabase,
    private val payloads: LlmOperationPayloads,
    private val attachments: LlmProjectionAttachments,
) {
    @Inject lateinit var legacy: LlmLegacyGenesisSource
    @Inject lateinit var paged: LlmGenesisPayloadSource

    /** 单包必须按类型和同步身份排序，不能用数据库行号代替原有清单顺序。 */
    suspend fun collect(space: String, now: Long): List<SyncGenesisProjectionEntity> {
        val capture = Capture(now, Verification.LEGACY_BYTES)
        val entities = mutableListOf<SyncGenesisProjectionEntity>()
        legacy.forEach { seed -> entities += resolve(space, seed, capture) }
        entities.sortWith(compareBy(SyncGenesisProjectionEntity::entityType, SyncGenesisProjectionEntity::entitySyncId))
        return entities
    }

    /** 固定源逐行交付，不回填活库身份，也不保留全库结果。 */
    suspend fun stream(options: SyncProjectionGenesisStream) {
        val verification = if (options.deferBlobVerification) Verification.AT_PUBLICATION else Verification.FILE
        val capture = Capture(options.now, verification)
        paged.forEach { seed -> options.consume(resolve(options.syncSpaceId, seed, capture)) }
    }

    /** 只查当前切点中的映射；本地引用全部转换后才登记正文拥有者。 */
    private suspend fun resolve(space: String, seed: LlmGenesisPayloadSeed, capture: Capture): SyncGenesisProjectionEntity {
        val mapping = SyncFrozenSourceContext.database(chat, "chat").syncIdentityMappingDao()
            .findByLocalId(space, seed.type.wireName, seed.localId)
            ?: error("Missing Genesis AI_HISTORY mapping for ${seed.type.wireName}/${seed.localId}")
        val resolved = payloads.resolve(space, seed.payloadJson)
        for (ref in SyncBlobPayloadCodec.references(resolved)) attachments.capture(mapping, ref, capture)
        return SyncGenesisProjectionEntity(
            entityType = seed.type.wireName, entitySyncId = mapping.syncId, generation = mapping.generation,
            fieldsJson = SyncOperationCanonicalizer.canonicalJson(resolved),
        )
    }
}

/** 旧单包沿用 Room 的历史枚举转换规则，不套用分页 SQL 对原始列的严格解析。 */
internal class LlmLegacyGenesisSource @Inject constructor(
    private val chat: LlmChatDatabase,
    private val files: SyncLocalBlobStore,
) {
    private val source get() = SyncFrozenSourceContext.database(chat, "chat").syncIdentitySourceDao()

    /** 按原有依赖顺序扫描；每个阶段只向后续筛选传递稳定父记录的主键。 */
    suspend fun forEach(consume: suspend (LlmGenesisPayloadSeed) -> Unit) {
        source.allConversations().forEach {
            consume(LlmGenesisPayloadSeed(SyncEntityType.CONVERSATION, it.id, it.toSyncPayloadJson()))
        }
        val assistants = messages(consume)
        val contexts = contexts(assistants, consume)
        val evidence = evidence(contexts, consume)
        val citations = citations(StableParents(assistants, contexts, evidence), consume)
        val annotations = annotations(assistants, consume)
        relations(annotations, citations, consume)
    }

    /** 用户消息也要导出，但只有非流式助手消息能成为工具结果和证据图的父记录。 */
    private suspend fun messages(consume: suspend (LlmGenesisPayloadSeed) -> Unit): Set<String> {
        val assistants = mutableSetOf<String>()
        for (row in source.allMessages()) {
            if (row.status == LlmMessageStatus.STREAMING) continue
            consume(LlmGenesisPayloadSeed(SyncEntityType.MESSAGE, row.id, row.toSyncPayloadJson()))
            if (row.role == LlmChatRole.ASSISTANT) assistants += row.id
        }
        for (row in source.allToolCalls()) {
            if (row.assistantMessageId !in assistants || row.status !in TERMINAL_TOOL_STATES) continue
            consume(LlmGenesisPayloadSeed(SyncEntityType.TOOL_CALL, row.id, row.toSyncPayloadJson(files)))
        }
        return assistants
    }

    /** 流式请求的上下文及其派生证据不得进入清单。 */
    private suspend fun contexts(assistants: Set<String>, consume: suspend (LlmGenesisPayloadSeed) -> Unit): Set<String> =
        buildSet {
            for (row in source.allContextRefs()) {
                if (row.assistantMessageId !in assistants) continue
                consume(LlmGenesisPayloadSeed(SyncEntityType.CONTEXT_REF, row.id, row.toSyncPayloadJson(files)))
                add(row.id)
            }
        }

    /** 只导出本次已选中上下文下的完整证据块。 */
    private suspend fun evidence(contexts: Set<String>, consume: suspend (LlmGenesisPayloadSeed) -> Unit): Set<String> =
        buildSet {
            for (row in source.allEvidenceBlocks()) {
                if (row.contextRefId !in contexts) continue
                consume(LlmGenesisPayloadSeed(SyncEntityType.EVIDENCE_BLOCK, row.id, row.toSyncPayloadJson(files)))
                add(row.id)
            }
        }

    private data class StableParents(val assistants: Set<String>, val contexts: Set<String>, val evidence: Set<String>)

    /** 上下文引用可以没有证据块；指定证据块时必须同时包含该块。 */
    private suspend fun citations(parents: StableParents, consume: suspend (LlmGenesisPayloadSeed) -> Unit): Set<String> =
        buildSet {
            for (row in source.allCitationRefs()) {
                if (row.assistantMessageId !in parents.assistants || row.contextRefId !in parents.contexts) continue
                if (row.evidenceBlockId != null && row.evidenceBlockId !in parents.evidence) continue
                consume(LlmGenesisPayloadSeed(SyncEntityType.CITATION_REF, row.id, row.toSyncPayloadJson(files)))
                add(row.id)
            }
        }

    /** 标记的存在只取决于助手消息；引用端点在关系导出时另行筛选。 */
    private suspend fun annotations(assistants: Set<String>, consume: suspend (LlmGenesisPayloadSeed) -> Unit): Set<String> =
        buildSet {
            for (row in source.allCitationAnnotations()) {
                if (row.assistantMessageId !in assistants) continue
                consume(LlmGenesisPayloadSeed(SyncEntityType.CITATION_ANNOTATION, row.id, row.toSyncPayloadJson()))
                add(row.id)
            }
        }

    /** 附件关系独立于消息状态；标记到引用的关系则必须有两个稳定端点。 */
    private suspend fun relations(annotations: Set<String>, citations: Set<String>, consume: suspend (LlmGenesisPayloadSeed) -> Unit) {
        for (row in source.allConversationArticles()) {
            val type = SyncEntityType.CONVERSATION_ARTICLE
            val id = SyncCanonicalIdentity.relationLocalId(type, row.conversationId, row.articleId)
            consume(LlmGenesisPayloadSeed(type, id, row.toSyncPayloadJson(files)))
        }
        for (row in source.allCitationAnnotationRefs()) {
            if (row.annotationId !in annotations || row.citationRefId !in citations) continue
            val type = SyncEntityType.CITATION_ANNOTATION_REF
            val id = SyncCanonicalIdentity.relationLocalId(type, row.annotationId, row.citationRefId)
            consume(LlmGenesisPayloadSeed(type, id, row.toSyncPayloadJson()))
        }
    }

    private companion object {
        /** 未完成或仍在等待授权的工具调用不属于稳定历史。 */
        val TERMINAL_TOOL_STATES = setOf(LlmToolCallStatus.COMPLETE, LlmToolCallStatus.DENIED, LlmToolCallStatus.ERROR)
    }
}
