package me.ash.reader.infrastructure.sync.core

import java.util.Base64
import kotlinx.coroutines.runBlocking
import me.ash.reader.infrastructure.db.AndroidDatabase
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.*

class SyncBlobTransferCoordinatorTest {
    @get:Rule val temp = TemporaryFolder()

    /** 保留真实清单、域策略和 ACK 逻辑，只替换 DAO 与端点边界。 */
    private class Fixture(text: String = "OrigRead resumable blob fixture") {
        val bytes = text.toByteArray()
        val hash = SyncOperationCanonicalizer.sha256Hex(text)
        val manifest = SyncBlobManifestWire(hash, bytes.size.toLong(), durability = SyncBlobDurability.SYNC_DURABLE)
        val dao = mock<SyncBlobDao>()
        val database = mock<AndroidDatabase>()
        val state = SyncBlobStateService(database)
        val transfer = SyncBlobTransferCoordinator(state)
        val session = mock<SyncEndpointSession>()
        val sent = mutableListOf<SyncBlobChunkWire>()
        val references = mutableListOf<SyncBlobReferenceEntity>()
        var stored: SyncBlobManifestEntity? = null
        var transferred = 0
        var allowed = true
        val request = SyncBlobTransferCoordinator.Request(
            syncSpaceId = "space", manifest = manifest, session = session,
            policyByLane = mapOf("ARTICLE_STATE" to "ENABLED"), chunkBytes = 5, now = 2L,
            authorize = { check(allowed) { "AUTH_REVOKED" } },
            onChunk = { transferred += it },
        )
        val ack = SyncBlobPersistedAckWire(
            syncSpaceId = "space", hash = hash, replicaId = "peer", totalBytes = manifest.totalBytes, persistedAt = 10,
        )

        /** 模拟真实 DAO 的清单变化和远端仅在末块签收的行为。 */
        suspend fun prepare() {
            whenever(database.syncBlobDao()).thenReturn(dao)
            whenever(dao.findManifest(hash)).thenAnswer { stored }
            doAnswer { call ->
                stored = call.getArgument<SyncBlobManifestEntity>(0)
                Unit
            }.whenever(dao).upsertManifest(any())
            doAnswer { call ->
                val change = call.getArgument<SyncBlobAvailabilityUpdate>(0)
                stored = checkNotNull(stored).copy(
                    availabilityState = change.availabilityState,
                    failureReason = change.failureReason,
                    persistedAt = change.persistedAt,
                    lastAccessedAt = change.lastAccessedAt,
                )
                1
            }.whenever(dao).updateAvailability(any())
            whenever(dao.listReferencesForBlob("space", hash)).thenAnswer { references.toList() }
            whenever(dao.countReferences(hash)).thenAnswer { references.size.toLong() }
            whenever(session.pushBlob(any())).thenAnswer { call ->
                val chunk = call.getArgument<SyncBlobChunkWire>(0)
                sent += chunk
                if (chunk.isFinal) ack else null
            }
        }

        /** 授权随远端响应变化，不能提前冻结布尔结果。 */
        suspend fun upload(
            source: SyncBlobUploadSource = SyncBlobUploadSource.Memory(bytes),
            context: SyncBlobTransferCoordinator.Request = request,
        ) = transfer.upload(SyncBlobTransferCoordinator.Upload(context), source)

        /** 模拟持久前缀，便于分别构造匹配和冲突。 */
        fun prefix(text: String) = SyncBlobStatusWire(
            hash = hash, totalBytes = manifest.totalBytes, receivedBytes = text.toByteArray().size.toLong(),
            receivedPrefixSha256 = SyncOperationCanonicalizer.sha256Hex(text), complete = false,
        )
    }

    /** 持久回执必须入库；旧 ACK 不代表保管责任已转移。 */
    @Test fun `durable upload records remote persisted ack and enables gc only after references are gone`(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        f.references += SyncBlobReferenceEntity(
            syncSpaceId = "space", replicationLaneId = "ARTICLE_STATE", ownerEntityType = "article",
            ownerEntitySyncId = "a-1", ownerEntityGeneration = 0, referenceKind = "full_content", hash = f.hash, createdAt = 1L,
        )
        assertEquals(f.ack, f.upload())
        verify(f.dao).upsertPersistedAck(argThat { replicaId == "peer" && hash == f.hash })
        assertEquals(SyncBlobAvailabilityState.READY.name, f.stored?.availabilityState)
        assertFalse(f.state.canAutoGc("space", f.hash, "local"))
        f.references.clear()
        assertFalse(f.state.canAutoGc("space", f.hash, "local"))
    }

    /** 即使有本机文件，暂停的唯一拥有域也不允许查询状态或上传。 */
    @Test fun `paused lane blocks blob transfer before transport`(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        f.references += SyncBlobReferenceEntity(
            syncSpaceId = "space", replicationLaneId = "AI_HISTORY", ownerEntityType = "message",
            ownerEntitySyncId = "m-1", ownerEntityGeneration = 0, referenceKind = "context", hash = f.hash, createdAt = 1L,
        )
        val request = f.request.copy(policyByLane = mapOf("AI_HISTORY" to "PAUSED"))
        val failure = runCatching { f.upload(context = request) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        verifyNoInteractions(f.session)
    }

    /** 仅计量断点之后的字节，双方校验一致时不得重传或设置 restart。 */
    @Test fun `matching remote prefix resumes from durable offset`(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        val prefix = f.prefix("OrigRead")
        whenever(f.session.getBlobStatus(f.hash)).thenReturn(prefix)
        f.upload()
        assertEquals(prefix.receivedBytes, f.sent.first().offset)
        assertFalse(f.sent.first().restart)
        assertTrue(f.sent.last().isFinal)
        assertEquals(f.manifest.totalBytes - prefix.receivedBytes, f.transferred.toLong())
    }

    /** 文件路径遇到冲突只重启一次；拼接实际发送内容检查分块偏移和末块。 */
    @Test fun mismatchedFilePrefixRestartsOnce(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        whenever(f.session.getBlobStatus(f.hash)).thenReturn(f.prefix("obsolete"))
        val file = temp.newFile().apply { writeBytes(f.bytes) }
        assertEquals(f.ack, f.upload(SyncBlobUploadSource.OnDisk(file)))
        assertEquals(0L, f.sent.first().offset)
        assertTrue(f.sent.first().restart)
        assertTrue(f.sent.drop(1).none { it.restart })
        val bytes = f.sent.flatMap { Base64.getDecoder().decode(it.bytesBase64).asIterable() }
        assertArrayEquals(f.bytes, bytes.toByteArray())
        verify(f.dao).upsertPersistedAck(any())
    }

    /** 收到第一块后撤销，第二块不得发出；新一轮从持久前缀续传，不能虚记 ACK。 */
    @Test fun revokedUploadResumesOnlyAfterAuthorizationReturns(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        val file = temp.newFile().apply { writeBytes(f.bytes) }
        val request = f.request.copy(onChunk = { f.allowed = false })
        val error = runCatching { f.upload(SyncBlobUploadSource.OnDisk(file), request) }.exceptionOrNull()
        assertEquals("AUTH_REVOKED", error?.message)
        assertEquals(0L, f.sent.single().offset)
        verify(f.dao, never()).upsertPersistedAck(any())
        val prefix = f.prefix(String(Base64.getDecoder().decode(f.sent.single().bytesBase64)))
        whenever(f.session.getBlobStatus(f.hash)).thenReturn(prefix)
        f.allowed = true
        assertEquals(f.ack, f.upload(SyncBlobUploadSource.OnDisk(file)))
        assertEquals(prefix.receivedBytes, f.sent[1].offset)
        assertFalse(f.sent[1].restart)
        verify(f.dao).upsertPersistedAck(any())
    }

    /** 零长度也要发送末块；已经持久完成时只登记回执。 */
    @Test fun emptyBlobRequiresFinalChunkUnlessDurablyComplete(): Unit = runBlocking {
        val f = Fixture("")
        f.prepare()
        assertEquals(f.ack, f.upload())
        assertTrue(f.sent.single().isFinal)
        assertEquals("", f.sent.single().bytesBase64)
        val complete = f.prefix("").copy(complete = true, replicaId = "other", persistedAt = 20L)
        whenever(f.session.getBlobStatus(f.hash)).thenReturn(complete)
        assertEquals("other", f.upload()?.replicaId)
        assertEquals(1, f.sent.size)
        verify(f.dao).upsertPersistedAck(argThat { replicaId == "other" })
    }

    /** 非末块提前返回 ACK 或末块缺失持久回执，都不能按成功登记。 */
    @Test fun prematureAndMissingDurableAcksAreRejected(): Unit = runBlocking {
        val f = Fixture()
        f.prepare()
        doReturn(f.ack).whenever(f.session).pushBlob(any())
        val early = runCatching { f.upload() }.exceptionOrNull()
        assertEquals("BlobPersistedAck arrived before the final chunk", early?.message)
        doAnswer { null }.whenever(f.session).pushBlob(any())
        val missing = runCatching { f.upload() }.exceptionOrNull()
        assertEquals("SYNC_DURABLE Blob requires a durable replica acknowledgement", missing?.message)
        verify(f.dao, never()).upsertPersistedAck(any())
    }

    /** 第一块前被撤销时不能发 GET；空内容免请求，但不免除发布前授权。 */
    @Test fun revokedDownloadCannotStartOrPublishEmptyContent(): Unit = runBlocking {
        for (text in listOf("body", "")) {
            val f = Fixture(text)
            f.prepare()
            f.allowed = false
            val failure = runCatching { f.transfer.fetch(f.request) { fail("unexpected publish") } }.exceptionOrNull()
            assertEquals("AUTH_REVOKED", failure?.message)
            verifyNoInteractions(f.session)
            assertEquals("BLOB_FAILED", f.stored?.availabilityState)
        }
    }

    /** 末块不完整时不发布；重新下载成功后才恢复 READY。 */
    @Test fun incompleteDownloadDoesNotPublishAndCanRetry(): Unit = runBlocking {
        val f = Fixture("body")
        f.prepare()
        val last = SyncBlobChunkWire(
            hash = f.hash, offset = 0L, totalBytes = f.manifest.totalBytes,
            bytesBase64 = Base64.getEncoder().encodeToString(f.bytes), isFinal = true,
        )
        whenever(f.session.fetchBlob(f.hash, 0L, f.request.chunkBytes.toLong()))
            .thenReturn(last.copy(bytesBase64 = "")).thenReturn(last)
        var published: ByteArray? = null
        val failure = runCatching { f.transfer.fetch(f.request) { published = it } }.exceptionOrNull()
        assertEquals("Final Blob chunk is incomplete", failure?.message)
        assertNull(published)
        assertEquals("BLOB_FAILED", f.stored?.availabilityState)
        f.transfer.fetch(f.request) { published = it }
        assertArrayEquals(f.bytes, published)
        assertEquals("READY", f.stored?.availabilityState)
    }
}
