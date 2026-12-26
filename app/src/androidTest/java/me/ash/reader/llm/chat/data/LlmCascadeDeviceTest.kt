package me.ash.reader.llm.chat.data

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ash.reader.infrastructure.sync.core.SyncApplyDeferredException
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.llm.runtime.LlmContextType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 真实外键图：引用通过会话、消息、上下文和证据多条路径被级联删除。 */
class LlmCascadeDeviceTest {
    /** 同一个后代只能产生一条清理义务；无关会话仍须保留。 */
    @Test fun visitsCitationOnceAndDoesNotCrossConversations(): Unit = fixture { chat ->
        val rows = LlmCascadeRows(chat)
        val seen = mutableListOf<String>()
        chat.withTransaction {
            rows.roots("conversation", "c") { root ->
                rows.visit(root) { row -> seen += rows.localId(row) }
                rows.delete(root)
            }
        }
        assertEquals(listOf("block", "c", "citation", "context", "message"), seen.sorted())
        assertEquals(listOf("other"), chat.syncIdentitySourceDao().conversations().map { it.id })
        assertTrue(chat.syncIdentitySourceDao().allCitationRefs().isEmpty())
    }

    /** 保留同步映射但证据行未到时，引用进入可重放队列；补齐行后无需改变原引用。 */
    @Test fun mappingAloneDoesNotSatisfyEvidenceDependency(): Unit = fixture { chat ->
        val dao = chat.rawChatDao()
        val type = SyncEntityType.EVIDENCE_BLOCK
        chat.syncIdentityMappingDao().insert(SyncIdentityMappingEntity(
            syncSpaceId = "space", entityType = type.wireName, localId = "block",
            syncId = "ref", createdAt = NOW, updatedAt = NOW,
        ))
        val original = chat.syncIdentitySourceDao().allEvidenceBlocks().single()
        dao.deleteEvidenceBlockById(original.id)
        val parents = LlmCascadeRows(chat)
        try {
            parents.requireLocalId("space", type, "ref")
            error("映射不应代替外键指向的实体")
        } catch (waiting: SyncApplyDeferredException) {
            // 缺失的是实体行，不应误报映射缺失或使整个会话因外键异常中止。
            assertTrue(waiting.message.orEmpty().contains("evidence_block"))
        }
        dao.insertEvidenceBlocks(listOf(original))
        assertEquals(original.id, parents.requireLocalId("space", type, "ref"))
    }

    /** 所有级联关系均以正式表结构建立；第二个会话不属于本次删除集。 */
    private fun fixture(test: suspend (LlmChatDatabase) -> Unit) = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val chat = Room.inMemoryDatabaseBuilder(context, LlmChatDatabase::class.java).build()
        try {
            val dao = chat.rawChatDao()
            val conversation = LlmConversationEntity(
                id = "c", title = "引用", providerId = null, model = null, createdAt = NOW, updatedAt = NOW,
            )
            dao.insertConversation(conversation)
            dao.insertConversation(conversation.copy(id = "other"))
            dao.insertMessage(LlmMessageEntity(
                id = "message", conversationId = "c", role = LlmChatRole.ASSISTANT, content = "正文",
                createdAt = NOW, updatedAt = NOW,
            ))
            dao.insertContextRefs(listOf(LlmContextRefEntity(
                id = "context", conversationId = "c", assistantMessageId = "message",
                contextId = "source", type = LlmContextType.ARTICLE, contentSnapshot = "原文", contentSha256 = "digest",
                priority = 1, includedInPrompt = true, truncatedInPrompt = false, createdAt = NOW,
            )))
            dao.insertEvidenceBlocks(listOf(LlmEvidenceBlockEntity(
                id = "block", contextRefId = "context", stableLocatorKey = "p",
                kind = LlmEvidenceBlockKind.PARAGRAPH, ordinal = 1, textSnapshot = "原文", normalizedSha256 = "digest",
                locator = LlmEvidenceLocatorV1(sourceKind = LlmEvidenceSourceKind.ARTICLE, normalizedHash = "digest"),
                createdAt = NOW,
            )))
            dao.insertCitationRefs(listOf(LlmCitationRefEntity(
                id = "citation", conversationId = "c", assistantMessageId = "message",
                contextRefId = "context", evidenceBlockId = "block", targetKind = LlmCitationTargetKind.EVIDENCE_BLOCK,
                protocolId = "q", quoteSnapshot = "原文", createdAt = NOW,
            )))
            test(chat)
        } finally {
            chat.close()
        }
    }

    private companion object {
        /** 一个固定时间点下建立完整的外键关系。 */
        const val NOW = 123L
    }
}
