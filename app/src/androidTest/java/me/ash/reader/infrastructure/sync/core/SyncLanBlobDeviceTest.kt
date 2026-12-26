package me.ash.reader.infrastructure.sync.core

import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** 共用真实 SQLite 与应用文件仓库，每个用例单独创建目录和安装代次。 */
class SyncLanBlobDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    private inner class Fixture(private val root: File) : AutoCloseable {
        val db = Room.inMemoryDatabaseBuilder(app, me.ash.reader.infrastructure.db.AndroidDatabase::class.java).build()
        val store = SyncLocalBlobStore(object : ContextWrapper(app) {
            override fun getFilesDir(): File = root
        })
        val staging = SyncLanBlobStaging(db, store, SyncLocalLanePolicy(db))
        val chunks = SyncLanBlobChunks(db, store, staging)
        val routes = SyncLanBlobRoutes(store, staging, chunks)
        val bytes = "0123456789".toByteArray()
        val hash = SyncHttpAuthCanonicalizer.sha256Hex(bytes)
        val target = LanBlobTarget("A", "peer", hash)
        val now = System.currentTimeMillis()

        /** 将文件所有权登记在 A，B 对同一 hash 的暂存不能影响 A 的保管。 */
        suspend fun register() {
            val dao = db.syncBlobDao()
            dao.upsertManifest(SyncBlobManifestEntity(
                hash = hash, totalBytes = bytes.size.toLong(), availabilityPolicy = "LAZY",
                durability = "SYNC_DURABLE", availabilityState = "READY", referenceCount = 1,
            ))
            dao.insertReferenceIgnore(SyncBlobReferenceEntity(
                syncSpaceId = "A", replicationLaneId = "ARTICLE_STATE", ownerEntityType = "article",
                ownerEntitySyncId = "id", ownerEntityGeneration = 0L, referenceKind = "body", hash = hash, createdAt = now,
            ))
        }

        /** 沿用生产预约格式，其他空间不共享预约凭据。 */
        fun reservation(data: ByteArray): SyncBlobUploadReservationWire {
            val digest = SyncHttpAuthCanonicalizer.sha256Hex(data)
            val manifest = SyncBlobManifestWire(hash = digest, totalBytes = data.size.toLong(), durability = SyncBlobDurability.SYNC_DURABLE)
            val ref = SyncBlobReferenceWire(
                replicationLaneId = "ARTICLE_STATE", ownerEntityType = "article", ownerEntitySyncId = "id",
                ownerEntityGeneration = 0L, referenceKind = "body", hash = digest,
            )
            return SyncBlobUploadReservationWire(manifest, listOf(ref))
        }

        /** 只移除本例自己创建的独立文件目录。 */
        override fun close() {
            db.close()
            check(root.deleteRecursively())
        }
    }

    /** 每例使用随机业务目录和独立内存数据库，不复用测试应用内的已配对设备。 */
    private fun withStore(test: suspend Fixture.() -> Unit): Unit = runBlocking(Dispatchers.IO) {
        val folder = File(app.cacheDir, "lan-blob-${UUID.randomUUID()}")
        check(folder.mkdir())
        Fixture(folder).use {
            it.db.syncRuntimeDao().replaceDeviceIdentity(SyncDeviceIdentityEntity(
                deviceId = "local", witnessId = "test", createdAt = it.now, updatedAt = it.now,
            ))
            it.test()
        }
    }

    /** B 的同名暂存过期，只清凭据；正式文件仍可由 A 校验并分段读取。 */
    @Test fun expiredReservationPreservesAnotherSpacesBlob() = withStore {
        register()
        store.putVerified(hash, bytes)
        val other = target.copy(space = "B")
        staging.reserve(other, reservation(bytes), now - TimeUnit.DAYS.toMillis(2))
        val next = reservation("next".toByteArray())
        staging.reserve(other.copy(hash = next.manifest.hash), next, now)
        assertFalse(File(store.getRoot(), "$hash.stage").exists())
        assertFalse(File(store.getRoot(), "$hash.reservation").exists())
        assertArrayEquals(bytes, store.readVerified(hash))
        val request = SyncHttpRequest(method = "GET", target = "/blobs/$hash", headers = mapOf("range" to "bytes=2-5"), bodyBytes = byteArrayOf())
        val reply = routes.handle(target, null, request)
        assertEquals(206, reply.status)
        assertEquals("bytes 2-5/10", reply.extraHeaders["content-range"])
        assertArrayEquals("2345".toByteArray(), reply.bodyBytes)
        val denied = runCatching { routes.handle(other, null, request) }.exceptionOrNull()
        assertEquals(403, (denied as LanRejection).status)
    }

    /** 清单和旧 .part 足够续传，损坏元数据不得使既有字节丢失。 */
    @Test fun resumeUsesManifestInsteadOfPrefixLength() = withStore {
        register()
        val part = File(store.getRoot(), "$hash.part")
        part.writeBytes(bytes.take(4).toByteArray())
        val status = checkNotNull(chunks.status(target))
        assertEquals(4L, status.receivedBytes)
        assertEquals(10L, status.totalBytes)
        val tail = LanBlobChunk(offset = 4L, total = 10L, last = true, bytes = bytes.drop(4).toByteArray())
        val prefix = staging.prefix(target)
        val meta = prefix.meta
        meta.writeText("11")
        val failure = runCatching { chunks.push(target, tail) }.exceptionOrNull()
        assertEquals("BLOB_STAGE_CORRUPTED", (failure as LanRejection).code)
        assertEquals(4L, prefix.data.length())
        assertTrue(meta.delete())
        val ack = checkNotNull(chunks.push(target, tail))
        assertEquals("HOLDING", ack.custodyState)
        assertEquals(store.storageGeneration, ack.storageGeneration)
        assertArrayEquals(bytes, store.readVerified(hash))
        assertEquals(10L, db.syncBlobDao().listPersistedAcks("A", hash).single().totalBytes)
        assertTrue(checkNotNull(chunks.status(target)).complete)
    }

    /** 先于日志到达的多块上传不提前签发持久回执，其他设备不能复用预约。 */
    @Test fun reservationBindsUploadAndFinalAck() = withStore {
        staging.reserve(target, reservation(bytes), now)
        val first = LanBlobChunk(offset = 0L, total = 10L, last = false, bytes = bytes.take(4).toByteArray())
        assertNull(chunks.push(target, first))
        assertTrue(db.syncBlobDao().listPersistedAcks("A", hash).isEmpty())
        val status = checkNotNull(chunks.status(target))
        assertEquals(10L, status.totalBytes)
        assertEquals(4L, status.receivedBytes)
        val foreign = runCatching { chunks.status(target.copy(peer = "foreign")) }.exceptionOrNull()
        assertTrue(foreign?.message.orEmpty().startsWith("AUTH_FORBIDDEN"))
        val ack = chunks.push(target, LanBlobChunk(offset = 4L, total = 10L, last = true, bytes = bytes.drop(4).toByteArray()))
        assertEquals(hash, ack?.hash)
        assertArrayEquals(bytes, store.readVerified(hash))
    }

    /** 两个空间同时上传同一附件，一个已有正式引用，另一个只有预约，不能互相改写临时字节。 */
    @Test fun formalAndReservedUploadsKeepIndependentPrefixes() = withStore {
        register()
        val other = target.copy(space = "B", peer = "other")
        staging.reserve(other, reservation(bytes), now)
        chunks.push(other, LanBlobChunk(offset = 0L, total = 10L, last = false, bytes = bytes.take(4).toByteArray()))
        staging.reserve(target, reservation(bytes), now)
        assertNull(chunks.status(target))
        chunks.push(target, LanBlobChunk(offset = 0L, total = 10L, last = false, bytes = bytes.take(2).toByteArray()))
        assertEquals(4L, chunks.status(other)?.receivedBytes)
        assertEquals(2L, chunks.status(target)?.receivedBytes)
        val rest = LanBlobChunk(offset = 4L, total = 10L, last = true, bytes = bytes.drop(4).toByteArray())
        assertEquals(hash, chunks.push(other, rest)?.hash)
        assertEquals(2L, staging.prefix(target).data.length())
        assertTrue(checkNotNull(chunks.status(target)).complete)
        assertArrayEquals(bytes, store.readVerified(hash))
    }

    /** 旧客户端可能先落预约，尚未写配额标记就中断。保留已有字节，但不让凭据永久独占摘要。 */
    @Test fun orphanReservationKeepsItsOriginalPrefixOnly() = withStore {
        register()
        val prior = target.copy(space = "B", peer = "other")
        val root = store.getRoot()
        SyncBlobUploadReservations.save(root, prior, reservation(bytes))
        File(root, "$hash.part").writeBytes(bytes.take(4).toByteArray())
        File(root, "$hash.meta").writeText("10")
        staging.reserve(target, reservation(bytes), now)
        assertNull(chunks.status(target))
        assertFalse(File(root, "$hash.reservation").exists())
        staging.reserve(prior, reservation(bytes), now)
        val resumed = checkNotNull(chunks.status(prior))
        assertEquals(4L, resumed.receivedBytes)
        assertEquals(10L, resumed.totalBytes)
    }

    /** 无凭据的旧正式上传不归后来预约同一摘要的空间，进程重启也不能改变归属。 */
    @Test fun newReservationCannotClaimOlderReferencedPrefix() = withStore {
        register()
        val root = store.getRoot()
        File(root, "$hash.part").writeBytes(bytes.take(4).toByteArray())
        File(root, "$hash.meta").writeText("10")
        val other = target.copy(space = "B", peer = "other")
        staging.reserve(other, reservation(bytes), now)
        assertNull(chunks.status(other))
        val reopened = SyncLanBlobStaging(db, store, SyncLocalLanePolicy(db))
        val uploads = SyncLanBlobChunks(db, store, reopened)
        assertNull(uploads.status(other))
        reopened.reserve(target, reservation(bytes), now)
        assertEquals(4L, uploads.status(target)?.receivedBytes)
        assertNull(uploads.status(other))
    }

    /** A 的旧正式断点尚未领取时，B 把自己的预约转成正式引用仍只能看到 B 的两字节。 */
    @Test fun registeredUploadRetainsItsNewerScopedPrefix() = withStore {
        register()
        val root = store.getRoot()
        File(root, "$hash.part").writeBytes(bytes.take(4).toByteArray())
        File(root, "$hash.meta").writeText("10")
        val other = target.copy(space = "B", peer = "other")
        staging.reserve(other, reservation(bytes), now)
        chunks.push(other, LanBlobChunk(offset = 0L, total = 10L, last = false, bytes = bytes.take(2).toByteArray()))
        val dao = db.syncBlobDao()
        val source = dao.listReferencesForBlob(target.space, hash).single()
        dao.insertReferenceIgnore(source.copy(syncSpaceId = other.space))
        assertEquals(2L, chunks.status(other)?.receivedBytes)
        assertEquals(4L, chunks.status(target)?.receivedBytes)
        assertEquals(2L, chunks.status(other)?.receivedBytes)
    }

    /** 配对行保留也不能让已解除绑定或暂停的空间继续接受被动访问。 */
    @Test fun accessRequiresLiveSpaceAndAccount() = withStore {
        val accounts = db.accountDao()
        val account = accounts.insert(me.ash.reader.domain.model.account.Account(
            name = "lan", type = me.ash.reader.domain.model.account.AccountType.Local,
        )).toInt()
        val peers = db.syncTrustedDeviceDao()
        peers.upsert(SyncTrustedDeviceEntity(
            id = "A:peer", syncSpaceId = "A", deviceId = "peer", staticPublicKey = "key", fingerprint = "fp",
            displayName = "paired", platform = "DESKTOP", trustState = "TRUSTED", pairedAt = now, lastSeenAt = now,
        ))
        val runtime = db.syncRuntimeDao()
        val binding = SyncLocalSpaceBindingEntity(account, "A", "ACTIVE", createdAt = now, updatedAt = now)
        for (state in listOf("ACTIVE", "STAGING", "REBASE_PREPARE", "GENESIS_CAPTURING")) {
            runtime.upsertBinding(binding.copy(lifecycleState = state))
            assertEquals("peer", peers.findBoundPeer("A", "peer")?.deviceId)
        }
        runtime.upsertBinding(binding.copy(lifecycleState = "PAUSED"))
        assertNull(peers.findBoundPeer("A", "peer"))
        runtime.deleteBinding(account)
        assertNull(peers.findBoundPeer("A", "peer"))
        assertEquals("TRUSTED", peers.find("A", "peer")?.trustState)
    }

    /** 第二条链非法不能提前提交第一条；重放旧的整批报告不得倒退。 */
    @Test fun invalidReportDoesNotAdvanceAnyActor() = withStore {
        val reports = SyncLanCoverage(db)
        fun call(value: String) = LanSpaceCall(
            space = "A", peer = "peer", segments = listOf("v1", "spaces", "A", "coverage", "applied"), query = null,
            request = SyncHttpRequest(method = "POST", target = "/coverage/applied", headers = emptyMap(), bodyBytes = value.toByteArray()),
        )
        val error = runCatching { reports.report(call("""{"applied":{"LIBRARY":{"a":5,"b":-1}}}""")) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().startsWith("INVALID_COVERAGE"))
        val dao = db.syncPeerCoverageReportDao()
        assertTrue(dao.list("A", "peer", "APPLIED").isEmpty())
        reports.report(call("""{"applied":{"LIBRARY":{"a":5}}}"""))
        reports.report(call("""{"applied":{"LIBRARY":{"a":2}}}"""))
        assertEquals(5L, dao.list("A", "peer", "APPLIED").single().sequence)
    }
}
