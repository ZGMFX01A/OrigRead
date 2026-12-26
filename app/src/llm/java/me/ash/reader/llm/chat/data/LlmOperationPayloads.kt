package me.ash.reader.llm.chat.data

import javax.inject.Inject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.core.SyncFrozenSourceContext
import me.ash.reader.infrastructure.sync.core.SyncLocalBlobStore
import me.ash.reader.infrastructure.sync.core.SyncPayloadBlobRefWire
import me.ash.reader.infrastructure.sync.identity.SyncEntityType

/** Chat 导出的本地引用按来源库解析；Genesis 和当前日志必须使用各自的固定视图。 */
class LlmOperationPayloads @Inject constructor(
    private val reader: AndroidDatabase,
    private val chat: LlmChatDatabase,
    private val files: SyncLocalBlobStore,
) {
    /** 根 id 是设备内部主键，嵌套 id 则是用户内容的一部分，必须原样保留。 */
    suspend fun resolve(space: String, payload: String): String =
        resolveValue(space, Json.parseToJsonElement(payload), root = true).toString()

    /** 列表、嵌套对象与标量沿用统一的 LocalId 到 SyncId 规则。 */
    private suspend fun resolveValue(space: String, value: JsonElement, root: Boolean = false): JsonElement =
        when (value) {
            is JsonObject -> JsonObject(buildMap {
                for ((key, child) in value) {
                    if (root && key == "id") continue
                    val type = REFERENCES[key]
                    if (type != null && child is JsonPrimitive && child.isString) {
                        put(key.removeSuffix("LocalId") + "SyncId", JsonPrimitive(syncId(space, type, child.content)))
                    } else put(key, resolveValue(space, child))
                }
            })
            is JsonArray -> JsonArray(value.map { resolveValue(space, it) })
            else -> value
        }

    /** 只有文章归 Reader 管理；找不到绑定不可将本机标识当作远端标识发送。 */
    private suspend fun syncId(space: String, type: SyncEntityType, localId: String): String {
        val dao = if (type == SyncEntityType.ARTICLE) {
            SyncFrozenSourceContext.database(reader).syncIdentityMappingDao()
        } else {
            SyncFrozenSourceContext.database(chat, "chat").syncIdentityMappingDao()
        }
        return checkNotNull(dao.findByLocalId(space, type.wireName, localId)) {
            "Missing ${type.wireName} Sync ID for local reference $localId"
        }.syncId
    }

    /** 首次建日志前流式核验附件，不在 Reader 写事务中加载整篇正文。 */
    fun verify(ref: SyncPayloadBlobRefWire) {
        val manifest = ref.manifest
        val file = checkNotNull(files.getBlobFile(manifest.hash)) { "Missing Chat Blob ${manifest.hash}" }
        check(file.length() == manifest.totalBytes && files.verifyFile(manifest.hash, file, force = true)) {
            "Chat Blob does not match its manifest: ${manifest.hash}"
        }
    }

    private companion object {
        /** Chat 载荷中需要跨设备转换的所有本地主键。 */
        val REFERENCES = mapOf(
            "conversationLocalId" to SyncEntityType.CONVERSATION,
            "assistantMessageLocalId" to SyncEntityType.MESSAGE,
            "contextRefLocalId" to SyncEntityType.CONTEXT_REF,
            "evidenceBlockLocalId" to SyncEntityType.EVIDENCE_BLOCK,
            "annotationLocalId" to SyncEntityType.CITATION_ANNOTATION,
            "citationRefLocalId" to SyncEntityType.CITATION_REF,
            "articleLocalId" to SyncEntityType.ARTICLE,
            "toolCallLocalId" to SyncEntityType.TOOL_CALL,
        )
    }
}
