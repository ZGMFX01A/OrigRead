package me.ash.reader.infrastructure.sync.core

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** 固定并发交错：本机维护未结束时，远端安装应排队而不是永久失败。 */
class SyncSnapshotSpaceOwnerTest {
    @Test fun serializeCaptureAndRemoteInstall() = runBlocking {
        val owner = SyncSnapshotSpaceOwner(InstrumentationRegistry.getInstrumentation().targetContext)
        val space = UUID.randomUUID().toString()
        val capture = SyncSnapshotSpaceOwner.Input(space, "capture", "CAPTURE")
        val install = SyncSnapshotSpaceOwner.Input(space, "install", "VERIFY_AND_INSTALL")
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val active = async(start = CoroutineStart.UNDISPATCHED) {
            owner.run(capture) {
                events.add("capture")
                release.await()
                owner.run(capture) { events.add("nested") }
            }
        }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            owner.run(install) { events.add("cancelled") }
        }
        cancelled.cancelAndJoin()
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            owner.run(install) { events.add("install") }
        }
        assertFalse(next.isCompleted)
        owner.run(install.copy(space = UUID.randomUUID().toString())) { events.add("independent") }
        release.complete(Unit)
        active.await()
        next.await()
        assertEquals(listOf("capture", "independent", "nested", "install"), events)
    }
}
