package me.ash.reader.infrastructure.backup.webdav

import java.time.Instant
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class WebDavXmlParserTest {
    private val directory = "https://dav.example/backup/".toHttpUrl()
    private val modified = Instant.parse("1994-11-06T08:49:37Z").toEpochMilli()

    @Test
    fun davPrefixDefaultNamespaceAndUnqualifiedXmlUseTheSameProperties() {
        val xml = """
            <multistatus xmlns="DAV:">
              <response><href>/backup/test.json</href><propstat><prop>
                <resourcetype/><getcontentlength>7</getcontentlength>
                <getlastmodified>Sun, 06 Nov 1994 08:49:37 GMT</getlastmodified>
              </prop><status>HTTP/1.1 200 OK</status></propstat></response>
            </multistatus>
        """.trimIndent()
        val variants = listOf(xml, xml.replace(" xmlns=\"DAV:\"", "")) + listOf("D", "d").map { prefix ->
            xml.replace("xmlns=", "xmlns:$prefix=")
                .replace(Regex("<(/?)([a-z]+)")) { "<" + it.groupValues[1] + "$prefix:" + it.groupValues[2] }
        }
        for (variant in variants) {
            val entry = WebDavXmlParser.parseChildren(variant, directory).single()
            assertEquals("test.json", entry.fileName)
            assertEquals(7L, entry.contentLength)
            assertEquals(modified, entry.lastModifiedEpochMs)
        }
    }

    @Test
    fun mergeSuccessfulPropstatsAndIgnoreUnavailablePropertiesAndEntries() {
        val xml = multistatus(
            """
            <response><href>test.json</href>
              <propstat><prop><resourcetype><collection/></resourcetype><getcontentlength>99</getcontentlength></prop>
                <status>HTTP/1.1 404 Not Found</status></propstat>
              <propstat><prop><resourcetype/><getcontentlength>7</getcontentlength></prop><status>HTTP/2 200</status></propstat>
              <propstat><prop><getlastmodified>Sunday, 06-Nov-94 08:49:37 GMT</getlastmodified></prop>
                <status>HTTP/1.1 200 OK</status></propstat>
            </response>
            <response><href>missing.json</href><propstat><prop/><status>HTTP/1.1 404 Not Found</status></propstat></response>
            """,
        )
        val entry = WebDavXmlParser.parseChildren(xml, directory).single()
        assertEquals(WebDavXmlParser.ResourceKind.FILE, entry.kind)
        assertEquals(7L, entry.contentLength)
        assertEquals(modified, entry.lastModifiedEpochMs)
    }

    @Test
    fun normalizeSelfPathsAndDecodeHrefOnceWithoutConvertingPlus() {
        val encoded = "/backup/%E4%B8%AD%E6%96%87%20a+b%2520.json"
        val xml = multistatus(
            response("https://dav.example/unused/../%62ackup", "<resourcetype><collection/></resourcetype>") +
                response("/backup/sub/", "<resourcetype><collection/></resourcetype>") +
                response(encoded, "<resourcetype/><getlastmodified>1994-11-06T08:49:37Z</getlastmodified>") +
                response("/backup/a%2Fb.json") +
                response("/backup/sub/nested.json") +
                response("https://elsewhere.example/backup/wrong.json"),
        )
        assertEquals(WebDavXmlParser.ResourceKind.COLLECTION, WebDavXmlParser.parseDirectory(xml, directory)?.kind)
        val entry = WebDavXmlParser.parseChildren(xml, directory).single()
        assertEquals("中文 a+b%20.json", entry.fileName)
        assertEquals(encoded, entry.href)
        assertEquals(modified, entry.lastModifiedEpochMs)
    }

    @Test
    fun missingResourceTypeCannotProduceADeletableChild() {
        val xml = multistatus(
            response("/backup/", "") +
                response("explicit.json") +
                response("ambiguous.json", "<getcontentlength>10</getcontentlength>") +
                response("collection.json/") +
                response("collection-with-query.json/?view=1") +
                response("collection-without-slash.json", "<resourcetype><collection/></resourcetype>"),
        )
        assertEquals(WebDavXmlParser.ResourceKind.COLLECTION, WebDavXmlParser.parseDirectory(xml, directory)?.kind)
        assertEquals(listOf("explicit.json"), WebDavXmlParser.parseChildren(xml, directory).map { it.fileName })
    }

    @Test
    fun doctypeIsRefusedBeforeXmlParsing() {
        val xml = "<!DOCTYPE multistatus [<!ENTITY label 'test'>]>" + multistatus("&label;")
        val error = assertThrows(WebDavException::class.java) { WebDavXmlParser.parseChildren(xml, directory) }
        assertEquals(WebDavErrorCategory.PROTOCOL, error.category)
    }

    private fun multistatus(body: String) = """<multistatus xmlns="DAV:">$body</multistatus>"""

    private fun response(href: String, props: String = "<resourcetype/>") =
        """<response><href>$href</href><propstat><prop>$props</prop><status>HTTP/2 200</status></propstat></response>"""
}
