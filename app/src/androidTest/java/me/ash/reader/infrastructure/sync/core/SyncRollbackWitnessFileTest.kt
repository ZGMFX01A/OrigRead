package me.ash.reader.infrastructure.sync.core

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 真实文件系统上验证见证的原子发布，测试账户与应用设备身份隔离。 */
class SyncRollbackWitnessFileTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    @get:Rule val files = TemporaryFolder(app.cacheDir)
    private val context = object : ContextWrapper(app) {
        override fun getNoBackupFilesDir(): File = files.root
    }

    /** 声明中有默认值的字段可能未写入旧版 JSON；仍须能在重启后恢复设备和序号。 */
    @Test fun preservesIdentityAndReservedSequenceAcrossReopen() {
        val store = AndroidSyncRollbackWitnessStore(context)
        assertEquals(SyncRollbackWitnessV1(), store.snapshot())
        store.replaceDevice("reader", "install")
        store.reserveSequence("actor", "LIBRARY", 1L)
        val reopened = AndroidSyncRollbackWitnessStore(context)
        assertEquals("reader", reopened.snapshot().deviceId)
        assertEquals("install", reopened.snapshot().deviceWitnessId)
        assertEquals(1L, reopened.highWater("actor", "LIBRARY"))
    }

    /** 损坏的见证不是首次安装，后续写入也不能静默替换旧文件。 */
    @Test fun malformedWitnessIsNotReinitialized() {
        val store = AndroidSyncRollbackWitnessStore(context)
        store.replaceDevice("reader", "install")
        val witness = files.root.listFiles()!!.single()
        witness.writeText("{")
        assertThrows(SerializationException::class.java) { store.replaceDevice("other", "new") }
        assertEquals("{", witness.readText())
        witness.writeText("""{"deviceId":"reader"}""")
        assertThrows(IllegalArgumentException::class.java) { store.snapshot() }
        witness.writeText("{}")
        assertThrows(IllegalArgumentException::class.java) { store.snapshot() }
    }

    /** 临时文件无法创建时，旧见证必须原样可读。 */
    @Test fun failedStagingKeepsPreviousIdentity() {
        val store = AndroidSyncRollbackWitnessStore(context)
        store.replaceDevice("reader", "install")
        val witness = files.root.listFiles()!!.single()
        files.newFolder(witness.name + ".tmp")
        assertThrows(IOException::class.java) { store.replaceDevice("other", "new") }
        assertEquals("reader", store.snapshot().deviceId)
    }

    /** 上下文建立后见证消失时，第一条 Dot 也不得写出无设备身份的文件。 */
    @Test fun cannotReserveWithoutDevice() {
        val store = AndroidSyncRollbackWitnessStore(context)
        assertThrows(IllegalStateException::class.java) { store.reserveSequence("actor", "LIBRARY", 1L) }
        assertEquals(0, files.root.listFiles()!!.size)
    }

    /** 损坏的序号键不能被当作空 lane；未知但结构完整的 lane 仍须保留。 */
    @Test fun requiresUnambiguousWriterKeys() {
        val store = AndroidSyncRollbackWitnessStore(context)
        store.replaceDevice("reader", "install")
        store.reserveSequence("actor", "FUTURE", 1L)
        assertEquals(mapOf("FUTURE" to 1L), store.snapshot().laneHighWater("actor"))
        val witness = files.root.listFiles()!!.single()
        val valid = witness.readText()
        for (key in listOf("actorFUTURE", "|FUTURE", "actor|", "actor||FUTURE")) {
            witness.writeText(valid.replace("actor|FUTURE", key))
            assertThrows(IllegalArgumentException::class.java) { store.snapshot() }
        }
    }
}
