package me.ash.reader.infrastructure.sync.core

import android.os.Bundle
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.ash.reader.domain.model.account.Account
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.infrastructure.android.AndroidApp
import me.ash.reader.infrastructure.android.MainActivity
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.llm.chat.data.LlmChatDatabase
import me.ash.reader.llm.chat.data.LlmChatDatabaseModule
import me.ash.reader.llm.chat.data.LlmSnapshotBodyField
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test

/** 仅由 legacy-join-author.mjs 运行；两次进程共用正式密钥、Reader 和 Chat 文件库。 */
class LegacyJoinAuthorDeviceTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AndroidApp
    private val db get() = AndroidDatabase.getInstance(app)
    private val graph by lazy { EntryPointAccessors.fromApplication(app, SyncDeviceTestGraph::class.java) }
    private val reader by lazy { EntryPointAccessors.fromApplication(app, ReaderBodyTestGraph::class.java) }
    private val owner = "legacy-join-owner"
    private val lane = SyncReplicationLane.AI_HISTORY

    /** 独立 OWNER 签发根和成员授权，本机始终是 MEMBER；主机只得到公开签名根。 */
    @Test fun prepareMember() = fixture {
        val account = app.accountService.addAccount(Account(name = "旧入组附件", type = AccountType.Local))
        val id = checkNotNull(account.id)
        graph.runtime().prepareSpace(id, space)
        val actor = graph.runtime().markActive(id)
        val keys = graph.keys()
        val key = keys.publicKeySpkiBase64(owner)
        val root = SyncAuthWireCodec.sign(SyncAuthProtocolObject(
            authObjectId = "pending", syncSpaceId = space, authEpoch = 0L, objectType = SyncAuthObjectType.SPACE_ROOT,
            authorDeviceId = owner, ownerDeviceId = owner, payloadHash = "pending", signingDigest = "pending",
            authorSignature = "pending",
            payloadJson = """{"ownerPublicKeySpkiBase64":"$key","publicKeySpkiBase64":"$key","spaceRootPublicKey":"$key"}""",
        ), keys)
        val device = actor.deviceId
        val grant = root.copy(objectType = SyncAuthObjectType.MEMBER_GRANT, authSequence = root.authSequence + 1L,
            targetDeviceId = device, payloadJson = """{"targetDeviceId":"$device","publicKeySpkiBase64":"${keys.publicKeySpkiBase64(device)}"}""")
        graph.ledger().appendAuthObjects(space, listOf(root, SyncAuthWireCodec.sign(grant, keys)),
            SyncAuthAppend(pin = SyncConfirmedIdentity(owner, key)))
        persist(actor)
        val status = Bundle().apply { putString("historyRoot", SyncAuthWireCodec.encode(root)) }
        InstrumentationRegistry.getInstrumentation().sendStatus(PUBLIC_ROOT, status)
    }

    /** 云端和本机均已接收全部旧日志。暂停域不传；恢复后只补字节、持久回执和原始日志引用。 */
    @Test fun reconnectAcknowledgedMember() = fixture {
        val actor = checkNotNull(db.syncRuntimeDao().findActiveActor(space))
        val rows = load(actor)
        val session = connect(actor.deviceId)
        seed(session, rows)
        val paused = run(actor, SyncSessionOptions(localPolicyByLane = mapOf(lane.wireName to "PAUSED")))
        assertEquals(0L, paused.blobBytesSent)
        val expected = if (missing) {
            verifyPassive()
            restoreLastBody(actor)
        } else bodies.sumOf { it.ref.manifest.totalBytes }
        val result = run(actor, SyncSessionOptions())
        assertEquals(expected, result.blobBytesSent)
        verifyCopies(session, rows)
        assertEquals(rows, load(actor))
        val before = blobRequests.size
        assertEquals(0L, run(actor, SyncSessionOptions()).blobBytesSent)
        assertEquals(before, blobRequests.size)
        session.close()
    }

    /** 无专项参数时跳过，不在普通设备测试中创建账号。 */
    private fun fixture(block: suspend History.() -> Unit) {
        val args = InstrumentationRegistry.getArguments()
        val space = args.getString("historySpace")
        val port = args.getString("historyPort")
        assumeNotNull(space, port)
        val fixture = History(UUID.fromString(space).toString(), checkNotNull(port).toInt())
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.IO) {
                app.accountService.currentAccountFlow.first { it != null }
                fixture.block()
            }
        }
    }

    private data class Body(val text: String, val ref: SyncPayloadBlobRefWire)

    private inner class History(val space: String, port: Int) {
        private val url = "http://127.0.0.1:$port"
        val missing = InstrumentationRegistry.getArguments().getString("historyMissing").toBoolean()
        val blobRequests = mutableListOf<String>()
        private val client = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            if ("/blobs/" in path) blobRequests += path
            chain.proceed(chain.request())
        }.build()
        val bodies = (LlmSnapshotBodyField.entries.map { it.target } +
            listOf(LlmSnapshotBodyField.ARTICLE_ORIGINAL, LlmSnapshotBodyField.TOOL_RESULT)).map { target ->
            val text = "原件-$space-${target.kind}"
            Body(text, SyncBlobPayloadCodec.utf8TextReference(target, text))
        }

        /** 同一实体可能有多个用途；内层冻结清单才是旧原件，外层没有 blobRefs。 */
        private fun refs(vararg kinds: String) =
            Json.encodeToString(bodies.map { it.ref }.filter { it.referenceKind in kinds })

        /** 与旧版按实体键排序的入组相同，保持真实父子字段和反序签名顺序。 */
        private fun entries(): List<SyncOutboxAllocator.Entry> {
            val parent = """"conversationSyncId":"conversation","assistantMessageSyncId":"message""""
            val evidence = """"contextRefSyncId":"context_ref","targetKind":"EVIDENCE_BLOCK","evidenceBlockSyncId":"evidence_block""""
            val article = """"conversationSyncId":"conversation","articleSyncId":"article""""
            return listOf(
                "citation_ref" to """{$parent,$evidence,"blobRefs":${refs("citation_quote")}}""",
                "context_ref" to """{$parent,"blobRefs":${refs("context_snapshot", "context_prompt_snapshot")}}""",
                "conversation" to """{"title":"会话"}""",
                "conversation_article" to """{$article,"blobRefs":${refs("conversation_article_original")}}""",
                "evidence_block" to """{"contextRefSyncId":"context_ref","blobRefs":${refs("evidence_text")}}""",
                "message" to """{"conversationSyncId":"conversation","content":"回答"}""",
                "tool_call" to """{$parent,"blobRefs":${refs("tool_result")}}""",
            ).map { (type, fields) ->
                val draft = SyncOutboxDraft(entityType = type, entitySyncId = type, mutationType = SyncMutationType.UPSERT,
                    payloadJson = """{"fields":$fields}""")
                SyncOutboxAllocator.Entry(lane, draft)
            }
        }

        /** 重建旧版已签状态，刻意不经过新版 commitExternal，避免建日志时就补上历史引用。 */
        suspend fun persist(actor: SyncWritableActorContext) {
            val available = if (missing) bodies.dropLast(1) else bodies
            for (body in available) reader.localBlobs().putUtf8Text(body.ref, body.text)
            val grant = graph.ledger().findActiveGrant(space, actor.deviceId)
            val author = SyncOperationAuthor.active(actor.deviceId, grant)
            val chat = LlmChatDatabaseModule.provideLlmChatDatabase(app)
            try {
                val dao = chat.syncOutboxDao()
                val drafts = entries().map { entry -> allocate(chat, actor, entry) }
                val bound = SyncJoinAuthorBound(actor.actorIncarnationId, drafts.last().sequence)
                assertEquals(listOf(bound), chat.syncProjectionGenesisCutDao().listJoinBounds(space))
                for (draft in drafts) {
                    val op = graph.operationBuilder().buildOperation(draft, author, draft.createdAt)
                    check(db.syncOperationDao().insertIgnore(op) != -1L)
                    assertEquals(1, dao.markBuilt(draft.outboxId, draft.createdAt))
                }
                assertEquals(drafts.size, graph.signer().signPending(space))
            } finally {
                chat.close()
            }
        }

        /** 旧分页写者每条实体独立入组，完成回执与草稿同一 Chat 事务。 */
        private suspend fun allocate(
            chat: LlmChatDatabase,
            actor: SyncWritableActorContext,
            entry: SyncOutboxAllocator.Entry,
        ) = chat.withTransaction {
            val batch = SyncOutboxAllocator.Batch(listOf(entry))
            val draft = graph.allocator().allocate(chat.syncOutboxDao(), actor, batch).single()
            chat.syncProjectionGenesisCutDao().insertAll(listOf(SyncProjectionGenesisCutEntity(
                syncSpaceId = space, crossDbCutId = "join-baseline:join-$space:${draft.entitySyncId}",
                replicationLaneId = lane.wireName, actorIncarnationId = actor.actorIncarnationId,
                sequence = draft.sequence, capturedAt = draft.createdAt,
            )))
            draft
        }

        /** 通过原 Dot 读回持久日志，避免用重签内容代替原件。 */
        suspend fun load(actor: SyncActorIncarnationEntity) = entries().indices.map { index ->
            val operation = db.syncOperationDao().findByDot(actor.actorIncarnationId, lane.wireName, index + 1L)
            SyncOperationWireCodec.toWire(checkNotNull(operation))
        }

        fun connect(device: String) = AndroidSyncHttpEndpointSession(client = client, baseUrl = url,
            syncSpaceId = space, deviceId = device, signingKeys = graph.keys())

        /** 本机与服务端均以正式接口收齐并确认同一组签名原件；不预存文件或伪造 ACK。 */
        suspend fun seed(session: SyncEndpointSession, rows: List<SyncOperationEnvelope>) {
            val grant = graph.ledger().getAuthLedger(space).objects.single { it.objectType == SyncAuthObjectType.MEMBER_GRANT }
            val admin = connect(owner)
            admin.pushAuthObjects(listOf(grant))
            admin.close()
            val result = session.pushOperations(rows)
            assertEquals(rows.map { it.operationId }, result.acceptedOperationIds)
            val actor = rows.first().actorIncarnationId
            assertEquals(rows.last().sequence, result.coverage.received[lane.wireName]?.get(actor))
            val range = SyncRangeWire(actorIncarnationId = actor, replicationLaneId = lane.wireName,
                fromSequence = rows.first().sequence, toSequence = rows.last().sequence)
            val page = session.requestOperations(listOf(range))
            assertEquals(rows, page.operations)
            val remote = reader.installer().validation.remote
            val received = remote.ingest(page.operations)
            assertEquals(result.acceptedOperationIds, received.acceptedOperationIds)
            session.acknowledgeReceived(remote.coverage(space).received)
            for (body in bodies) assertTrue(session.getBlobStatus(body.ref.manifest.hash)?.complete != true)
        }

        /** 认证之后的被动路由先按正式空间引用准入；向量公告只能恢复本机入组签名所属的文件。 */
        suspend fun verifyPassive() {
            val body = bodies.first()
            val hash = body.ref.manifest.hash
            val denied = runCatching { lan("blobs/$hash") }.exceptionOrNull()
            assertEquals(403, (denied as LanRejection).status)
            assertEquals(200, lan("state").status)
            assertArrayEquals(body.text.toByteArray(), lan("blobs/$hash").bodyBytes)
            val unrelated = SyncBlobPayloadCodec.utf8TextReference(LlmSnapshotBodyField.TOOL_RESULT, space)
            reader.localBlobs().putUtf8Text(unrelated, space)
            val other = runCatching { lan("blobs/${unrelated.manifest.hash}") }.exceptionOrNull()
            assertEquals(403, (other as LanRejection).status)
        }

        /** 直接核对已验签请求之后的正式 LAN 操作和文件授权边界。 */
        private suspend fun lan(path: String): LanHttpResponse {
            val target = "v1/spaces/$space/$path"
            val request = SyncHttpRequest(method = "GET", target = "/$target", headers = emptyMap(), bodyBytes = byteArrayOf())
            return graph.lanSpaces().handle(LanSpaceCall(space = space, peer = owner,
                segments = target.split('/'), query = null, request = request))
        }

        /** 前五件已上传而最后一件缺失时不能宣称完成；恢复真实文件后不重发前五件。 */
        suspend fun restoreLastBody(actor: SyncActorIncarnationEntity): Long {
            val error = runCatching { run(actor, SyncSessionOptions()) }.exceptionOrNull()
            assertEquals("Local operation references an unavailable Blob", error?.message)
            val last = bodies.last()
            reader.localBlobs().putUtf8Text(last.ref, last.text)
            return last.ref.manifest.totalBytes
        }

        /** 不调用附件实现，重连必须走完整主动会话。 */
        suspend fun run(actor: SyncActorIncarnationEntity, options: SyncSessionOptions): AndroidSyncSessionRunResult {
            val session = connect(actor.deviceId)
            try {
                val result = graph.sessions().run(space, session, options)
                // 新账号首次预检可捕获独立的配置差分，不能用这些真实写入混淆旧签名日志的重发次数。
                val original = load(actor).mapTo(hashSetOf()) { it.operationId }
                assertEquals(emptySet<String>(), result.pushedOperationIds.intersect(original))
                assertEquals(emptySet<String>(), result.pulledOperationIds.intersect(original))
                return result
            } finally {
                session.close()
            }
        }

        /** 按真实副本确认每个文件和持久回执，同时确认 LAN 需要的日志原件引用。 */
        suspend fun verifyCopies(session: SyncEndpointSession, rows: List<SyncOperationEnvelope>) {
            val dao = db.syncBlobDao()
            for (body in bodies) {
                val hash = body.ref.manifest.hash
                val status = checkNotNull(session.getBlobStatus(hash))
                assertTrue(status.complete)
                assertEquals(hash, status.receivedPrefixSha256)
                val ack = dao.listPersistedAcks(space, hash).single { it.replicaId == status.replicaId }
                assertEquals(body.ref.manifest.totalBytes, ack.totalBytes)
            }
            val references = rows.flatMap { row ->
                dao.listReferencesForOwner(space, row.replicationLaneId, "__operation__", row.operationId, 0L)
            }
            assertEquals(bodies.map { it.ref.manifest.hash }.sorted(), references.map { it.hash }.sorted())
        }
    }

    private companion object {
        /** 非终态仪器事件，只向主机提供服务初始化所需的公开根。 */
        const val PUBLIC_ROOT = 2
    }
}
