package me.ash.reader.infrastructure.backup.webdav

import okhttp3.HttpUrl

/** 默认保留最近 10 份本机自动备份。 */
const val DEFAULT_AUTO_RETENTION_COUNT = 10

enum class WebDavBackupTrigger {
    /** 用户主动发起的备份。 */
    MANUAL,

    /** 定时任务发起的备份。 */
    AUTO,
}

enum class WebDavSnapshotKind {
    /** 可以恢复，不纳入自动清理。 */
    MANUAL,

    /** 仅当安装 ID 属于本机时才纳入自动清理。 */
    AUTO,

    /** 无规范快照文件名的可见 JSON 文件，不纳入自动清理。 */
    EXTERNAL,
}

data class WebDavBackupSettings(
    val directoryUrl: String = "",
    val username: String = "",
    val hasPassword: Boolean = false,
    val passwordUnreadable: Boolean = false,
    val boundAccountId: Int? = null,
    val autoBackupEnabled: Boolean = false,
    val autoBackupWifiOnly: Boolean = false,
    val autoRetentionCount: Int = DEFAULT_AUTO_RETENTION_COUNT,
    val installationId: String,
    val lastSuccessAtEpochMs: Long? = null,
    val lastSuccessTrigger: WebDavBackupTrigger? = null,
    val lastErrorMessage: String? = null,
    val lastErrorAtEpochMs: Long? = null,
    val lastUploadedContentHash: String? = null,
    val hasPendingAutoBackup: Boolean = false,
    val connectionGeneration: Long = 0L,
    val connectionVerifiedWrite: Boolean = false,
)

sealed interface WebDavPasswordReadResult {
    data class Present(val password: String) : WebDavPasswordReadResult {
        override fun toString(): String = "Present"
    }

    data object Missing : WebDavPasswordReadResult
    data class Unreadable(val cause: Throwable) : WebDavPasswordReadResult
}

data class WebDavConnectionConfig(val directoryUrl: String, val username: String, val password: String) {
    override fun toString(): String = "WebDavConnectionConfig"
}

sealed interface WebDavConnectionTestResult {
    data class ReadWriteOk(val normalizedUrl: String) : WebDavConnectionTestResult
    data class ReadOnly(val normalizedUrl: String, val detail: String) : WebDavConnectionTestResult
    data class DirectoryNotFound(val normalizedUrl: String) : WebDavConnectionTestResult
    data class NotADirectory(val normalizedUrl: String) : WebDavConnectionTestResult
    data class AuthFailed(val httpCode: Int, val detail: String) : WebDavConnectionTestResult
    data class Failed(val httpCode: Int?, val detail: String, val retryable: Boolean) : WebDavConnectionTestResult
}

data class WebDavRemoteSnapshot(
    val fileName: String,
    val remotePathHref: String,
    val kind: WebDavSnapshotKind,
    val createdAtEpochMs: Long,
    val lastModifiedEpochMs: Long?,
    val sizeBytes: Long?,
    val installationId: String?,
    val isCurrentInstallation: Boolean,
)

/** 是否因服务端不支持 MOVE 而直接上传到正式文件名。 */
data class WebDavUploadResult(val usedFallbackDirectPut: Boolean)

enum class WebDavErrorCategory {
    /** 认证失败或权限不足（401 / 403）。 */
    AUTH,

    /** 请求的目录或文件不存在（404）。 */
    NOT_FOUND,

    /** URL 或文件名等本地配置无效。 */
    INVALID_CONFIG,

    /** 禁止明文传输、异源重定向与协议降级。 */
    SECURITY_BLOCKED,

    /** 响应体超过该操作允许的大小。 */
    PAYLOAD_TOO_LARGE,

    /** 请求过于频繁（429）。 */
    RATE_LIMITED,

    /** 服务端错误（5xx）。 */
    SERVER_ERROR,

    /** 请求或读取响应时发生网络错误。 */
    NETWORK,

    /** 服务端响应不符合操作所需的 WebDAV 协议。 */
    PROTOCOL,
}

class WebDavException(
    val category: WebDavErrorCategory,
    val httpCode: Int?,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    val isRetryable: Boolean
        get() = when (category) {
            WebDavErrorCategory.NETWORK, WebDavErrorCategory.RATE_LIMITED, WebDavErrorCategory.SERVER_ERROR -> true
            else -> false
        }
}

internal fun WebDavBackupSettings.canReusePassword(
    directoryUrl: String,
    username: String,
    normalize: (String) -> HttpUrl = { normalizeWebDavDirectoryUrl(it) },
): Boolean {
    if (this.username.isBlank() || this.username.trim() != username.trim()) return false
    return try {
        normalize(this.directoryUrl).hasSameWebDavOrigin(normalize(directoryUrl))
    } catch (_: WebDavException) {
        false
    }
}
