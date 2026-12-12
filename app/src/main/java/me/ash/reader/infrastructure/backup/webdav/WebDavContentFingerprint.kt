package me.ash.reader.infrastructure.backup.webdav

import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

object WebDavContentFingerprint {
    /** 忽略导出时间和对象字段顺序，保留数组顺序及嵌套配置中的时间字段。 */
    fun compute(backupJson: String): String {
        val content = Json.parseToJsonElement(backupJson).jsonObject
        val canonical = JsonObject(content + ("createdAtEpochMillis" to JsonPrimitive(0L))).sortedKeys()
        return MessageDigest.getInstance("SHA-256")
            .digest(canonical.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    private fun JsonElement.sortedKeys(): JsonElement = when (this) {
        is JsonObject -> JsonObject(toSortedMap().mapValues { (_, value) -> value.sortedKeys() })
        is JsonArray -> JsonArray(map { it.sortedKeys() })
        is JsonPrimitive -> this
    }
}
