package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 文章正文的逻辑字段，传输时以附件引用表示。 */
const val SYNC_ARTICLE_FULL_CONTENT_FIELD = "fullContentHtml"
/** 正文和其他文章附件不能共用写入目标。 */
const val SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND = "article_full_content"

object SyncBlobPayloadCodec {
    /** 解码忽略扩展字段，但保留声明清单要求的必填项。 */
    private val json = Json { ignoreUnknownKeys = true }

    data class TextTarget(val field: String, val kind: String, val durability: SyncBlobDurability)

    /** 旧版内联正文没有引用；有声明的载荷必须能完整解码，不能当作无附件继续发送。 */
    fun references(payloadJson: String): List<SyncPayloadBlobRefWire> =
        references(json.parseToJsonElement(payloadJson).jsonObject)

    /** 仅解码指定层的原始清单，是否允许读取内层由持有版本和实体类型的调用方决定。 */
    internal fun references(payload: JsonObject): List<SyncPayloadBlobRefWire> {
        val refs = payload["blobRefs"] ?: return emptyList()
        if (refs == JsonNull) return emptyList()
        require(refs is JsonArray) { "Operation blobRefs must be an array" }
        return json.decodeFromJsonElement(ListSerializer(SyncPayloadBlobRefWire.serializer()), refs)
    }

    /** 核对协议字段和值指向同一篇正文，缺失依赖仍按原操作语义等待。 */
    internal fun articleBodyReference(payloadJson: String, value: JsonElement): SyncPayloadBlobRefWire {
        val hash = value.jsonPrimitive.content
        val reference = references(payloadJson).singleOrNull {
            it.field == SYNC_ARTICLE_FULL_CONTENT_FIELD && it.referenceKind == SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND
        } ?: throw SyncApplyDeferredException("Article full-content operation has no Blob reference")
        require(reference.manifest.hash == hash) { "Article full-content field hash does not match Blob manifest" }
        return reference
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
