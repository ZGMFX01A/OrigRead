package me.ash.reader.llm.chat.data

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.ash.reader.infrastructure.sync.core.SyncBlobPayloadCodec
import me.ash.reader.infrastructure.sync.core.SyncApplyDeferredException
import me.ash.reader.infrastructure.sync.core.SyncGenesisProjectionEntity
import me.ash.reader.infrastructure.sync.core.SyncOperationEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.kotlin.mock

class LlmSmallFieldUpdateTest {
    /** 即时附件不能借用其他字段或实体写入；历史内联文本没有 blobRefs，仍可直接读。 */
    @Test fun attachmentOwnershipIsTheSameForSendAndReceive() {
        val target = LlmSnapshotBodyField.TOOL_RESULT
        val ref = SyncBlobPayloadCodec.utf8TextReference(target, "报表😀")
        val json = Json.encodeToString(mapOf("blobRefs" to listOf(ref)))
        assertEquals(listOf(ref), LlmSnapshotBodyField.references("tool_call", json))
        assertEquals(10L, ref.manifest.totalBytes)
        assertThrows(IllegalStateException::class.java) { LlmSnapshotBodyField.references("conversation_article", json) }
        val moved = Json.encodeToString(mapOf("blobRefs" to listOf(ref.copy(field = "arguments"))))
        assertThrows(IllegalStateException::class.java) { LlmSnapshotBodyField.references("tool_call", moved) }
        assertEquals(emptyList<Any>(), LlmSnapshotBodyField.references("tool_call", """{"resultContent":"内联"}"""))
        assertThrows(IllegalArgumentException::class.java) { SyncBlobPayloadCodec.references("""{"blobRefs":{}}""") }
        assertThrows(IllegalArgumentException::class.java) { SyncBlobPayloadCodec.references("{") }
    }

    /** 旧包只保留作者在 fields 声明的候选。低时钟操作不能留下将来可能生效的错列引用。 */
    @Test fun oldJoinReferencesAreValidatedBeforeChoosingTheWinner() {
        val ref = SyncBlobPayloadCodec.utf8TextReference(LlmSnapshotBodyField.TOOL_RESULT, "data")
        val raw = Json.encodeToString(listOf(ref))
        val op = SyncOperationEntity(
            operationId = "incoming", syncSpaceId = "space", authorDeviceId = "peer", actorIncarnationId = "writer",
            replicationLaneId = "AI_HISTORY", sequence = 1, logicalClock = 1, causalContextJson = "{}",
            dependencyDotsJson = "[]", entityType = "tool_call", entitySyncId = "call", entityGeneration = 0,
            operationType = "UPSERT", payloadSchemaVersion = 1, schemaVersion = 1, createdWallClock = 1L,
            payloadJson = """{"fields":{"name":"job"},"blobRefs":$raw}""",
            payloadHash = "", signingDigest = "", buildStatus = "SIGNED", createdAt = 1L, updatedAt = 1L,
        )
        val fields = LlmPagedOperationMerge.incomingFields(op)
        assertEquals(setOf("name"), fields.keys)
        val signed = op.copy(payloadJson = """{"fields":{"name":"job","blobRefs":$raw},"blobRefs":$raw}""")
        assertEquals(setOf("name", "blobRefs"), LlmPagedOperationMerge.incomingFields(signed).keys)
        val bad = Json.encodeToString(listOf(ref.copy(field = "argumentsJson")))
        assertThrows(IllegalStateException::class.java) {
            LlmPagedOperationMerge.incomingFields(op.copy(payloadJson = """{"blobRefs":$bad}"""))
        }
    }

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

    /** 旧版签名保留两份相同索引只产生一次字节传输；冲突或错列必须在访问文件前失败。 */
    @Test fun oldJoinTransportRequiresIdenticalCommitmentsAndExactFields() {
        val target = LlmSnapshotBodyField.TOOL_RESULT
        val ref = SyncBlobPayloadCodec.utf8TextReference(target, "结果")
        val inner = Json.encodeToString(listOf(ref))
        val same = Json.parseToJsonElement("""{"fields":{"blobRefs":$inner},"blobRefs":$inner}""").jsonObject
        assertEquals(listOf(ref), LlmSnapshotBodyField.joinReferences("tool_call", same))
        val other = Json.encodeToString(listOf(SyncBlobPayloadCodec.utf8TextReference(target, "另一份")))
        val conflict = Json.parseToJsonElement("""{"fields":{"blobRefs":$inner},"blobRefs":$other}""").jsonObject
        assertThrows(IllegalStateException::class.java) { LlmSnapshotBodyField.joinReferences("tool_call", conflict) }
        assertThrows(IllegalStateException::class.java) { LlmSnapshotBodyField.joinReferences("context_ref", same) }
        val invalid = Json.encodeToString(listOf(ref.copy(field = "argumentsJson")))
        val wrong = Json.parseToJsonElement("""{"fields":{"blobRefs":$invalid}}""").jsonObject
        assertThrows(IllegalStateException::class.java) { LlmSnapshotBodyField.joinReferences("tool_call", wrong) }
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
