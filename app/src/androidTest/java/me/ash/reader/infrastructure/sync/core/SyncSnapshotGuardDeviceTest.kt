package me.ash.reader.infrastructure.sync.core

import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.db.LocalConfigStateEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 用同一条真实 SQLite 语句跨账户、跨围栏执行，确认 SQL 模板不缓存许可。 */
class SyncSnapshotGuardDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val space = UUID.randomUUID().toString()

    /** 用真实 Room DAO 读写本地及在线维护键。A 仍被围栏保护，B 可独立提交两个窗口。 */
    @Test fun maintenanceKeysOnlyObserveTheirOwningSpace(): Unit = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(context, AndroidDatabase::class.java)
            .openHelperFactory(SyncSnapshotGuardFactory(context)).build()
        try {
            db.openHelper.writableDatabase
            SyncSnapshotJobsDatabase(context).use { jobs ->
                val control = jobs.writableDatabase
                control.execSQL("INSERT INTO snapshot_install_fence VALUES(?,?,?,?,?)", arrayOf(space, BLOCKED, "root", "CONFIG", 1))
                try {
                    checkMaintenance(db)
                } finally {
                    control.delete("snapshot_install_fence", "space=?", arrayOf(space))
                }
            }
        } finally {
            db.close()
        }
    }

    /** 两类维护键均须按完整空间身份判断；同前缀的另一账户不受影响。 */
    private suspend fun checkMaintenance(db: AndroidDatabase) {
        val schedule = SyncMaintenanceSchedule(db)
        val dao = db.localConfigStateDao()
        for (local in listOf(true, false)) {
            val open = SyncMaintenanceSchedule.Window("$space:second", NOW, local)
            val blocked = SyncMaintenanceSchedule.Window(space, NOW, local)
            schedule.run(open) { SyncMaintenanceSchedule.Outcome.COMPLETED }
            assertEquals(NOW.toString(), dao.read(open.key))
            val failure = runCatching { dao.read(blocked.key) }.exceptionOrNull()
            assertTrue(failure.toString(), failure is SyncSnapshotInstallingException)
            val write = runCatching { dao.write(LocalConfigStateEntity(blocked.key, "1")) }.exceptionOrNull()
            assertTrue(write.toString(), write is SyncSnapshotInstallingException)
        }
        val shared = runCatching { dao.read("ordinary") }.exceptionOrNull()
        assertTrue(shared.toString(), shared is SyncSnapshotInstallingException)
    }

    /** 用独立内存数据表隔离业务，只在控制库写本用例拥有的安装围栏。 */
    @Test fun cachedPlanUsesCurrentFenceAndBindings() {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context).callback(Tables()).build()
        SyncSnapshotGuardFactory(context).create(config).use { helper ->
            val db = helper.writableDatabase
            db.execSQL("INSERT INTO article VALUES (?,?),(?,?)", arrayOf(BLOCKED, "a", ACTIVE, "b"))
            SyncSnapshotJobsDatabase(context).use { jobs ->
                val control = jobs.writableDatabase
                db.compileStatement("UPDATE article SET title=? WHERE accountId=?").use { update ->
                    update.bindString(1, "new")
                    update.bindLong(2, BLOCKED)
                    assertEquals(1, update.executeUpdateDelete())
                    control.execSQL("INSERT INTO snapshot_install_fence VALUES(?,?,?,?,?)",
                        arrayOf(space, BLOCKED, "root", "LIBRARY", 1))
                    try {
                        assertThrows(SyncSnapshotInstallingException::class.java) { update.executeUpdateDelete() }
                        update.bindLong(2, ACTIVE)
                        assertEquals(1, update.executeUpdateDelete())
                        checkQueries(db)
                        checkPolicy(db)
                    } finally {
                        control.delete("snapshot_install_fence", "space=?", arrayOf(space))
                    }
                    update.bindLong(2, BLOCKED)
                    assertEquals(1, update.executeUpdateDelete())
                }
            }
        }
    }

    /** Room 查询必须按当前真实绑定选择账户；全局读取仍受围栏约束。 */
    private fun checkQueries(db: SupportSQLiteDatabase) {
        val query = "SELECT title FROM article WHERE accountId=?"
        db.query(SimpleSQLiteQuery(query, arrayOf(ACTIVE))).use { assertEquals(1, it.count) }
        assertThrows(SyncSnapshotInstallingException::class.java) {
            db.query(SimpleSQLiteQuery(query, arrayOf(BLOCKED))).close()
        }
        assertThrows(SyncSnapshotInstallingException::class.java) { db.query("SELECT title FROM article").close() }
    }

    /** 政策例外只由 key 决定，不能因 value 相同或上一次绑定的 key 取得许可。 */
    private fun checkPolicy(db: SupportSQLiteDatabase) {
        db.compileStatement("INSERT INTO local_config_state(key,value) VALUES(?,?)").use { statement ->
            statement.bindString(1, "sync.lane-policy:$space")
            statement.bindString(2, "PAUSED")
            statement.executeInsert()
            statement.clearBindings()
            statement.bindString(1, "ordinary")
            statement.bindString(2, "sync.lane-policy:$space")
            assertThrows(SyncSnapshotInstallingException::class.java) { statement.executeInsert() }
        }
    }

    /** 使用生产表名与占位符布局触发正式围栏路径。 */
    private class Tables : SupportSQLiteOpenHelper.Callback(1) {
        override fun onCreate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE article(accountId INTEGER, title TEXT)")
            db.execSQL("CREATE TABLE local_config_state(key TEXT, value TEXT)")
        }

        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
            error("内存围栏测试不应涉及迁移")
    }

    private companion object {
        /** 隔离测试窗口的首次提交时间。 */
        const val NOW = 123L
        /** 安装中的账户。 */
        const val BLOCKED = 901L
        /** 不参与当前安装的对照账户。 */
        const val ACTIVE = 902L
    }
}
