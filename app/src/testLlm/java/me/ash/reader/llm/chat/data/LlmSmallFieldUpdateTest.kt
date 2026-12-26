package me.ash.reader.llm.chat.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.ash.reader.infrastructure.sync.core.SyncApplyDeferredException
import me.ash.reader.infrastructure.sync.core.SyncGenesisProjectionEntity
import me.ash.reader.infrastructure.sync.core.SyncOperationEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.kotlin.mock

class LlmSmallFieldUpdateTest {
    /** 两个投影入口共用同一列映射，只有真实会话和消息小字段可以确认。 */
    @Test fun sharedFieldSelectionAcceptsOnlyWritableChatColumns() {
        val title = Json.parseToJsonElement("""{"field":"title","value":"new"}""").jsonObject
        val message = Json.parseToJsonElement("""{"field":"historyActive","value":false}""").jsonObject
        assertEquals(LlmSmallFieldUpdate.Change("llm_conversations", "title", "new"),
            LlmSmallFieldUpdate.change("conversation", title))
        assertEquals(LlmSmallFieldUpdate.Change("llm_messages", "history_active", 0),
            LlmSmallFieldUpdate.change("message", message))
        assertThrows(IllegalStateException::class.java) { LlmSmallFieldUpdate.change("conversation", message) }
        assertThrows(IllegalArgumentException::class.java) { LlmSmallFieldUpdate.change("message", title) }
        assertThrows(SyncApplyDeferredException::class.java) { LlmSmallFieldUpdate.change("tool_call", title) }
    }

    /** 实际扩展只认关系实体的 RELATION_SET；实体快照、增量与原操作核销必须使用同一种变更。 */
    @Test fun snapshotAndOperationAgreeOnChatRelationshipMutations() {
        val chat = mock<LlmChatDatabase>()
        val index = LlmProjectionIndex(mock(), chat, LlmCascadeRows(chat))
        val owner = LlmSyncBusinessProjection(chat, index, LlmProjectionEntities(chat, index, LlmSmallFieldUpdate(chat)))
        val cases = mapOf(
            "conversation_article" to "RELATION_SET",
            "citation_annotation_ref" to "RELATION_SET",
            "conversation" to "UPSERT",
        )
        for ((type, expected) in cases) {
            val entity = SyncGenesisProjectionEntity(type, "entity-1", 0L, "{}")
            val subject = LlmProjectionSubject.snapshot("space", entity)
            assertEquals(expected, subject.operationType)
            val source = SyncOperationEntity(
                operationId = "op", syncSpaceId = "space", authorDeviceId = "author", actorIncarnationId = "actor",
                replicationLaneId = "AI_HISTORY", sequence = 1L, logicalClock = 1L, causalContextJson = "{}", dependencyDotsJson = "[]",
                entityType = type, entitySyncId = entity.entitySyncId, entityGeneration = 0L, operationType = expected,
                payloadSchemaVersion = 1, payloadJson = entity.fieldsJson, schemaVersion = 1, createdWallClock = 1L,
                payloadHash = "", signingDigest = "", buildStatus = "SIGNED", createdAt = 1L, updatedAt = 1L,
            )
            owner.requireSnapshotOperation(source)
            val invalid = if (expected == "UPSERT") "RELATION_SET" else "UPSERT"
            assertThrows(SyncApplyDeferredException::class.java) {
                owner.requireSnapshotOperation(source.copy(operationType = invalid))
            }
        }
    }
}
