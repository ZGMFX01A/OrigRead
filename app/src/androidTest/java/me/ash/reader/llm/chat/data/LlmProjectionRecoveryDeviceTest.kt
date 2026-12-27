package me.ash.reader.llm.chat.data

import android.content.ContextWrapper
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.model.group.Group
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.core.*
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity
import me.ash.reader.llm.runtime.LlmContextType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 真实的两套 Room 库和分页记录索引；接收端不复用发送端的业务主键和身份映射。 */
class LlmProjectionRecoveryDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    @get:Rule val files = TemporaryFolder(app.cacheDir)
    private val context = object : ContextWrapper(app) {
        override fun getNoBackupFilesDir(): File = files.root
        override fun getFilesDir(): File = files.root
    }
    private val bundle = UUID.randomUUID().toString()

    /** 源库文章身份是 b，空目标先装 a 再装 b，仅留下 a 的直接映射。 */
    @Test fun aliasesRestoreAttachmentAndNestedNavigationOnEmptyTarget(): Unit = fixture {
        val records = captureSource(store)
        val dao = chat.rawChatDao()
        assertTrue(chat.syncIdentitySourceDao().conversations().isEmpty())
        assertTrue(reader.syncIdentityMappingDao().findByType(SPACE, "article").isEmpty())
        val articles = listOf(article("a"), article("b"))
        for (item in articles) store.writeRecord(bundle, "ARTICLE_STATE", item)
        restoreArticles(reader, articles)
        val target = reader.syncIdentityMappingDao().findByType(SPACE, "article").single()
        assertEquals("a", target.syncId)
        assertNull(reader.syncIdentityMappingDao().findBySyncId(SPACE, "article", "b"))
        for (entity in records) assertTrue(owner.materializePagedEntity(page(entity)))
        val conversation = chat.syncIdentitySourceDao().conversations().single()
        assertEquals(target.localId, conversation.articleId)
        val link = dao.getConversationArticles(conversation.id).single()
        assertEquals(target.localId, link.articleId)
        assertEquals("附件原文", link.originalContent)
        assertEquals(target.localId, chat.syncIdentitySourceDao().contextRefs().single().articleId)
        assertEquals(target.localId, chat.syncIdentitySourceDao().allEvidenceBlocks().single().locator.articleId)

        // 同步身份相同但账户已变，或别名图只覆盖旧代，均不能借用此行。
        val relation = page(records.single { it.entityType == "conversation_article" })
        val resolver = LlmProjectionArticles(reader, AndroidSyncAliasResolver(reader), store)
        assertEquals(target.localId, resolver.localId(SPACE, "b", null))
        assertNull(resolver.localId("other", "b", null))
        val sql = reader.openHelper.writableDatabase
        sql.execSQL("UPDATE article SET accountId=? WHERE id=?", arrayOf(OTHER_ACCOUNT, target.localId))
        assertNull(resolver.localId(SPACE, "b", relation))
        sql.execSQL("UPDATE article SET accountId=? WHERE id=?", arrayOf(ACCOUNT, target.localId))
        reader.syncIdentityMappingDao().update(target.copy(generation = NEXT))
        assertNull(resolver.localId(SPACE, "b", relation))
    }

    /** 源库导出真实附件、引用和嵌套定位器，本地身份 a 对应逻辑 b，关系本身仍为初始代。 */
    private suspend fun captureSource(store: SyncPagedSnapshotStore): List<SyncGenesisProjectionEntity> {
        val reader = Room.inMemoryDatabaseBuilder(app, AndroidDatabase::class.java).build()
        val chat = Room.inMemoryDatabaseBuilder(app, LlmChatDatabase::class.java).build()
        try {
            reader.syncIdentityMappingDao().insert(mapping("article", "b", "a"))
            restoreArticles(reader, listOf(article("b")))
            val dao = chat.rawChatDao()
            dao.insertConversation(LlmConversationEntity(
                id = "c", title = "对话", providerId = null, model = null, articleId = "a", createdAt = NOW, updatedAt = NOW,
            ))
            dao.insertConversationArticles(listOf(LlmConversationArticleEntity(
                conversationId = "c", articleId = "a", title = "附件", originalContent = "附件原文", position = 0, createdAt = NOW,
            )))
            insertCitationHistory(dao, NOW)
            val projection = LlmDeviceProjection(reader, chat, SyncLocalBlobStore(context)).projection(store)
            projection.prepareRawGenesis(SPACE, NOW)
            val records = mutableListOf<SyncGenesisProjectionEntity>()
            projection.streamGenesis(SyncProjectionGenesisStream(SPACE, bundle, NOW) { records += it })
            return records
        } finally {
            reader.close()
            chat.close()
        }
    }

    /** 真实别名组件和文章批次决议，不在接收端预填文章映射。 */
    private suspend fun restoreArticles(db: AndroidDatabase, articles: List<SyncSnapshotRecord>) {
        db.syncRuntimeDao().upsertBinding(SyncLocalSpaceBindingEntity(
            localAccountId = ACCOUNT, syncSpaceId = SPACE, lifecycleState = "STAGING", createdAt = NOW, updatedAt = NOW,
        ))
        db.groupDao().insert(Group("group", "订阅", ACCOUNT))
        db.feedDao().insert(Feed(id = "feed", name = "来源", url = "https://example.org", groupId = "group", accountId = ACCOUNT))
        db.syncIdentityMappingDao().insert(mapping("feed", "feed", "feed"))
        val resolver = AndroidSyncAliasResolver(db)
        resolver.applyEdge(AndroidSyncAliasResolver.Edge(SPACE, SyncAliasEdgePayloadV1("article", "a", FIRST, "b", FIRST)))
        val identities = SyncPagedEntityIdentity(db).apply { aliases = resolver }
        val restore = SyncPagedArticleRestore(db, identities)
        db.withTransaction { restore.restore(SyncPagedArticleRestore.Target(ACCOUNT, SPACE, NOW), articles) }
    }

    /** 每条记录使用正式字段名与规范业务键，两个同步 ID 指向同一篇文章。 */
    private fun article(id: String) = record(SyncGenesisProjectionEntity("article", id, FIRST, buildJsonObject {
        put("feedSyncId", "feed"); put("feedGeneration", FIRST)
        put("publishedAt", NOW); put("title", "同一篇"); put("url", "https://example.org/article")
        put("contentHtml", "正文"); put("description", "描述")
        put("isUnread", true); put("isStarred", false); put("isReadLater", false)
    }.toString()))

    /** 后继代次必须由同根的 Chat 提交证明；Reader 游标未赶上、已赶上两种中断点均可恢复。 */
    @Test fun onlyCommittedSuccessorInOriginalInstallationCanCoverOlderGeneration(): Unit = fixture {
        reader.syncIdentityMappingDao().insert(mapping("article", "b", "local"))
        owner.materializeSnapshotEntity(SPACE, SyncGenesisProjectionEntity("conversation", "chat", FIRST, "{}"), NOW)
        val fields = """{"conversationSyncId":"chat","articleSyncId":"b","title":"附件","originalContent":"正文"}"""
        val first = SyncGenesisProjectionEntity("conversation_article", "edge", FIRST, fields)
        val next = first.copy(generation = NEXT)
        for (row in listOf(first, next)) store.writeRecord(bundle, LANE, record(row))
        val phase = SyncSnapshotReaderBatches.Phase(manifest, "entity:conversation_article")
        assertNull(installer.validateEntities(manifest))
        val target = installation()
        target.start(reader, store, SyncCoverageVector())
        installer.batches.crossDatabase(phase, sequenceOf(record(first))) {
            assertTrue(owner.materializePagedEntity(page(first)))
        }

        // 同包含有下一代、但 Chat 尚未为它提交回执时，单凭本机新映射不能放行。
        val mappings = chat.syncIdentityMappingDao()
        val known = checkNotNull(mappings.findBySyncId(SPACE, first.entityType, first.entitySyncId))
        mappings.update(known.copy(generation = NEXT))
        requireRecovery()
        mappings.update(known)
        assertTrue(owner.materializePagedEntity(page(next)))
        assertEquals("SNAPSHOT_INSTALL_STARTED", installer.validateEntities(manifest)?.reason)
        installer.batches.crossDatabase(phase, sequenceOf(record(first), record(next))) {
            assertEquals(record(next).key, it.key)
            assertTrue(owner.materializePagedEntity(page(next)))
        }
        assertEquals("SNAPSHOT_INSTALL_STARTED", installer.validateEntities(manifest)?.reason)
        val peer = SyncInstallSource(account = ACCOUNT, peer = "other", endpoint = null, paged = true, inbound = true)
        SyncSnapshotInstallJournal.withSource(peer, null) { requireRecovery() }
        val other = runCatching { installer.validateEntities(manifest.copy(rootHash = "other")) }.exceptionOrNull()
        assertTrue(other?.message.orEmpty().contains("REBASE_UNSAFE"))
        target.record(reader)
        requireRecovery()
    }

    /** 删除胜出的旧代只推进 Reader 游标；同根重入须能识别随后真实提交的新代。 */
    @Test fun deletedPredecessorResumesWithoutChatReceipt(): Unit = fixture {
        reader.syncIdentityMappingDao().insert(mapping("article", "b", "local"))
        owner.materializeSnapshotEntity(SPACE, SyncGenesisProjectionEntity("conversation", "chat", FIRST, "{}"), NOW)
        val fields = """{"conversationSyncId":"chat","articleSyncId":"b","title":"附件","originalContent":"正文"}"""
        val first = SyncGenesisProjectionEntity("conversation_article", "edge", FIRST, fields)
        val next = first.copy(generation = NEXT)
        reader.syncInboxDao().upsertTombstone(SyncTombstoneEntity(
            syncSpaceId = SPACE, entityType = first.entityType, entitySyncId = first.entitySyncId,
            entityGeneration = FIRST, versionToken = SyncVersionToken.operation("writer", LANE, FIRST), updatedAt = NOW,
        ))
        for (row in listOf(first, next)) store.writeRecord(bundle, LANE, record(row))
        assertNull(installer.validateEntities(manifest))
        installation().start(reader, store, SyncCoverageVector())
        val phase = SyncSnapshotReaderBatches.Phase(manifest, "entity:conversation_article")
        installer.batches.crossDatabase(phase, sequenceOf(record(first))) {
            assertTrue(owner.materializePagedEntity(page(first)))
        }
        assertTrue(receiptStates(first).isEmpty())
        assertEquals(record(first).key, installer.batches.progress(phase)?.cursor)
        assertTrue(owner.materializePagedEntity(page(next)))
        assertEquals(listOf(true), receiptStates(next))
        assertEquals("SNAPSHOT_INSTALL_STARTED", installer.validateEntities(manifest)?.reason)

        // 只移除旧代删除证据，后继回执和游标本身不足以解释旧回执的缺失。
        reader.openHelper.writableDatabase.execSQL(
            "DELETE FROM sync_tombstone WHERE syncSpaceId=? AND entityType=? AND entitySyncId=?",
            arrayOf(SPACE, first.entityType, first.entitySyncId),
        )
        requireRecovery()
    }

    /** 正式根和跨库进度通过生产代码写入；仅验证恢复预检，不模拟发布或验签结果。 */
    private inner class Target(val reader: AndroidDatabase, val chat: LlmChatDatabase, val store: SyncPagedSnapshotStore) {
        /** 测试只比较该代次回执的条数及物化标记，不用生产 DAO 为断言读回所有签名正文。 */
        fun receiptStates(entity: SyncGenesisProjectionEntity): List<Boolean> {
            val query = """SELECT materialized FROM llm_sync_apply_journal
                WHERE syncSpaceId=? AND entityType=? AND entitySyncId=? AND entityGeneration=?"""
            val ids = arrayOf(SPACE, entity.entityType, entity.entitySyncId, entity.generation)
            return chat.openHelper.readableDatabase.query(query, ids).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getInt(0) != 0) }
            }
        }

        val owner = LlmDeviceProjection(reader, chat, SyncLocalBlobStore(context)).projection(store)
        private val actors = SyncActorAuthority(reader.syncRuntimeDao(), AndroidSyncRollbackWitnessStore(context),
            setOf(reader.syncOutboxDao(), chat.syncOutboxDao()))
        val installer = SyncPagedSnapshotInstaller(reader, store, SyncRuntimeCoordinator(reader, actors)).apply {
            extensions = setOf(owner)
            batches = SyncSnapshotReaderBatches(this@Target.reader)
        }

        /** 本机新代缺乏精确提交证明时，必须回到显式恢复流程。 */
        suspend fun requireRecovery() {
            val failure = runCatching { installer.validateEntities(manifest) }.exceptionOrNull()
            assertTrue(failure.toString(), failure is SyncLocalRecoverySnapshotRequiredException)
        }
    }

    /** 每次使用独立目标库和唯一 bundle，释放真实分页存储的私有捕获。 */
    private fun fixture(test: suspend Target.() -> Unit) = runBlocking(Dispatchers.IO) {
        val reader = Room.inMemoryDatabaseBuilder(app, AndroidDatabase::class.java).build()
        val chat = Room.inMemoryDatabaseBuilder(app, LlmChatDatabase::class.java).build()
        val store = SyncPagedSnapshotStore(context)
        try {
            store.beginCapture(SyncPagedSnapshotStore.Capture(bundle, SPACE, NOW))
            Target(reader, chat, store).test()
        } finally {
            store.discardCapture(bundle)
            store.database.close()
            reader.close()
            chat.close()
        }
    }

    private val manifest = SyncPagedSnapshotManifest(
        formatVersion = PAGED_SNAPSHOT_FORMAT, snapshotBundleId = bundle, sourceSnapshotBundleId = bundle, syncSpaceId = SPACE,
        snapshotClass = "FULL", genesisBaselineId = "genesis", crossDbCutId = "cut", policyHash = "policy",
        capturedAt = NOW, lanes = listOf(SyncSnapshotLanePages(LANE, "{}", emptyList(), NEXT)), coverage = emptyMap(),
        requiredCoreShardIds = emptyList(), authStabilityCheckpoint = null, coverageCommitment = null, authorDeviceId = "author",
        rootHash = "root", authorSignature = "signature",
    )

    /** 复用正式安装日志与作用域，旧游标不能脱离 STARTED 单独生效。 */
    private fun installation(): SyncSnapshotInstallJournal.Target {
        val value = SyncSnapshotBundleEntity(
            snapshotBundleId = bundle, syncSpaceId = SPACE, snapshotClass = manifest.snapshotClass, schemaVersion = manifest.formatVersion,
            snapshotEpoch = FIRST, crossDbCutId = manifest.crossDbCutId, replicationPolicyHash = manifest.policyHash,
            requiredCoreShardIdsJson = "[]", shardDescriptorsJson = "[]", rootHash = manifest.rootHash,
            createdByDeviceId = manifest.authorDeviceId, createdAt = NOW,
        )
        return SyncSnapshotInstallJournal.Target(value, setOf(LANE), NOW)
    }

    /** 沿用正式 ENTITY 记录键；不同代次必须产生不同的跨库回执。 */
    private fun record(entity: SyncGenesisProjectionEntity): SyncSnapshotRecord {
        val value = buildJsonObject {
            put("entityType", entity.entityType); put("entitySyncId", entity.entitySyncId)
            put("generation", entity.generation); put("fields", Json.parseToJsonElement(entity.fieldsJson))
        }
        return SyncSnapshotRecord("ENTITY", SyncSnapshotRecordCodec.key("ENTITY", value), value)
    }

    private fun page(entity: SyncGenesisProjectionEntity) = SyncPagedProjectionEntity(
        space = SPACE, bundleId = bundle, rootHash = manifest.rootHash, recordKey = record(entity).key, entity = entity, now = NOW,
    )

    private fun mapping(type: String, id: String, local: String) = SyncIdentityMappingEntity(
        syncSpaceId = SPACE, entityType = type, localId = local, syncId = id, generation = FIRST, createdAt = NOW, updatedAt = NOW,
    )

    private companion object {
        /** 目标空间与实体所属域。 */
        const val SPACE = "llm-projection"
        const val LANE = "AI_HISTORY"
        /** 正确与错误的本地账户，用于核对导航归属。 */
        const val ACCOUNT = 1
        const val OTHER_ACCOUNT = 2
        /** 文章、关系代次及设备测试的固定时间。 */
        const val FIRST = 1L
        const val NEXT = 2L
        const val NOW = 1_000L
    }
}

/** 让首装与恢复用例共用正式两库依赖，避免在生产构造函数外分叉组装策略。 */
internal class LlmDeviceProjection(
    private val reader: AndroidDatabase,
    private val chat: LlmChatDatabase,
    private val localFiles: SyncLocalBlobStore,
) {
    private val blobs = SyncBlobStateService(reader)

    /** 组合产品投影与其真实的两库依赖；使用测试专用的正文目录。 */
    fun projection(pages: SyncPagedSnapshotStore): LlmSyncBusinessProjection {
        val rows = LlmCascadeRows(chat)
        val index = LlmProjectionIndex(reader, chat, rows).apply {
            articles = LlmProjectionArticles(reader, AndroidSyncAliasResolver(reader), pages)
        }
        val entities = LlmProjectionEntities(chat, index, LlmSmallFieldUpdate(chat))
        val projection = LlmSyncBusinessProjection(chat, index, entities)
        val payloads = LlmOperationPayloads(reader, chat, localFiles)
        projection.attachments = LlmProjectionAttachments(localFiles, blobs, LlmSnapshotBodies(chat, reader, localFiles))
        projection.identityBackfill = LlmGenesisIdentityBackfill(reader, chat)
        projection.genesis = LlmProjectionGenesis(chat, payloads, projection.attachments).also {
            it.legacy = LlmLegacyGenesisSource(chat, localFiles)
            val converters = LlmGenesisPayloadRows(LlmGenesisChatRows(localFiles), LlmGenesisEvidenceRows(localFiles))
            it.paged = LlmGenesisPayloadSource(chat, SyncSnapshotSqlRows(), converters)
        }
        projection.stableOutbox = LlmStableOutbox(chat, reader)
        projection.pagedOperationMerge = LlmPagedOperationMerge(reader, chat, SyncSnapshotSqlRows()).also {
            it.payloads = payloads
            it.resolver = SyncPagedFieldResolver(pages)
        }
        projection.pagedDeletion = LlmPagedDeletion(chat, reader, pages).also {
            it.rows = rows
            it.blobs = blobs
        }
        return projection
    }
}

/** 真实外键连接助手消息、上下文、证据、引用和标记；未完成的分支用作反例。 */
internal suspend fun insertCitationHistory(dao: LlmChatDao, now: Long) {
    val message = LlmMessageEntity(
        id = "m", conversationId = "c", role = LlmChatRole.ASSISTANT, content = "回答", createdAt = now, updatedAt = now,
    )
    dao.insertMessage(message)
    dao.insertMessage(message.copy(id = "stream", status = LlmMessageStatus.STREAMING))
    val call = LlmToolCallEntity(
        id = "call", conversationId = "c", assistantMessageId = "m", providerCallId = "provider", toolId = "tool",
        apiName = "read", argumentsJson = "{}", status = LlmToolCallStatus.COMPLETE, resultContent = "结果",
        createdAt = now, updatedAt = now,
    )
    dao.insertToolCalls(listOf(call, call.copy(id = "running", status = LlmToolCallStatus.RUNNING)))
    val context = LlmContextRefEntity(
        id = "ctx", conversationId = "c", assistantMessageId = "m", contextId = "source", type = LlmContextType.ARTICLE,
        articleId = "a", contentSnapshot = "原文", promptContentSnapshot = "片段", contentSha256 = "digest",
        priority = 1, includedInPrompt = true, truncatedInPrompt = true, createdAt = now,
    )
    dao.insertContextRefs(listOf(context, context.copy(id = "unstable", assistantMessageId = "stream")))
    dao.insertEvidenceBlocks(listOf(LlmEvidenceBlockEntity(
        id = "block", contextRefId = "ctx", stableLocatorKey = "p", kind = LlmEvidenceBlockKind.PARAGRAPH,
        ordinal = 0, textSnapshot = "证据", normalizedSha256 = "digest", createdAt = now,
        locator = LlmEvidenceLocatorV1(
            sourceKind = LlmEvidenceSourceKind.ARTICLE, articleId = "a", toolCallId = "call", normalizedHash = "digest",
        ),
    )))
    dao.insertCitationRefs(listOf(LlmCitationRefEntity(
        id = "citation", conversationId = "c", assistantMessageId = "m", contextRefId = "ctx",
        evidenceBlockId = "block", targetKind = LlmCitationTargetKind.EVIDENCE_BLOCK,
        protocolId = "q", quoteSnapshot = "摘录", createdAt = now,
    )))
    dao.insertCitationAnnotations(listOf(LlmCitationAnnotationEntity(
        id = "annotation", conversationId = "c", assistantMessageId = "m", canonicalInsertionOffset = 0,
        occurrenceOrdinal = 0, createdAt = now,
    )))
    dao.insertCitationAnnotationRefs(listOf(LlmCitationAnnotationRefEntity("annotation", "citation", 0)))
}
