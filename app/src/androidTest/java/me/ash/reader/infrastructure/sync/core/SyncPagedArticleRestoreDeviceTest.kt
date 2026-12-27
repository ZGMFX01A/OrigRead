package me.ash.reader.infrastructure.sync.core

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.model.group.Group
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncCanonicalIdentity
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 使用正式 Room 表、别名图及批次游标，验证同批可见性与失败后的恢复。 */
class SyncPagedArticleRestoreDeviceTest {
    private val space = UUID.randomUUID().toString()
    private val target = SyncPagedArticleRestore.Target(ACCOUNT, space, INITIAL)
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    /** 两个新别名不能各自创建本地行；跨代后不能再借用上一代成员。 */
    @Test fun aliasAndParentGenerations(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AndroidDatabase::class.java).build()
        try {
            val restore = prepare(db)
            val aliases = AndroidSyncAliasResolver(db)
            aliases.applyEdge(AndroidSyncAliasResolver.Edge(space, SyncAliasEdgePayloadV1("article", "a", INITIAL, "b", INITIAL)))
            aliases.applyEdge(AndroidSyncAliasResolver.Edge(space, SyncAliasEdgePayloadV1("feed", "feed", INITIAL, "shared", INITIAL)))
            val rows = listOf(article("a"), article("b", fields = Fields(parent = "shared")), article("c"), article("c", NEXT))
            db.withTransaction { restore.restore(target, rows) }
            val dao = db.syncIdentityMappingDao()
            val known = dao.findByType(space, "article").associateBy { it.syncId }
            assertEquals(setOf("a", "c"), known.keys)
            assertEquals(NEXT, known.getValue("c").generation)
            assertEquals(known.getValue("a"), aliases.resolveMapping(ReaderEntityKey(space, "article", "b", INITIAL)))
            assertEquals(SyncCanonicalIdentity.articleCandidateKey("feed-key", "https://example.org/a"), known.getValue("a").canonicalKey)
            db.withTransaction { restore.restore(target, listOf(article("b", NEXT))) }
            assertEquals(setOf("a", "b", "c"), dao.findByType(space, "article").map { it.syncId }.toSet())
            val failure = runCatching {
                db.withTransaction { restore.restore(target, listOf(article("d"), article("e", fields = Fields(parentGeneration = NEXT)))) }
            }.exceptionOrNull()
            assertTrue(failure.toString(), failure is SnapshotDependencyMissingError)
            assertNull(dao.findBySyncId(space, "article", "d"))
            val reversal = runCatching {
                db.withTransaction { restore.restore(target, listOf(article("c"))) }
            }.exceptionOrNull()
            assertTrue(reversal.toString(), reversal?.message.orEmpty().contains("LOCAL_RECOVERY_REQUIRED"))
        } finally {
            db.close()
        }
    }

    /** 首批超窗正文正常提交；尾批跨账户冲突时映射和游标同时回滚，修复归属后只重放尾批。 */
    @Test fun resumeAfterForeignArticle(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AndroidDatabase::class.java).build()
        val store = SyncPagedSnapshotStore(context)
        val phase = SyncSnapshotReaderBatches.Phase(manifest(), "entity:article")
        val bundle = phase.manifest.snapshotBundleId
        try {
            val restore = prepare(db)
            val batches = SyncSnapshotReaderBatches(db)
            val previous = article("z")
            db.withTransaction { restore.restore(target, listOf(previous)) }
            val sql = db.openHelper.writableDatabase
            sql.execSQL("UPDATE article SET accountId=?,updateAt=?,fullContent=?", arrayOf(FOREIGN_ACCOUNT, INITIAL, "私有正文"))
            store.beginCapture(SyncPagedSnapshotStore.Capture(bundle, space, INITIAL))
            val large = article("a", fields = Fields(body = "文".repeat(LARGE_CHARS)))
            for (row in listOf(large, article("b"), article("z", NEXT))) store.writeRecord(bundle, "ARTICLE_STATE", row)
            val records = store.records(SyncPagedSnapshotStore.RecordFilter(bundle, "ARTICLE_STATE", "ENTITY"))
            val failure = runCatching {
                batches.apply(phase, records) { restore.restore(target, it) }
            }.exceptionOrNull()
            assertTrue(failure.toString(), failure?.message.orEmpty().contains("another account"))
            val dao = db.syncIdentityMappingDao()
            assertNull(dao.findBySyncId(space, "article", "b"))
            assertEquals(INITIAL, dao.findBySyncId(space, "article", "z")?.generation)
            assertEquals(large.key, db.snapshotInstallProgressDao().find(bundle, phase.name)?.cursor)
            sql.execSQL("UPDATE article SET accountId=? WHERE accountId=?", arrayOf(ACCOUNT, FOREIGN_ACCOUNT))
            val resumed = batches.apply(phase, records) { restore.restore(target.copy(now = NEXT), it) }
            assertEquals(large.key, resumed?.cursor)
            assertEquals(INITIAL, dao.findBySyncId(space, "article", "a")?.updatedAt)
            assertEquals(NEXT, dao.findBySyncId(space, "article", "b")?.updatedAt)
            assertEquals(NEXT, dao.findBySyncId(space, "article", "z")?.generation)
            verifySharedColumns(db)
        } finally {
            db.close()
            store.discardCapture(bundle)
            store.database.close()
        }
    }

    /** c 的两代同批提交后中断；只有相同未完成根的已提交前缀能跳过预检。 */
    @Test fun preflightAfterCommittedGenerations(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AndroidDatabase::class.java).build()
        val store = SyncPagedSnapshotStore(context)
        val manifest = manifest()
        try {
            val restore = prepare(db)
            val actor = SyncActorAuthority(db.syncRuntimeDao(), AndroidSyncRollbackWitnessStore(context), setOf(db.syncOutboxDao()))
            val installer = SyncPagedSnapshotInstaller(db, store, SyncRuntimeCoordinator(db, actor)).apply {
                batches = SyncSnapshotReaderBatches(db)
                identities = SyncPagedEntityIdentity(db)
            }
            val prefix = listOf(article("c"), article("c", NEXT))
            store.beginCapture(SyncPagedSnapshotStore.Capture(space, space, INITIAL))
            for (row in prefix + article("d")) store.writeRecord(space, "ARTICLE_STATE", row)
            assertNull(installer.validateEntities(manifest))
            val receipt = installation(manifest)
            receipt.start(db, store, SyncCoverageVector())
            val phase = SyncSnapshotReaderBatches.Phase(manifest, "entity:article")
            installer.batches.apply(phase, prefix.asSequence()) { restore.restore(target, it) }
            assertEquals(NEXT, db.syncIdentityMappingDao().findBySyncId(space, "article", "c")?.generation)
            assertEquals("SNAPSHOT_INSTALL_STARTED", installer.validateEntities(manifest)?.reason)
            val other = runCatching { installer.validateEntities(manifest.copy(rootHash = "other")) }.exceptionOrNull()
            assertTrue(other.toString(), other?.message.orEmpty().contains("REBASE_UNSAFE"))
            val progress = db.snapshotInstallProgressDao()
            val cursor = checkNotNull(progress.find(space, phase.name))
            progress.save(cursor.copy(rootHash = "another-root"))
            val mismatch = runCatching { installer.validateEntities(manifest) }.exceptionOrNull()
            assertTrue(mismatch.toString(), mismatch?.message.orEmpty().contains("SNAPSHOT_CONFLICT"))
            progress.save(cursor)
            // 新代未覆盖尾部 d@1，不能让已存在的 c 游标替它通过。
            db.withTransaction { restore.restore(target, listOf(article("d", NEXT))) }
            val stale = runCatching { installer.validateEntities(manifest) }.exceptionOrNull()
            assertTrue(stale.toString(), stale?.message.orEmpty().contains("LOCAL_RECOVERY_REQUIRED"))
            // 隔离尾部冲突；仅去掉 STARTED 资格，旧游标就不能替 c@1 通过首装预检。
            val mapping = checkNotNull(db.syncIdentityMappingDao().findBySyncId(space, "article", "d"))
            db.syncIdentityMappingDao().update(mapping.copy(generation = INITIAL))
            assertEquals("SNAPSHOT_INSTALL_STARTED", installer.validateEntities(manifest)?.reason)
            receipt.record(db)
            val old = runCatching { installer.validateEntities(manifest) }.exceptionOrNull()
            assertTrue(old.toString(), old?.message.orEmpty().contains("LOCAL_RECOVERY_REQUIRED"))
        } finally {
            db.close()
            store.discardCapture(space)
            store.database.close()
        }
    }

    /** 用正式 journal 在内存库中登记当前根。 */
    private fun installation(manifest: SyncPagedSnapshotManifest): SyncSnapshotInstallJournal.Target {
        val bundle = SyncSnapshotBundleEntity(
            snapshotBundleId = manifest.snapshotBundleId, syncSpaceId = manifest.syncSpaceId,
            snapshotClass = manifest.snapshotClass, schemaVersion = manifest.formatVersion, snapshotEpoch = INITIAL,
            crossDbCutId = manifest.crossDbCutId, replicationPolicyHash = manifest.policyHash, requiredCoreShardIdsJson = "[]",
            shardDescriptorsJson = "[]", rootHash = manifest.rootHash, createdByDeviceId = manifest.authorDeviceId,
            createdAt = manifest.capturedAt,
        )
        return SyncSnapshotInstallJournal.Target(bundle, manifest.lanes.map { it.replicationLaneId }.toSet(), INITIAL)
    }

    /** 以逐篇完整裁决为对照，跨窗口和代次读取，包含跨窗单篇、多候选、别名与非内联长字段。 */
    @Test fun fieldWindowsMatchIndependentProjection(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AndroidDatabase::class.java).build()
        val store = SyncPagedSnapshotStore(context)
        try {
            val aliases = AndroidSyncAliasResolver(db)
            aliases.applyEdge(AndroidSyncAliasResolver.Edge(space, SyncAliasEdgePayloadV1("article", "a", INITIAL, "b", INITIAL)))
            val projection = SyncPagedAliasProjection(store, aliases, SyncSnapshotFieldIndex(store, SyncPagedFieldResolver(store)))
            val manifest = manifest()
            val project = projection.articles(manifest, db)
            store.beginCapture(SyncPagedSnapshotStore.Capture(space, space, INITIAL))
            writeVersions(store)
            val filter = SyncPagedSnapshotStore.RecordFilter(space, "ARTICLE_STATE", "ENTITY")
            for (record in store.records(filter)) {
                val selected = project(record)
                assertEquals(projection.project(SyncPagedAliasProjection.Options(manifest, record)), selected)
                val id = record.value.getValue("entitySyncId").jsonPrimitive.content
                val generation = record.value.getValue("generation").jsonPrimitive.long
                if (id == "c") assertEquals(JsonPrimitive("投影后的标题$generation"), selected.value.getValue("fields").jsonObject["title"])
            }
        } finally {
            db.close()
            store.discardCapture(space)
            store.database.close()
        }
    }

    /** 真实业务键和 Genesis token 覆盖字段数恰好跨窗、单个实体超窗和单字段多候选。 */
    private fun writeVersions(store: SyncPagedSnapshotStore) {
        val rows = listOf(article("a"), article("b"), article("c"), article("c", NEXT),
            article("d", fields = Fields(body = "字".repeat(LONG_FIELD))), article("e")) +
            List(EXTRA_ARTICLES) { article("row-$it") }
        store.database.beginTransaction()
        try {
            for (row in rows) {
                store.writeRecord(space, "ARTICLE_STATE", row)
                writeFields(store, row)
            }
            store.database.setTransactionSuccessful()
        } finally {
            store.database.endTransaction()
        }
    }

    /** 让 ENTITY 标题和因果胜者不同，避免仅回传 ENTITY 也能通过比对。 */
    private fun writeFields(store: SyncPagedSnapshotStore, row: SyncSnapshotRecord) {
        val id = row.value.getValue("entitySyncId").jsonPrimitive.content
        val generation = row.value.getValue("generation").jsonPrimitive.long
        for ((name, initial) in row.value.getValue("fields").jsonObject) {
            val versions = when {
                name != "title" -> 1
                id == "e" -> SyncPagedSnapshotRecords.PREFETCH_ROWS + 1
                id == "c" -> TITLE_VERSIONS
                else -> 1
            }
            repeat(versions) { version ->
                val value = if (id == "c" && version > 0) JsonPrimitive("投影后的标题$generation") else initial
                val token = SyncVersionToken.genesis(SyncVersionToken.Genesis("seed-$version", "ARTICLE_STATE"), id, name)
                val field = buildJsonObject {
                    put("entityType", "article"); put("entitySyncId", id); put("entityGeneration", generation)
                    put("fieldId", name); put("valueJson", value.toString()); put("versionToken", token)
                }
                val record = SyncSnapshotRecord("FIELD_VERSION", SyncSnapshotRecordCodec.key("FIELD_VERSION", field), field)
                store.writeRecord(space, "ARTICLE_STATE", record)
            }
        }
    }

    /** 同根先后留下 c@1 正文和 c@2 空正文，初次安装与重入都不能把旧文件写到新一代。 */
    @Test fun attachmentRequiresCommittedSuccessor(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AndroidDatabase::class.java).build()
        val store = SyncPagedSnapshotStore(context)
        store.database.beginTransaction()
        try {
            val restore = prepare(db)
            val manifest = publishAttachmentRoot(store)
            val root = SyncPagedEntityIdentity.ArticleRoot(manifest, store, ACCOUNT)
            val identities = SyncPagedEntityIdentity(db).apply { aliases = AndroidSyncAliasResolver(db) }
            val projection = SyncPagedAliasProjection(store, identities.aliases, SyncSnapshotFieldIndex(store, SyncPagedFieldResolver(store)))
            val phase = SyncSnapshotReaderBatches.Phase(manifest, "entity:article", projection.articles(manifest, db))
            val batches = SyncSnapshotReaderBatches(db)
            val records = store.records(SyncPagedSnapshotStore.RecordFilter(space, "ARTICLE_STATE", "ENTITY"))
            val old = ReaderEntityKey(space, "article", "c", INITIAL)
            installation(manifest).start(db, store, SyncCoverageVector())
            val selected = projection.articleAttachment(SyncPagedAliasProjection.Options(manifest, records.first()))
            assertEquals(JsonPrimitive(oldBody.hash), selected.value.getValue("fields").jsonObject["fullContentHash"])
            assertNull(batches.apply(phase, records) { restore.restore(target, it) })
            assertNull(identities.attachment(old, root))
            val resumed = batches.apply(phase, records) { error("重入不得重复写入文章") }
            assertEquals(article("c", NEXT).key, resumed?.cursor)
            assertNull(identities.attachment(old, root))
            requireRejectedAttachment(identities, old.copy(id = "unknown"), root)
            requireRejectedAttachment(identities, old.copy(generation = INITIAL - 1), root)
            requireRejectedAttachment(identities, old, root.copy(manifest = manifest.copy(rootHash = "other")))
            val progress = checkNotNull(resumed)
            db.snapshotInstallProgressDao().save(progress.copy(cursor = article("c").key))
            requireRejectedAttachment(identities, old, root)
            db.snapshotInstallProgressDao().save(progress)
            db.withTransaction { restore.restore(target, listOf(article("alias"))) }
            identities.aliases.applyEdge(AndroidSyncAliasResolver.Edge(space, SyncAliasEdgePayloadV1("article", "c", INITIAL, "alias", INITIAL)))
            assertEquals("alias", identities.attachment(old, root)?.syncId)
        } finally {
            db.close()
            store.database.endTransaction()
            store.database.close()
        }
    }

    /** 没有同根的新代实体及提交凭据，仍须明确拒绝未知或已变更的附件身份。 */
    private suspend fun requireRejectedAttachment(
        identities: SyncPagedEntityIdentity,
        key: ReaderEntityKey,
        root: SyncPagedEntityIdentity.ArticleRoot,
    ) {
        val failure = runCatching { identities.attachment(key, root) }.exceptionOrNull()
        assertTrue(failure.toString(), failure?.message.orEmpty().contains("REBASE_UNSAFE"))
    }

    private val oldBody = SyncBlobPayloadCodec.articleFullContentReference("旧代正文").manifest

    /** 用正式分页写入器和实体图核验两代记录；只给旧代登记正文候选、清单及引用。 */
    private fun publishAttachmentRoot(store: SyncPagedSnapshotStore): SyncPagedSnapshotManifest {
        store.beginCapture(SyncPagedSnapshotStore.Capture(space, space, INITIAL))
        val writer = SyncSnapshotPageWriter(SyncSnapshotPageWriter.Options(space, store))
        appendEntity(writer, "LIBRARY", buildJsonObject {
            put("entityType", "group"); put("entitySyncId", "group"); put("generation", INITIAL)
            put("fields", buildJsonObject { put("name", "组") })
        })
        appendEntity(writer, "LIBRARY", buildJsonObject {
            put("entityType", "feed"); put("entitySyncId", "feed"); put("generation", INITIAL)
            put("fields", buildJsonObject {
                put("groupSyncId", "group"); put("groupGeneration", INITIAL); put("name", "来源")
                put("url", "https://example.org"); put("sourceType", "RSS")
                put("isNotification", false); put("isFullContent", false); put("isBrowser", false)
            })
        })
        val first = article("c").value
        val fields = first.getValue("fields").jsonObject + ("fullContentHash" to JsonPrimitive(oldBody.hash))
        appendEntity(writer, "ARTICLE_STATE", JsonObject(first + ("fields" to JsonObject(fields))))
        appendEntity(writer, "ARTICLE_STATE", article("c", NEXT).value)
        writer.append("ARTICLE_STATE", "BLOB_MANIFEST", buildJsonObject {
            put("hash", oldBody.hash); put("totalBytes", oldBody.totalBytes)
            put("referenceCount", 1); put("durability", oldBody.durability.name)
        })
        writer.append("ARTICLE_STATE", "BLOB_REFERENCE", buildJsonObject {
            put("replicationLaneId", "ARTICLE_STATE"); put("ownerEntityType", "article"); put("ownerEntitySyncId", "c")
            put("ownerEntityGeneration", INITIAL); put("referenceKind", SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND)
            put("hash", oldBody.hash)
        })
        val lanes = listOf("AUTH", "CORE_META", "LIBRARY", "ARTICLE_STATE")
        val pages = writer.finish(lanes.associateWith { """[{"replicationLaneId":"$it","actorFrontiers":{}}]""" })
        val unsigned = manifest().copy(snapshotClass = "WORKING", lanes = pages, coverage = lanes.associateWith { emptyMap() })
        val published = unsigned.copy(rootHash = SyncPagedSnapshotWire.rootHash(unsigned))
        store.publish(published, INITIAL)
        SyncPagedEntityGraph.requireComplete(store, space)
        return published
    }

    /** 每个实体逐代保留完整 Genesis 字段证据，正文使用正式寄存器名。 */
    private fun appendEntity(writer: SyncSnapshotPageWriter, lane: String, value: JsonObject) {
        writer.append(lane, "ENTITY", value)
        val id = value.getValue("entitySyncId").jsonPrimitive.content
        val generation = value.getValue("generation").jsonPrimitive.long
        for ((name, field) in value.getValue("fields").jsonObject) {
            val key = if (name == "fullContentHash") SYNC_ARTICLE_FULL_CONTENT_FIELD else name
            val token = SyncVersionToken.genesis(SyncVersionToken.Genesis("origin-$generation", lane), id, key)
            writer.append(lane, "FIELD_VERSION", buildJsonObject {
                put("entityType", value.getValue("entityType")); put("entitySyncId", id); put("entityGeneration", generation)
                put("fieldId", key); put("valueJson", field.toString()); put("versionToken", token)
            })
        }
    }

    /** 只查询长度和短列，不让测试本身把超窗正文读回内存。 */
    private fun verifySharedColumns(db: AndroidDatabase) {
        val sql = db.openHelper.readableDatabase
        sql.query("SELECT length(rawDescription),author,img FROM article WHERE title=?", arrayOf("a")).use {
            assertTrue(it.moveToFirst())
            assertEquals(LARGE_CHARS, it.getInt(0))
            assertEquals("作者", it.getString(1))
            assertEquals("图片", it.getString(2))
        }
        sql.query("SELECT updateAt,fullContent FROM article WHERE title=?", arrayOf("z")).use {
            assertTrue(it.moveToFirst())
            assertEquals(INITIAL, it.getLong(0))
            assertEquals("私有正文", it.getString(1))
        }
    }

    /** 本机父身份与远端 ID 不同，用真实 Feed 外键检测是否误写了远端 ID。 */
    private suspend fun prepare(db: AndroidDatabase): SyncPagedArticleRestore {
        db.groupDao().insert(Group("local-group", "订阅", ACCOUNT))
        db.feedDao().insert(Feed(id = "local-feed", name = "来源", url = "https://example.org",
            groupId = "local-group", accountId = ACCOUNT))
        db.syncIdentityMappingDao().insert(SyncIdentityMappingEntity(syncSpaceId = space, entityType = "feed",
            localId = "local-feed", syncId = "feed", generation = INITIAL, canonicalKey = "feed-key",
            createdAt = INITIAL, updatedAt = INITIAL))
        val identities = SyncPagedEntityIdentity(db).apply { aliases = AndroidSyncAliasResolver(db) }
        return SyncPagedArticleRestore(db, identities)
    }

    private data class Fields(val parent: String = "feed", val parentGeneration: Long = INITIAL, val body: String = "摘要")

    /** 使用与快照相同的实体键生成规则，不依赖本机主键。 */
    private fun article(id: String, generation: Long = INITIAL, fields: Fields = Fields()): SyncSnapshotRecord {
        val value = buildJsonObject {
            put("entityType", "article"); put("entitySyncId", id); put("generation", generation)
            put("fields", buildJsonObject {
                put("feedSyncId", fields.parent); put("feedGeneration", fields.parentGeneration)
                put("publishedAt", generation); put("title", id); put("author", "作者"); put("imageUrl", "图片")
                put("url", "https://example.org/$id"); put("contentHtml", fields.body); put("description", "描述")
                put("isUnread", true); put("isStarred", false); put("isReadLater", true)
            })
        }
        return SyncSnapshotRecord("ENTITY", SyncSnapshotRecordCodec.key("ENTITY", value), value)
    }

    /** 同一根的重入必须复用同一份持久进度。 */
    private fun manifest() = SyncPagedSnapshotManifest(
        formatVersion = PAGED_SNAPSHOT_FORMAT, snapshotBundleId = space, sourceSnapshotBundleId = space, syncSpaceId = space,
        snapshotClass = "FULL", genesisBaselineId = "genesis", crossDbCutId = "cut", policyHash = "policy",
        capturedAt = INITIAL, lanes = emptyList(), coverage = emptyMap(), requiredCoreShardIds = emptyList(),
        authStabilityCheckpoint = null, coverageCommitment = null, authorDeviceId = "author",
        rootHash = "root", authorSignature = "signature",
    )

    private companion object {
        /** 两个本地账户用于制造可恢复的归属冲突。 */
        const val ACCOUNT = 1
        const val FOREIGN_ACCOUNT = 2
        /** 代次和写入时间同时区分首次安装与恢复。 */
        const val INITIAL = 1L
        const val NEXT = 2L
        /** 每个汉字占三个 UTF-8 字节，正文独占一个超过 2 MiB 的批次。 */
        const val LARGE_CHARS = 1024 * 1024
        /** 让一个实际字段超过内联阈值，再以正常文章填满下一个字段窗口。 */
        const val LONG_FIELD = 8192
        const val EXTRA_ARTICLES = 16
        /** 独立身份多候选仍须按完整因果集选取胜者。 */
        const val TITLE_VERSIONS = 2
    }
}
