package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject

/** 文章正文的逻辑字段，传输时以附件引用表示。 */
const val SYNC_ARTICLE_FULL_CONTENT_FIELD = "fullContentHtml"
/** 正文和其他文章附件不能共用写入目标。 */
const val SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND = "article_full_content"

object SyncBlobPayloadCodec {
    /** 解码忽略扩展字段，但保留声明清单要求的必填项。 */
    private val json = Json { ignoreUnknownKeys = true }

    data class TextTarget(val field: String, val kind: String, val durability: SyncBlobDurability)

    /** 旧版内联正文没有引用；有声明的载荷必须能完整解码，不能当作无附件继续发送。 */
    fun references(payloadJson: String): List<SyncPayloadBlobRefWire> {
        val refs = json.parseToJsonElement(payloadJson).jsonObject["blobRefs"] ?: return emptyList()
        if (refs == JsonNull) return emptyList()
        require(refs is JsonArray) { "Operation blobRefs must be an array" }
        return json.decodeFromJsonElement(ListSerializer(SyncPayloadBlobRefWire.serializer()), refs)
    }

    /** 摘要和字节数取同一份 UTF-8 内容；用途及持久级别来自发送方的字段契约。 */
    fun utf8TextReference(target: TextTarget, text: String): SyncPayloadBlobRefWire {
        val bytes = text.toByteArray(Charsets.UTF_8)
        return SyncPayloadBlobRefWire(
            field = target.field,
            referenceKind = target.kind,
            manifest = SyncBlobManifestWire(
                hash = SyncOperationCanonicalizer.sha256Hex(bytes),
                totalBytes = bytes.size.toLong(),
                mediaType = "text/plain; charset=utf-8",
                durability = target.durability,
            ),
        )
    }

    /** 文章可重新抓取，仍使用原有的可再生缓存策略。 */
    fun articleFullContentReference(text: String): SyncPayloadBlobRefWire =
        utf8TextReference(TextTarget(SYNC_ARTICLE_FULL_CONTENT_FIELD, SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND,
            SyncBlobDurability.REHYDRATABLE), text)
}
