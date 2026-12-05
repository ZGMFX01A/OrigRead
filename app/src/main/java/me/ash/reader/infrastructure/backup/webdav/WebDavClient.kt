package me.ash.reader.infrastructure.backup.webdav

import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.ash.reader.infrastructure.net.useCancellable
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer

/** 配置备份的 WebDAV 传输边界：凭据仅发往配置的 HTTPS 源站。 */
@Singleton
class WebDavClient internal constructor(
    baseOkHttpClient: OkHttpClient,
    private val allowInsecureHttpForTest: Boolean = false,
) {
    @Inject
    constructor(baseOkHttpClient: OkHttpClient) : this(baseOkHttpClient, false)

    private val client = baseOkHttpClient.newBuilder()
        .cache(null)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    fun normalizeDirectoryUrl(raw: String): HttpUrl =
        normalizeWebDavDirectoryUrl(raw, allowInsecureHttpForTest)

    suspend fun testConnection(config: WebDavConnectionConfig): WebDavConnectionTestResult {
        val credentials = config.credentials()
        return try {
            val (url, isCollection) = checkDirectory(normalizeDirectoryUrl(config.directoryUrl), credentials)
            when (isCollection) {
                null -> WebDavConnectionTestResult.DirectoryNotFound(url.toString())
                false -> WebDavConnectionTestResult.NotADirectory(url.toString())
                true -> probeWrite(url, credentials)
            }
        } catch (error: WebDavException) {
            val detail = error.message.orEmpty()
            val code = error.httpCode
            if (code != null && error.category == WebDavErrorCategory.AUTH) {
                WebDavConnectionTestResult.AuthFailed(code, detail)
            } else {
                WebDavConnectionTestResult.Failed(code, detail, error.isRetryable)
            }
        }
    }

    suspend fun createDirectory(config: WebDavConnectionConfig): HttpUrl {
        val url = normalizeDirectoryUrl(config.directoryUrl)
        val credentials = config.credentials()
        val (effectiveUrl, created) = exchange(request(url, "MKCOL", credentials)) { response ->
            val directory = response.request.url.withDirectorySlash()
            when (response.code) {
                201 -> directory to true
                405 -> directory to false
                409 -> throw WebDavException(WebDavErrorCategory.PROTOCOL, 409, "上级目录不存在，请先确认路径或先创建上级目录")
                else -> throw response.toWebDavError()
            }
        }
        if (created) return effectiveUrl

        val (existingUrl, isCollection) = checkDirectory(effectiveUrl, credentials)
        return when (isCollection) {
            true -> existingUrl
            false -> throw WebDavException(WebDavErrorCategory.PROTOCOL, 405, "目标路径已存在，但不是目录")
            null -> throw WebDavException(WebDavErrorCategory.NOT_FOUND, 404, "目标目录不存在，服务器未能创建目录")
        }
    }

    suspend fun listSnapshots(config: WebDavConnectionConfig, currentInstallationId: String): List<WebDavRemoteSnapshot> =
        readSnapshots(config, currentInstallationId)
            .sortedByDescending { it.createdAtEpochMs }
            .take(MAX_SNAPSHOTS)
            .toList()

    /** 保留策略使用与 UI 相同的解析结果，但不受列表展示的条数限制。 */
    internal suspend fun listSnapshotsForRetention(
        config: WebDavConnectionConfig,
        currentInstallationId: String,
    ): List<WebDavRemoteSnapshot> = readSnapshots(config, currentInstallationId).toList()

    private suspend fun readSnapshots(
        config: WebDavConnectionConfig,
        currentInstallationId: String,
    ): Sequence<WebDavRemoteSnapshot> =
        listEntries(config).asSequence()
            .mapNotNull {
                WebDavSnapshotNaming.parseSnapshotFileName(
                    it.fileName, currentInstallationId, it.lastModifiedEpochMs, it.contentLength, it.href,
                )
            }
            .distinctBy { it.fileName }

    /** 仅识别有服务端时间戳且已早于阈值的上传临时文件。 */
    suspend fun listOrphanTempFiles(config: WebDavConnectionConfig, olderThanEpochMs: Long): List<String> =
        listEntries(config)
            .filter {
                WebDavSnapshotNaming.isTempUploadFile(it.fileName) &&
                    it.lastModifiedEpochMs?.let { time -> time < olderThanEpochMs } == true
            }
            .map { it.fileName }
            .distinct()

    suspend fun uploadSnapshot(
        config: WebDavConnectionConfig,
        finalFileName: String,
        contentUtf8: ByteArray,
    ): WebDavUploadResult {
        if (contentUtf8.size.toLong() > DOWNLOAD_LIMIT) {
            throw WebDavException(WebDavErrorCategory.PAYLOAD_TOO_LARGE, null, "配置备份超过 10 MB 大小限制，无法上传")
        }
        requireFileName(finalFileName)
        val directory = normalizeDirectoryUrl(config.directoryUrl)
        val credentials = config.credentials()
        val body = contentUtf8.toRequestBody(JSON_MEDIA_TYPE)
        var temporaryUrl = fileUrl(directory, WebDavSnapshotNaming.generateTempUploadFileName())
        val effectiveFinalUrl: HttpUrl
        var published = false
        try {
            exchange(request(temporaryUrl, "PUT", credentials, body)) { response ->
                temporaryUrl = response.request.url
                response.requireSuccess()
            }
            val effectiveDirectory = temporaryUrl.parentDirectoryUrl()
            effectiveFinalUrl = fileUrl(effectiveDirectory, finalFileName)
            val move = request(temporaryUrl, "MOVE", credentials).newBuilder()
                .header("Destination", effectiveFinalUrl.toString())
                .header("Overwrite", "F")
                .build()
            exchange(move, allowRedirects = false) { response ->
                when (response.code) {
                    200, 201, 204 -> published = true
                    405, 501, 502, in 300..399 -> Unit
                    else -> throw response.toWebDavError()
                }
            }
        } finally {
            if (!published) deleteBestEffort(temporaryUrl, credentials)
        }
        if (published) return WebDavUploadResult(usedFallbackDirectPut = false)

        // 服务器不支持 MOVE 时仍要求目标不存在，避免覆盖另一份正式快照。
        val directPut = request(effectiveFinalUrl, "PUT", credentials, body).newBuilder()
            .header("If-None-Match", "*")
            .build()
        exchange(directPut) { it.requireSuccess() }
        return WebDavUploadResult(usedFallbackDirectPut = true)
    }

    suspend fun downloadSnapshot(config: WebDavConnectionConfig, fileName: String): String {
        val url = fileUrl(normalizeDirectoryUrl(config.directoryUrl), fileName)
        val credentials = config.credentials()
        return exchange(request(url, "GET", credentials)) { response ->
            // 206 是部分内容，不能当作完整备份交给恢复流程。
            if (response.code != 200) throw response.toWebDavError()
            response.readBounded(DOWNLOAD_LIMIT).toString(Charsets.UTF_8).removePrefix("\uFEFF")
        }
    }

    suspend fun deleteFile(config: WebDavConnectionConfig, fileName: String) {
        val url = fileUrl(normalizeDirectoryUrl(config.directoryUrl), fileName)
        delete(url, config.credentials())
    }

    private suspend fun probeWrite(directory: HttpUrl, credentials: RequestCredentials): WebDavConnectionTestResult {
        var url = fileUrl(directory, WebDavSnapshotNaming.generateWriteProbeFileName())
        var shouldClean = true
        try {
            return exchange(request(url, "PUT", credentials, PROBE_BODY)) { response ->
                url = response.request.url
                shouldClean = response.isSuccessful
                when {
                    response.isSuccessful && response.code != 207 -> WebDavConnectionTestResult.ReadWriteOk(directory.toString())
                    response.code == 403 || response.code == 405 -> WebDavConnectionTestResult.ReadOnly(
                        directory.toString(), "WebDAV 目录可读取，但没有写入权限（HTTP ${response.code}），仅可恢复备份",
                    )
                    else -> throw response.toWebDavError()
                }
            }
        } finally {
            if (shouldClean) deleteBestEffort(url, credentials)
        }
    }

    /** null 表示 HTTP 404；false 表示服务端确认目标是文件。 */
    private suspend fun checkDirectory(url: HttpUrl, credentials: RequestCredentials): Pair<HttpUrl, Boolean?> =
        propfind(url, credentials, depth = 0) { response ->
            val effectiveUrl = response.request.url.withDirectorySlash()
            when (response.code) {
                404 -> effectiveUrl to null
                207 -> {
                    val entry = WebDavXmlParser.parseDirectory(response.readXml(), effectiveUrl)
                        ?: throw WebDavException(WebDavErrorCategory.PROTOCOL, 207, "WebDAV 目录响应缺少目标路径的属性")
                    when (entry.kind) {
                        WebDavXmlParser.ResourceKind.COLLECTION -> effectiveUrl to true
                        WebDavXmlParser.ResourceKind.FILE -> effectiveUrl to false
                        WebDavXmlParser.ResourceKind.UNKNOWN ->
                            throw WebDavException(WebDavErrorCategory.PROTOCOL, 207, "WebDAV 目录响应缺少资源类型属性")
                    }
                }
                else -> throw response.toWebDavError()
            }
        }

    private suspend fun listEntries(config: WebDavConnectionConfig): List<WebDavXmlParser.Entry> {
        val credentials = config.credentials()
        val url = normalizeDirectoryUrl(config.directoryUrl)
        return propfind(url, credentials, depth = 1) { response ->
            if (response.code != 207) throw response.toWebDavError()
            WebDavXmlParser.parseChildren(response.readXml(), response.request.url)
        }
    }

    private suspend fun <T> propfind(
        url: HttpUrl,
        credentials: RequestCredentials,
        depth: Int,
        read: (Response) -> T,
    ): T {
        val find = request(url, "PROPFIND", credentials, PROPFIND_BODY).newBuilder()
            .header("Depth", depth.toString())
            .build()
        return exchange(find, consume = read)
    }

    private suspend fun delete(url: HttpUrl, credentials: RequestCredentials) {
        exchange(request(url, "DELETE", credentials), allowRedirects = false) { response ->
            if (response.code in 300..399) {
                throw WebDavException(WebDavErrorCategory.SECURITY_BLOCKED, response.code, "已拦截 WebDAV 删除请求的重定向")
            }
            if (response.code !in DELETE_SUCCESS_CODES) throw response.toWebDavError()
        }
    }

    private suspend fun deleteBestEffort(url: HttpUrl, credentials: RequestCredentials) {
        // 上传或探针被取消时也补偿，但不无限期阻塞取消，且不覆盖原操作的错误。
        withContext(NonCancellable + Dispatchers.IO) {
            withTimeoutOrNull(CLEANUP_TIMEOUT_MS) {
                try {
                    delete(url, credentials)
                } catch (_: WebDavException) {
                    // 已有正式结果，或者后续可通过过期临时文件清理补偿。
                }
            }
        }
    }

    private fun request(
        url: HttpUrl,
        method: String,
        credentials: RequestCredentials,
        body: RequestBody? = null,
    ): Request = Request.Builder().url(url).header("Authorization", credentials.header).method(method, body).build()

    private sealed interface ExchangeResult<out T> {
        data class Done<T>(val value: T) : ExchangeResult<T>
        data class Redirect(val url: HttpUrl) : ExchangeResult<Nothing>
    }

    private suspend fun <T> exchange(
        initialRequest: Request,
        allowRedirects: Boolean = true,
        consume: (Response) -> T,
    ): T = withContext(Dispatchers.IO) {
        var request = initialRequest
        var hops = 0
        try {
            while (true) {
                val result = client.newCall(request).useCancellable { response ->
                    if (allowRedirects && response.code in REDIRECT_CODES) {
                        val next = checkedRedirect(response)
                        if (hops == MAX_REDIRECTS) {
                            throw WebDavException(WebDavErrorCategory.PROTOCOL, response.code, "WebDAV 重定向次数过多")
                        }
                        ExchangeResult.Redirect(next)
                    } else {
                        ExchangeResult.Done(consume(response))
                    }
                }
                when (result) {
                    is ExchangeResult.Done -> return@withContext result.value
                    is ExchangeResult.Redirect -> {
                        // 与网页重定向不同，WebDAV 需要保留原方法、Depth、请求体与 Destination。
                        request = request.newBuilder().url(result.url).build()
                        hops++
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("WebDAV 请求必须返回响应或抛出异常")
        } catch (error: IOException) {
            throw WebDavException(WebDavErrorCategory.NETWORK, null, "WebDAV 网络连接或响应读取失败", error)
        }
    }

    private fun checkedRedirect(response: Response): HttpUrl {
        val from = response.request.url
        val next = response.header("Location")?.takeIf { it.isNotBlank() }?.let(from::resolve)
            ?: throw WebDavException(WebDavErrorCategory.PROTOCOL, response.code, "WebDAV 重定向缺少有效的目标地址")
        if (!allowsScheme(next) || !from.hasSameWebDavOrigin(next) || next.hasUserInfo()) {
            throw WebDavException(WebDavErrorCategory.SECURITY_BLOCKED, response.code, "已拦截不安全的 WebDAV 重定向")
        }
        return next
    }

    private fun allowsScheme(url: HttpUrl): Boolean = url.isHttps || allowInsecureHttpForTest

    private fun HttpUrl.parentDirectoryUrl(): HttpUrl =
        newBuilder().removePathSegment(pathSegments.lastIndex).build().withDirectorySlash()

    private fun fileUrl(directory: HttpUrl, fileName: String): HttpUrl {
        requireFileName(fileName)
        return directory.newBuilder().addPathSegment(fileName).build()
    }

    private fun requireFileName(fileName: String) {
        if (!isWebDavFileName(fileName)) {
            throw WebDavException(WebDavErrorCategory.INVALID_CONFIG, null, "WebDAV 文件名必须是单个有效的路径段")
        }
    }

    private fun Response.readXml(): String {
        val bytes = readBounded(PROPFIND_LIMIT)
        // 字节限制先于解码；支持普通 UTF-8 及带 BOM 的 UTF-16 响应。
        val charset = if (bytes.size >= 2 &&
            ((bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte()) ||
                (bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte()))
        ) Charsets.UTF_16 else body?.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        return bytes.toString(charset).removePrefix("\uFEFF")
    }

    private fun Response.readBounded(limit: Long): ByteArray {
        val responseBody = body ?: throw WebDavException(WebDavErrorCategory.PROTOCOL, code, "WebDAV 响应缺少正文")
        if (responseBody.contentLength() > limit) throw payloadTooLarge(code, limit)

        val source = responseBody.source()
        val bytes = Buffer()
        while (bytes.size <= limit) {
            // 最多读取上限加一个字节，兼容 chunked 或经透明解压的响应。
            val count = source.read(bytes, minOf(8_192L, limit + 1 - bytes.size))
            if (count == -1L) return bytes.readByteArray()
        }
        throw payloadTooLarge(code, limit)
    }

    private fun payloadTooLarge(code: Int, limit: Long) = WebDavException(
        WebDavErrorCategory.PAYLOAD_TOO_LARGE, code, "WebDAV 响应超过 ${limit / (1024 * 1024)} MB 限制",
    )

    private fun Response.requireSuccess() {
        if (!isSuccessful || code == 207) throw toWebDavError()
    }

    private fun Response.toWebDavError(): WebDavException {
        val (category, message) = when (code) {
            401 -> WebDavErrorCategory.AUTH to "WebDAV 认证失败（HTTP 401），请检查用户名与应用密码"
            403 -> WebDavErrorCategory.AUTH to "WebDAV 权限不足（HTTP 403）"
            404 -> WebDavErrorCategory.NOT_FOUND to "WebDAV 目录或文件不存在（HTTP 404）"
            413 -> WebDavErrorCategory.PAYLOAD_TOO_LARGE to "WebDAV 服务端拒绝：文件过大（HTTP 413）"
            429 -> WebDavErrorCategory.RATE_LIMITED to "WebDAV 请求过于频繁（HTTP 429），请稍后重试"
            in 500..599 -> WebDavErrorCategory.SERVER_ERROR to "WebDAV 服务端错误（HTTP $code）"
            else -> WebDavErrorCategory.PROTOCOL to "WebDAV 服务端返回异常状态（HTTP $code）"
        }
        return WebDavException(category, code, message)
    }

    private class RequestCredentials(val header: String)

    private fun WebDavConnectionConfig.credentials() =
        RequestCredentials(Credentials.basic(username, password, Charsets.UTF_8))

    private companion object {
        // WebDAV 请求的 UTF-8 内容类型、属性清单与固定两字节写探针。
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val PROPFIND_BODY = """
            <?xml version="1.0" encoding="utf-8"?>
            <propfind xmlns="DAV:"><prop><resourcetype/><getcontentlength/><getlastmodified/></prop></propfind>
        """.trimIndent().toRequestBody("application/xml; charset=utf-8".toMediaType())
        val PROBE_BODY = "{}".toByteArray(Charsets.UTF_8).toRequestBody(JSON_MEDIA_TYPE)

        // 重定向最多三跳；删除不存在的目标视为成功。
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        const val MAX_REDIRECTS = 3
        val DELETE_SUCCESS_CODES = setOf(200, 204, 404)
        const val CLEANUP_TIMEOUT_MS = 5_000L

        // 目录正文、备份内容和返回条数的资源上限。
        const val PROPFIND_LIMIT = 4L * 1024 * 1024
        const val DOWNLOAD_LIMIT = 10L * 1024 * 1024
        const val MAX_SNAPSHOTS = 200

    }
}

private val absoluteWebDavUrl = Regex("""^https?://([^/?#\\]+)""", RegexOption.IGNORE_CASE)

internal fun normalizeWebDavDirectoryUrl(raw: String, allowInsecureHttp: Boolean = false): HttpUrl {
    val value = raw.trim()
    val authority = absoluteWebDavUrl.find(value)?.groupValues?.get(1)
    val url = value.toHttpUrlOrNull()
    if (authority == null || '@' in authority || url == null || url.hasUserInfo()) {
        throw WebDavException(WebDavErrorCategory.INVALID_CONFIG, null, "请输入有效且不含内嵌凭据的 WebDAV 目录 URL")
    }
    if (!url.isHttps && !allowInsecureHttp) {
        throw WebDavException(WebDavErrorCategory.SECURITY_BLOCKED, null, "WebDAV 连接必须使用 HTTPS")
    }
    return url.newBuilder().fragment(null).build().withDirectorySlash()
}

private fun HttpUrl.hasUserInfo(): Boolean = username.isNotEmpty() || password.isNotEmpty()
