package me.ash.reader.infrastructure.backup.webdav

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class WebDavSnapshotNamingTest {
    private val time = Instant.parse("2026-12-05T07:08:09Z").toEpochMilli()

    @Test
    fun formalNameRoundTripsUtcTimestampAndInstallation() {
        val name = WebDavSnapshotNaming.generateSnapshotFileName(time + 999, WebDavBackupTrigger.MANUAL, "abcd1234", "aaa123")
        assertEquals("origread-v1-20261205T070809Z-manual-abcd1234-aaa123.json", name)
        val snapshot = parse(name)!!
        assertEquals(time, snapshot.createdAtEpochMs)
        assertEquals(WebDavSnapshotKind.MANUAL, snapshot.kind)
        assertEquals("abcd1234", snapshot.installationId)
        assertEquals(99L, snapshot.lastModifiedEpochMs)
        assertEquals(8L, snapshot.sizeBytes)
        assertEquals("/backup/$name", snapshot.remotePathHref)
        assertTrue(snapshot.isCurrentInstallation)
    }

    @Test
    fun visibleJsonFilesAreRecoverableButNoncanonicalNamesAreExternal() {
        for (name in listOf("OrigRead-config-2026.JSON", "restore.json", "origread-v1-20260230T000000Z-auto-abcd1234-aaa123.json")) {
            val snapshot = parse(name)!!
            assertEquals(WebDavSnapshotKind.EXTERNAL, snapshot.kind)
            assertEquals(99L, snapshot.createdAtEpochMs)
            assertNull(snapshot.installationId)
            assertFalse(snapshot.isCurrentInstallation)
        }
        val temp = WebDavSnapshotNaming.generateTempUploadFileName("abc123abc123")
        val probe = WebDavSnapshotNaming.generateWriteProbeFileName("abc123abc123")
        assertEquals(".origread-uploading-abc123abc123.tmp", temp)
        assertEquals(".origread-probe-abc123abc123.tmp", probe)
        assertTrue(WebDavSnapshotNaming.isTempUploadFile(temp))
        assertFalse(WebDavSnapshotNaming.isTempUploadFile(probe))
        for (name in listOf(temp, probe, ".hidden.json", "backup.json.tmp", "backup.zip", "../backup.json")) {
            assertNull(parse(name))
        }
    }

    @Test
    fun pruningPreservesOtherInstallationsManualAndExternalFiles() {
        fun snapshot(seconds: Long, trigger: WebDavBackupTrigger, id: String = "abcd1234") =
            parse(WebDavSnapshotNaming.generateSnapshotFileName(time + seconds * 1_000, trigger, id, "abc123"))!!

        val old = snapshot(0, WebDavBackupTrigger.AUTO)
        val newest = snapshot(2, WebDavBackupTrigger.AUTO)
        val middle = snapshot(1, WebDavBackupTrigger.AUTO)
        val manual = snapshot(3, WebDavBackupTrigger.MANUAL)
        val other = snapshot(4, WebDavBackupTrigger.AUTO, "abcd5678")
        val external = parse("OrigRead-config-old.json")!!
        val all = listOf(old, newest, other, middle, external, manual)
        assertEquals(listOf(old), WebDavSnapshotNaming.selectSnapshotsToPrune(all, 2))
        assertEquals(listOf(newest, middle, old), WebDavSnapshotNaming.selectSnapshotsToPrune(all, 0))
    }

    private fun parse(name: String) =
        WebDavSnapshotNaming.parseSnapshotFileName(name, "abcd1234", 99L, 8L, "/backup/$name")
}
