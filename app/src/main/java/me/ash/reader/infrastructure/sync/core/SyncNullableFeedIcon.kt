package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** 图标和其他 Feed 字段一起裁决。显式 JSON null 清空图标，未提供字段保留原值。 */
internal fun JsonElement?.feedIcon(previous: String?): String? {
    if (this == null) return previous
    require(this == JsonNull || (this is JsonPrimitive && isString)) { "Feed icon must be a string or null" }
    return jsonPrimitive.contentOrNull
}
