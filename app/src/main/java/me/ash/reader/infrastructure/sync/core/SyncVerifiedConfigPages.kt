package me.ash.reader.infrastructure.sync.core

import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** VERIFIED 证明旧页完整，不等于已按当前凭据规则检查。直接读将要发送的记录，兼容无来源池的旧页。 */
internal object SyncVerifiedConfigPages {
    /** 记录及 UTF-8 字符都可能跨页；只在配置所属域逐行恢复完整记录，不拼接整包。 */
    fun check(lane: SyncSnapshotLanePages, load: (Int) -> ByteArray) {
        if (lane.replicationLaneId !in SyncConfigExport.CONFIG_LANES) return
        val stream = SyncSnapshotPageInputStream(SyncSnapshotPageInputStream.Options(lane.pageHashes.size, load))
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        InputStreamReader(stream, decoder).buffered().useLines { lines ->
            for (line in lines) {
                SyncSnapshotCancellation.checkpoint()
                val record = SyncConfigExport.parse(line).jsonObject
                val value = record.getValue("value").jsonObject
                when (record.getValue("kind").jsonPrimitive.content) {
                    "ENTITY" -> SyncConfigExport.requireExportable(value.getValue("entityType").jsonPrimitive.content,
                        value.getValue("fields"))
                    "FIELD_VERSION" -> SyncConfigExport.checkVersion(value)
                }
            }
        }
    }
}
