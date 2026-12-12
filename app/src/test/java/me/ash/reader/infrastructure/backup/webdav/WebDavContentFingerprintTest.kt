package me.ash.reader.infrastructure.backup.webdav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class WebDavContentFingerprintTest {
    @Test
    fun ignoresExportTimestampAndObjectKeyOrderAtEveryDepth() {
        val first = """{"createdAtEpochMillis":1,"feeds":[{"url":"https://example.com","read":true}],"rules":{}}"""
        val second = """{"rules":{},"feeds":[{"read":true,"url":"https://example.com"}],"createdAtEpochMillis":2}"""

        val fingerprint = WebDavContentFingerprint.compute(first)
        assertEquals(fingerprint, WebDavContentFingerprint.compute(second))
        assertEquals(64, fingerprint.length)
    }

    @Test
    fun detectsSubscriptionRuleAndPreferenceChanges() {
        val original = """{"feeds":["rss"],"rules":{"name":"rule"},"preferences":{"enabled":true}}"""
        val fingerprint = WebDavContentFingerprint.compute(original)

        for (changed in listOf(
            original.replace("rss", "atom"),
            original.replace("\"rule\"", "\"other\""),
            original.replace("true", "false"),
        )) {
            assertNotEquals(fingerprint, WebDavContentFingerprint.compute(changed))
        }
    }
}
