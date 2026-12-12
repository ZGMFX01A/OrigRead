package me.ash.reader.infrastructure.backup.webdav

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale
import java.util.UUID

object WebDavSnapshotNaming {
    /** 严格解析 UTC 文件名时间戳，不接受不存在的公历日期。 */
    private val timestamp = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT)

    /** 只有完整匹配命名协议的文件才能归类为本应用生成的快照。 */
    private val snapshotPattern = Regex("""origread-v1-(\d{8}T\d{6}Z)-(manual|auto)-([0-9a-f]{8})-[0-9a-f]{6}\.json""")

    /** 仅匹配本应用上传使用的临时文件，排除写探针。 */
    private val tempUploadPattern = Regex("""\.origread-uploading-[0-9a-f]{12}\.tmp""")

    fun generateSnapshotFileName(
        createdAtEpochMs: Long,
        trigger: WebDavBackupTrigger,
        installationId: String,
        randomHex: String = randomWebDavHex(6),
    ): String {
        requireLowerHex(installationId, 8)
        requireLowerHex(randomHex, 6)
        val date = Instant.ofEpochMilli(createdAtEpochMs).atOffset(ZoneOffset.UTC)
        require(date.year in 0..9999) { "快照时间超出文件名支持的年份范围" }
        return "origread-v1-${timestamp.format(date)}-${trigger.name.lowercase(Locale.ROOT)}-$installationId-$randomHex.json"
    }

    fun generateTempUploadFileName(randomHex: String = randomWebDavHex(12)): String {
        requireLowerHex(randomHex, 12)
        return ".origread-uploading-$randomHex.tmp"
    }

    fun generateWriteProbeFileName(randomHex: String = randomWebDavHex(12)): String {
        requireLowerHex(randomHex, 12)
        return ".origread-probe-$randomHex.tmp"
    }

    fun parseSnapshotFileName(
        fileName: String,
        currentInstallationId: String,
        lastModifiedEpochMs: Long?,
        sizeBytes: Long?,
        remotePathHref: String,
    ): WebDavRemoteSnapshot? {
        if (fileName.startsWith('.') || !fileName.endsWith(".json", ignoreCase = true) ||
            !isWebDavFileName(fileName)
        ) return null

        val match = snapshotPattern.matchEntire(fileName)
        if (match != null) {
            val (date, trigger, installationId) = match.destructured
            val createdAt = try {
                LocalDateTime.parse(date, timestamp).toInstant(ZoneOffset.UTC).toEpochMilli()
            } catch (_: DateTimeParseException) {
                null
            }
            if (createdAt != null) {
                return WebDavRemoteSnapshot(
                    fileName = fileName,
                    remotePathHref = remotePathHref,
                    kind = if (trigger == "auto") WebDavSnapshotKind.AUTO else WebDavSnapshotKind.MANUAL,
                    createdAtEpochMs = createdAt,
                    lastModifiedEpochMs = lastModifiedEpochMs,
                    sizeBytes = sizeBytes,
                    installationId = installationId,
                    isCurrentInstallation = installationId == currentInstallationId,
                )
            }
        }

        return WebDavRemoteSnapshot(
            fileName = fileName,
            remotePathHref = remotePathHref,
            kind = WebDavSnapshotKind.EXTERNAL,
            createdAtEpochMs = lastModifiedEpochMs ?: 0L,
            lastModifiedEpochMs = lastModifiedEpochMs,
            sizeBytes = sizeBytes,
            installationId = null,
            isCurrentInstallation = false,
        )
    }

    fun isTempUploadFile(fileName: String): Boolean = tempUploadPattern.matches(fileName)

    fun selectSnapshotsToPrune(
        snapshots: List<WebDavRemoteSnapshot>,
        retentionCount: Int,
    ): List<WebDavRemoteSnapshot> =
        snapshots.filter { it.kind == WebDavSnapshotKind.AUTO && it.isCurrentInstallation }
            .sortedByDescending { it.createdAtEpochMs }
            .drop(retentionCount.coerceAtLeast(0))

    private fun requireLowerHex(value: String, length: Int) {
        require(value.length == length && value.all { it in '0'..'9' || it in 'a'..'f' }) {
            "快照文件名要求 $length 位小写十六进制字符"
        }
    }
}

/** 生成安装标识或文件名所需的随机小写十六进制片段。 */
internal fun randomWebDavHex(length: Int): String = UUID.randomUUID().toString().replace("-", "").take(length)

/** 文件操作仅接受单个解码后的路径段，不允许越过备份目录。 */
internal fun isWebDavFileName(name: String): Boolean =
    name.isNotBlank() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it.isISOControl() }
