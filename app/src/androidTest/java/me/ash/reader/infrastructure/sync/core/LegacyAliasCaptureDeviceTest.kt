package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import me.ash.reader.domain.model.account.Account
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.domain.model.article.Article
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.model.group.Group
import me.ash.reader.infrastructure.android.AndroidApp
import me.ash.reader.infrastructure.android.MainActivity
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 隔离设备上的真实授权、收件、Cloud 单包签发和重装；别名 B 从未拥有独立的文章行。 */
class LegacyAliasCaptureDeviceTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AndroidApp
    private val db get() = AndroidDatabase.getInstance(app)
    private val reader by lazy { EntryPointAccessors.fromApplication(app, ReaderBodyTestGraph::class.java) }
    private val graph by lazy { EntryPointAccessors.fromApplication(app, SyncDeviceTestGraph::class.java) }
    private val keys by lazy { graph.keys() }
    private val ledger by lazy { graph.ledger() }
    private val actor = UUID.randomUUID().toString()
    private val peer = "legacy-alias-peer"
    private val alias = "legacy-alias-b"
    private val lane = SyncReplicationLane.ARTICLE_STATE.wireName

    /** B 的临时收藏已经写在 A 的物理行；重装之后撤销 B 必须恢复未收藏，不能留下 A 的永久 true。 */
    @Test fun provisionalAliasSurvivesCaptureAndRollsBackAfterInstall() = withAliases { account, mapping ->
        val space = mapping.syncSpaceId
        assertStars(account, false)
        val operation = receive(account, mapping)
        assertStars(account, true)
        val wire = capture(account, space)
        verifyEvidence(wire, mapping, operation)
        install(account, wire)
        assertStars(account, true)
        assertEquals(operation.operationId, db.syncInboxDao().findFieldVersion(space, "article", alias, "isStarred")?.sourceOperationId)
        revoke(space)
        assertEquals("REVOKED", db.syncInboxDao().findAuthorizationState(operation.operationId))
        assertStars(account, false)
    }

    /** B 只有正文操作，没有任何临时状态。装包前把文件改回旧版，确保恢复真正采用了 B 的后写版本。 */
    @Test fun bodyOnlyAliasRetainsSignedOwnerAndRestoresNewerContent() = withAliases { account, mapping ->
        val space = mapping.syncSpaceId
        val previous = "A 的原始正文"
        val latest = "B 的后写正文"
        val owner = ReaderEntityKey(space, "article", mapping.syncId, mapping.generation)
        val grant = authorize(space)
        val operations = listOf(
            operation(owner, grant, bodyWrite(FIRST_DOT, previous)),
            operation(owner.copy(id = alias), grant, bodyWrite(FIRST_DOT + 1L, latest)),
        )
        val remote = reader.installer().validation.remote
        val incoming = remote.ingest(operations.map(SyncOperationWireCodec::toWire))
        assertEquals(operations.map { it.operationId }, incoming.acceptedOperationIds)
        // 正文不能在临时授权下投影，必须在正式接收之后由 OWNER 确认连续前缀。
        checkNotNull(ledger.issueStabilityCheckpoint(space))
        val applied = remote.applyPendingWithBusinessApplier(SyncProjectionRequest(space))
        assertEquals(incoming.acceptedOperationIds, applied.appliedOperationIds)
        assertEquals(latest, reader.files().read(mapping.localId, account))
        assertEquals(null, db.syncIdentityMappingDao().findBySyncId(space, "article", alias))
        // 物理文章 A 重新抓取的正文恰好等于当前胜者 B；只能补齐 B，不能破坏 A 原正文的引用。
        val physical = checkNotNull(db.articleDao().queryById(mapping.localId)).article
        val before = db.syncOutboxDao().countBySpace(space)
        reader.readerCache().writeContentToCache(latest, physical)
        assertEquals(before, db.syncOutboxDao().countBySpace(space))
        val wire = capture(account, space)
        verifyBodies(wire, operations)
        reader.files().write(previous, mapping.localId, account)
        install(account, wire)
        assertEquals(latest, reader.files().read(mapping.localId, account))
        val restored = db.syncInboxDao().findFieldVersion(space, "article", alias, SYNC_ARTICLE_FULL_CONTENT_FIELD)
        assertEquals(operations.last().operationId, restored?.sourceOperationId)
    }

    /** 两种操作均从隔离本地账户和非零代次的同一别名关系出发。 */
    private fun withAliases(test: suspend (Int, SyncIdentityMappingEntity) -> Unit) {
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.IO) {
                app.accountService.currentAccountFlow.first { it != null }
                val account = checkNotNull(app.accountService.addAccount(Account(name = "旧包别名", type = AccountType.Local)).id)
                assertEquals(account, app.accountService.getCurrentAccountId())
                test(account, seed(account))
            }
        }
    }

    /** 使用 Cloud 正式生成入口和受选域约束的作者签名。 */
    private suspend fun capture(account: Int, space: String): SyncSnapshotBundleWire {
        val cut = app.syncManager.genesisSnapshotService.run(account, space, System.currentTimeMillis())
        return LegacySnapshotExport(db, keys).wire(cut.snapshotBundleId, setOf("CORE_META", "AUTH", "LIBRARY", lane))
    }

    /** 重装实际传输包，验签后按正式尾部流程激活。 */
    private suspend fun install(account: Int, wire: SyncSnapshotBundleWire) {
        val author = SyncPeerKey(keys.publicKeySpkiBase64(checkNotNull(wire.authorDeviceId)))
        val installer = reader.legacyInstaller()
        val result = installer.installWire(SnapshotInstallTarget(account), wire, author)
        assertEquals(wire.snapshotBundleId, result.snapshotBundleId)
        installer.activateAfterTail(SnapshotActivation(account), result.snapshotBundleId)
    }

    /** 首次激活产生真实映射，再建立非零代次的同代边，避免代次漏写被默认值掩盖。 */
    private suspend fun seed(account: Int): SyncIdentityMappingEntity {
        val group = Group("alias-group-$account", "测试", account)
        val feed = Feed(id = "alias-feed-$account", name = "测试", url = "https://example.org/feed",
            groupId = group.id, accountId = account)
        val article = Article(id = "alias-item-$account", date = Date(), title = "同一文章", rawDescription = "正文",
            shortDescription = "摘要", link = "https://example.org/item", feedId = feed.id, accountId = account, isStarred = false)
        db.groupDao().insert(group)
        db.feedDao().insert(feed)
        db.articleDao().insert(article)
        // 无别名的对照行也只有首次覆盖前的裸旧值，没有预先签发的 Genesis 候选。
        db.articleDao().insert(article.copy(id = "control-$account", link = "https://example.org/control"))
        val space = app.syncManager.activateGenesis().syncSpaceId
        val dao = db.syncIdentityMappingDao()
        val initial = checkNotNull(dao.findByLocalId(space, "article", article.id))
        val mapping = initial.copy(generation = initial.generation + 1L)
        val edge = SyncAliasEdgePayloadV1(
            targetEntityType = "article", leftSyncId = mapping.syncId, leftGeneration = mapping.generation,
            rightSyncId = alias, rightGeneration = mapping.generation,
        )
        db.syncProjectionMutex.withLock {
            db.withTransaction {
                dao.update(mapping)
                AndroidSyncAliasResolver(db).applyEdge(space, edge)
            }
        }
        assertEquals(null, dao.findBySyncId(space, "article", alias))
        return mapping
    }

    /** OWNER 将真实成员公钥加入账本，后续收件与快照核验使用同一授权。 */
    private suspend fun authorize(space: String): ActiveAuthGrant {
        val root = ledger.ensureLocalSpaceRoot(space)
        val grant = root.copy(
            objectType = SyncAuthObjectType.MEMBER_GRANT, authSequence = root.authSequence + 1L, targetDeviceId = peer,
            payloadJson = """{"targetDeviceId":"$peer","publicKeySpkiBase64":"${keys.publicKeySpkiBase64(peer)}"}""",
        )
        ledger.appendAuthObjects(space, listOf(SyncAuthWireCodec.sign(grant, keys)))
        return checkNotNull(ledger.findActiveGrant(space, peer))
    }

    /** 临时收藏操作的签名在真实收件和投影时验证，不签稳定检查点。 */
    private suspend fun receive(account: Int, mapping: SyncIdentityMappingEntity): SyncOperationEntity {
        val space = mapping.syncSpaceId
        val authorization = authorize(space)
        val payload = """{"field":"isStarred","value":true}"""
        val control = checkNotNull(db.syncIdentityMappingDao().findByLocalId(space, "article", "control-$account"))
        val operations = listOf(
            operation(ReaderEntityKey(space, "article", alias, mapping.generation), authorization, Write(FIRST_DOT, payload)),
            operation(ReaderEntityKey(space, "article", control.syncId, control.generation), authorization, Write(FIRST_DOT + 1L, payload)),
        )
        val remote = reader.installer().validation.remote
        val ids = operations.map { it.operationId }
        val incoming = remote.ingest(operations.map(SyncOperationWireCodec::toWire))
        assertEquals(ids, incoming.acceptedOperationIds)
        val applied = remote.applyPendingWithBusinessApplier(SyncProjectionRequest(space))
        assertEquals(ids, applied.appliedOperationIds)
        for (id in ids) assertEquals("PROVISIONAL_AUTHORIZED", db.syncInboxDao().findAuthorizationState(id))
        return operations.first()
    }

    private data class Write(val sequence: Long, val payload: String)

    /** 字节经正式 Blob 仓库存储，签名载荷只携带正文哈希及其清单。 */
    private fun bodyWrite(sequence: Long, text: String): Write {
        val ref = SyncBlobPayloadCodec.articleFullContentReference(text)
        reader.localBlobs().putUtf8Text(ref, text)
        val payload = buildJsonObject {
            put("field", ref.field)
            put("value", ref.manifest.hash)
            put("blobRefs", legacyJson.encodeToJsonElement(listOf(ref)))
        }
        return Write(sequence, SyncOperationCanonicalizer.canonicalJson(payload.toString()))
    }

    /** 签名覆盖原始同步身份、代次、字段和操作时钟，投影后也不能把 Dot 挪给其他成员。 */
    private fun operation(key: ReaderEntityKey, grant: ActiveAuthGrant, write: Write): SyncOperationEntity {
        val now = System.currentTimeMillis()
        val (sequence, payload) = write
        val id = SyncOperationCanonicalizer.operationId(
            syncSpaceId = key.space, actorIncarnationId = actor, replicationLaneId = lane, sequence = sequence,
        )
        val draft = SyncOperationEntity(
            operationId = id, syncSpaceId = key.space, authorDeviceId = peer, actorIncarnationId = actor,
            replicationLaneId = lane, sequence = sequence, logicalClock = sequence, causalContextJson = "{}",
            dependencyDotsJson = "[]", entityType = key.type, entitySyncId = key.id, entityGeneration = key.generation,
            operationType = SyncMutationType.FIELD_SET.name, payloadSchemaVersion = OPERATION_SCHEMA,
            payloadJson = payload, schemaVersion = OPERATION_SCHEMA,
            authGrantId = grant.authGrantId, authEpoch = grant.authEpoch, createdWallClock = now,
            payloadHash = SyncOperationCanonicalizer.sha256Hex(payload), signingDigest = "pending",
            buildStatus = SyncOperationBuildStatus.SIGNED.name, createdAt = now, updatedAt = now,
        )
        return draft.copy(
            signingDigest = SyncOperationCanonicalizer.signingDigest(draft),
            authorSignature = keys.signBase64(peer, SyncOperationCanonicalizer.signingMaterial(draft).toByteArray()),
        )
    }

    /** 同时核对实体、候选和引用三处的真实归属，不能只靠安装前已有缓存或本机历史通过。 */
    private fun verifyBodies(wire: SyncSnapshotBundleWire, operations: List<SyncOperationEntity>) {
        val shard = wire.shards.single { it.replicationLaneId == lane }
        val articles = legacyJson.decodeFromString<GenesisArticleState>(shard.entityStateJson).articles
        val versions = legacyJson.decodeFromString<List<GenesisFieldVersionSnapshot>>(shard.fieldVersionStateJson)
        val refs = legacyJson.decodeFromString<List<SyncBlobReferenceWire>>(checkNotNull(shard.blobReferenceIndexJson))
        for (operation in operations) {
            val id = operation.entitySyncId
            val hash = SyncBlobPayloadCodec.references(operation.payloadJson).single().manifest.hash
            assertEquals(hash, articles.single { it.syncId == id }.fullContentHash)
            val version = versions.single { it.entitySyncId == id && it.fieldId == SYNC_ARTICLE_FULL_CONTENT_FIELD }
            assertEquals(SyncVersionToken.operation(actor, lane, operation.sequence), version.versionToken)
            assertEquals(JsonPrimitive(hash).toString(), version.valueJson)
            assertEquals(operation.entityGeneration, version.entityGeneration)
            assertEquals(hash, refs.single { it.ownerEntitySyncId == id && it.ownerEntityGeneration == operation.entityGeneration }.hash)
        }
        assertEquals(SYNC_ARTICLE_FULL_CONTENT_FIELD, versions.single { it.entitySyncId == alias }.fieldId)
    }

    /** 直接检查发送给对端的实体和字段，避免仅凭本机尚存的寄存器通过回归。 */
    private fun verifyEvidence(wire: SyncSnapshotBundleWire, mapping: SyncIdentityMappingEntity, op: SyncOperationEntity) {
        val shard = wire.shards.single { it.replicationLaneId == lane }
        val rows = legacyJson.decodeFromString<GenesisArticleState>(shard.entityStateJson).articles
        assertFalse(rows.single { it.syncId == mapping.syncId }.isStarred)
        assertTrue(rows.single { it.syncId == alias }.isStarred)
        val generations = legacyJson.decodeFromString<Map<String, Long>>(checkNotNull(shard.generationSummaryJson))
        assertEquals(mapping.generation, generations.getValue("article:$alias"))
        val versions = legacyJson.decodeFromString<List<GenesisFieldVersionSnapshot>>(shard.fieldVersionStateJson)
        val states = versions.filter { it.fieldId == "isStarred" }
        assertEquals("false", states.single { it.entitySyncId == mapping.syncId }.valueJson)
        assertTrue(versions.filter { it.entitySyncId == alias }.all { it.fieldId == "isStarred" })
        val own = states.filter { it.entitySyncId == alias }
        val dot = own.single { it.versionToken == SyncVersionToken.operation(actor, lane, FIRST_DOT) }
        assertEquals("true", dot.valueJson)
        assertEquals(op.logicalClock, dot.logicalClock)
        assertEquals(op.causalContextJson, dot.causalContextJson)
        assertEquals("false", own.single { SyncVersionToken.source(it.versionToken) == SyncVersionSource.GENESIS }.valueJson)
    }

    /** 以 OWNER 的真实签名将成员有效前缀截为零，触发正式 AUTH 事务内的回滚。 */
    private suspend fun revoke(space: String) {
        val grant = ledger.getAuthLedger(space).objects.last()
        val event = grant.copy(
            objectType = SyncAuthObjectType.MEMBER_REVOKE, authSequence = grant.authSequence + 1L,
            targetDeviceId = peer, revokeCutoffByActorLane = emptyMap(), payloadJson = """{"targetDeviceId":"$peer"}""",
        )
        ledger.appendAuthObjects(space, listOf(SyncAuthWireCodec.sign(event, keys)))
    }

    /** 除测试文章和对照行外，别名不应创建额外物理行。 */
    private suspend fun assertStars(account: Int, expected: Boolean) {
        val articles = db.articleDao().queryAllByAccountId(account)
        assertEquals(listOf(expected, expected), articles.map { it.isStarred })
    }

    private companion object {
        /** 新成员本域的第一条操作，接收至应用之间没有前缀缺口。 */
        const val FIRST_DOT = 1L
        /** V1 的 FIELD_SET 信封与载荷采用同一协议版本。 */
        const val OPERATION_SCHEMA = 1
    }
}
