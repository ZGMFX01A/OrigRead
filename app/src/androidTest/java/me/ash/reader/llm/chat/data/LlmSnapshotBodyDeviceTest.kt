package me.ash.reader.llm.chat.data

import android.content.ContextWrapper
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.core.SyncBlobDurability
import me.ash.reader.infrastructure.sync.core.SyncBlobPayloadCodec
import me.ash.reader.infrastructure.sync.core.SyncBlobReferenceWire
import me.ash.reader.infrastructure.sync.core.SyncBlobStateService
import me.ash.reader.infrastructure.sync.core.SyncFetchedBlob
import me.ash.reader.infrastructure.sync.core.SyncGenesisProjectionEntity
import me.ash.reader.infrastructure.sync.core.SyncLocalBlobStore
import me.ash.reader.infrastructure.sync.core.SyncLocalLanePolicy
import me.ash.reader.infrastructure.sync.core.SyncPagedProjectionEntity
import me.ash.reader.infrastructure.sync.core.SyncPayloadBlobRefWire
import me.ash.reader.infrastructure.sync.core.SyncReplicationLane
import me.ash.reader.infrastructure.sync.core.SyncSnapshotSqlRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 真实分页实体、双库引用和大于 CursorWindow 的 Chat 正文，文件目录按用例隔离。 */
class LlmSnapshotBodyDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    @get:Rule val files = TemporaryFolder(app.cacheDir)
    private val context = object : ContextWrapper(app) {
        override fun getFilesDir(): File = files.root
    }

    /** 正文先到，写入时已有超大原文。再次回填提示词不得读取或覆盖同一行的原文。 */
    @Test fun verifiesLargeExistingContextAndRejectsSameLengthCorruption(): Unit = fixture {
        val text = largeText()
        val original = reference("contentSnapshot", "context_snapshot", text)
        val prompt = reference("promptContentSnapshot", "context_prompt_snapshot", "提示词")
        assertEquals(BODY_BYTES.toLong(), original.manifest.totalBytes)
        store.putUtf8Text(original, text)
        store.putUtf8Text(prompt, "提示词")
        installContext(listOf(original, prompt))
        assertContext(text, "提示词")
        projection.requirePagedBodies(SPACE, BUNDLE)
        assertContext(text, "提示词")
        val obligations = contextBodies()
        assertEquals(setOf("contentSnapshot", "promptContentSnapshot"), obligations.map { it.field }.toSet())
        assertTrue(obligations.all { it.state == "MATERIALIZED" })

        // 只修改最后一个字节，长度、首块及此前回执均不变，必须检查实际尾部。
        val body = obligations.single { it.field == "contentSnapshot" }
        chat.openHelper.writableDatabase.execSQL(
            "UPDATE llm_context_refs SET content_snapshot=? WHERE context_id=?", arrayOf(text.dropLast(1) + "?", SOURCE),
        )
        rejected("SNAPSHOT_BODY_WRITE_MISMATCH") { bodies.materializer.requireText(body, text) }
        rejected("SNAPSHOT_BODY_CORRUPTED") { bodies.materializer.requireBody(body) }
    }

    /** 元数据先到，暂停时文件可落盘但禁止改写业务正文；恢复后从同一份义务完成真实回填。 */
    @Test fun pausedLaneDefersLargeArrivalAndResumeFillsTheCurrentOwner(): Unit = fixture {
        val text = largeText()
        val original = reference("contentSnapshot", "context_snapshot", text)
        installContext(listOf(original))
        bodies.policy.set(SPACE, SyncReplicationLane.AI_HISTORY, "PAUSED")
        deliver(original, text)
        assertContext("", null)
        rejected("SNAPSHOT_BODY_POLICY_PAUSED") { projection.requirePagedBodies(SPACE, BUNDLE) }
        assertEquals("FAILED", contextBodies().single().state)
        assertContext("", null)
        bodies.policy.set(SPACE, SyncReplicationLane.AI_HISTORY, "ENABLED")
        projection.requirePagedBodies(SPACE, BUNDLE)
        assertEquals("MATERIALIZED", contextBodies().single().state)
        assertContext(text, null)
    }

    /** 唯一的原文引用被错标成提示词时，文件前后都必须拒绝整条记录，不得污染任一数据库。 */
    @Test fun mismatchedContextFieldCannotBindBeforeOrAfterDownload(): Unit = fixture {
        val text = largeText()
        val wrong = reference("promptContentSnapshot", "context_snapshot", text)
        rejected("SNAPSHOT_BODY_REFERENCE_MISMATCH") { installContext(listOf(wrong)) }
        deliver(wrong, text)
        rejected("SNAPSHOT_BODY_REFERENCE_MISMATCH") { installContext(listOf(wrong)) }
        assertTrue(contextBodies().isEmpty())
        assertTrue(chat.syncIdentitySourceDao().contextRefs().isEmpty())
        assertTrue(reader.syncBlobDao().listReferencesForBlob(SPACE, wrong.manifest.hash).isEmpty())

        // 同一字节、同一记录键改回正确字段后可安装，拒绝时不能留下已完成回执。
        installContext(listOf(wrong.copy(field = "contentSnapshot")))
        projection.requirePagedBodies(SPACE, BUNDLE)
        assertContext(text, null)
    }

    /** 从旧版错误义务恢复时，下载回调与最终扫描都不得按引用用途自行增补另一列。 */
    @Test fun existingWrongFieldCannotCreateASecondObligation(): Unit = fixture {
        val text = "待补原文"
        val original = reference("contentSnapshot", "context_snapshot", text)
        installContext(listOf(original))
        val body = contextBodies().single()
        val wrong = body.copy(field = "promptContentSnapshot")
        chat.withTransaction {
            chat.snapshotBodyDao().removeField(body.ownerKey, body.field)
            chat.snapshotBodyDao().save(wrong)
        }
        rejected("SNAPSHOT_BODY_REFERENCE_MISMATCH") { deliver(original, text) }
        rejected("SNAPSHOT_BODY_REFERENCE_MISMATCH") { projection.requirePagedBodies(SPACE, BUNDLE) }
        assertEquals(wrong, contextBodies().single())
        assertContext("", null)
    }

    /** 证据和引用均可延后到达；使用不同内容并保留合法的空上下文，避免列映射互换仍然通过。 */
    @Test fun fillsEvidenceAndCitationWithoutReplacingEmptyContext(): Unit = fixture {
        val empty = reference("contentSnapshot", "context_snapshot", "")
        val evidence = reference("textSnapshot", "evidence_text", "证据内容")
        val quote = reference("quoteSnapshot", "citation_quote", "摘录")
        installContext(listOf(empty))
        install("evidence_block", "block", buildJsonObject {
            put("contextRefSyncId", "context")
            put("blobRefs", Json.encodeToJsonElement(listOf(evidence)))
        }.toString())
        install("citation_ref", "citation", buildJsonObject {
            put("conversationSyncId", "conversation")
            put("assistantMessageSyncId", "message")
            put("contextRefSyncId", "context")
            put("evidenceBlockSyncId", "block")
            put("targetKind", "EVIDENCE_BLOCK")
            put("blobRefs", Json.encodeToJsonElement(listOf(quote)))
        }.toString())
        store.putUtf8Text(empty, "")
        store.putUtf8Text(evidence, "证据内容")
        store.putUtf8Text(quote, "摘录")
        projection.requirePagedBodies(SPACE, BUNDLE)
        assertEquals("MATERIALIZED", contextBodies().single().state)
        assertContext("", null)
        assertEquals("证据内容", chat.syncIdentitySourceDao().allEvidenceBlocks().single().textSnapshot)
        assertEquals("摘录", chat.syncIdentitySourceDao().allCitationRefs().single().quoteSnapshot)
    }

    /** 以正式投影建立父行和同步映射，不绕过实体的外键检查。 */
    private fun fixture(test: suspend Fixture.() -> Unit) = runBlocking(Dispatchers.IO) {
        val reader = Room.inMemoryDatabaseBuilder(context, AndroidDatabase::class.java).build()
        val chat = Room.inMemoryDatabaseBuilder(context, LlmChatDatabase::class.java).build()
        try {
            val fixture = Fixture(reader, chat, SyncLocalBlobStore(context))
            fixture.install("conversation", "conversation", """{"title":"对话"}""")
            fixture.install("message", "message", """{"conversationSyncId":"conversation","role":"ASSISTANT"}""")
            fixture.test()
        } finally {
            chat.close()
            reader.close()
        }
    }

    /** 使用实际投影与 AI_HISTORY 策略，Reader 事务只覆盖实体登记，正文验收在事务外执行。 */
    private class Fixture(
        val reader: AndroidDatabase,
        val chat: LlmChatDatabase,
        val store: SyncLocalBlobStore,
    ) {
        val bodies = LlmSnapshotBodies(chat, reader, store).also {
            it.materializer = LlmSnapshotBodyMaterializer(chat, SyncSnapshotSqlRows())
            it.inventory = LlmSnapshotBodyInventory(reader, chat)
            it.policy = SyncLocalLanePolicy(reader)
        }
        private val index = LlmProjectionIndex(reader, chat, LlmCascadeRows(chat))
        private val entities = LlmProjectionEntities(chat, index, LlmSmallFieldUpdate(chat))
        val projection = LlmSyncBusinessProjection(chat, index, entities).also {
            it.attachments = LlmProjectionAttachments(store, SyncBlobStateService(reader), bodies)
        }

        /** 通过正式入口同时登记 Reader 清单与引用、Chat 实体与正文义务。 */
        suspend fun install(type: String, id: String, payload: String) {
            val entity = SyncGenesisProjectionEntity(
                entityType = type, entitySyncId = id, generation = 0L, fieldsJson = payload,
            )
            val page = SyncPagedProjectionEntity(
                space = SPACE, bundleId = BUNDLE, rootHash = "root", recordKey = id, entity = entity, now = NOW,
            )
            reader.withTransaction { assertTrue(projection.materializePagedEntity(page)) }
        }

        /** 来源标识与正文独立，用于校验定列更新没有覆盖原行的元数据。 */
        suspend fun installContext(refs: List<SyncPayloadBlobRefWire>) {
            install("context_ref", "context", buildJsonObject {
                put("conversationSyncId", "conversation")
                put("assistantMessageSyncId", "message")
                put("contextId", SOURCE)
                put("contentSha256", refs.first().manifest.hash)
                put("blobRefs", Json.encodeToJsonElement(refs))
            }.toString())
        }

        /** 后到的文件只有引用用途和拥有者，不能借用载荷中的字段名选择列。 */
        suspend fun deliver(ref: SyncPayloadBlobRefWire, text: String) {
            val owner = SyncBlobReferenceWire(
                replicationLaneId = "AI_HISTORY", ownerEntityType = "context_ref", ownerEntitySyncId = "context",
                ownerEntityGeneration = 0L, referenceKind = ref.referenceKind, hash = ref.manifest.hash,
            )
            projection.persistFetchedBlob(SyncFetchedBlob(SPACE, owner, ref.manifest), text.toByteArray())
        }

        suspend fun contextBodies() = chat.snapshotBodyDao().owner(bodies.ownerKey(SPACE, "context_ref", "context"))

        /** 直接对比 SQLite 中的原始字节，测试断言本身不经过产品的分块读取器。 */
        fun assertContext(text: String, prompt: String?) {
            val sql = """SELECT 1 FROM llm_context_refs WHERE context_id=?
                AND CAST(content_snapshot AS BLOB)=? AND prompt_content_snapshot IS ?"""
            val args = arrayOf<Any?>(SOURCE, text.toByteArray(), prompt)
            chat.openHelper.readableDatabase.query(sql, args).use { assertTrue(it.moveToFirst()) }
        }
    }

    /** 原文的首个汉字使四字节字符跨过分块边界，内嵌 NUL 之后仍有正文。 */
    private fun largeText(): String {
        val pattern = "文🌍\u0000"
        return "开" + pattern.repeat(BODY_BYTES / pattern.toByteArray().size - 1) + "尾!!"
    }

    /** 快照引用使用生产编码的摘要、UTF-8 长度与持久性。 */
    private fun reference(field: String, kind: String, text: String) = SyncBlobPayloadCodec.utf8TextReference(
        field = field, referenceKind = kind, text = text, durability = SyncBlobDurability.SYNC_DURABLE,
    )

    /** 只接受指定拒绝原因，SQLite 窗口溢出或其他错误必须使测试失败。 */
    private suspend fun rejected(reason: String, block: suspend () -> Unit) {
        try {
            block()
            error("预期正文验收被拒绝")
        } catch (failure: IllegalStateException) {
            // 断言完整错误类别，不能把未抛错或其他失败误判为指定的权限或数据错误。
            assertTrue(failure.message.orEmpty().startsWith(reason))
        }
    }

    private companion object {
        /** 独立同步空间和分页包标识，不依赖设备上已有的快照。 */
        const val SPACE = "snapshot-body-test"
        /** 当前测试用例内所有实体共享同一包。 */
        const val BUNDLE = "snapshot-body-bundle"
        /** 业务来源键，独立于随机分配的本地行主键。 */
        const val SOURCE = "source-article"
        /** 固定安装时刻。 */
        const val NOW = 123L
        /** 超过常见 CursorWindow 的 3 MiB UTF-8 正文。 */
        const val BODY_BYTES = 3 * 1024 * 1024
    }
}
