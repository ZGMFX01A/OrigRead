package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.ash.reader.domain.model.account.Account
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.infrastructure.android.AndroidApp
import me.ash.reader.infrastructure.android.MainActivity
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity
import me.ash.reader.llm.chat.data.LlmChatDatabaseModule
import me.ash.reader.llm.chat.data.LlmSnapshotBodyField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 旧版入组按实体键分配 Dot；隔离设备上使用真实签名、授权账本、收件和业务投影。 */
class LegacyJoinRecoveryDeviceTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AndroidApp
    private val db get() = AndroidDatabase.getInstance(app)
    private val graph by lazy { EntryPointAccessors.fromApplication(app, SyncDeviceTestGraph::class.java) }
    private val reader by lazy { EntryPointAccessors.fromApplication(app, ReaderBodyTestGraph::class.java) }
    private val remote get() = reader.installer().validation.remote
    private val actor = UUID.randomUUID().toString()
    private val peer = "legacy-join-peer"

    /** 两条订阅都在分组之前；只缺第二条时不能越洞，补洞后仍须等到完整的稳定检查点。 */
    @Test fun feedsRecoverAcrossPagesOnlyAfterStableContiguousHistory() = fixture("LIBRARY") {
        val rows = signed(listOf(
            Row("feed", "a", """{"name":"a","groupSyncId":"y","sourceType":"rss","url":"https://example.org/a"}"""),
            Row("feed", "b", """{"name":"b","groupSyncId":"x","sourceType":"rss","url":"https://example.org/b"}"""),
            Row("group", "x", """{"name":"x"}"""),
            Row("group", "y", """{"name":"y"}"""),
        ))
        val (first, second, x, y) = rows
        receive(listOf(first, x, y))
        checkNotNull(graph.ledger().issueStabilityCheckpoint(space))
        assertTrue(project().appliedOperationIds.isEmpty())
        receive(listOf(second))
        assertTrue(project().appliedOperationIds.isEmpty())
        assertEquals(0L, db.syncInboxDao().findCoverage(space, lane, actor)?.processedPrefix)
        assertNull(db.syncIdentityMappingDao().findBySyncId(space, "group", "x"))
        checkNotNull(graph.ledger().issueStabilityCheckpoint(space))
        verifyCommit(rows)
        for ((feed, group) in listOf("a" to "y", "b" to "x")) {
            val id = checkNotNull(db.syncIdentityMappingDao().findBySyncId(space, "feed", feed)).localId
            val parent = checkNotNull(db.syncIdentityMappingDao().findBySyncId(space, "group", group)).localId
            assertEquals(parent, db.feedDao().queryById(id)?.groupId)
        }
    }

    /** 附件关系的原操作仍为旧版 UPSERT；独立连接确认 Chat 外键、正文及每条原始签名回执。 */
    @Test fun reversedChatRestoresRealRowsAndOriginalReceipts() = fixture("AI_HISTORY") {
        val articleText = "原文-$actor"
        val article = SyncBlobPayloadCodec.utf8TextReference(LlmSnapshotBodyField.ARTICLE_ORIGINAL, articleText)
        val body = Json.encodeToString(listOf(article))
        db.syncIdentityMappingDao().insert(SyncIdentityMappingEntity(
            syncSpaceId = space, entityType = "article", localId = actor, syncId = "a", createdAt = now, updatedAt = now,
        ))
        val rows = signed(listOf(
            Row("context_ref", "r", """{"conversationSyncId":"c","assistantMessageSyncId":"m","contentSnapshot":"上下文"}"""),
            Row("conversation", "c", """{"title":"会话"}"""),
            Row("conversation_article", "l", """{"conversationSyncId":"c","articleSyncId":"a","blobRefs":$body}"""),
            Row("message", "m", """{"conversationSyncId":"c","content":"回答"}"""),
        ))
        receive(rows)
        checkNotNull(graph.ledger().issueStabilityCheckpoint(space))
        // 第三条关系的原文未取回，前两条不能单独提交。真实字节按原件校验落盘后才恢复。
        assertTrue(project().appliedOperationIds.isEmpty())
        assertEquals(0L, db.syncInboxDao().findCoverage(space, lane, actor)?.appliedPrefix)
        val previous = rows.single { it.entityType == "conversation" }
        val after = SyncInboxPosition(previous.operationId, lane, actor, previous.sequence)
        val query = SyncProjectionRequest(space, limit = PAGE_SIZE).payloadAfter(after)
        val pending = db.syncInboxDao().listPendingPayloads(query).single()
        val operation = SyncOperationWireCodec.decode(pending.operationJson)
        assertEquals(rows.single { it.entityType == "conversation_article" }, operation)
        assertEquals(listOf(article), reader.applier().operationReferences(operation))
        reader.localBlobs().putUtf8Text(article, articleText)
        verifyCommit(rows)
        val chat = LlmChatDatabaseModule.provideLlmChatDatabase(app)
        try {
            val dao = chat.rawChatDao()
            val id = checkNotNull(chat.syncIdentityMappingDao().findBySyncId(space, "conversation", "c")).localId
            val message = dao.getMessages(id).single()
            assertEquals("回答", message.content)
            assertEquals("上下文", dao.getContextRefsForAssistant(message.id).single().contentSnapshot)
            assertEquals(articleText, dao.getConversationArticles(id).single().originalContent)
            for (op in rows) {
                val receipt = checkNotNull(chat.syncApplyJournalDao().find(op.operationId))
                assertTrue(receipt.materialized)
                assertEquals(SyncOperationWireCodec.encode(op), receipt.operationJson)
            }
        } finally {
            chat.close()
        }
    }

    /** Chat 已提交后强制 Reader 回滚；重开 Chat 连接、撤销原作者，再凭稳定前缀和真实回执恢复。 */
    @Test fun committedChatSurvivesReaderRollbackAndAuthorRevocation() = fixture("AI_HISTORY") {
        val rows = signed(listOf(
            Row("context_ref", "r", """{"conversationSyncId":"c","assistantMessageSyncId":"m","contentSnapshot":"上下文"}"""),
            Row("conversation", "c", """{"title":"原会话"}"""),
            Row("message", "m", """{"conversationSyncId":"c","content":"回答"}"""),
        ))
        receive(rows)
        checkNotNull(graph.ledger().issueStabilityCheckpoint(space))
        failReaderCommit(rows.first().operationId)
        assertEquals(0L, db.syncInboxDao().findCoverage(space, lane, actor)?.appliedPrefix)
        for (row in rows) assertEquals("PENDING", db.syncInboxDao().findState(row.operationId))
        val chat = LlmChatDatabaseModule.provideLlmChatDatabase(app)
        try {
            for (row in rows) assertTrue(checkNotNull(chat.syncApplyJournalDao().find(row.operationId)).materialized)
            val id = checkNotNull(chat.syncIdentityMappingDao().findBySyncId(space, "conversation", "c")).localId
            chat.rawChatDao().renameConversation(id, "本机后改", now)
        } finally {
            chat.close()
        }
        db.syncProjectionMutex.withLock {
            db.withTransaction { graph.ledger().revokeMemberLocked(space, peer) }
        }
        val restored = remote.applyPendingWithBusinessApplier(SyncProjectionRequest(space))
        assertEquals(rows.map { it.operationId }, restored.appliedOperationIds)
        assertEquals(rows.last().sequence, db.syncInboxDao().findCoverage(space, lane, actor)?.appliedPrefix)
        val reopened = LlmChatDatabaseModule.provideLlmChatDatabase(app)
        try {
            val id = checkNotNull(reopened.syncIdentityMappingDao().findBySyncId(space, "conversation", "c")).localId
            assertEquals("本机后改", reopened.rawChatDao().getConversation(id)?.title)
            assertEquals("回答", reopened.rawChatDao().getMessages(id).single().content)
        } finally {
            reopened.close()
        }
    }

    private data class Row(val type: String, val id: String, val fields: String)

    /** 每例使用新本地账号与空间，隔离旧设备成员和真实稳定前缀。 */
    private fun fixture(lane: String, test: suspend History.() -> Unit) {
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.IO) {
                app.accountService.currentAccountFlow.first { it != null }
                val account = app.accountService.addAccount(Account(name = "旧入组", type = AccountType.Local))
                assertEquals(checkNotNull(account.id), app.accountService.getCurrentAccountId())
                val space = app.syncManager.activateGenesis().syncSpaceId
                val ledger = graph.ledger()
                val root = ledger.ensureLocalSpaceRoot(space)
                val key = graph.keys().publicKeySpkiBase64(peer)
                val grant = root.copy(objectType = SyncAuthObjectType.MEMBER_GRANT, authSequence = root.authSequence + 1L,
                    targetDeviceId = peer, payloadJson = """{"targetDeviceId":"$peer","publicKeySpkiBase64":"$key"}""")
                ledger.appendAuthObjects(space, listOf(SyncAuthWireCodec.sign(grant, graph.keys())))
                History(space, lane, SyncOperationAuthor.active(peer, ledger.findActiveGrant(space, peer))).test()
            }
        }
    }

    /** 使用原写者分配的前一序号冻结观察，沿用正式协议的空显式依赖和签名算法。 */
    private inner class History(val space: String, val lane: String, val author: SyncOperationAuthor) {
        val now = System.currentTimeMillis()

        /** 还原旧版 fields 包装和 UPSERT 类型，再由正式 Builder 生成不可变协议字段。 */
        fun signed(rows: List<Row>): List<SyncOperationEnvelope> = rows.mapIndexed { index, row ->
            val previous = SyncLaneWriterStateEntity(space, actor, lane, index.toLong(), now)
            val sequence = previous.lastSequence + 1L
            val draft = SyncOutboxEntity(
                outboxId = "$actor:$lane:$sequence", syncSpaceId = space, actorIncarnationId = actor,
                replicationLaneId = lane, sequence = sequence, entityType = row.type, entitySyncId = row.id,
                entityGeneration = 0L, mutationType = "UPSERT", payloadSchemaVersion = LEGACY_SCHEMA,
                payloadJson = """{"fields":${row.fields}}""", status = SyncOutboxStatus.PENDING_BUILD.name,
                causalContextJson = SyncCausalContextCodec.freeze(listOf(previous), emptyList()), createdAt = now, updatedAt = now,
            )
            val op = graph.operationBuilder().buildOperation(draft, author, now)
            val signature = graph.keys().signBase64(peer, SyncOperationCanonicalizer.signingMaterial(op).toByteArray())
            SyncOperationWireCodec.toWire(op.copy(authorSignature = signature, buildStatus = SyncOperationBuildStatus.SIGNED.name))
        }

        /** 确保测试未因错误签名或授权停在接收层。 */
        suspend fun receive(rows: List<SyncOperationEnvelope>) {
            assertEquals(rows.map { it.operationId }, remote.ingest(rows).acceptedOperationIds)
        }

        /** 单行页迫使依赖跨页；回执顺序和原始签名均不能改变。 */
        suspend fun project() = remote.applyPendingWithBusinessApplier(SyncProjectionRequest(space, limit = PAGE_SIZE))

        /** 仅为本次内存连接中的指定原件注入 SQLite 故障，Chat 已提交时 Reader 仍不能确认。 */
        suspend fun failReaderCommit(id: String) {
            val sql = db.openHelper.writableDatabase
            sql.execSQL("CREATE TEMP TABLE legacy_fault(id TEXT PRIMARY KEY)")
            sql.execSQL("INSERT INTO legacy_fault VALUES(?)", arrayOf(id))
            sql.execSQL("""CREATE TEMP TRIGGER fail_legacy_join BEFORE UPDATE OF state ON sync_inbox_operation
                WHEN NEW.state='APPLIED' AND NEW.operationId IN (SELECT id FROM legacy_fault)
                BEGIN SELECT RAISE(ABORT,'fail_legacy_join'); END""")
            try {
                assertEquals(listOf(id), project().failedOperationIds)
            } finally {
                sql.execSQL("DROP TRIGGER fail_legacy_join")
                sql.execSQL("DROP TABLE legacy_fault")
            }
        }

        /** 只有真实投影产生的回执才能计为完成，重复接收不再执行业务。 */
        suspend fun verifyCommit(rows: List<SyncOperationEnvelope>) {
            val ids = rows.map { it.operationId }
            assertEquals(SyncApplyResult(ids, emptyList(), emptyList()), project())
            assertEquals(rows.last().sequence, db.syncInboxDao().findCoverage(space, lane, actor)?.appliedPrefix)
            for (row in rows) {
                assertEquals("COMMITTED", db.syncInboxDao().findApplyJournal(row.operationId)?.state)
                assertEquals(row, SyncOperationWireCodec.toWire(checkNotNull(db.syncOperationDao().findById(row.operationId))))
            }
            assertEquals(ids, remote.ingest(rows).duplicateOperationIds)
            assertTrue(project().appliedOperationIds.isEmpty())
        }
    }

    private companion object {
        /** 旧版入组的载荷协议版本。 */
        const val LEGACY_SCHEMA = 1
        /** 父操作必须从另一页读取。 */
        const val PAGE_SIZE = 1
    }
}
