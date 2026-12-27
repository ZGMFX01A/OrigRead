package me.ash.reader.llm.chat.data

import android.content.ContextWrapper
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.core.*
import me.ash.reader.infrastructure.sync.identity.SyncCanonicalIdentity
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 在真实的 Chat 和 Reader 两个 Room 事务之间注入中断，设备见证与正文目录均隔离。 */
class LlmOutboxCommitDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    @get:Rule val files = TemporaryFolder(app.cacheDir)
    private val context = object : ContextWrapper(app) {
        override fun getNoBackupFilesDir(): File = files.root
        override fun getFilesDir(): File = files.root
    }

    /** 删除尚未入 Reader，重加也须换代。重放更新不能再增加代次，已回收 Outbox 时以 Reader 墓碑为准。 */
    @Test fun offlineReattachAndPostGcReattachUseNextGeneration(): Unit = fixture {
        relation(SyncMutationType.RELATION_SET)
        relation(SyncMutationType.GLOBAL_DELETE)
        relation(SyncMutationType.RELATION_SET)
        relation(SyncMutationType.RELATION_SET)
        relation(SyncMutationType.GLOBAL_DELETE)
        val drafts = pending()
        assertEquals(listOf(0L, 0L, 1L, 1L, 1L), drafts.map { it.entityGeneration })
        assertEquals(1, drafts.map { it.entitySyncId }.distinct().size)
        assertEquals(drafts.size, builder.buildPending(SPACE))
        val last = drafts.last()
        val tombstone = checkNotNull(reader.syncInboxDao().findTombstone(SPACE, last.entityType, last.entitySyncId))
        assertEquals(1L, tombstone.entityGeneration)
        assertEquals(committed(last)?.operationId, tombstone.sourceOperationId)
        chat.syncOutboxDao().deleteBuiltThroughPrefix(
            syncSpaceId = SPACE, lane = last.replicationLaneId, actor = last.actorIncarnationId, prefix = last.sequence,
        )
        assertEquals(0, chat.syncOutboxDao().countBySpace(SPACE))
        relation(SyncMutationType.RELATION_SET)
        assertEquals(2L, pending().single().entityGeneration)
    }

    /** Reader 已提交，Chat 标记失败；即使随后发生所有权转移，恢复也只能确认原 Dot。 */
    @Test fun interruptedBridgeKeepsOriginalGrantAndDetectsChangedDraft(): Unit = fixture {
        relation(SyncMutationType.RELATION_SET)
        val draft = pending().single()
        interruptAfterReader()
        val original = checkNotNull(committed(draft))
        assertEquals(0L, original.authEpoch)
        assertEquals(draft, pending().single())
        transferOwnership()
        changeTitle("conflict")
        try {
            builder.buildPending(SPACE)
            error("不同草稿被误认为已提交")
        } catch (collision: SyncDotCollisionException) {
            // 仅同一 Dot、不同载荷属于预期冲突，不能借换代掩盖数据损坏。
            assertTrue(collision.message.orEmpty().contains("DOT_COLLISION"))
        }
        assertEquals(1, pending().size)
        changeTitle("original")
        assertEquals(1, builder.buildPending(SPACE))
        assertEquals(original, committed(draft))
        assertTrue(pending().isEmpty())
        relation(SyncMutationType.RELATION_SET)
        val next = pending().single()
        builder.buildPending(SPACE)
        assertEquals(1L, committed(next)?.authEpoch)
    }

    /** 重放只补回执，不应恢复后来已解除的实体引用，操作自身对同一正文的保留义务仍存在。 */
    @Test fun committedReplayDoesNotReattachSupersededBlob(): Unit = fixture {
        val article = LlmConversationArticleEntity(
            conversationId = "c", articleId = "a", title = "附件", originalContent = "文章正文", position = 0, createdAt = NOW,
        )
        val mapping = SyncIdentityMappingEntity(
            syncSpaceId = SPACE, entityType = SyncEntityType.ARTICLE.wireName, localId = "a",
            syncId = "sync-article", createdAt = NOW, updatedAt = NOW,
        )
        reader.syncIdentityMappingDao().insert(mapping)
        chat.syncIdentityMappingDao().insert(mapping.copy(
            entityType = SyncEntityType.CONVERSATION.wireName, localId = "c", syncId = "sync-conversation",
        ))
        relation(SyncMutationType.RELATION_SET, article.toSyncPayloadJson(localFiles))
        val row = pending().single()
        interruptAfterReader()
        val operation = checkNotNull(committed(row))
        assertTrue("sync-article" in operation.payloadJson && "sync-conversation" in operation.payloadJson)
        val hash = SyncBlobPayloadCodec.references(operation.payloadJson).single().manifest.hash
        assertEquals(2L, reader.syncBlobDao().countReferences(hash))
        SyncBlobStateService(reader).removeOwnerReferences(
            syncSpaceId = SPACE, lane = row.replicationLaneId, ownerEntityType = row.entityType,
            ownerEntitySyncId = row.entitySyncId, ownerEntityGeneration = row.entityGeneration,
        )
        assertEquals(1, builder.buildPending(SPACE))
        val retained = reader.syncBlobDao().listReferencesForBlob(SPACE, hash).single()
        assertEquals("__operation__", retained.ownerEntityType)
        assertEquals(operation.operationId, retained.ownerEntitySyncId)
    }

    /** 旧包整域分配也必须让父行先于子行，不按字段字典顺序产生 Dot。 */
    @Test fun legacyJoinBuildsChatDependenciesAndAttachments(): Unit = fixture { verifyJoin(paged = false) }

    /** 分页切点后的引用图变动不能替换冻结附件；按原记录键重入不重复分配。 */
    @Test fun pagedJoinKeepsFrozenChatBodiesAndOriginalDots(): Unit = fixture { verifyJoin(paged = true) }

    /** 旧分配器把冻结字段包进 UPSERT.fields，活库引用清空时六种正文均没有外层传输清单。 */
    @Test fun oldWrappedJoinRetainsSignedChatAttachments(): Unit = projectionFixture { projection ->
        populateJoinHistory(chat, NOW)
        val history = projection.prepareGenesis(SPACE, "baseline", NOW)
        SyncBlobStateService(reader).clearMaterializedLaneReferences(SPACE, SyncReplicationLane.AI_HISTORY.wireName)
        val entries = history.map { row ->
            val draft = SyncOutboxDraft(entityType = row.entityType, entitySyncId = row.entitySyncId,
                entityGeneration = row.generation, mutationType = SyncMutationType.UPSERT,
                payloadJson = """{"fields":${row.fieldsJson}}""")
            SyncOutboxAllocator.Entry(SyncReplicationLane.AI_HISTORY, draft)
        }
        val allocator = SyncOutboxAllocator(AndroidSyncRollbackWitnessStore(context))
        val writer = SyncWritableActorContext(localAccountId = 1, syncSpaceId = SPACE, deviceId = actor.deviceId,
            actorIncarnationId = actor.actorIncarnationId, lifecycleState = SyncSpaceLifecycleState.GENESIS_CAPTURING)
        val drafts = chat.withTransaction {
            allocator.allocate(chat.syncOutboxDao(), writer, SyncOutboxAllocator.Batch(entries))
        }
        assertEquals(entries.size, builder.buildPending(SPACE))
        assertEquals(entries.size, SyncOperationSigner(reader, SyncDeviceSigningKeyStore()).signPending(SPACE))
        val retained = mutableListOf<String>()
        for (draft in drafts) {
            val op = checkNotNull(committed(draft))
            assertEquals(SyncOperationCanonicalizer.canonicalJson(draft.payloadJson), op.payloadJson)
            assertTrue(SyncBlobPayloadCodec.references(op.payloadJson).isEmpty())
            val refs = reader.syncBlobDao().listReferencesForOwner(SPACE, op.replicationLaneId, "__operation__", op.operationId, 0L)
            retained += refs.map { it.referenceKind.removePrefix("payload:") }
        }
        assertEquals(listOf("citation_quote", "context_prompt_snapshot", "context_snapshot",
            "conversation_article_original", "evidence_text", "tool_result"), retained.sorted())
    }

    /** feed 的记录键自然排序早于 group。入组必须使父组先获得序号，重入不再分配。 */
    @Test fun pagedLibraryJoinAllocatesGroupBeforeItsFeed(): Unit = fixture {
        val pages = SyncPagedSnapshotStore(context)
        try {
            val allocator = SyncOutboxAllocator(AndroidSyncRollbackWitnessStore(context))
            val join = SyncSpaceJoinBaselineCapture(reader, allocator)
            val entities = listOf(
                SyncGenesisProjectionEntity("feed", "f", 1L, """{"groupSyncId":"g","groupGeneration":1,"name":"源"}"""),
                SyncGenesisProjectionEntity("group", "g", 1L, """{"name":"组"}"""),
            )
            JoinHistory(actor, entities, NOW).paged(SyncPagedGenesisPublication(reader, pages, join), pages)
            val drafts = reader.syncOutboxDao().listPending(SPACE, 10).sortedBy { it.sequence }
            assertEquals(listOf("group", "feed"), drafts.map { it.entityType })
            assertEquals(drafts.first().sequence + 1, drafts.last().sequence)
        } finally {
            pages.database.close()
        }
    }

    /** 由真实 Chat 历史生成入组草稿，经过 Reader 授权建日志、签名及接收端变更类型校验。 */
    private suspend fun Fixture.verifyJoin(paged: Boolean) {
        val pages = SyncPagedSnapshotStore(context)
        try {
            val owner = projection(pages)
            val allocator = SyncOutboxAllocator(AndroidSyncRollbackWitnessStore(context))
            owner.joinOutboxAllocator = allocator
            val join = SyncSpaceJoinBaselineCapture(reader, allocator, setOf(owner))
            populateJoinHistory(chat, NOW)
            val history = owner.prepareGenesis(SPACE, "baseline", NOW)
            val source = JoinHistory(actor, history, NOW)
            if (paged) {
                SyncBlobStateService(reader).clearMaterializedLaneReferences(SPACE, SyncReplicationLane.AI_HISTORY.wireName)
                source.paged(SyncPagedGenesisPublication(reader, pages, join), pages)
            } else source.legacy(join)
            val drafts = pending()
            assertEquals(listOf(
                "conversation", "message", "tool_call", "context_ref", "evidence_block", "citation_ref",
                "citation_annotation", "conversation_article", "citation_annotation_ref",
            ), drafts.sortedBy { it.sequence }.map { it.entityType })
            assertEquals(history.size, builder.buildPending(SPACE))
            assertEquals(history.size, SyncOperationSigner(reader, SyncDeviceSigningKeyStore()).signPending(SPACE))
            val operations = drafts.map { checkNotNull(committed(it)) }
            for (op in operations) {
                val entity = history.single { it.entitySyncId == op.entitySyncId && it.entityType == op.entityType }
                assertEquals(entity.fieldsJson, op.payloadJson)
                assertEquals(entity.generation, op.entityGeneration)
                owner.requireSnapshotOperation(op)
            }
            val kinds = operations.flatMap { SyncBlobPayloadCodec.references(it.payloadJson) }.map { it.referenceKind }
            assertEquals(listOf(
                "citation_quote", "context_prompt_snapshot", "context_snapshot",
                "conversation_article_original", "evidence_text", "tool_result",
            ), kinds.sorted())
        } finally {
            pages.database.close()
        }
    }

    /** 九种正式实体跨格式往返；不稳定消息与工具调用不能漏进历史，分页重放不能覆盖新编辑。 */
    @Test fun stableHistoryRoundTripsAcrossGenesisFormats(): Unit = projectionFixture { projection ->
        val dao = chat.rawChatDao()
        val conversation = populateJoinHistory(chat, NOW)
        val expected = projection.prepareGenesis(SPACE, "baseline", NOW)
        val streamed = mutableListOf<SyncGenesisProjectionEntity>()
        projection.streamGenesis(SyncProjectionGenesisStream(SPACE, "baseline", NOW) { streamed += it })
        assertEquals(listOf(
            "citation_annotation", "citation_annotation_ref", "citation_ref", "context_ref", "conversation",
            "conversation_article", "evidence_block", "message", "tool_call",
        ), expected.map { it.entityType })
        assertEquals(expected, streamed.sortedBy { it.entityType })

        dao.deleteConversation(conversation)
        assertTrue(dao.getMessages("c").isEmpty())
        val pages = streamed.map { entity ->
            SyncPagedProjectionEntity(
                space = SPACE, bundleId = "bundle", rootHash = "root", recordKey = entity.entitySyncId, entity = entity, now = NOW,
            )
        }
        for (page in pages) assertTrue(projection.materializePagedEntity(page))
        assertEquals("文章正文", dao.getConversationArticles("c").single().originalContent)
        assertEquals("a", dao.getEvidenceBlockById("block")?.locator?.articleId)
        assertEquals("摘录", dao.getCitationRefById("citation")?.quoteSnapshot)
        assertEquals(expected, projection.prepareGenesis(SPACE, "restored", NOW))

        val edited = checkNotNull(dao.getMessageById("m")).copy(content = "新编辑")
        dao.updateMessage(edited)
        assertTrue(projection.materializePagedEntity(pages.single { it.entity.entityType == "message" }))
        assertEquals(edited, dao.getMessageById("m"))
    }

    /** 本地已解除附件但尚未桥接 Reader，同代操作及两种快照都不能把它重新挂回。 */
    @Test fun unbridgedDeleteBlocksDelayedRelationAndBothSnapshotFormats(): Unit = projectionFixture { projection ->
        val old = createArticleHistory()
        detachArticle()
        assertEquals(SyncMutationType.GLOBAL_DELETE.name, pending().single().mutationType)
        assertNull(reader.syncInboxDao().findTombstone(SPACE, old.entityType, old.entitySyncId))
        projection.apply(old)
        assertTrue(chat.rawChatDao().getConversationArticles("c").isEmpty())
        val entity = SyncGenesisProjectionEntity(
            entityType = old.entityType, entitySyncId = old.entitySyncId,
            generation = old.entityGeneration, fieldsJson = old.payloadJson,
        )
        assertTrue(projection.materializeSnapshotEntity(SPACE, entity, NOW))
        assertTrue(chat.rawChatDao().getConversationArticles("c").isEmpty())
        assertTrue(projection.materializePagedEntity(SyncPagedProjectionEntity(
            space = SPACE, bundleId = "bundle", rootHash = "root", recordKey = old.entitySyncId, entity = entity, now = NOW,
        )))
        assertTrue(chat.rawChatDao().getConversationArticles("c").isEmpty())
    }

    /** 远端删除先到，稍后才建成的本地旧代操作不能再替已删业务行持有正文。 */
    @Test fun firstBridgeAfterRemoteDeletionOnlyRetainsOperationBytes(): Unit = projectionFixture { projection ->
        val old = createArticleHistory()
        attachArticle("尚未生成日志的正文")
        val draft = pending().single()
        val deletion = signedRemoteDeletion(old)
        reader.withTransaction { projection.apply(deletion) }
        assertTrue(chat.rawChatDao().getConversationArticles("c").isEmpty())
        assertEquals(1, builder.buildPending(SPACE))
        val operation = checkNotNull(committed(draft))
        val hash = SyncBlobPayloadCodec.references(operation.payloadJson).single().manifest.hash
        val ref = reader.syncBlobDao().listReferencesForBlob(SPACE, hash).single()
        assertEquals("__operation__", ref.ownerEntityType)
        assertEquals(operation.operationId, ref.ownerEntitySyncId)
        attachArticle("重加后的正文")
        val current = pending().single()
        assertEquals(1L, current.entityGeneration)
        assertEquals(1, builder.buildPending(SPACE))
        val replacement = checkNotNull(committed(current))
        val fresh = SyncBlobPayloadCodec.references(replacement.payloadJson).single().manifest.hash
        val owners = reader.syncBlobDao().listReferencesForBlob(SPACE, fresh)
        assertEquals(setOf("__operation__", current.entityType), owners.map { it.ownerEntityType }.toSet())
    }

    /** Chat 先提交真实远端删除。Reader 回滚后，本机重加要依据签名回执换代，重放只能补旧墓碑。 */
    @Test fun committedRemoteDeleteSurvivesReaderRollbackAndLocalReattach(): Unit = projectionFixture { projection ->
        val old = createArticleHistory()
        val deletion = signedRemoteDeletion(old)
        try {
            reader.withTransaction<Unit> {
                projection.apply(deletion)
                throw ReaderInterruption()
            }
            error("未观察到 Reader 事务中断")
        } catch (_: ReaderInterruption) {
            // 只接受 Chat 已完成后主动抛出的异常，不掩盖投影或事务失败。
            assertNull(reader.syncInboxDao().findTombstone(SPACE, old.entityType, old.entitySyncId))
        }
        val receipt = checkNotNull(chat.syncApplyJournalDao().find(deletion.operationId))
        assertEquals(SyncOperationWireCodec.encode(SyncOperationWireCodec.toWire(deletion)), receipt.operationJson)
        assertTrue(chat.rawChatDao().getConversationArticles("c").isEmpty())
        projection.apply(old)
        assertTrue(chat.rawChatDao().getConversationArticles("c").isEmpty())
        attachArticle("新正文")
        val current = pending().single()
        assertEquals(old.entitySyncId, current.entitySyncId)
        assertEquals(1L, current.entityGeneration)
        reader.withTransaction { projection.apply(deletion) }
        assertEquals(0L, reader.syncInboxDao().findTombstone(SPACE, old.entityType, old.entitySyncId)?.entityGeneration)
        assertEquals("新正文", chat.rawChatDao().getConversationArticles("c").single().originalContent)
    }

    /** 旧版本标为 BUILT 的删除可能没有 Reader 墓碑，稳定回收必须先保存最后一份删除事实。 */
    @Test fun stableGcPreservesLegacyBuiltDeletionWithoutReaderTombstone(): Unit = projectionFixture { projection ->
        val old = createArticleHistory()
        detachArticle()
        val deletion = pending().single()
        assertEquals(1, chat.syncOutboxDao().markBuilt(deletion.outboxId, NOW))
        assertNull(reader.syncInboxDao().findTombstone(SPACE, old.entityType, old.entitySyncId))
        val coverage = mapOf(deletion.replicationLaneId to mapOf(deletion.actorIncarnationId to deletion.sequence))
        projection.compactStableCoverage(SPACE, coverage)
        assertEquals(0, chat.syncOutboxDao().countBySpace(SPACE))
        val marker = checkNotNull(reader.syncInboxDao().findTombstone(SPACE, old.entityType, old.entitySyncId))
        assertEquals(old.entityGeneration, marker.entityGeneration)
        assertEquals(SyncVersionToken.operation(deletion.actorIncarnationId, deletion.replicationLaneId, deletion.sequence), marker.versionToken)
        attachArticle("新正文")
        val current = pending().single()
        assertEquals(old.entitySyncId, current.entitySyncId)
        assertEquals(1L, current.entityGeneration)
    }

    /** 同一快照先写入重建关系，再处理旧代删除；本机独有的新代仍必须触发恢复。 */
    @Test fun priorDeletionCannotRemoveReattachedArticle(): Unit = projectionFixture { projection ->
        val older = createArticleHistory()
        val body = """{"conversationSyncId":"sync-conversation","articleSyncId":"sync-article","title":"重加","originalContent":"新正文"}"""
        val revived = SyncGenesisProjectionEntity(
            entityType = older.entityType, entitySyncId = older.entitySyncId, generation = 1L, fieldsJson = body,
        )
        assertTrue(projection.materializeSnapshotEntity(SPACE, revived, NOW))
        val deletion = SyncProjectionDeletion(
            space = SPACE, type = older.entityType, id = older.entitySyncId, generation = 0L, liveGeneration = 1L,
        )
        try {
            projection.validateSnapshotTombstone(deletion.copy(liveGeneration = null))
            error("快照不能仅凭旧墓碑覆盖本机独有的新代")
        } catch (required: SyncLocalRecoverySnapshotRequiredException) {
            // 必须明确要求本机先恢复，不能将新代误删。
            assertTrue(required.message.orEmpty().contains("LOCAL_RECOVERY_REQUIRED"))
        }
        // 旧更新先于它的旧代删除到达，不能因尚无墓碑进入永久延后。
        projection.apply(older)
        val token = SyncVersionToken.operation(actor.actorIncarnationId, older.replicationLaneId, 2L)
        assertTrue(projection.materializeSnapshotTombstone(deletion, token, NOW))
        assertTrue(projection.materializeSnapshotTombstone(deletion, token, NOW))
        val tombstone = reader.syncInboxDao().findTombstone(SPACE, deletion.type, deletion.id)
        assertEquals(0L, tombstone?.entityGeneration)
        val current = chat.rawChatDao().getConversationArticles("c").single()
        assertEquals("新正文", current.originalContent)
        val refs = reader.syncBlobDao().listReferencesForLane(SPACE, older.replicationLaneId)
        assertEquals("__operation__", refs.single().ownerEntityType)
        // 使用同一份真实映射做阳性对照，防止关系主键无法定位导致旧代保护测试假绿。
        val currentDelete = deletion.copy(generation = revived.generation, liveGeneration = null)
        val nextToken = SyncVersionToken.operation(actor.actorIncarnationId, older.replicationLaneId, 3L)
        assertTrue(projection.materializeSnapshotTombstone(currentDelete, nextToken, NOW))
        assertTrue(chat.rawChatDao().getConversationArticles("c").isEmpty())
    }

    /** 用本次测试数据库内的触发器模拟进程在两个提交之间退出。 */
    private suspend fun Fixture.interruptAfterReader() {
        val sql = chat.openHelper.writableDatabase
        sql.execSQL("""CREATE TRIGGER interrupt_mark BEFORE UPDATE OF status ON sync_outbox
            BEGIN SELECT RAISE(ABORT,'interrupt_mark'); END""")
        try {
            builder.buildPending(SPACE)
            error("未观察到 Chat 回执失败")
        } catch (error: SQLiteConstraintException) {
            // 不把其他约束错误当作预期的中断。
            if ("interrupt_mark" !in error.message.orEmpty()) throw error
        } finally {
            sql.execSQL("DROP TRIGGER interrupt_mark")
        }
    }

    /** 只在 Chat 提交成功后打断 Reader 的外层事务。 */
    private class ReaderInterruption : RuntimeException()

    /** 每次投影使用独立的持久清理计划库，失败时也释放连接。 */
    private fun projectionFixture(test: suspend Fixture.(LlmSyncBusinessProjection) -> Unit) = fixture {
        val pages = SyncPagedSnapshotStore(context)
        try {
            this.test(projection(pages))
        } finally {
            pages.database.close()
        }
    }

    /** 两端写者共享安装身份和见证，但各自持有不同连接。 */
    private fun fixture(test: suspend Fixture.() -> Unit) = runBlocking(Dispatchers.IO) {
        val reader = Room.inMemoryDatabaseBuilder(app, AndroidDatabase::class.java).build()
        val chat = Room.inMemoryDatabaseBuilder(app, LlmChatDatabase::class.java).build()
        try {
            val witness = AndroidSyncRollbackWitnessStore(context)
            val actors = SyncActorAuthority(reader.syncRuntimeDao(), witness, setOf(reader.syncOutboxDao(), chat.syncOutboxDao()))
            val actor = reader.withTransaction { actors.resolve(SPACE, NOW) }
            val fixture = Fixture(reader, chat, actor)
            fixture.initialize(witness)
            fixture.test()
        } finally {
            chat.close()
            reader.close()
        }
    }

    /** 只构造实际依赖；权限、草稿、日志和墓碑均由产品实现写入。 */
    private inner class Fixture(
        val reader: AndroidDatabase,
        val chat: LlmChatDatabase,
        val actor: SyncActorIncarnationEntity,
    ) {
        private val keys = SyncDeviceSigningKeyStore()
        private val blobs = SyncBlobStateService(reader)
        private val ledger = SyncOperationAuthority(reader, SyncValidatedAuthObjects(), keys)
        private lateinit var journal: LlmOutboxJournal
        private lateinit var root: SyncAuthProtocolObject
        val localFiles = SyncLocalBlobStore(context)
        val builder = LlmOperationBuilder(
            chat, ReaderOperationBuilder(reader, blobs, ledger),
            LlmOperationPayloads(reader, chat, localFiles),
        )

        /** 使用真实根证书初始化本机作者。 */
        suspend fun initialize(witness: AndroidSyncRollbackWitnessStore) {
            journal = LlmOutboxJournal(chat, reader, SyncOutboxAllocator(witness))
            val owner = actor.deviceId
            root = append(SyncAuthProtocolObject(
                authObjectId = "pending", syncSpaceId = SPACE, authEpoch = 0L, objectType = SyncAuthObjectType.SPACE_ROOT,
                authorDeviceId = owner, ownerDeviceId = owner, payloadHash = "pending",
                payloadJson = buildJsonObject { put("ownerPublicKeySpkiBase64", keys.publicKeySpkiBase64(owner)) }.toString(),
                signingDigest = "pending", authorSignature = "pending",
            ))
        }

        /** 预检、合并、正文和删除均复用实际的产品依赖。 */
        fun projection(pages: SyncPagedSnapshotStore): LlmSyncBusinessProjection =
            LlmDeviceProjection(reader, chat, localFiles).projection(pages).also { it.operationBuilder = builder }

        /** 走真实附件生成、Reader 建日志与签名，保留旧代的业务引用及历史引用。 */
        suspend fun createArticleHistory(): SyncOperationEntity {
            chat.rawChatDao().insertConversation(LlmConversationEntity(
                id = "c", title = "对话", providerId = null, model = null, createdAt = NOW, updatedAt = NOW,
            ))
            val mapping = SyncIdentityMappingEntity(
                syncSpaceId = SPACE, entityType = SyncEntityType.ARTICLE.wireName, localId = "a",
                syncId = "sync-article", createdAt = NOW, updatedAt = NOW,
            )
            reader.syncIdentityMappingDao().insert(mapping)
            chat.syncIdentityMappingDao().insert(mapping.copy(
                entityType = SyncEntityType.CONVERSATION.wireName, localId = "c", syncId = "sync-conversation",
            ))
            attachArticle("旧正文")
            val draft = pending().single()
            builder.buildPending(SPACE)
            SyncOperationSigner(reader, keys).signPending(SPACE)
            return checkNotNull(committed(draft))
        }

        /** 关系与正文对应的草稿和真实业务行必须在同一 Chat 事务内落盘。 */
        suspend fun attachArticle(body: String) {
            val article = LlmConversationArticleEntity(
                conversationId = "c", articleId = "a", title = "附件", originalContent = body, position = 0, createdAt = NOW,
            )
            relation(SyncMutationType.RELATION_SET, article.toSyncPayloadJson(localFiles)) {
                chat.rawChatDao().insertConversationArticles(listOf(article))
            }
        }

        /** 先证明待删除的业务行确实存在，避免用空表验证防复活。 */
        suspend fun detachArticle() {
            assertEquals("a", chat.rawChatDao().getConversationArticles("c").single().articleId)
            relation(SyncMutationType.GLOBAL_DELETE) { chat.rawChatDao().deleteConversationArticle("c", "a") }
            assertTrue(chat.rawChatDao().getConversationArticles("c").isEmpty())
        }

        /** 给另一台设备签发成员授权，以独立 Dot 删除同代关系，使用正式协议重算摘要并验签。 */
        suspend fun signedRemoteDeletion(old: SyncOperationEntity): SyncOperationEntity {
            val device = "remote-chat-device"
            val writer = "remote-chat-actor"
            val publicKey = keys.publicKeySpkiBase64(device)
            val grant = append(root.copy(
                objectType = SyncAuthObjectType.MEMBER_GRANT, targetDeviceId = device, authSequence = 1L,
                payloadJson = buildJsonObject { put("publicKeySpkiBase64", publicKey) }.toString(),
            ))
            val payload = """{"deleted":true}"""
            val deletion = old.copy(
                operationId = SyncOperationCanonicalizer.operationId(SPACE, SyncOperationDot(writer, old.replicationLaneId, 1L)),
                actorIncarnationId = writer, authorDeviceId = device, sequence = 1L, authGrantId = grant.authObjectId,
                operationType = SyncMutationType.GLOBAL_DELETE.name, payloadJson = payload,
                payloadHash = SyncOperationCanonicalizer.sha256Hex(payload),
            )
            val signed = SyncOperationWireCodec.toWire(deletion.copy(
                signingDigest = SyncOperationCanonicalizer.signingDigest(deletion),
                authorSignature = keys.signBase64(device, SyncOperationCanonicalizer.signingMaterial(deletion).toByteArray()),
            ))
            assertTrue(SyncOperationWireCodec.verify(signed, publicKey, keys))
            return SyncOperationWireCodec.fromWire(signed)
        }

        /** 先授予新设备成员资格，再关闭原世代，原作者仍可在新世代生成操作。 */
        suspend fun transferOwnership() {
            val target = "next-owner"
            val member = append(root.copy(
                objectType = SyncAuthObjectType.MEMBER_GRANT, targetDeviceId = target, authSequence = 1L,
                payloadJson = buildJsonObject { put("publicKeySpkiBase64", keys.publicKeySpkiBase64(target)) }.toString(),
            ))
            append(member.copy(
                objectType = SyncAuthObjectType.OWNER_TRANSFER, authEpoch = 1L, authSequence = 0L,
                previousEpochFinalAcceptedPrefixByActorLane = mapOf("AI_HISTORY" to mapOf(actor.actorIncarnationId to 1L)),
            ))
        }

        /** 存入本机签名的完整 AUTH 对象，不依赖内存成员缓存。 */
        private suspend fun append(value: SyncAuthProtocolObject): SyncAuthProtocolObject {
            val signed = SyncAuthWireCodec.sign(value, keys)
            reader.syncAuthLedgerDao().upsertAll(listOf(SyncAuthLedgerEntity(
                authObjectId = signed.authObjectId, syncSpaceId = SPACE, authEpoch = signed.authEpoch,
                authObjectJson = SyncAuthWireCodec.encode(signed), updatedAt = NOW,
            )))
            return signed
        }

        /** 同一关系反复附加或删除，经过正式 Chat 写入和序号分配。 */
        suspend fun relation(
            mutation: SyncMutationType,
            payload: String = """{"title":"original"}""",
            mutate: suspend () -> Unit = {},
        ) {
            val writer = SyncWritableActorContext(
                localAccountId = 1, syncSpaceId = SPACE, deviceId = actor.deviceId,
                actorIncarnationId = actor.actorIncarnationId, lifecycleState = SyncSpaceLifecycleState.ACTIVE,
            )
            val type = SyncEntityType.CONVERSATION_ARTICLE
            val localId = SyncCanonicalIdentity.relationLocalId(type, "c", "a")
            val draft = LlmSyncMutationDraft(
                entityType = type, localId = localId, mutationType = mutation,
                payloadJson = if (mutation == SyncMutationType.GLOBAL_DELETE) syncDeletePayloadJson(localId) else payload,
            )
            journal.commit(writer, listOf(draft), mutate)
        }

        suspend fun pending() = chat.syncOutboxDao().listPending(SPACE, 10)
        suspend fun committed(draft: SyncOutboxEntity) = reader.syncOperationDao().findByDot(
            draft.actorIncarnationId, draft.replicationLaneId, draft.sequence,
        )

        /** 注入同 Dot 的不同原始内容，避免只验证是否存在。 */
        fun changeTitle(title: String) {
            val payload = buildJsonObject { put("title", title) }.toString()
            chat.openHelper.writableDatabase.execSQL("UPDATE sync_outbox SET payloadJson=? WHERE status='PENDING_BUILD'", arrayOf(payload))
        }
    }

    private companion object {
        /** 测试专用空间，所有数据库仅存在于该用例内存。 */
        const val SPACE = "chat-recovery"
        /** 生成初始 actor 和账本的固定时钟。 */
        const val NOW = 1_000L
    }
}

/** 以正常业务表构造九类实体，保留同一套字段和正文作为最终操作的比对基线。 */
private suspend fun populateJoinHistory(chat: LlmChatDatabase, now: Long): LlmConversationEntity {
    val dao = chat.rawChatDao()
    val conversation = LlmConversationEntity(
        id = "c", title = "对话", providerId = null, model = null, createdAt = now, updatedAt = now,
    )
    dao.insertConversation(conversation)
    dao.insertConversationArticles(listOf(LlmConversationArticleEntity(
        conversationId = "c", articleId = "a", title = "附件", originalContent = "文章正文", position = 0, createdAt = now,
    )))
    insertCitationHistory(dao, now)
    return conversation
}

/** 两种发布入口分别消费整域胜者和按键存放的实体；均使用相同的已授权作者。 */
private class JoinHistory(
    private val actor: SyncActorIncarnationEntity,
    private val history: List<SyncGenesisProjectionEntity>,
    private val now: Long,
) {
    private val space = actor.syncSpaceId
    private val lane = SyncReplicationLane.entries.single {
        it.wireName == SyncSnapshotRecordLane.entityLane(history.first().entityType)
    }
    private val cut = SyncGenesisCut(
        syncSpaceId = space, genesisSessionId = "join-${actor.actorIncarnationId}", genesisBaselineId = "baseline",
        crossDbCutId = "cut", capturedAt = now, laneFrontiers = emptyMap(),
    )

    /** 用旧包字段编码器还原胜者，重复捕获同一入组会话。 */
    suspend fun legacy(join: SyncSpaceJoinBaselineCapture) {
        val context = SyncWritableActorContext(
            localAccountId = 1, syncSpaceId = space, deviceId = actor.deviceId,
            actorIncarnationId = actor.actorIncarnationId, lifecycleState = SyncSpaceLifecycleState.GENESIS_CAPTURING,
        )
        val fields = LegacySnapshotFields(cut, emptyList(), emptyList())
        val winners = fields.projection(lane.wireName, history.map(::LegacyEntity))
        val input = SyncSpaceJoinBaselineCapture.JoinBaselineLane(
            context = context, lane = lane, baselineId = cut.genesisSessionId, winners = winners,
        )
        join.capture(input)
        join.capture(input)
    }

    /** 真实索引按记录键而非插入顺序读取，第二遍调用验证原始断点。 */
    suspend fun paged(publication: SyncPagedGenesisPublication, pages: SyncPagedSnapshotStore) {
        val bundle = cut.genesisSessionId
        pages.beginCapture(SyncPagedSnapshotStore.Capture(bundle, space, now))
        try {
            for (row in history) {
                val value = LegacyEntity(row).record()
                val record = SyncSnapshotRecord("ENTITY", SyncSnapshotRecordCodec.key("ENTITY", value), value)
                pages.writeRecord(bundle, lane.wireName, record)
            }
            val session = SyncGenesisSessionEntity(
                genesisSessionId = bundle, syncSpaceId = space, genesisBaselineId = cut.genesisBaselineId,
                state = SyncGenesisStage.CUT_CAPTURED.name, createdAt = now, updatedAt = now,
            )
            val manifest = SyncPagedSnapshotManifest(
                formatVersion = PAGED_SNAPSHOT_FORMAT, snapshotBundleId = bundle, sourceSnapshotBundleId = bundle,
                syncSpaceId = space, snapshotClass = "WORKING", genesisBaselineId = cut.genesisBaselineId,
                crossDbCutId = cut.crossDbCutId, policyHash = "policy", capturedAt = now,
                lanes = listOf(SyncSnapshotLanePages(lane.wireName, "{}", emptyList(), history.size.toLong())),
                coverage = emptyMap(), requiredCoreShardIds = emptyList(), authStabilityCheckpoint = null,
                coverageCommitment = null, authorDeviceId = actor.deviceId, rootHash = "root", authorSignature = "signature",
            )
            val options = SyncPagedGenesisPublication.Options(accountId = 1, session = session, cut = cut, manifest = manifest)
            publication.captureJoin(options)
            publication.captureJoin(options)
        } finally {
            pages.discardCapture(bundle)
        }
    }
}
