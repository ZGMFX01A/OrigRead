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
}
