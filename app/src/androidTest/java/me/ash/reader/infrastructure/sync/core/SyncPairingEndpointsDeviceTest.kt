package me.ash.reader.infrastructure.sync.core

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ash.reader.infrastructure.android.AndroidApp
import me.ash.reader.infrastructure.db.AndroidDatabase
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 使用独立 Room 文件验证同一远端在两个空间的端点、游标、重开和撤销边界。 */
class SyncPairingEndpointsDeviceTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AndroidApp
    private val device = "peer:1"
    private val legacy = "lan:$device"
    private val second = SyncLanEndpointKey("reader:二", device)

    /** 关闭重开后仍能识别旧键，非零授权代次和原空间的进度均不丢失。 */
    @Test fun reopeningAndRevokingOnlyAffectsOneSpace(): Unit = runBlocking(Dispatchers.IO) {
        val name = "pairing-${UUID.randomUUID()}.db"
        try {
            val first = Room.databaseBuilder(app, AndroidDatabase::class.java, name).build()
            try {
                saveBoth(first)
            } finally {
                first.close()
            }
            val db = Room.databaseBuilder(app, AndroidDatabase::class.java, name).build()
            try {
                val endpoints = db.syncEndpointDao()
                val isolated = endpoints.listAll().single { second.matches(it) }
                assertEquals(device, isolated.pairedDeviceId())
                assertEquals(3L, db.syncTrustedDeviceDao().find("reader:二", device)?.authEpoch)
                assertEquals("reader", endpoints.findEnabled(legacy)?.syncSpaceId)
                assertEquals("cut", db.syncPeerCursorDao().findCursor(legacy)?.cursorJson)
                db.withTransaction { second.disable(endpoints, 4L) }
                assertTrue(endpoints.findEnabled(isolated.endpointId) == null)
                assertTrue(endpoints.findEnabled(legacy) != null)
                assertEquals("cut", db.syncPeerCursorDao().findCursor(legacy)?.cursorJson)
            } finally {
                db.close()
            }
        } finally {
            app.deleteDatabase(name)
        }
    }

    /** 设置读取、编辑和删除都以账户绑定为空间边界，旧端点 ID 不能改写另一空间。 */
    @Test fun settingsOperationsStayWithinTheBoundSpace(): Unit = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(app, AndroidDatabase::class.java).build()
        try {
            db.syncRuntimeDao().upsertBinding(binding(1, "space-a"))
            db.syncRuntimeDao().upsertBinding(binding(2, "space-b"))
            db.syncEndpointDao().upsert(endpoint("endpoint-a", "space-a"))
            db.syncEndpointDao().upsert(endpoint("endpoint-b", "space-b"))
            db.syncPeerCursorDao().saveCursor(SyncPeerCursorEntity("endpoint-a", "space-a", "cursor-a", 3L))
            val registry = registry(db)

            assertEquals(listOf("endpoint-a"), registry.listForSpace("space-a").map { it.endpointId })
            var rejected = false
            try {
                registry.saveForAccount(endpoint("endpoint-a", "space-b", "https://other.example"), 2)
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue(rejected)
            assertFalse(registry.removeForAccount("endpoint-a", 2, "space-b"))
            assertEquals("https://space-a.example", db.syncEndpointDao().listAll().single { it.endpointId == "endpoint-a" }.baseUrl)
            assertEquals("cursor-a", db.syncPeerCursorDao().findCursor("endpoint-a")?.cursorJson)
            assertTrue(registry.removeForAccount("endpoint-a", 1, "space-a"))
        } finally {
            db.close()
        }
    }

    /** 使用实际注册表与持久化映射，两次按历史习惯传入相同 LAN 键。 */
    private suspend fun saveBoth(db: AndroidDatabase) {
        val monitor = checkNotNull(app.syncManager.networkMonitor)
        val connector = SyncLanPeerConnector(db, monitor)
        val connections = SyncOutboundConnections(OkHttpClient(), SyncDeviceSigningKeyStore(), connector)
        val registry = AndroidSyncEndpointRegistry(db, connections, app)
        val config = AndroidSyncEndpointConfig(
            endpointId = legacy, syncSpaceId = "reader", transport = "LAN", baseUrl = "https://127.0.0.1:8788",
        )
        registry.save(config, 1L)
        db.syncPeerCursorDao().saveCursor(SyncPeerCursorEntity(
            endpointId = legacy, syncSpaceId = "reader", cursorJson = "cut", updatedAt = 2L,
        ))
        val session = ActivePairingSession(
            sessionId = "pairing", localAccountId = 2, syncSpaceId = "reader:二", role = "RESPONDER",
            remoteDeviceId = device, remoteDisplayName = "Desktop", remotePlatform = "DESKTOP",
            remoteStaticPublicKey = "peer-key", remoteFingerprint = "peer", localFingerprint = "local",
            sasCode = "AAAA-BBBB-CCCC", status = "CONFIRMED", localConfirmed = true, remoteConfirmed = true,
            expiresAt = System.currentTimeMillis(),
        )
        db.syncTrustedDeviceDao().upsert(PairingCommit(3L, 3L).trustedDevice(session))
        registry.save(config.copy(syncSpaceId = session.syncSpaceId, baseUrl = "https://127.0.0.1:9798"), 3L)
    }

    private fun registry(db: AndroidDatabase): AndroidSyncEndpointRegistry {
        val monitor = checkNotNull(app.syncManager.networkMonitor)
        val connector = SyncLanPeerConnector(db, monitor)
        val connections = SyncOutboundConnections(OkHttpClient(), SyncDeviceSigningKeyStore(), connector)
        return AndroidSyncEndpointRegistry(db, connections, app)
    }

    private fun binding(accountId: Int, space: String) = SyncLocalSpaceBindingEntity(
        localAccountId = accountId,
        syncSpaceId = space,
        lifecycleState = "ACTIVE",
        createdAt = 1L,
        updatedAt = 1L,
    )

    private fun endpoint(id: String, space: String, url: String = "https://$space.example") = SyncEndpointEntity(
        endpointId = id,
        syncSpaceId = space,
        baseUrl = url,
        createdAt = 1L,
        updatedAt = 1L,
    )
}
