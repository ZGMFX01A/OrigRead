package me.ash.reader.infrastructure.backup.webdav

import java.io.StringReader
import java.time.Instant
import java.time.Year
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoField
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException
import okhttp3.HttpUrl
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler

internal object WebDavXmlParser {
    /** WebDAV 元素名称按命名空间 URI 匹配，而非按前缀匹配。 */
    private const val DAV_NAMESPACE = "DAV:"

    private val successStatus = Regex("""HTTP/\d+(?:\.\d+)?\s+200(?:\s+.*)?""")

    enum class ResourceKind { COLLECTION, FILE, UNKNOWN }

    data class Entry(
        val href: String,
        val fileName: String,
        val kind: ResourceKind,
        val contentLength: Long?,
        val lastModifiedEpochMs: Long?,
    )

    fun parseDirectory(xml: String, requestUrl: HttpUrl): Entry? =
        parseEntries(xml, requestUrl).firstOrNull { it.path == requestUrl.collectionPath() }?.entry

    fun parseChildren(xml: String, requestUrl: HttpUrl): List<Entry> {
        val directory = requestUrl.collectionPath()
        return parseEntries(xml, requestUrl).mapNotNull { (path, entry) ->
            entry.takeIf {
                it.kind == ResourceKind.FILE && path.size == directory.size + 1 && path.dropLast(1) == directory &&
                    isWebDavFileName(it.fileName)
            }
        }.toList()
    }

    private data class ResolvedEntry(val path: List<String>, val entry: Entry)

    private fun parseEntries(xml: String, requestUrl: HttpUrl): Sequence<ResolvedEntry> {
        val root = parseDocument(xml)
        val directory = requestUrl.withDirectorySlash()
        return root.children("response").mapNotNull { response ->
            val href = response.children("href").firstOrNull()?.textContent?.trim().orEmpty()
            if (href.isEmpty()) return@mapNotNull null
            val target = directory.resolve(href)?.takeIf { location ->
                location.hasSameWebDavOrigin(directory) && location.username.isEmpty() && location.password.isEmpty()
            } ?: return@mapNotNull null
            val properties = response.children("propstat").filter { propstat ->
                val status = propstat.children("status").firstOrNull()?.textContent?.trim().orEmpty()
                successStatus.matches(status)
            }.flatMap { it.children("prop") }.toList()
            val resourceTypes = properties.flatMap { it.children("resourcetype").toList() }

            // HttpUrl 对路径段按 UTF-8 解码一次，保留字面 + 与段边界，不使用表单 URLDecoder。
            val path = target.collectionPath()
            val entry = Entry(
                href = href,
                fileName = path.lastOrNull().orEmpty(),
                kind = when {
                    href.endsWith('/') || target.encodedPath.endsWith('/') ||
                        resourceTypes.any { it.children("collection").any() } -> ResourceKind.COLLECTION
                    resourceTypes.isNotEmpty() -> ResourceKind.FILE
                    else -> ResourceKind.UNKNOWN
                },
                contentLength = properties.asSequence().flatMap { it.children("getcontentlength") }
                    .firstNotNullOfOrNull { it.textContent.trim().toLongOrNull()?.takeIf { size -> size >= 0 } },
                lastModifiedEpochMs = properties.asSequence().flatMap { it.children("getlastmodified") }
                    .firstNotNullOfOrNull { parseHttpDate(it.textContent.trim()) },
            )
            ResolvedEntry(path, entry)
        }
    }

    private fun parseDocument(xml: String): Element {
        // 在同一字符流上先拒绝 DTD，即使 Android 的 DOM 实现不支持部分安全 feature 也不会处理实体声明。
        if ("<!DOCTYPE" in xml) throw invalidXml()
        try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isExpandEntityReferences = false
                try {
                    isXIncludeAware = false
                } catch (_: UnsupportedOperationException) {
                    // 不支持 XInclude 的解析器无需设置此开关。
                }
                setFeatureIfSupported("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeatureIfSupported("http://xml.org/sax/features/external-general-entities", false)
                setFeatureIfSupported("http://xml.org/sax/features/external-parameter-entities", false)
                setFeatureIfSupported("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            }
            val builder = factory.newDocumentBuilder().apply {
                setEntityResolver { _, _ -> throw SAXException("禁止解析外部实体") }
                setErrorHandler(object : DefaultHandler() {
                    override fun error(error: SAXParseException) { throw error }
                    override fun fatalError(error: SAXParseException) { throw error }
                })
            }
            val root = builder.parse(InputSource(StringReader(xml))).documentElement
            return root.takeIf { it.isDavElement("multistatus") } ?: throw invalidXml()
        } catch (_: SAXException) {
            // 解析器错误可能含服务器原文，统一使用本地错误消息。
            throw invalidXml()
        } catch (_: ParserConfigurationException) {
            throw invalidXml()
        }
    }

    private fun DocumentBuilderFactory.setFeatureIfSupported(name: String, value: Boolean) {
        try {
            setFeature(name, value)
        } catch (_: ParserConfigurationException) {
            // Android 和 JVM 支持的 feature 不同；DTD 预检与实体解析器始终生效。
        }
    }

    private fun Element.children(name: String): Sequence<Element> =
        generateSequence(firstChild, Node::getNextSibling).filterIsInstance<Element>().filter { it.isDavElement(name) }

    private fun Element.isDavElement(name: String): Boolean =
        (namespaceURI == DAV_NAMESPACE || namespaceURI.isNullOrEmpty()) && (localName ?: nodeName) == name

    private fun HttpUrl.collectionPath(): List<String> =
        pathSegments.let { if (it.last() == "") it.dropLast(1) else it }

    private fun parseHttpDate(value: String): Long? {
        val instant = try {
            Instant.parse(value)
        } catch (_: DateTimeParseException) {
            null
        }
        if (instant != null) {
            return try {
                instant.toEpochMilli()
            } catch (_: ArithmeticException) {
                null
            }
        }

        return parseZonedDate(value, DateTimeFormatter.RFC_1123_DATE_TIME) ?: parseZonedDate(value, rfc850Date())
    }

    private fun rfc850Date(): DateTimeFormatter = DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .appendPattern("EEEE, dd-MMM-")
        // RFC 850 两位年份不能落在未来超过 50 年的位置。
        .appendValueReduced(ChronoField.YEAR, 2, 2, Year.now(ZoneOffset.UTC).value - 49)
        .appendPattern(" HH:mm:ss z")
        .toFormatter(Locale.US)

    private fun parseZonedDate(value: String, formatter: DateTimeFormatter): Long? = try {
        ZonedDateTime.parse(value, formatter).toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
        null
    }

    private fun invalidXml() =
        WebDavException(WebDavErrorCategory.PROTOCOL, 207, "WebDAV 目录响应不是有效的 Multi-Status XML")
}

/** WebDAV 重定向和目录项校验均以完整的 HTTP 源站为边界。 */
internal fun HttpUrl.hasSameWebDavOrigin(other: HttpUrl): Boolean =
    scheme == other.scheme && host == other.host && port == other.port

internal fun HttpUrl.withDirectorySlash(): HttpUrl =
    if (encodedPath.endsWith('/')) this else newBuilder().addPathSegment("").build()
