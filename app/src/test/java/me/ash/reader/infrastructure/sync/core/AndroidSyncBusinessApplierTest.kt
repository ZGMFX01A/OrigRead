package me.ash.reader.infrastructure.sync.core

import android.database.Cursor
import java.util.Date
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.whenever
import me.ash.reader.domain.model.article.Article
import me.ash.reader.domain.model.article.ArticleWithFeed
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.model.feed.SourceType
import me.ash.reader.domain.model.group.Group
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.filter.ArticleFilterRepository
import me.ash.reader.infrastructure.filter.ArticleFilterRule
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.ArgumentMatchers.anyList
import org.mockito.Mockito.RETURNS_DEEP_STUBS
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class AndroidSyncBusinessApplierTest {
    private fun stubSupportedSchema(operation: SyncOperationEntity) {
        `when`(operation.schemaVersion).thenReturn(1)
        `when`(operation.payloadSchemaVersion).thenReturn(1)
    }

    private val filterRules = mock(ArticleFilterRepository::class.java)
    private val sqlRows = mock(SyncSnapshotSqlRows::class.java)
    private val candidates = mutableListOf<SyncFieldVersionEntity>()

    /** 使用同一条合法的操作数据结构，各用例按自己的实体和载荷修改。 */
    private fun operation() =
        SyncOperationEntity(
            operationId = "operation",
            syncSpaceId = "space",
            authorDeviceId = "peer",
            actorIncarnationId = "actor",
            replicationLaneId = "LIBRARY",
            sequence = 1L,
            logicalClock = 1L,
            causalContextJson = "{}",
            dependencyDotsJson = "[]",
            entityType = "feed",
            entitySyncId = "feed-sync-1",
            entityGeneration = 0L,
            operationType = SyncMutationType.RELATION_SET.name,
            payloadSchemaVersion = 1,
            payloadJson = "{\"feedSyncId\":\"feed-sync-1\",\"groupSyncId\":\"group-sync-2\"}",
            schemaVersion = 1,
            createdWallClock = 1L,
            payloadHash = "hash",
            signingDigest = "digest",
            authorSignature = "signature",
            buildStatus = SyncOperationBuildStatus.SIGNED.name,
            createdAt = 1L,
            updatedAt = 1L,
        )

    /** 手动装配生产投影器，仅替换本机持久化与仓库依赖。 */
    private fun createApplier(database: AndroidDatabase): AndroidSyncBusinessApplier {
        return AndroidSyncBusinessApplier(
            database = database,
            localBlobStore = mock(SyncLocalBlobStore::class.java),
            blobState = mock(SyncBlobStateService::class.java),
            localEviction = mock(SyncLocalEvictionService::class.java),
            readerCacheHelper = mock(me.ash.reader.infrastructure.rss.ReaderCacheHelper::class.java),
            articleFilterRepository = filterRules,
            websiteRuleRepository =
                mock(me.ash.reader.infrastructure.website.WebsiteRuleRepository::class.java),
            jsonRuleRepository =
                mock(me.ash.reader.infrastructure.json.JsonRuleRepository::class.java),
            rssHubSettingsRepository =
                mock(me.ash.reader.infrastructure.rsshub.RssHubSettingsRepository::class.java),
            rssHubSubscriptionRepository =
                mock(me.ash.reader.infrastructure.rsshub.RssHubSubscriptionRepository::class.java),
            websiteParsePreferenceRepository =
                mock(me.ash.reader.infrastructure.website.WebsiteParsePreferenceRepository::class.java),
        ).also { wireRowFixtures(it, database) }
    }

    /** 手动构造投影器时显式接入 Hilt 在生产中提供的三个行读取依赖。 */
    private fun wireRowFixtures(applier: AndroidSyncBusinessApplier, database: AndroidDatabase) {
        applier.fieldRows = fieldRowsFixture(database)
        applier.retainedFields = SyncRetainedFieldMerge(database, sqlRows, applier.fieldRows).also {
            it.aliases = AndroidSyncAliasResolver(database)
            it.resolver = SyncPagedFieldResolver(mock(SyncPagedSnapshotStore::class.java))
            it.feedConfigs = mock(SyncFeedConfigProjection::class.java)
            runBlocking { whenever(it.feedConfigs.groups(any())).thenReturn(null) }
        }
        applier.boundedArticles = mock(SyncBoundedArticleRows::class.java).also { articles ->
            runBlocking {
                org.mockito.kotlin.whenever(articles.queryById(org.mockito.kotlin.any())).thenAnswer { call ->
                    runBlocking { database.articleDao().queryById(call.getArgument(0)) }
                }
            }
        }
    }

    /** 夹具保存生产裁决器真正写入的候选，保留代次、来源和真实 GC 前证据。 */
    private fun fieldRowsFixture(database: AndroidDatabase): SyncFieldStateRows {
        val rows = mock(SyncFieldStateRows::class.java)
        val inbox = database.syncInboxDao()
        runBlocking {
            doAnswer { call ->
                val inserted = call.getArgument<List<SyncFieldCandidateEntity>>(0)
                candidates.addAll(inserted.map { it.version })
                Unit
            }.`when`(inbox).upsertFieldCandidates(anyList())
        }
        whenever(rows.current(any(), any())).thenReturn(emptyMap())
        whenever(rows.find(any())).thenAnswer { call ->
            val field = call.getArgument<SyncFieldStateRows.Field>(0)
            runBlocking { database.syncInboxDao().findFieldVersion(field.syncSpaceId, field.entityType, field.entitySyncId, field.fieldId) }
        }
        whenever(rows.candidates(any())).thenAnswer { call ->
            val input = call.getArgument<SyncFieldStateRows.Candidates>(0)
            candidates.asSequence().filter { ReaderEntityKey(it).candidates(it.fieldId) == input }.map(::record)
        }
        whenever(rows.exactValue(any(), any())).thenAnswer { call ->
            val scope = call.getArgument<SyncFieldStateRows.Candidates>(0)
            val token = call.getArgument<String>(1)
            candidates.find { ReaderEntityKey(it).candidates(it.fieldId) == scope && it.versionToken == token }?.valueJson
        }
        whenever(rows.selected(any())).thenCallRealMethod()
        return rows
    }

    /** 与磁盘读取器相同的字段格式，让候选与胜者路径使用真实解码器。 */
    private fun record(row: SyncFieldVersionEntity) = SyncSnapshotRecord("FIELD_VERSION", row.versionToken, buildJsonObject {
        put("syncSpaceId", row.syncSpaceId)
        put("entityType", row.entityType)
        put("entitySyncId", row.entitySyncId)
        put("fieldId", row.fieldId)
        put("entityGeneration", row.entityGeneration)
        put("versionToken", row.versionToken)
        put("sourceOperationId", JsonPrimitive(row.sourceOperationId))
        put("valueJson", row.valueJson)
        put("updatedAt", row.updatedAt)
        put("causalContextJson", JsonPrimitive(row.causalContextJson))
        put("logicalClock", JsonPrimitive(row.logicalClock))
    })

    @Test
    fun groupCreationAllocatesLocalIdentity() {
        runBlocking {
            val (database, operation) = groupFixture()
            `when`(operation.operationType).thenReturn(SyncMutationType.UPSERT.name)
            `when`(operation.payloadJson).thenReturn("{\"fields\":{\"name\":\"new\"}}")
            `when`(database.syncIdentityMappingDao().findBySyncId("space", "group", "remote-group")).thenReturn(null)
            var inserted: List<Group> = emptyList()
            val groups = database.groupDao()
            doAnswer { invocation -> inserted = invocation.getArgument(0); Unit }
                .`when`(groups).insertAll(anyList())
            createApplier(database).apply(operation)
            assertEquals("new", inserted.single().name)
            assertEquals(7, inserted.single().accountId)
            assertNotEquals("remote-group", inserted.single().id)
        }
    }

    @Test
    fun groupRenameUsesStableMappingAndCurrentAccount() {
        runBlocking {
            val (database, operation) = groupFixture()
            val group = Group("local-group", "old", 7)
            `when`(database.syncIdentityMappingDao().findBySyncId("space", "group", "remote-group"))
                .thenReturn(SyncIdentityMappingEntity("space", "group", group.id, "remote-group", createdAt = 1, updatedAt = 1))
            `when`(database.groupDao().queryById(group.id)).thenReturn(group)
            createApplier(database).apply(operation)
            verify(database.groupDao()).update(group.copy(name = "new"))
            verify(database.groupDao(), never()).insertAll(anyList())
        }
    }

    @Test
    fun groupFromAnotherAccountCannotBeRenamed() {
        runBlocking {
            val (database, operation) = groupFixture()
            val group = Group("local-group", "old", 99)
            `when`(database.syncIdentityMappingDao().findBySyncId("space", "group", "remote-group"))
                .thenReturn(SyncIdentityMappingEntity("space", "group", group.id, "remote-group", createdAt = 1, updatedAt = 1))
            `when`(database.groupDao().queryById(group.id)).thenReturn(group)
            assertThrows(IllegalStateException::class.java) {
                runBlocking { createApplier(database).apply(operation) }
            }
        }
    }

    @Test
    fun deletedGroupIgnoresOldGeneration() {
        runBlocking {
            val (database, operation) = groupFixture()
            `when`(database.syncInboxDao().findTombstone("space", "group", "remote-group"))
                .thenReturn(SyncTombstoneEntity("space", "group", "remote-group", 0, "tombstone", updatedAt = 1))
            createApplier(database).apply(operation)
            verify(database, never()).groupDao()
        }
    }

    @Test
    fun groupDeletionRemovesLocalRowAndRecordsTombstone() {
        runBlocking {
            val (database, operation) = groupFixture()
            val group = Group("local-group", "old", 7)
            `when`(operation.operationType).thenReturn(SyncMutationType.GLOBAL_DELETE.name)
            `when`(database.syncIdentityMappingDao().findBySyncId("space", "group", "remote-group"))
                .thenReturn(SyncIdentityMappingEntity("space", "group", group.id, "remote-group", createdAt = 1, updatedAt = 1))
            `when`(database.groupDao().queryById(group.id)).thenReturn(group)
            `when`(database.feedDao().queryByGroupId(7, group.id)).thenReturn(emptyList())

            createApplier(database).apply(operation)
            verify(database.groupDao()).delete(group)
        }
    }

    @Test
    fun feedCreationDefersWhenGroupMappingMissing() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val operation = mock(SyncOperationEntity::class.java)
            stubSupportedSchema(operation)
            `when`(operation.entityType).thenReturn("feed")
            `when`(operation.operationType).thenReturn(SyncMutationType.UPSERT.name)
            `when`(operation.payloadJson).thenReturn("{\"fields\":{\"name\":\"Tech\",\"url\":\"https://example.com/rss\",\"groupSyncId\":\"group-sync-1\"}}")
            `when`(operation.syncSpaceId).thenReturn("space")
            `when`(operation.entitySyncId).thenReturn("feed-sync-1")
            `when`(operation.actorIncarnationId).thenReturn("actor")
            `when`(operation.replicationLaneId).thenReturn("LIBRARY")
            `when`(operation.sequence).thenReturn(1L)
            `when`(database.syncRuntimeDao().findBindingBySpace("space"))
                .thenReturn(SyncLocalSpaceBindingEntity(7, "space", "ACTIVE", createdAt = 1, updatedAt = 1))
            `when`(database.syncInboxDao().findTombstone("space", "feed", "feed-sync-1")).thenReturn(null)
            `when`(database.syncIdentityMappingDao().findBySyncId("space", "group", "group-sync-1")).thenReturn(null)
            whenever(database.syncInboxDao().findTombstone("space", "group", "group-sync-1")).thenReturn(null)
            whenever(database.syncIdentityMappingDao().findBySyncId("space", "feed", "feed-sync-1")).thenReturn(null)
            `when`(database.syncAliasDao().listEdges("space", "feed")).thenReturn(emptyList())
            `when`(database.groupDao().queryAll(7)).thenReturn(
                listOf(Group("local-default", "Default", 7))
            )

            assertThrows(SyncApplyDeferredException::class.java) {
                runBlocking { createApplier(database).apply(operation) }
            }
        }
    }

    @Test
    fun feedCreationSucceedsWithResolvedGroup() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val operation = mock(SyncOperationEntity::class.java)
            stubSupportedSchema(operation)
            `when`(operation.entityType).thenReturn("feed")
            `when`(operation.operationType).thenReturn(SyncMutationType.UPSERT.name)
            `when`(operation.payloadJson).thenReturn("{\"fields\":{\"name\":\"Tech News\",\"url\":\"https://example.com/rss\",\"groupSyncId\":\"group-sync-1\",\"sourceType\":\"RSS\"}}")
            `when`(operation.syncSpaceId).thenReturn("space")
            `when`(operation.entitySyncId).thenReturn("feed-sync-1")
            `when`(operation.actorIncarnationId).thenReturn("actor")
            `when`(operation.replicationLaneId).thenReturn("LIBRARY")
            `when`(operation.sequence).thenReturn(1L)
            `when`(database.syncRuntimeDao().findBindingBySpace("space"))
                .thenReturn(SyncLocalSpaceBindingEntity(7, "space", "ACTIVE", createdAt = 1, updatedAt = 1))
            `when`(database.syncInboxDao().findTombstone("space", "feed", "feed-sync-1")).thenReturn(null)

            val group = Group("local-group-1", "Tech", 7)
            `when`(database.syncIdentityMappingDao().findBySyncId("space", "group", "group-sync-1"))
                .thenReturn(SyncIdentityMappingEntity("space", "group", group.id, "group-sync-1", createdAt = 1, updatedAt = 1))
            `when`(database.groupDao().queryById(group.id)).thenReturn(group)
            `when`(database.groupDao().queryAll(7)).thenReturn(listOf(group))
            `when`(database.syncIdentityMappingDao().findBySyncId("space", "feed", "feed-sync-1")).thenReturn(null)
            `when`(database.syncAliasDao().listEdges("space", "feed")).thenReturn(emptyList())

            var insertedFeeds: List<Feed> = emptyList()
            val feedDao = database.feedDao()
            doAnswer { invocation ->
                insertedFeeds = invocation.getArgument(0)
                Unit
            }.`when`(feedDao).insertAll(anyList())

            createApplier(database).apply(operation)
            assertEquals("Tech News", insertedFeeds.single().name)
            assertEquals("local-group-1", insertedFeeds.single().groupId)
        }
    }

    @Test
    fun feedRelationUpdateChangesGroupId() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val operation = operation()
            whenever(database.syncInboxDao().findTombstone("space", "feed", "feed-sync-1")).thenReturn(null)
            `when`(database.syncRuntimeDao().findBindingBySpace("space"))
                .thenReturn(SyncLocalSpaceBindingEntity(7, "space", "ACTIVE", createdAt = 1, updatedAt = 1))

            val feed = Feed("local-feed-1", "Tech", null, "https://example.com/rss", "local-group-1", 7, false, false, false, SourceType.RSS)
            val newGroup = Group("local-group-2", "New Group", 7)
            `when`(database.syncIdentityMappingDao().findBySyncId("space", "feed", "feed-sync-1"))
                .thenReturn(SyncIdentityMappingEntity("space", "feed", feed.id, "feed-sync-1", canonicalKey = "feed:v1:original", createdAt = 1, updatedAt = 1))
            `when`(database.syncIdentityMappingDao().findBySyncId("space", "group", "group-sync-2"))
                .thenReturn(SyncIdentityMappingEntity("space", "group", newGroup.id, "group-sync-2", createdAt = 1, updatedAt = 1))
            `when`(database.feedDao().queryById(feed.id)).thenReturn(feed)
            `when`(database.groupDao().queryById(newGroup.id)).thenReturn(newGroup)

            var updatedFeeds: List<Feed> = emptyList()
            val feedDao = database.feedDao()
            doAnswer { invocation ->
                updatedFeeds = invocation.getArgument(0)
                Unit
            }.`when`(feedDao).updateAll(anyList())

            createApplier(database).apply(operation)
            assertEquals("local-group-2", updatedFeeds.single().groupId)
            // 变更所属分组不得把历史候选键升级成基于当前 URL 的 v2。
            org.mockito.kotlin.verify(database.syncIdentityMappingDao(), org.mockito.kotlin.never())
                .update(org.mockito.kotlin.any())
        }
    }

    private suspend fun groupFixture(): Pair<AndroidDatabase, SyncOperationEntity> {
        val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
        val operation = mock(SyncOperationEntity::class.java)
        stubSupportedSchema(operation)
        `when`(operation.entityType).thenReturn("group")
        `when`(operation.operationType).thenReturn(SyncMutationType.FIELD_SET.name)
        `when`(operation.payloadJson).thenReturn("{\"field\":\"name\",\"value\":\"new\"}")
        `when`(operation.syncSpaceId).thenReturn("space")
        `when`(operation.entitySyncId).thenReturn("remote-group")
        `when`(operation.actorIncarnationId).thenReturn("actor")
        `when`(operation.replicationLaneId).thenReturn("LIBRARY")
        `when`(operation.operationId).thenReturn("operation")
        `when`(operation.sequence).thenReturn(1L)
        `when`(database.syncRuntimeDao().findBindingBySpace("space"))
            .thenReturn(SyncLocalSpaceBindingEntity(7, "space", "ACTIVE", createdAt = 1, updatedAt = 1))
        `when`(database.syncInboxDao().findTombstone("space", "group", "remote-group")).thenReturn(null)
        `when`(database.syncInboxDao().findFieldVersion("space", "group", "remote-group", "name")).thenReturn(null)
        `when`(database.syncAliasDao().listEdges("space", "group")).thenReturn(emptyList())
        return database to operation
    }

    @Test
    fun unsupportedRelationRemainsDeferredWithoutWritingBusinessState() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val operation = mock(SyncOperationEntity::class.java)
            stubSupportedSchema(operation)
            `when`(operation.entityType).thenReturn("unknown_entity")
            `when`(operation.operationType).thenReturn(SyncMutationType.RELATION_SET.name)
            `when`(operation.payloadJson).thenReturn("{}")
            `when`(operation.syncSpaceId).thenReturn("space")
            `when`(database.syncRuntimeDao().findBindingBySpace("space"))
                .thenReturn(SyncLocalSpaceBindingEntity(7, "space", "ACTIVE", createdAt = 1, updatedAt = 1))
            assertThrows(SyncApplyDeferredException::class.java) {
                runBlocking { createApplier(database).apply(operation) }
            }
        }
    }

    @Test
    fun malformedPayloadCannotBecomeSuccessfulNoOp() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val operation = mock(SyncOperationEntity::class.java)
            stubSupportedSchema(operation)
            `when`(operation.entityType).thenReturn(SyncEntityType.ARTICLE.wireName)
            `when`(operation.operationType).thenReturn(SyncMutationType.FIELD_SET.name)
            `when`(operation.payloadJson).thenReturn("not json")
            `when`(operation.syncSpaceId).thenReturn("space")
            `when`(operation.entitySyncId).thenReturn("article")
            `when`(database.syncRuntimeDao().findBindingBySpace("space"))
                .thenReturn(SyncLocalSpaceBindingEntity(7, "space", "ACTIVE", createdAt = 1, updatedAt = 1))
            `when`(
                database.syncInboxDao().findTombstone(
                    "space",
                    SyncEntityType.ARTICLE.wireName,
                    "article",
                )
            ).thenReturn(null)
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { createApplier(database).apply(operation) }
            }
        }
    }

    /** 文章与映射只建一次，用真实 DAO 调用次数检查多字段投影的读写边界。 */
    private suspend fun articleFixture(database: AndroidDatabase): Article {
        val feed = Feed(id = "f1", name = "Feed", url = "https://example.org/rss", groupId = "g1", accountId = 7)
        val article = Article(id = "local-art-1", date = Date(1_000_000L), title = "Test", author = "Writer",
            rawDescription = "", shortDescription = "", link = "https://example.org/1", feedId = feed.id, accountId = 7,
            isStarred = true, isUnread = true)
        whenever(database.syncInboxDao().findTombstone("space", "article", "remote-art-1")).thenReturn(null)
        whenever(database.syncIdentityMappingDao().findBySyncId("space", "article", "remote-art-1"))
            .thenReturn(SyncIdentityMappingEntity("space", "article", article.id, "remote-art-1", createdAt = 1, updatedAt = 1))
        whenever(database.syncRuntimeDao().findBindingBySpace("space"))
            .thenReturn(SyncLocalSpaceBindingEntity(7, "space", "ACTIVE", createdAt = 1, updatedAt = 1))
        whenever(database.articleDao().queryById(article.id)).thenReturn(ArticleWithFeed(article, feed))
        return article
    }

    private val field = SyncFieldStateRows.Field("space", "article", "remote-art-1", "isStarred")
    private val primaryScope = SyncFieldStateRows.Candidates(field, 0L)
    private val aliasScope = SyncFieldStateRows.Candidates(field.copy(entitySyncId = "article-b"), 0L)
    private val revokedAliases = setOf("bad-op-1", "bad-op-2")

    /** 被撤销的操作仍是当前胜者，只有它可以触发恢复。 */
    private suspend fun revoked(database: AndroidDatabase): SyncFieldVersionEntity {
        val current = SyncFieldVersionEntity("space", "article", "remote-art-1", "isStarred", 0,
            SyncVersionToken.operation("revoked", "ARTICLE_STATE", 1), "bad-op-1", "true", 1000)
        whenever(database.syncInboxDao().findFieldVersion("space", "article", "remote-art-1", "isStarred"))
            .thenReturn(current)
        whenever(database.syncInboxDao().findRollbackBaseline("space", "article", "remote-art-1", 0, "isStarred"))
            .thenReturn(null)
        return current
    }

    @Test
    fun rollbackRestoresBaselineWhenNoCandidateSurvives() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val article = articleFixture(database)
            revoked(database)
            whenever(database.syncInboxDao().findRollbackBaseline("space", "article", "remote-art-1", 0, "isStarred"))
                .thenReturn(SyncFieldRollbackBaselineEntity("space", "article", "remote-art-1", 0, "isStarred", "false"))
            createApplier(database).rollbackField(primaryScope, setOf("bad-op-1"))
            verify(database.syncInboxDao()).deleteFieldVersion("space", "article", "remote-art-1", "isStarred")
            verify(database.articleDao()).update(article.copy(isStarred = false))
        }
    }

    @Test
    fun rollbackKeepsCompactedWinnerOriginWithoutScanningSpace() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val article = articleFixture(database)
            val rejected = revoked(database)
            val retained = rejected.copy(versionToken = SyncVersionToken.operation("other", "ARTICLE_STATE", 2),
                sourceOperationId = null, valueJson = "false", causalContextJson = "{}", logicalClock = 2L)
            // 真正压缩后的候选只保留 token 与证据；同一作者的旧操作即使时钟更大也不能胜出。
            val older = retained.copy(versionToken = SyncVersionToken.operation("other", "ARTICLE_STATE", 1),
                sourceOperationId = "older", valueJson = "true", logicalClock = 10L)
            candidates += listOf(rejected, older, retained, retained.copy(entityGeneration = 1, valueJson = "true"))
            createApplier(database).rollbackField(primaryScope, setOf("bad-op-1"))
            val saved = argumentCaptor<SyncFieldVersionEntity>()
            verify(database.syncInboxDao()).upsertFieldVersion(saved.capture())
            assertEquals(retained, saved.firstValue.copy(updatedAt = retained.updatedAt))
            verify(database.articleDao()).update(article.copy(isStarred = false))
            verify(database.syncInboxDao(), never()).listAppliedInbox(any())
            verify(database.syncOperationDao(), never()).findById(any())
        }
    }

    /** 撤销的 C 只观察了 A。撤销前 A 被淘汰，B 的时钟高于 C；撤销后 A 应重新击败 B。 */
    @Test
    fun losingProvisionalSourceStillRequiresReelection() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val article = articleFixture(database).copy(isStarred = false)
            val feed = Feed(id = article.feedId, name = "Feed", url = "https://example.org/rss", groupId = "g1", accountId = 7)
            whenever(database.articleDao().queryById(article.id)).thenReturn(ArticleWithFeed(article, feed))
            val lane = "ARTICLE_STATE"
            val a = SyncFieldVersionEntity("space", "article", "remote-art-1", "isStarred", 0,
                SyncVersionToken.operation("A", lane, 1), "a", "true", 1, "{}", 10)
            val b = a.copy(versionToken = SyncVersionToken.operation("B", lane, 1), sourceOperationId = "b",
                valueJson = "false", logicalClock = 9)
            val c = a.copy(versionToken = SyncVersionToken.operation("C", lane, 1), sourceOperationId = "c", logicalClock = 1,
                causalContextJson = """{"schemaVersion":1,"lanes":[{"replicationLaneId":"ARTICLE_STATE","actors":[{"actorIncarnationId":"A","prefix":1}]}]}""")
            candidates += listOf(a, b, c)
            val applier = createApplier(database)
            val before = applier.retainedFields.resolver.resolveRecords("isStarred", { candidates.asSequence().map(::record) })
            assertEquals(JsonPrimitive(b.versionToken), before.value.getValue("versionToken"))
            val inbox = database.syncInboxDao()
            whenever(inbox.findFieldVersion("space", "article", a.entitySyncId, a.fieldId)).thenReturn(b)
            whenever(inbox.findRollbackBaseline("space", "article", a.entitySyncId, 0L, a.fieldId)).thenReturn(null)
            whenever(inbox.listAppliedProvisionalInbox("space"))
                .thenReturn(listOf(SyncProvisionalEffect("c", "C", lane, 1L, "FIELD_SET", "peer", 1L)))
            whenever(inbox.provisionalFields("space"))
                .thenReturn(listOf(SyncProvisionalField("c", "article", a.entitySyncId, a.fieldId, 0L)))
            whenever(database.inTransaction()).thenReturn(true)
            whenever(inbox.findCoverage("space", lane, "C")).thenReturn(null)
            val coordinator = SyncRemoteApplyCoordinator(database, mock(SyncOperationAuthority::class.java), applier)
            val event = SyncAuthProtocolObject(authObjectId = "revoke", syncSpaceId = "space", authEpoch = 1L,
                objectType = SyncAuthObjectType.MEMBER_REVOKE, authorDeviceId = "owner", ownerDeviceId = "owner",
                targetDeviceId = "peer", revokeCutoffByActorLane = emptyMap(), payloadJson = "{}",
                payloadHash = "hash", signingDigest = "digest", authorSignature = "signature")
            assertEquals(listOf("c"), coordinator.rollbackAuthorization(event, 2L))
            val saved = argumentCaptor<SyncFieldVersionEntity>()
            verify(inbox).upsertFieldVersion(saved.capture())
            assertEquals(a, saved.firstValue.copy(updatedAt = a.updatedAt))
            verify(database.articleDao()).update(article.copy(isStarred = true))
        }
    }

    @Test
    fun revokingOldCandidateCannotRewriteRevivedGeneration() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val current = revoked(database).copy(entityGeneration = 1L, sourceOperationId = "revived")
            val inbox = database.syncInboxDao()
            whenever(inbox.findFieldVersion("space", "article", current.entitySyncId, current.fieldId)).thenReturn(current)
            createApplier(database).rollbackField(primaryScope, setOf("bad-op-1"))
            verify(inbox, never()).upsertFieldVersion(any())
            verify(inbox, never()).deleteFieldVersion(any(), any(), any(), any())
            verify(database, never()).articleDao()
        }
    }

    @Test
    fun articleUpsertUsesOneHistoryPassAndOneBusinessWrite() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val article = articleFixture(database)
            val prior = SyncFieldVersionEntity("space", "article", "remote-art-1", "title", 0,
                SyncVersionToken.operation("known", "ARTICLE_STATE", 1), "known-source", "\"Retained\"", 1000, "{}", 5L)
            candidates += prior
            val op = operation().copy(entityType = "article", entitySyncId = "remote-art-1", replicationLaneId = "ARTICLE_STATE",
                operationType = "UPSERT", payloadJson = """{"fields":{"title":"New","isUnread":false,"author":null}}""")
            createApplier(database).apply(op)
            verify(database.articleDao()).queryById(article.id)
            // 标题保留历史胜者；已读和作者采用本次操作的值。
            verify(database.articleDao()).update(article.copy(title = "Retained", isUnread = false, author = null))
            val saved = argumentCaptor<List<SyncFieldVersionEntity>>()
            verify(database.syncInboxDao()).upsertFieldVersionRows(saved.capture())
            val origins = saved.firstValue.associate { it.fieldId to it.sourceOperationId }
            assertEquals(mapOf("title" to "known-source", "isUnread" to op.operationId, "author" to op.operationId), origins)
            val scans = argumentCaptor<SyncSnapshotSqlRows.Selection>()
            verify(sqlRows, org.mockito.kotlin.times(2)).forEachRowId(scans.capture(), any())
            assertEquals(1, scans.allValues.count { "sync_operation_log" in it.sql })
            assertEquals(1, scans.allValues.count { "sync_outbox" in it.sql })
            scans.allValues.forEach { assertEquals(listOf("space", "article", "remote-art-1", 0L), it.arguments.toList()) }
            verify(database.syncInboxDao(), never()).upsertFieldVersion(any())
        }
    }

    @Test
    fun filterExplicitNullClearsSubscriptionWithoutDiscardingOtherProperties() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val rule = ArticleFilterRule("rule", "news", feedId = "old-feed", feedName = "Old", enabled = false)
            val op = operation().copy(entityType = "filter_rule", entitySyncId = "rule-sync", replicationLaneId = "CONFIG",
                operationType = "UPSERT", payloadJson = """{"fields":{"feedSyncId":null,"feedGeneration":null,"feedName":null}}""")
            whenever(filterRules.getAll()).thenReturn(listOf(rule))
            whenever(database.syncInboxDao().findTombstone("space", "filter_rule", "rule-sync")).thenReturn(null)
            whenever(database.syncIdentityMappingDao().findBySyncId("space", "filter_rule", "rule-sync"))
                .thenReturn(SyncIdentityMappingEntity("space", "filter_rule", rule.id, "rule-sync", createdAt = 1, updatedAt = 1))
            whenever(database.syncIdentityMappingDao().findByLocalId("space", "feed", "old-feed"))
                .thenReturn(SyncIdentityMappingEntity("space", "feed", "old-feed", "feed-sync", createdAt = 1, updatedAt = 1))
            createApplier(database).apply(op)
            verify(filterRules).getAll()
            verify(filterRules).upsert(rule.copy(feedId = null, feedName = null))
            verify(database.syncIdentityMappingDao()).findByLocalId("space", "feed", "old-feed")
        }
    }

    @Test
    fun malformedRollbackDoesNotRecordFalseSuccess() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            articleFixture(database)
            revoked(database)
            whenever(database.syncInboxDao().findRollbackBaseline("space", "article", "remote-art-1", 0, "isStarred"))
                .thenReturn(SyncFieldRollbackBaselineEntity("space", "article", "remote-art-1", 0, "isStarred", "42"))
            assertThrows(SyncRebaseUnsafeException::class.java) {
                runBlocking { createApplier(database).rollbackField(primaryScope, setOf("bad-op-1")) }
            }
            verify(database.articleDao(), never()).update(any())
            verify(database.syncInboxDao(), never()).deleteFieldVersion(any(), any(), any(), any())
        }
    }

    /** A 没有自己的本机行，须从同代组件找到 B 的业务行。 */
    private suspend fun aliasArticle(database: AndroidDatabase): Article {
        val article = articleFixture(database)
        val mapping = SyncIdentityMappingEntity("space", "article", article.id, "article-b", createdAt = 1, updatedAt = 1)
        whenever(database.syncIdentityMappingDao().findBySyncId("space", "article", "remote-art-1")).thenReturn(null)
        whenever(database.syncIdentityMappingDao().findBySyncId("space", "article", "article-b")).thenReturn(mapping)
        whenever(database.syncInboxDao().findTombstone("space", "article", "article-b")).thenReturn(null)
        val sql = database.openHelper.writableDatabase
        whenever(sql.query(org.mockito.ArgumentMatchers.startsWith("SELECT aliasSyncId"), any())).thenAnswer {
            val cursor = mock(Cursor::class.java)
            whenever(cursor.moveToNext()).thenReturn(true, true, false)
            whenever(cursor.getString(0)).thenReturn("remote-art-1", "article-b")
            cursor
        }
        return article
    }

    @Test
    fun revokingAliasKeepsIndependentWinnerButProjectsSurvivingComponent() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val article = aliasArticle(database)
            val rejected = revoked(database)
            val a = rejected.copy(versionToken = SyncVersionToken.operation("writer", "ARTICLE_STATE", 1),
                sourceOperationId = "a-prior", valueJson = "true", causalContextJson = "{}", logicalClock = 1)
            val b = a.copy(entitySyncId = "article-b", versionToken = SyncVersionToken.operation("writer", "ARTICLE_STATE", 2),
                sourceOperationId = "b-valid", valueJson = "false", logicalClock = 2)
            candidates += listOf(rejected, a, b)
            createApplier(database).rollbackField(primaryScope, setOf("bad-op-1"))
            val saved = argumentCaptor<SyncFieldVersionEntity>()
            verify(database.syncInboxDao()).upsertFieldVersion(saved.capture())
            assertEquals(a, saved.firstValue.copy(updatedAt = a.updatedAt))
            verify(database.articleDao()).update(article.copy(isStarred = false))
        }
    }

    @Test
    fun emptyUpsertCannotSucceedOnAnExistingArticleOrFeed() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            articleFixture(database)
            val feed = Feed(id = "feed", name = "Feed", url = "https://example.org/rss", groupId = "g1", accountId = 7)
            whenever(database.syncInboxDao().findTombstone("space", "feed", "feed-sync-1")).thenReturn(null)
            whenever(database.syncIdentityMappingDao().findBySyncId("space", "feed", "feed-sync-1"))
                .thenReturn(SyncIdentityMappingEntity("space", "feed", feed.id, "feed-sync-1", createdAt = 1, updatedAt = 1))
            whenever(database.feedDao().queryById(feed.id)).thenReturn(feed)
            val applier = createApplier(database)
            val empty = operation().copy(operationType = "UPSERT", payloadJson = """{"fields":{}}""")
            assertThrows(SyncApplyDeferredException::class.java) { runBlocking { applier.apply(empty) } }
            val article = empty.copy(entityType = "article", entitySyncId = "remote-art-1", replicationLaneId = "ARTICLE_STATE")
            assertThrows(SyncApplyDeferredException::class.java) { runBlocking { applier.apply(article) } }
            verify(database.syncInboxDao(), never()).upsertFieldVersionRows(anyList())
        }
    }

    @Test
    fun filterWithoutFeedCannotCarryANonNullGeneration() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val op = operation().copy(entityType = "filter_rule", entitySyncId = "rule-sync", replicationLaneId = "CONFIG",
                operationType = "UPSERT", payloadJson = """{"fields":{"keyword":"news","feedSyncId":null,"feedGeneration":3}}""")
            whenever(database.syncInboxDao().findTombstone("space", "filter_rule", "rule-sync")).thenReturn(null)
            whenever(database.syncIdentityMappingDao().findBySyncId("space", "filter_rule", "rule-sync")).thenReturn(null)
            assertThrows(SyncApplyDeferredException::class.java) { runBlocking { createApplier(database).apply(op) } }
            verify(filterRules, never()).upsert(any())
            verify(database.syncInboxDao(), never()).upsertFieldVersionRows(anyList())
        }
    }

    @Test
    fun feedEvidenceKeepsOriginalValuesAndDerivesOnlySignedAliases() {
        val entity = ReaderEntityKey(operation())
        val payload = ReaderFieldPayload.parse("""{"fields":{"title":"News","groupId":"g","sourceType":"RSS"}}""")
        val evidence = ReaderFieldPayload.evidence(entity, "UPSERT", payload)
        assertEquals(evidence.getValue("title"), evidence.getValue("name"))
        assertEquals(evidence.getValue("groupId"), evidence.getValue("groupSyncId"))
        assertEquals(JsonPrimitive("RSS"), evidence.getValue("sourceType"))
        val relation = ReaderFieldPayload.parse("""{"feedSyncId":"feed-sync-1","targetGroupId":"g","targetGroupGeneration":2}""")
        val mapped = ReaderFieldPayload.evidence(entity, "RELATION_SET", relation)
        assertEquals(mapped.getValue("targetGroupId"), mapped.getValue("groupSyncId"))
        assertEquals(mapped.getValue("targetGroupGeneration"), mapped.getValue("groupGeneration"))
        assertThrows(SyncApplyDeferredException::class.java) {
            ReaderFieldPayload.evidence(entity.copy(id = "different-feed"), "RELATION_SET", relation)
        }
    }

    /** B 先被 SELECT 返回，但真正先写入的是 A。两者通过别名共享 B 的本机行。 */
    private fun sharedBaselineRows(database: AndroidDatabase, localId: String) {
        val sql = database.openHelper.writableDatabase
        whenever(sql.query(org.mockito.ArgumentMatchers.startsWith("SELECT a.aliasSyncId,m.localId,b.rowid"), any())).thenAnswer {
            val cursor = mock(Cursor::class.java)
            whenever(cursor.moveToNext()).thenReturn(true, true, false)
            whenever(cursor.getString(0)).thenReturn("article-b", "remote-art-1")
            whenever(cursor.getString(1)).thenReturn(localId, null)
            whenever(cursor.getLong(2)).thenReturn(2L, 1L)
            cursor
        }
    }

    @Test
    fun revokingBothAliasesRestoresStateBeforeTheFirstTemporaryWrite() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val article = aliasArticle(database).copy(isStarred = false)
            val feed = Feed(id = article.feedId, name = "Feed", url = "https://example.org/rss", groupId = "g1", accountId = 7)
            whenever(database.articleDao().queryById(article.id)).thenReturn(ArticleWithFeed(article, feed))
            sharedBaselineRows(database, article.id)
            val a = revoked(database)
            val b = a.copy(entitySyncId = "article-b", sourceOperationId = "bad-op-2",
                versionToken = SyncVersionToken.operation("revoked", "ARTICLE_STATE", 2), valueJson = "false")
            val inbox = database.syncInboxDao()
            whenever(inbox.findFieldVersion("space", "article", "article-b", "isStarred")).thenReturn(b)
            val old = SyncFieldRollbackBaselineEntity("space", "article", "remote-art-1", 0L, "isStarred", "false")
            val baselines = linkedMapOf(old.entitySyncId to old, "article-b" to old.copy(entitySyncId = "article-b", valueJson = "true"))
            whenever(inbox.findRollbackBaseline(any(), any(), any(), any(), any())).thenAnswer { call ->
                baselines[call.getArgument<String>(2)]
            }
            whenever(inbox.updateRollbackBaseline(any())).thenAnswer { call ->
                val row = call.getArgument<SyncFieldRollbackBaselineEntity>(0)
                baselines[row.entitySyncId] = row
                1
            }
            val applier = createApplier(database)
            applier.rollbackField(primaryScope, revokedAliases)
            applier.rollbackField(aliasScope, revokedAliases)
            verify(inbox).deleteFieldVersion("space", "article", "remote-art-1", "isStarred")
            verify(inbox).deleteFieldVersion("space", "article", "article-b", "isStarred")
            // A 收藏、B 取消后物理行已经是 false。任一撤销都不能再写回被污染的 true。
            verify(database.articleDao(), never()).update(any())
            verify(inbox).updateRollbackBaseline(old.copy(entitySyncId = "article-b"))
            verify(inbox, never()).upsertFieldVersion(any())
            assertNextSnapshotKeepsUnstarred(database, baselines, applier.fieldRows)
        }
    }

    /** 每个别名都保有自己的 Genesis 版本，值可以不同。 */
    private fun genesis(id: String, value: Boolean) = SyncFieldVersionEntity(
        "space", "article", id, "isStarred", 0L, SyncVersionToken.genesis(SyncVersionToken.Genesis("baseline", "ARTICLE_STATE"), id, "isStarred"),
        sourceOperationId = null, valueJson = value.toString(), updatedAt = 1L,
    )

    /** 先于修复代码生成的 V2 格式，允许单独注入已污染的旧值。 */
    private fun baselineV2(version: SyncFieldVersionEntity, raw: String = version.valueJson) =
        SyncFieldRollbackBaselineEntity("space", "article", version.entitySyncId, 0L, "isStarred", buildJsonObject {
            put("__syncRollbackBaselineV2", true)
            put("valueJson", raw)
            put("versionToken", version.versionToken)
        }.toString())

    @Test
    fun provisionalAliasCapturesItsOwnTokenAndValueInsteadOfTheSharedRow() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val shared = aliasArticle(database)
            assertEquals(true, shared.isStarred)
            val prior = genesis("article-b", false)
            val op = operation().copy(entityType = "article", entitySyncId = prior.entitySyncId, replicationLaneId = "ARTICLE_STATE",
                operationType = "FIELD_SET", payloadJson = """{"field":"isStarred","value":false}""")
            val applier = createApplier(database)
            whenever(applier.fieldRows.current(ReaderEntityKey(op), setOf("isStarred"))).thenReturn(mapOf("isStarred" to prior))
            whenever(database.syncInboxDao().findAuthorizationState(op.operationId)).thenReturn("PROVISIONAL_AUTHORIZED")
            applier.apply(op)
            verify(database.syncInboxDao()).upsertRollbackBaseline(baselineV2(prior))
        }
    }

    @Test
    fun survivingGenesisRepairsOnlyItsMatchingLegacyBaselineBeforeRecapture() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            aliasArticle(database)
            val rejected = revoked(database)
            val inbox = database.syncInboxDao()
            val a = genesis("remote-art-1", false)
            val b = genesis("article-b", false)
            candidates += listOf(a, b)
            val baselines = linkedMapOf(a.entitySyncId to baselineV2(a), b.entitySyncId to baselineV2(b, "true"))
            whenever(inbox.findFieldVersion("space", "article", b.entitySyncId, "isStarred"))
                .thenReturn(rejected.copy(entitySyncId = b.entitySyncId, sourceOperationId = "bad-op-2", valueJson = "false",
                    versionToken = SyncVersionToken.operation("revoked", "ARTICLE_STATE", 2)))
            whenever(inbox.findRollbackBaseline(any(), any(), any(), any(), any())).thenAnswer { call ->
                baselines[call.getArgument<String>(2)]
            }
            whenever(inbox.updateRollbackBaseline(any())).thenAnswer { call ->
                val row = call.getArgument<SyncFieldRollbackBaselineEntity>(0)
                baselines[row.entitySyncId] = row
                1
            }
            val applier = createApplier(database)
            // 已完成撤销的旧库不会再次回滚；单独冻结时也只能导出同 token 的真实前任值。
            assertNextSnapshotKeepsUnstarred(database, baselines, applier.fieldRows)
            applier.rollbackField(primaryScope, revokedAliases)
            applier.rollbackField(aliasScope, revokedAliases)
            verify(inbox).updateRollbackBaseline(baselineV2(b))
            val saved = argumentCaptor<SyncFieldVersionEntity>()
            verify(inbox, org.mockito.kotlin.times(2)).upsertFieldVersion(saved.capture())
            assertEquals(listOf(a, b), saved.allValues.map { it.copy(updatedAt = 1L) })
            assertEquals(baselineV2(b), baselines[b.entitySyncId])
            assertNextSnapshotKeepsUnstarred(database, baselines, applier.fieldRows)
        }
    }

    /** 以撤销事务写回的基线作为冻结视图，真实捕获两个身份的当前值和前任，再按恢复规则裁决。 */
    private suspend fun assertNextSnapshotKeepsUnstarred(
        database: AndroidDatabase,
        baselines: Map<String, SyncFieldRollbackBaselineEntity>,
        fieldRows: SyncFieldStateRows,
    ) {
        val cut = AliasCut("""{"isStarred":false}""", baselines)
        val records = captureAliases(database, fieldRows, cut).filter { it.kind == "FIELD_VERSION" }
        val captured = records.groupingBy { it.value.getValue("entitySyncId") }.eachCount()
        assertEquals(mapOf(JsonPrimitive("remote-art-1") to 2, JsonPrimitive("article-b") to 2), captured)
        val resolver = SyncPagedFieldResolver(mock(SyncPagedSnapshotStore::class.java))
        val winner = resolver.resolveRecords("isStarred", { records.asSequence() })
        assertEquals(JsonPrimitive("false"), winner.value.getValue("valueJson"))
    }

    private data class AliasCut(
        val physical: String,
        val baselines: Map<String, SyncFieldRollbackBaselineEntity> = emptyMap(),
    )

    /** 模拟冻结存储的行读取，候选生成和业务值解释使用正式 WORKING 快照捕获器。 */
    private suspend fun captureAliases(
        database: AndroidDatabase,
        fieldRows: SyncFieldStateRows,
        source: AliasCut,
    ): List<SyncSnapshotRecord> {
        val store = mock(SyncPagedSnapshotStore::class.java)
        val aliases = AndroidSyncAliasResolver(database)
        val history = mock(SyncFrozenFieldHistory::class.java)
        whenever(history.snapshot(any(), any())).thenAnswer { call ->
            val scope = call.getArgument<SyncFrozenFieldHistory.Scope>(0)
            val id = scope.entity.entitySyncId
            val versions = candidates.filter { it.entitySyncId == id }
                .associate { version -> version.fieldId to { record(version).value } }
            val prior = source.baselines[id]
            val old = if (prior == null) emptyMap() else mapOf(prior.fieldId to {
                buildJsonObject { put("valueJson", prior.valueJson) }
            })
            SyncFrozenFieldHistory.Snapshot(versions, old)
        }
        val records = mutableListOf<SyncSnapshotRecord>()
        val sink = mock(SyncSnapshotPageSink::class.java)
        whenever(sink.captureRecord(any(), any(), any())).thenAnswer { call ->
            records.add(call.getArgument<SyncSnapshotRecord>(2))
        }
        val writer = SyncSnapshotPageWriter(SyncSnapshotPageWriter.Options("next-bundle", sink, deferPages = true))
        val capture = SyncPagedSnapshotCapture(database, sqlRows)
        capture.aliases = aliases
        capture.feedConfigs = SyncPagedFeedConfig(database, store, aliases)
        capture.history = history
        capture.fieldRows = fieldRows
        val cut = SyncGenesisCut("space", "session", "next-baseline", "cut", 1L, emptyMap())
        val entity = SyncGenesisProjectionEntity("article", "article-b", 0L, source.physical)
        capture.appendEntity(SyncPagedSnapshotCapture.Entity(SyncPagedSnapshotCapture.Context(cut, writer), "ARTICLE_STATE", entity))
        return records
    }

    /** A 的临时收藏正在物化，B 的独立 Genesis 未收藏。安装原始身份字段后撤销 A，不能复活收藏。 */
    @Test
    fun workingCaptureDoesNotPromoteAnotherAliasesTemporaryStar() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val article = aliasArticle(database)
            val temporary = revoked(database).copy(causalContextJson = """{"schemaVersion":1,"lanes":[]}""", logicalClock = 2L)
            val prior = genesis(temporary.entitySyncId, false)
            val b = genesis("article-b", false)
            candidates += listOf(temporary, b)
            val applier = createApplier(database)
            val source = AliasCut("""{"isStarred":true}""", mapOf(prior.entitySyncId to baselineV2(prior)))
            val records = captureAliases(database, applier.fieldRows, source)
            val entityB = records.single { it.kind == "ENTITY" && it.value["entitySyncId"] == JsonPrimitive(b.entitySyncId) }
            assertEquals(JsonPrimitive(false), entityB.value.getValue("fields").jsonObject["isStarred"])
            val versions = records.filter { it.kind == "FIELD_VERSION" }
            val own = versions.single { it.value["entitySyncId"] == JsonPrimitive(b.entitySyncId) }
            assertEquals(JsonPrimitive(b.versionToken), own.value["versionToken"])
            assertEquals(JsonPrimitive("false"), own.value["valueJson"])
            val before = applier.retainedFields.resolver.resolveRecords("isStarred", { versions.asSequence() })
            assertEquals(JsonPrimitive(temporary.versionToken), before.value["versionToken"])
            candidates.clear()
            installAliasVersions(database, versions, applier.retainedFields.resolver)
            applier.rollbackField(primaryScope, setOf("bad-op-1"))
            verify(database.articleDao()).update(article.copy(isStarred = false))
        }
    }

    /** 恢复阶段仅替换页索引、来源日志与事务介质；寄存器写入走正式分页恢复逻辑。 */
    private suspend fun installAliasVersions(
        database: AndroidDatabase,
        versions: List<SyncSnapshotRecord>,
        resolver: SyncPagedFieldResolver,
    ) {
        val entries = versions.groupBy { it.value.getValue("entitySyncId") }.values.flatMap { group ->
            val winner = resolver.resolveRecords("isStarred", { group.asSequence() })
            group.map { SyncSnapshotFieldIndex.Entry(it, if (it === group.last()) winner else null, 0L) }
        }
        val index = mock(SyncSnapshotFieldIndex::class.java)
        whenever(index.entries(any())).thenReturn(entries.asSequence())
        val batches = mock(SyncSnapshotReaderBatches::class.java)
        whenever(batches.applyFields(any(), any(), any())).thenAnswer { call ->
            val rows = call.getArgument<Sequence<SyncSnapshotFieldIndex.Entry>>(1)
            val write = call.getArgument<suspend (List<SyncSnapshotFieldIndex.Entry>) -> Unit>(2)
            runBlocking { write(rows.toList()) }
        }
        val source = mock(Cursor::class.java)
        whenever(source.moveToNext()).thenReturn(true, false)
        whenever(source.getString(1)).thenReturn("bad-op-1")
        whenever(database.openHelper.readableDatabase.query(org.mockito.ArgumentMatchers.startsWith("WITH requested"), any()))
            .thenReturn(source)
        val manifest = mock(SyncPagedSnapshotManifest::class.java)
        whenever(manifest.syncSpaceId).thenReturn("space")
        whenever(manifest.snapshotBundleId).thenReturn("next-bundle")
        val restore = SyncPagedFieldRestore(database, index)
        restore.batches = batches
        restore.restore(SyncPagedFieldRestore.Options(manifest, "ARTICLE_STATE", 3L))
        // 模拟批写事务的持久结果，撤销必须从实际保留的候选里重新选举，不能只提供胜者。
        val restored = argumentCaptor<List<SyncFieldVersionEntity>>()
        val winners = argumentCaptor<List<SyncFieldVersionEntity>>()
        val inbox = database.syncInboxDao()
        verify(batches).saveRegisters(restored.capture(), winners.capture())
        candidates.addAll(restored.firstValue)
        val current = winners.firstValue.single { it.entitySyncId == "remote-art-1" }
        assertEquals("bad-op-1", current.sourceOperationId)
        whenever(inbox.findFieldVersion("space", "article", current.entitySyncId, current.fieldId)).thenReturn(current)
    }

    @Test
    fun aliasWithoutRegisterOrPredecessorDoesNotInventATemporaryGenesis() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val article = aliasArticle(database)
            sharedBaselineRows(database, article.id)
            val first = genesis("remote-art-1", false)
            val temporary = revoked(database).copy(causalContextJson = """{"schemaVersion":1,"lanes":[]}""", logicalClock = 2L)
            candidates += listOf(first, temporary)
            val rows = fieldRowsFixture(database)
            val source = AliasCut("""{"isStarred":true,"title":"Reader"}""")
            val records = captureAliases(database, rows, source)
            val b = records.filter { it.value["entitySyncId"] == JsonPrimitive("article-b") }
            val fields = b.single { it.kind == "ENTITY" }.value.getValue("fields").jsonObject
            assertEquals(JsonPrimitive("Reader"), fields["title"])
            assertEquals(false, "isStarred" in fields)
            assertEquals(false, b.any { it.value["fieldId"] == JsonPrimitive("isStarred") })
        }
    }

    /** 同一物理行已有两个别名的不同正文，A 还留有旧版误复制的 B 引用。 */
    @Test
    fun aliasBodiesKeepOnlyTheirMatchingReferences() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            aliasArticle(database)
            val a = SyncBlobReferenceEntity("space", "ARTICLE_STATE", "article", "remote-art-1", 0L,
                SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND, "a".repeat(64), 1L)
            val b = a.copy(ownerEntitySyncId = "article-b", hash = "b".repeat(64))
            val blobs = database.syncBlobDao()
            whenever(blobs.listReferencesForOwner("space", "ARTICLE_STATE", "article", a.ownerEntitySyncId, 0L))
                .thenReturn(listOf(a, a.copy(hash = b.hash)))
            whenever(blobs.listReferencesForOwner("space", "ARTICLE_STATE", "article", b.ownerEntitySyncId, 0L))
                .thenReturn(listOf(b))
            val field = SYNC_ARTICLE_FULL_CONTENT_FIELD
            candidates += genesis(a.ownerEntitySyncId, false).copy(fieldId = field, valueJson = JsonPrimitive(a.hash).toString(),
                versionToken = SyncVersionToken.genesis(SyncVersionToken.Genesis("baseline", "ARTICLE_STATE"), a.ownerEntitySyncId, field))
            val cut = AliasCut("""{"fullContentHash":"${b.hash}"}""")
            val records = captureAliases(database, fieldRowsFixture(database), cut)
            val owners = records.filter { it.kind == "ENTITY" }.associateBy { it.value.getValue("entitySyncId").jsonPrimitive.content }
            for (ref in listOf(a, b)) {
                val fields = owners.getValue(ref.ownerEntitySyncId).value.getValue("fields").jsonObject
                assertEquals(JsonPrimitive(ref.hash), fields["fullContentHash"])
            }
            assertOnlyMatchingBodyReference(database, owners.getValue(a.ownerEntitySyncId), a)
        }
    }

    /** 用真实捕获的实体检查下一次清单计数不再包含旧引用。 */
    private fun assertOnlyMatchingBodyReference(
        database: AndroidDatabase,
        owner: SyncSnapshotRecord,
        body: SyncBlobReferenceEntity,
    ) {
        val store = mock(SyncPagedSnapshotStore::class.java)
        val source = SyncSnapshotMetadataSource(database, sqlRows, store)
        val filter = SyncPagedSnapshotStore.RecordFilter("bundle", "ARTICLE_STATE", "ENTITY", "article", body.ownerEntitySyncId, 0L)
        whenever(store.records(filter)).thenReturn(sequenceOf(owner))
        val sink = mock(SyncSnapshotPageSink::class.java)
        val writer = SyncSnapshotPageWriter(SyncSnapshotPageWriter.Options("bundle", sink, deferPages = true))
        val row = buildJsonObject {
            put("ownerEntityType", "article")
            put("ownerEntitySyncId", body.ownerEntitySyncId)
            put("ownerEntityGeneration", 0L)
            put("replicationLaneId", "ARTICLE_STATE")
            put("referenceKind", body.referenceKind)
            put("hash", body.hash)
        }
        source.appendArticleReference(writer, filter, row)
        source.appendArticleReference(writer, filter, JsonObject(row + ("hash" to JsonPrimitive("b".repeat(64)))))
        val saved = argumentCaptor<SyncSnapshotRecord>()
        verify(sink).captureRecord(any(), any(), saved.capture())
        assertEquals(JsonPrimitive(body.hash), saved.firstValue.value["hash"])
    }

    @Test
    fun verifiedReplaySkipsOnlyTheRepairedEmptyUpsert() {
        runBlocking {
            val database = mock(AndroidDatabase::class.java, RETURNS_DEEP_STUBS)
            val article = articleFixture(database)
            val first = operation().copy(entityType = "article", entitySyncId = "remote-art-1", replicationLaneId = "ARTICLE_STATE",
                operationType = "UPSERT", payloadJson = """{"fields":{}}""")
            val repair = first.copy(operationId = "next", sequence = 2, payloadJson = """{"fields":{"title":"Recovered"}}""")
            whenever(database.syncOperationDao().hasLaterNonEmptyUpsert(first.operationId)).thenReturn(false, true)
            val applier = createApplier(database)
            assertThrows(SyncApplyDeferredException::class.java) {
                runBlocking { applier.projectVerifiedOperation(database, first) }
            }
            applier.projectVerifiedOperation(database, first)
            applier.projectVerifiedOperation(database, repair)
            verify(database.articleDao()).update(article.copy(title = "Recovered"))
        }
    }

    @Test
    fun feedSourceTypeIsNormalizedOnlyForTheBusinessRow() {
        val operation = operation().copy(operationType = "UPSERT", payloadJson = """{"fields":{"sourceType":" RsS "}}""")
        val raw = operation.readerFields().getValue("sourceType")
        assertEquals(JsonPrimitive(" RsS "), raw)
        assertEquals(SourceType.RSS, readerSourceType(" RsS "))
    }
}
