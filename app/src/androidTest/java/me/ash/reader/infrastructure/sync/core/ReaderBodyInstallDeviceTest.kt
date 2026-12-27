package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonPrimitive
import me.ash.reader.domain.model.account.Account
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.domain.model.article.Article
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.model.group.Group
import me.ash.reader.infrastructure.android.AndroidApp
import me.ash.reader.infrastructure.android.MainActivity
import me.ash.reader.infrastructure.content.FullContentException
import me.ash.reader.infrastructure.content.FullContentFailureReason
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.rss.ReaderCacheMissException
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 独占空白 AVD：真实签名的后写正文 B 应胜过早期 ENTITY 中的 A，并覆盖已有阅读缓存。 */
class ReaderBodyInstallDeviceTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AndroidApp
    private val graph by lazy { EntryPointAccessors.fromApplication(app, ReaderBodyTestGraph::class.java) }
    private val db get() = AndroidDatabase.getInstance(app)
    private val texts = listOf("较早的正文", "后写入的正文").sortedBy { hash(it) }
    private val original = texts.first()
    private val current = texts.last()
    private val delayed = "网络恢复后才到达的正文"

    /** 用同一条文章的两个真实本机操作形成因果顺序；重放败者后再装入含历史引用的快照。 */
    @Test fun attachmentUsesTheInstalledFieldWinner() {
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.IO) {
                app.accountService.currentAccountFlow.first { it != null }
                // 默认账户首次拉取发行订阅可能跨过 Genesis 切点，形成只由快照覆盖的前缀。
                // 独立的空白本地账户从第一条真实签名正文操作开始，证明不依赖外部 RSS 的到达时间。
                val created = app.accountService.addAccount(Account(name = "正文安装验证", type = AccountType.Local))
                val account = checkNotNull(created.id)
                assertEquals(account, app.accountService.getCurrentAccountId())
                check(db.syncRuntimeDao().findBinding(account) == null) { "需要未绑定的隔离账户" }
                val article = seed(account)
                val offline = article.copy(id = "reader-offline-item", title = "离线正文", link = "https://example.org/offline")
                db.articleDao().insert(offline)
                val space = activateAfterConfigurationRepair(article)
                val mapping = checkNotNull(db.syncIdentityMappingDao().findByLocalId(space, "article", article.id))
                val other = checkNotNull(db.syncIdentityMappingDao().findByLocalId(space, "article", offline.id))
                for (text in texts) {
                    graph.readerCache().writeContentToCache(text, article)
                    graph.readerCache().writeContentToCache(if (text == original) original else delayed, offline)
                    if (text == original) sealWithGenesis(space) else {
                        graph.capture().buildPending(space)
                        graph.signing().signPending(space)
                    }
                }
                certifyOperations(space, setOf(mapping.syncId, other.syncId))
                replayMixedJoin(mapping, article)
                replayLoser(mapping)
                replayAlias(mapping, article)
                val manifest = historicalSnapshot(mapping)
                graph.files().write(original, article)
                // 同一份真实快照同时覆盖本地命中与离线缺件；新字节移走后仅保留旧 A 缓存。
                graph.files().write(original, offline)
                assertTrue(graph.localBlobs().remove(hash(delayed)))
                val result = graph.installer().install(SyncPagedSnapshotInstaller.Options(account, manifest, System.currentTimeMillis()))
                assertEquals(manifest.snapshotBundleId, result.snapshotBundleId)
                assertEquals(current, graph.files().read(article))
                graph.files().delete(article.id, account)
                assertEquals(current, graph.readerCache().readFullContent(article).getOrThrow())
                verifyOfflineRecovery(space, offline)
            }
        }
    }

    /** 旧订阅在首次冻结后被拒绝。用户修正 URL 后须重取共同切点，不能混用旧页或旧前缀。 */
    private suspend fun activateAfterConfigurationRepair(article: Article): String {
        val feed = checkNotNull(db.feedDao().queryById(article.feedId))
        val blocked = feed.copy(url = feed.url + "?token=" + java.util.UUID.randomUUID())
        db.feedDao().update(blocked)
        val failure = runCatching { app.syncManager.activateGenesis() }.exceptionOrNull()
        assertTrue(failure.toString(), failure is SyncConfigExportFailure)
        val binding = checkNotNull(db.syncRuntimeDao().findBinding(article.accountId))
        val session = checkNotNull(db.syncGenesisDao().findSession(checkNotNull(binding.genesisSessionId)))
        val oldCut = checkNotNull(session.crossDbCutId)
        assertTrue(!SyncRawSnapshotFreeze.complete(db, oldCut))
        assertEquals(blocked.url, db.feedDao().queryById(feed.id)?.url)
        db.feedDao().update(feed)
        val result = app.syncManager.activateGenesis()
        assertEquals(session.genesisSessionId, result.genesisSessionId)
        assertTrue(result.crossDbCutId != oldCut)
        return result.syncSpaceId
    }

    /** 模拟准备期间尚未构建的两次正文修改，切点必须写出可独立验签的真实来源。 */
    private suspend fun sealWithGenesis(space: String) {
        val first = db.syncGenesisDao().listPublishedBaselines(space).single()
        val pending = db.syncOutboxDao().listPending(space, texts.size)
        assertEquals(texts.size, pending.size)
        val cut = app.syncManager.activateGenesis()
        assertEquals(space, cut.syncSpaceId)
        // AUTH 没有字段候选可补救，两次捕获的基线必须直接出现在该域的真实 GENESIS 索引。
        val auth = graph.pages().records(SyncPagedSnapshotStore.RecordFilter(cut.snapshotBundleId, "AUTH", "GENESIS"))
        assertEquals(setOf(first, cut.genesisBaselineId), auth.map { it.value.getValue("genesisBaselineId").jsonPrimitive.content }.toSet())
        for (draft in pending) {
            val op = checkNotNull(db.syncOperationDao().findByDot(
                draft.actorIncarnationId, draft.replicationLaneId, draft.sequence,
            ))
            assertEquals("SIGNED", op.buildStatus)
            assertTrue(graph.signing().verify(graph.signing().publicKeySpkiBase64(op.authorDeviceId), op))
        }
    }

    /** 分页已提交而连接中断：快照不能消费 A，阅读页等待 B；校验文件补回后走正式全拥有者投影。 */
    private suspend fun verifyOfflineRecovery(space: String, article: Article) {
        val reference = SyncBlobPayloadCodec.articleFullContentReference(delayed)
        val hash = reference.manifest.hash
        val dao = db.syncBlobDao()
        assertEquals("BLOB_MISSING", dao.findManifest(hash)?.availabilityState)
        assertTrue(dao.hasArticleProjection(space, hash))
        assertEquals(original, graph.files().read(article))
        val snapshot = graph.readerCache().readFullContentForAccount(article.accountId, article.id)
        assertTrue(snapshot.exceptionOrNull() is ReaderCacheMissException)
        val error = graph.readerCache().readOrFetchFullContentForReading(article).exceptionOrNull()
        assertEquals(FullContentFailureReason.SYNC_PENDING, (error as FullContentException).reason)
        assertEquals(original, graph.files().read(article))
        graph.localBlobs().putUtf8Text(reference, delayed)
        graph.blobs().markReadyVerified(hash, reference.manifest.totalBytes)
        assertTrue(dao.hasArticleProjection(space, hash))
        val binding = checkNotNull(db.syncRuntimeDao().findBinding(article.accountId))
        assertTrue(graph.articleProjection().publish(binding, reference.manifest, System.currentTimeMillis()))
        assertFalse(dao.hasArticleProjection(space, hash))
        assertEquals(delayed, graph.readerCache().readFullContent(article).getOrThrow())
        assertEquals(delayed, graph.readerCache().readFullContentForAccount(article.accountId, article.id).getOrThrow())
    }

    /** 不抓取外部 RSS；创建实际可被 Genesis 捕获的本机业务行。 */
    private suspend fun seed(account: Int): Article {
        val group = Group("reader-body-group", "正文验证", account)
        val feed = Feed(id = "reader-body-feed", name = "正文验证", url = "https://example.org/feed",
            groupId = group.id, accountId = account)
        val article = Article(id = "reader-body-item", date = Date(), title = "正文", rawDescription = "摘要",
            shortDescription = "摘要", link = "https://example.org/item", feedId = feed.id, accountId = account)
        db.groupDao().insert(group)
        db.feedDao().insert(feed)
        db.articleDao().insert(article)
        return article
    }

    /** 正文不能临时授权；由真实 OWNER 签发稳定证明，逐条核验目标字段的签名操作均被覆盖。 */
    private suspend fun certifyOperations(space: String, ids: Set<String>) {
        val ledger = EntryPointAccessors.fromApplication(app, SyncDeviceTestGraph::class.java).ledger()
        val checkpoint = checkNotNull(ledger.issueStabilityCheckpoint(space))
        assertEquals(checkpoint.authObjectId, ledger.getAuthLedger(space).authStabilityCheckpointId)
        val accepted = kotlinx.serialization.json.Json.parseToJsonElement(checkpoint.payloadJson).jsonObject
            .getValue("acceptedPrefixByActorLane").jsonObject
        val operations = db.syncOperationDao().listAllForRecovery(space)
            .filter { it.entitySyncId in ids && it.operationType == "FIELD_SET" }
        assertEquals(ids.associateWith { texts.size }, operations.groupingBy { it.entitySyncId }.eachCount())
        for (operation in operations) {
            assertEquals("SIGNED", operation.buildStatus)
            val prefix = accepted.getValue(operation.replicationLaneId).jsonObject
                .getValue(operation.actorIncarnationId).jsonPrimitive.content.toLong()
            assertTrue(prefix >= operation.sequence)
        }
    }

    /** 真实签名的入组操作同时创建文章和正文。缺件必须回滚整条操作，补件后仍使用原 Dot。 */
    private suspend fun replayMixedJoin(mapping: SyncIdentityMappingEntity, article: Article) {
        val space = mapping.syncSpaceId
        val content = "入组正文:$space"
        val reference = SyncBlobPayloadCodec.articleFullContentReference(content)
        val feed = checkNotNull(db.syncIdentityMappingDao().findByLocalId(space, "feed", article.feedId))
        val base = db.syncOperationDao().listAllForRecovery(space).first {
            it.entitySyncId == mapping.syncId && it.operationType == "FIELD_SET"
        }
        val operation = mixedOperation(base, feed, reference)
        val id = operation.entitySyncId
        val signer = graph.signing()
        val key = signer.publicKeySpkiBase64(operation.authorDeviceId)
        assertTrue(signer.verify(key, operation))
        val failure = runCatching {
            db.syncProjectionMutex.withLock { db.withTransaction { graph.applier().apply(operation) } }
        }.exceptionOrNull()
        assertTrue(failure.toString(), failure is SyncApplyDeferredException && failure.message == "BLOB_MISSING:${reference.manifest.hash}")
        assertEquals(null, db.syncIdentityMappingDao().findBySyncId(space, "article", id))
        assertTrue(db.syncInboxDao().listFieldCandidates(space).none { it.entitySyncId == id })
        assertTrue(db.syncBlobDao().listReferencesForBlob(space, reference.manifest.hash).isEmpty())
        graph.localBlobs().putUtf8Text(reference, content)
        try {
            db.syncProjectionMutex.withLock {
                db.withTransaction { verifyMixedProjection(operation, article, content) }
            }
            assertTrue(signer.verify(key, operation))
        } finally {
            check(graph.localBlobs().remove(reference.manifest.hash))
        }
    }

    /** 新文章与候选只在用例保存点内可见，避免影响后续快照的真实签名来源。 */
    private suspend fun verifyMixedProjection(op: SyncOperationEntity, seed: Article, content: String) {
        val sql = db.openHelper.writableDatabase
        sql.execSQL("SAVEPOINT mixed_join")
        graph.applier().apply(op)
        val id = checkNotNull(db.syncIdentityMappingDao().findBySyncId(op.syncSpaceId, "article", op.entitySyncId)).localId
        val article = checkNotNull(db.articleDao().queryById(id)).article
        assertEquals(seed.feedId, article.feedId)
        assertEquals("入组文章", article.title)
        assertEquals(content, graph.files().read(article))
        val versions = db.syncInboxDao().listFieldVersions(op.syncSpaceId).filter { it.entitySyncId == op.entitySyncId }
        assertEquals(setOf("feedSyncId", "feedGeneration", "title", SYNC_ARTICLE_FULL_CONTENT_FIELD), versions.map { it.fieldId }.toSet())
        val token = SyncVersionToken.operation(op.actorIncarnationId, op.replicationLaneId, op.sequence)
        assertTrue(versions.all { it.sourceOperationId == op.operationId && it.versionToken == token })
        assertEquals(op.entitySyncId, db.syncBlobDao().listReferencesForBlob(op.syncSpaceId, hash(content)).single().ownerEntitySyncId)
        assertTrue(graph.files().delete(id, article.accountId))
        sql.execSQL("ROLLBACK TO mixed_join")
        sql.execSQL("RELEASE mixed_join")
    }

    /** 按入组发送格式签署完整 fields 和外层 blobRefs；使用独立写者，避免和原操作争用 Dot。 */
    private fun mixedOperation(
        base: SyncOperationEntity,
        feed: SyncIdentityMappingEntity,
        reference: SyncPayloadBlobRefWire,
    ): SyncOperationEntity {
        val payload = buildJsonObject {
            put("fields", buildJsonObject {
                put("feedSyncId", feed.syncId); put("feedGeneration", feed.generation); put("title", "入组文章")
                put(SYNC_ARTICLE_FULL_CONTENT_FIELD, reference.manifest.hash)
            })
            put("blobRefs", buildJsonArray { add(Json.encodeToJsonElement(SyncPayloadBlobRefWire.serializer(), reference)) })
        }
        val raw = SyncOperationCanonicalizer.canonicalValue(payload)
        val actor = java.util.UUID.randomUUID().toString()
        val dot = SyncOperationDot(actor, base.replicationLaneId, base.sequence)
        val op = base.copy(operationId = SyncOperationCanonicalizer.operationId(base.syncSpaceId, dot),
            actorIncarnationId = actor, entitySyncId = "join:$actor", operationType = "UPSERT",
            payloadJson = raw, payloadHash = SyncOperationCanonicalizer.sha256Hex(raw))
        val keys = EntryPointAccessors.fromApplication(app, SyncDeviceTestGraph::class.java).keys()
        return op.copy(signingDigest = SyncOperationCanonicalizer.signingDigest(op),
            authorSignature = keys.signBase64(op.authorDeviceId, SyncOperationCanonicalizer.signingMaterial(op).toByteArray()))
    }

    /** 模拟乱序重放已签名的旧操作，检查引用与缓存仍由当前胜者拥有。 */
    private suspend fun replayLoser(mapping: SyncIdentityMappingEntity) {
        val operations = db.syncOperationDao().listAllForRecovery(mapping.syncSpaceId)
            .filter { it.entitySyncId == mapping.syncId && it.operationType == "FIELD_SET" }
        val previous = operations.single { hash(original) in it.payloadJson }
        assertTrue(operations.any { hash(current) in it.payloadJson })
        db.syncProjectionMutex.withLock { db.withTransaction { graph.applier().apply(previous) } }
        val refs = db.syncBlobDao().listReferencesForOwner(mapping.syncSpaceId, "ARTICLE_STATE", "article",
            mapping.syncId, mapping.generation)
        assertEquals(listOf(hash(current)), refs.map { it.hash })
    }

    /** B 自身只有早期版本，A 已有同一作者的后写版本；两个身份都保留引用，但只有 A 拥有文件。 */
    private suspend fun replayAlias(mapping: SyncIdentityMappingEntity, article: Article) {
        val space = mapping.syncSpaceId
        val alias = "reader-body-alias"
        val operations = db.syncOperationDao().listAllForRecovery(space)
            .filter { it.entitySyncId == mapping.syncId && it.operationType == "FIELD_SET" }
        val earlier = operations.single { hash(original) in it.payloadJson }
        val latest = operations.single { hash(current) in it.payloadJson }
        val edge = SyncAliasEdgePayloadV1("article", mapping.syncId, mapping.generation, alias, mapping.generation)
        // 只验证投影层，回滚临时别名与引用，后续真实签名快照不包含变更身份的测试输入。
        db.syncProjectionMutex.withLock {
            db.withTransaction {
                val sql = db.openHelper.writableDatabase
                sql.execSQL("SAVEPOINT alias_replay")
                AndroidSyncAliasResolver(db).applyEdge(space, edge)
                graph.applier().apply(earlier.copy(entitySyncId = alias))
                for ((id, expected) in listOf(mapping.syncId to current, alias to original)) {
                    val refs = db.syncBlobDao().listReferencesForOwner(space, "ARTICLE_STATE", "article", id, mapping.generation)
                    assertEquals(listOf(hash(expected)), refs.map { it.hash })
                }
                assertEquals(current, graph.files().read(article))
                db.syncBlobDao().evictArticleBody(article.accountId, article.id, System.currentTimeMillis())
                graph.files().delete(article.id, article.accountId)
                graph.applier().apply(latest.copy(entitySyncId = alias))
                val absent = runCatching { graph.files().read(article) }.exceptionOrNull()
                assertTrue(absent is ReaderCacheMissException)
                sql.execSQL("ROLLBACK TO alias_replay")
                sql.execSQL("RELEASE alias_replay")
            }
        }
        graph.files().write(current, article)
    }

    /** 历史库可能同时保有两个引用；按原查询顺序使 ENTITY 指向 A，完整候选仍由操作 B 获胜。 */
    private suspend fun historicalSnapshot(mapping: SyncIdentityMappingEntity): SyncPagedSnapshotManifest {
        graph.blobs().addReference(syncSpaceId = mapping.syncSpaceId, lane = "ARTICLE_STATE", ownerEntityType = "article",
            ownerEntitySyncId = mapping.syncId, ownerEntityGeneration = mapping.generation,
            referenceKind = SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND, hash = hash(original))
        val cut = app.syncManager.activateGenesis()
        val manifest = graph.export().manifest(SyncPagedSnapshotExport.Scope(cut.snapshotBundleId))
        val source = graph.pages().records(SyncPagedSnapshotStore.RecordFilter(cut.snapshotBundleId, "ARTICLE_STATE",
            kind = "ENTITY", entityType = "article", entitySyncId = mapping.syncId)).single()
        val projected = graph.aliasProjection().project(SyncPagedAliasProjection.Options(manifest, source))
        assertEquals(hash(original), source.value.getValue("fields").jsonObject.getValue("fullContentHash").jsonPrimitive.content)
        assertEquals(hash(current), projected.value.getValue("fields").jsonObject.getValue("fullContentHash").jsonPrimitive.content)
        // 当前设备的旧正文仓库可能掩盖导出缺件；直接检查发送给空白接收端的清单与引用。
        val expected = setOf(hash(original), hash(current))
        for (kind in listOf("BLOB_REFERENCE", "BLOB_MANIFEST")) {
            val records = graph.pages().records(SyncPagedSnapshotStore.RecordFilter(cut.snapshotBundleId, "ARTICLE_STATE", kind))
            val exported = records.map { it.value.getValue("hash").jsonPrimitive.content }.toSet()
            assertTrue("Missing $kind for historical article winner", exported.containsAll(expected))
        }
        return manifest
    }

    /** 测试以真实协议内容寻址保证两个引用的稳定排序。 */
    private fun hash(text: String) = SyncBlobPayloadCodec.articleFullContentReference(text).manifest.hash
}
