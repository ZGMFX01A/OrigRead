package me.ash.reader.llm.chat.data

import kotlinx.serialization.json.JsonPrimitive
import me.ash.reader.infrastructure.sync.core.legacyJoinFields
import me.ash.reader.infrastructure.sync.core.SyncApplyDeferredException
import me.ash.reader.infrastructure.sync.core.SyncGenesisProjectionEntity
import me.ash.reader.infrastructure.sync.core.SyncMutationType
import me.ash.reader.infrastructure.sync.core.SyncOperationEntity
import me.ash.reader.infrastructure.sync.identity.SyncEntityType

/** 业务投影所需身份独立于签名 Operation，快照不伪造作者、Dot 或逻辑时钟。 */
internal data class LlmProjectionSubject(val syncSpaceId: String, val entityType: String,
    val entitySyncId: String, val entityGeneration: Long, val operationType: String) {
    /** 只有已识别的旧入组整行才能恢复关系语义，普通关系 UPSERT 仍须拒绝。 */
    fun requireStateMutation() {
        val expected = stateMutation(entityType)
        if (operationType != expected.name) throw SyncApplyDeferredException("$entityType requires ${expected.name}")
    }

    companion object {
        /** 两类关联实体由关系操作写入；普通实体的整行投影使用 UPSERT。 */
        fun stateMutation(type: String): SyncMutationType = when (type) {
            SyncEntityType.CONVERSATION_ARTICLE.wireName,
            SyncEntityType.CITATION_ANNOTATION_REF.wireName -> SyncMutationType.RELATION_SET
            else -> SyncMutationType.UPSERT
        }

        /** 已验签操作保留真实 mutation 类型，只提取业务投影需要的身份。 */
        fun operation(value: SyncOperationEntity): LlmProjectionSubject = LlmProjectionSubject(
            syncSpaceId = value.syncSpaceId, entityType = value.entityType, entitySyncId = value.entitySyncId,
            entityGeneration = value.entityGeneration, operationType = projectionType(value))

        /** 只还原业务写端语义；两端点必须都来自原作者签名的 fields，原件和回执仍保留 UPSERT。 */
        private fun projectionType(op: SyncOperationEntity): String {
            val endpoints = when (op.entityType) {
                "conversation_article" -> listOf("conversationSyncId", "articleSyncId")
                "citation_annotation_ref" -> listOf("annotationSyncId", "citationRefSyncId")
                else -> return op.operationType
            }
            val fields = op.legacyJoinFields() ?: return op.operationType
            val complete = endpoints.all { key ->
                val id = fields[key] as? JsonPrimitive
                id != null && id.isString && id.content.isNotBlank()
            }
            return if (complete) SyncMutationType.RELATION_SET.name else op.operationType
        }

        /** Snapshot ENTITY 直接表达完整状态；关系实体沿用正式 RELATION_SET 投影。 */
        fun snapshot(space: String, entity: SyncGenesisProjectionEntity): LlmProjectionSubject = LlmProjectionSubject(
            syncSpaceId = space, entityType = entity.entityType, entitySyncId = entity.entitySyncId,
            entityGeneration = entity.generation, operationType = stateMutation(entity.entityType).name)
    }
}
