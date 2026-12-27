package me.ash.reader.llm.chat.data

import kotlinx.serialization.json.JsonObject
import me.ash.reader.infrastructure.sync.core.SyncBlobDurability
import me.ash.reader.infrastructure.sync.core.SyncBlobPayloadCodec
import me.ash.reader.infrastructure.sync.core.SyncBlobPayloadCodec.TextTarget
import me.ash.reader.infrastructure.sync.core.SyncPayloadBlobRefWire
import me.ash.reader.infrastructure.sync.core.legacyFields
import me.ash.reader.infrastructure.sync.identity.SyncEntityType

/** 正文从即时投影到延迟补齐都按同一组实体、引用用途和业务字段定位。 */
internal enum class LlmSnapshotBodyField(val type: SyncEntityType, val kind: String, val field: String) {
    /** 完整的来源文本。 */
    CONTENT(SyncEntityType.CONTEXT_REF, "context_snapshot", "contentSnapshot"),
    /** 本轮真正送入模型的文本，允许与来源正文不同。 */
    PROMPT(SyncEntityType.CONTEXT_REF, "context_prompt_snapshot", "promptContentSnapshot"),
    /** 引用定位使用的证据块。 */
    EVIDENCE(SyncEntityType.EVIDENCE_BLOCK, "evidence_text", "textSnapshot"),
    /** 展示给用户的引用摘录。 */
    QUOTE(SyncEntityType.CITATION_REF, "citation_quote", "quoteSnapshot");

    /** 发送、接收与延后物化共用同一字段和用途，避免同一内容被写进另一列。 */
    val target = TextTarget(field, kind, SyncBlobDurability.SYNC_DURABLE)

    /** 旧版可能把相同用途记到另一列；下载和盘点在追加义务前都要核对同代记录。 */
    fun existing(obligations: List<LlmSnapshotBodyObligation>, generation: Long): LlmSnapshotBodyObligation? {
        for (body in obligations) {
            if (body.generation == generation) resolve(body.entityType, body.referenceKind, body.field)
        }
        return obligations.firstOrNull { it.field == field }
    }

    companion object {
        /** 工具结果和文章原文必须即时拿到文件，不能进入延后回填队列。 */
        val TOOL_RESULT = TextTarget("resultContent", "tool_result", SyncBlobDurability.SYNC_DURABLE)
        /** 会话附加的原文与可重新抓取的文章缓存是不同的持久内容。 */
        val ARTICLE_ORIGINAL = TextTarget("originalContent", "conversation_article_original", SyncBlobDurability.SYNC_DURABLE)

        /** Reader 的引用图只保存用途，不保存载荷中的字段名。 */
        val kinds = entries.map { it.kind }

        /** 文件到达和策略探测只有实体与用途，不能仅凭用途推测所属实体。 */
        fun find(type: String, kind: String): LlmSnapshotBodyField? =
            entries.firstOrNull { it.type.wireName == type && it.kind == kind }

        /** 旧版义务也须核对用途与字段，不能将同一份正文回填到另一列。 */
        fun resolve(type: String, kind: String, field: String? = null): LlmSnapshotBodyField {
            val target = find(type, kind)
            check(target != null && (field == null || target.field == field)) {
                "SNAPSHOT_BODY_REFERENCE_MISMATCH: $type/$kind/$field"
            }
            return target
        }

        /** 即时必需正文和可延期正文共用实体与用途校验，仅后者进入回填队列。 */
        internal fun target(type: String, kind: String): TextTarget {
            val target = when (kind) {
                TOOL_RESULT.kind -> TOOL_RESULT.takeIf { type == SyncEntityType.TOOL_CALL.wireName }
                ARTICLE_ORIGINAL.kind -> ARTICLE_ORIGINAL.takeIf { type == SyncEntityType.CONVERSATION_ARTICLE.wireName }
                else -> find(type, kind)?.target
            }
            return checkNotNull(target) { "SNAPSHOT_BODY_REFERENCE_MISMATCH: $type/$kind" }
        }

        /** 先检查整组引用再登记 Reader 图；工具结果、会话附件和旧版内联文本沿用原路径。 */
        fun references(type: String, payload: String): List<SyncPayloadBlobRefWire> =
            SyncBlobPayloadCodec.references(payload).onEach { requireTarget(type, it) }

        /** 旧版外层清单来自活库，内层才是冻结字段。只合并传输义务，不改写原始操作或候选。 */
        internal fun joinReferences(type: String, root: JsonObject): List<SyncPayloadBlobRefWire> {
            val outer = SyncBlobPayloadCodec.references(root)
            val fields = root.legacyFields() ?: return outer
            val byKind = linkedMapOf<String, SyncPayloadBlobRefWire>()
            for (ref in SyncBlobPayloadCodec.references(fields) + outer) {
                requireTarget(type, ref)
                val previous = byKind.put(ref.referenceKind, ref)
                check(previous == null || previous == ref) { "AI_HISTORY_BLOB_CONFLICT: ${ref.referenceKind}" }
            }
            return byKind.values.toList()
        }

        /** 传输和实际写列共用唯一的用途校验。 */
        private fun requireTarget(type: String, ref: SyncPayloadBlobRefWire) {
            check(target(type, ref.referenceKind).field == ref.field) {
                "SNAPSHOT_BODY_REFERENCE_MISMATCH: $type/${ref.referenceKind}/${ref.field}"
            }
        }
    }
}
