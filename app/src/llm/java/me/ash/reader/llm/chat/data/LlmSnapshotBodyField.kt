package me.ash.reader.llm.chat.data

import me.ash.reader.infrastructure.sync.core.SyncBlobPayloadCodec
import me.ash.reader.infrastructure.sync.core.SyncPayloadBlobRefWire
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

    /** 旧版可能把相同用途记到另一列；下载和盘点在追加义务前都要核对同代记录。 */
    fun existing(obligations: List<LlmSnapshotBodyObligation>, generation: Long): LlmSnapshotBodyObligation? {
        for (body in obligations) {
            if (body.generation == generation) resolve(body.entityType, body.referenceKind, body.field)
        }
        return obligations.firstOrNull { it.field == field }
    }

    companion object {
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

        /** 先检查整组引用再登记 Reader 图；工具结果、会话附件和旧版内联文本沿用原路径。 */
        fun references(type: String, payload: String): List<SyncPayloadBlobRefWire> =
            SyncBlobPayloadCodec.references(payload).onEach { ref ->
                if (ref.referenceKind in kinds || entries.any { it.field == ref.field }) {
                    resolve(type, ref.referenceKind, ref.field)
                }
            }
    }
}
