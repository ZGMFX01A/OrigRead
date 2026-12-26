package me.ash.reader.infrastructure.sync.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.ash.reader.domain.model.article.Article
import me.ash.reader.domain.model.feed.Feed
import me.ash.reader.domain.model.group.Group
import me.ash.reader.domain.repository.ArticleDao
import me.ash.reader.domain.repository.FeedDao
import me.ash.reader.domain.repository.GroupDao
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.filter.ArticleFilterRepository
import me.ash.reader.infrastructure.json.JsonRuleRepository
import me.ash.reader.infrastructure.rsshub.RssHubSettingsRepository
import me.ash.reader.infrastructure.rsshub.RssHubSubscriptionRepository
import me.ash.reader.infrastructure.sync.identity.SyncCanonicalIdentity
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingDao
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity
import me.ash.reader.infrastructure.website.WebsiteParsePreferenceRepository
import me.ash.reader.infrastructure.website.WebsiteRuleRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class AndroidSnapshotInstallServiceTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun authRoot(syncSpaceId: String): SyncAuthProtocolObject {
        val payloadJson = "{}"
        val payloadHash = SyncOperationCanonicalizer.sha256Hex(payloadJson)
        val withId =
            SyncAuthProtocolObject(
                authObjectId =
                    SyncAuthWireCodec.authObjectId(
                        syncSpaceId = syncSpaceId,
                        authEpoch = 0L,
                        objectType = SyncAuthObjectType.SPACE_ROOT,
                        authorDeviceId = "device-1",
                        payloadHash = payloadHash,
                        authSequence = 0L,
                    ),
                syncSpaceId = syncSpaceId,
                authEpoch = 0L,
                authSequence = 0L,
                objectType = SyncAuthObjectType.SPACE_ROOT,
                authorDeviceId = "device-1",
                ownerDeviceId = "device-1",
                payloadJson = payloadJson,
                payloadHash = payloadHash,
                signingDigest = "",
                authorSignature = "fixture-signature",
            )
        return withId.copy(signingDigest = SyncAuthWireCodec.signingDigest(withId))
    }

    /** 先生成每个域的真实摘要，再由有序描述符构造工作快照。 */
    private fun createValidBundleAndShards(
        syncSpaceId: String = "space-1",
        includeOrphanArticle: Boolean = false,
        includeAi: Boolean = false,
    ): Pair<SyncSnapshotBundleEntity, List<SyncSnapshotShardEntity>> {
        val input = SnapshotInput(syncSpaceId, includeOrphanArticle)
        val lanes = listOf(
            SyncReplicationLane.CORE_META,
            SyncReplicationLane.CONFIG,
            SyncReplicationLane.AUTH,
            SyncReplicationLane.LIBRARY,
            SyncReplicationLane.ARTICLE_STATE,
        )
        val domains = if (includeAi) lanes + SyncReplicationLane.AI_HISTORY else lanes
        val shards = domains.map { input.shard(it) }
        return bundle(input, shards)
    }

    /** 自定义跨端分片必须和原包走相同的签名材料，不能绕过完整性校验。 */
    private fun adjusted(includeAi: Boolean = false, change: (SyncSnapshotShardEntity) -> SyncSnapshotShardEntity):
        Pair<SyncSnapshotBundleEntity, List<SyncSnapshotShardEntity>> {
        val input = SnapshotInput("space-1", false)
        val shards = createValidBundleAndShards(includeAi = includeAi).second.map { original ->
            val row = change(original)
            row.copy(shardHash = SyncSnapshotWireCodec.richShardHash(SyncSnapshotWireCodec.toWireShard(row)))
        }
        return bundle(input, shards)
    }

    /** 由调整后的分片真实摘要创建完整清单。 */
    private fun bundle(input: SnapshotInput, shards: List<SyncSnapshotShardEntity>):
        Pair<SyncSnapshotBundleEntity, List<SyncSnapshotShardEntity>> {
        val syncSpaceId = input.syncSpaceId
        val descriptors = shards.map {
            GenesisShardDescriptor(it.replicationLaneId, it.shardHash, it.frontierByActorJson)
        }.sortedBy(GenesisShardDescriptor::replicationLaneId)
        val descriptorsJson = json.encodeToString(descriptors)
        val requiredCoreShardIdsJson = SyncGenesisCodec.encodeStringList(listOf("CORE_META", "AUTH"))
        val bundleMaterial = GenesisBundleHashMaterial(
            schemaVersion = 1,
            snapshotEpoch = 1,
            crossDbCutId = "cut-1",
            replicationPolicyHash = "policy-hash",
            requiredCoreShardIdsJson = requiredCoreShardIdsJson,
            shardDescriptorsJson = descriptorsJson,
        )
        val rootHash = SyncGenesisCodec.hashCanonicalJson(json.encodeToString(bundleMaterial))

        val bundle = SyncSnapshotBundleEntity(
            snapshotBundleId = input.bundleId,
            syncSpaceId = syncSpaceId,
            snapshotClass = "WORKING",
            schemaVersion = 1,
            snapshotEpoch = 1,
            crossDbCutId = "cut-1",
            replicationPolicyHash = "policy-hash",
            requiredCoreShardIdsJson = requiredCoreShardIdsJson,
            shardDescriptorsJson = descriptorsJson,
            rootHash = rootHash,
            createdByDeviceId = "device-1",
            createdAt = input.now,
        )

        return bundle to shards
    }

    /** 构造同一时点的来源数据；孤立文章和聊天重建分别验证依赖与代次。 */
    private inner class SnapshotInput(val syncSpaceId: String, includeOrphanArticle: Boolean) {
        private val baselineId = "baseline-1"
        val bundleId = "genesis:v1:$baselineId"
        val now = 1000L
        private val groupSnapshot = GenesisGroupSnapshot(syncId = "group-sync-1", name = "Tech")
        private val feedSnapshot = GenesisFeedSnapshot(
            syncId = "feed-sync-1",
            groupSyncId = "group-sync-1",
            name = "Hacker News",
            url = "https://news.ycombinator.com/rss",
            sourceType = "RSS",
            isNotification = true,
            isFullContent = false,
            isBrowser = true,
        )
        private val articleSnapshot = GenesisArticleSnapshot(
            syncId = "article-sync-1",
            feedSyncId = if (includeOrphanArticle) "non-existent-feed-sync" else "feed-sync-1",
            title = "Cool News",
            author = "author",
            link = "https://news.ycombinator.com/item?id=1",
            date = 1600000000000L,
            isUnread = true,
            isStarred = false,
            isReadLater = false,
        )
        private val rssHubSettingsSyncId =
            SyncCanonicalIdentity.configRuleSyncId(
                SyncEntityType.RSSHUB_SETTINGS,
                "rsshub-settings",
            )

        /** 不同域持有各自的业务实体，聊天保留旧墓碑和当前代次。 */
        private fun entities(lane: SyncReplicationLane): String {
            return when (lane) {
                SyncReplicationLane.CORE_META -> json.encodeToString(
                    GenesisCoreState(genesisBaselineId = baselineId, mappings = emptyList()),
                )
                SyncReplicationLane.CONFIG ->
                    """{"schemaVersion":1,"lane":"CONFIG","entities":[{"entityType":"${SyncEntityType.RSSHUB_SETTINGS.wireName}","entitySyncId":"$rssHubSettingsSyncId","generation":0,"fields":{"settings":{"enabled":true,"instances":[]}}}]}"""
                SyncReplicationLane.AUTH -> {
                    val root = authRoot(syncSpaceId)
                    """{"schemaVersion":1,"lane":"AUTH","entities":[{"entityType":"auth_ledger","entitySyncId":"$syncSpaceId:auth","generation":0,"fields":{"objects":[${json.encodeToString(root)}]}}]}"""
                }
                SyncReplicationLane.LIBRARY -> json.encodeToString(
                    GenesisLibraryState(groups = listOf(groupSnapshot), feeds = listOf(feedSnapshot)),
                )
                SyncReplicationLane.ARTICLE_STATE -> json.encodeToString(
                    GenesisArticleState(articles = listOf(articleSnapshot)),
                )
                SyncReplicationLane.AI_HISTORY -> """{"entities":[{"entityType":"conversation","entitySyncId":"conversation-1","generation":1,"fields":{}}]}"""
            }
        }

        /** 分组使用原始 Genesis 字段令牌，其余域仅靠实体恢复。 */
        private fun versions(lane: SyncReplicationLane): String {
            return when (lane) {
                SyncReplicationLane.LIBRARY -> json.encodeToString(
                    listOf(
                        GenesisFieldVersionSnapshot(
                            entitySyncId = "group-sync-1",
                            fieldId = "name",
                            valueJson = "\"Tech\"",
                            versionToken = SyncVersionToken.genesis(SyncVersionToken.Genesis(baselineId, lane.wireName), "group-sync-1", "name"),
                        ),
                    ),
                )
                else -> "[]"
            }
        }

        /** 对原始字段和删除见证一起计算承诺，避免测试加载与摘要不同的分片。 */
        fun shard(lane: SyncReplicationLane): SyncSnapshotShardEntity {
            val frontierJson =
                SyncGenesisCodec.encodeFrontiers(
                    mapOf(lane.wireName to mapOf("actor-1" to 10L)),
                )
            val entityStateJson = entities(lane)
            val fieldVersionStateJson = versions(lane)
            val causalMetadata = """{"schemaVersion":1,"genesisBaselineId":"$baselineId"}"""
            val genesisCoverageJson = """["$baselineId"]"""
            val deletions = if (lane == SyncReplicationLane.AI_HISTORY) {
                """[{"entityType":"conversation","entitySyncId":"conversation-1","generation":0,"deletedAt":999,"versionToken":"old-delete"}]"""
            } else "[]"
            val material = GenesisShardHashMaterial(
                replicationLaneId = lane.wireName,
                frontierByActorJson = frontierJson,
                entityStateJson = entityStateJson,
                fieldVersionStateJson = fieldVersionStateJson,
                causalMergeMetadataJson = causalMetadata,
                genesisCoverageJson = genesisCoverageJson,
                deletionSummaryJson = deletions,
                generationSummaryJson = "{}",
                blobManifestIndexJson = "[]",
                blobReferenceIndexJson = "[]",
            )
            val shardHash = SyncGenesisCodec.hashCanonicalJson(json.encodeToString(material))
            return SyncSnapshotShardEntity(
                snapshotBundleId = bundleId,
                syncSpaceId = syncSpaceId,
                replicationLaneId = lane.wireName,
                frontierByActorJson = frontierJson,
                receivedCoverageSummaryJson = frontierJson,
                entityStateJson = entityStateJson,
                fieldVersionStateJson = fieldVersionStateJson,
                causalMergeMetadataJson = causalMetadata,
                genesisCoverageJson = genesisCoverageJson,
                deletionSummaryJson = deletions,
                generationSummaryJson = "{}",
                blobManifestIndexJson = "[]",
                blobReferenceIndexJson = "[]",
                shardHash = shardHash,
            )
        }
    }

    private class DatabaseFixture(val accountId: Int, val syncSpaceId: String) {
        val database: AndroidDatabase = mock(AndroidDatabase::class.java)
        val syncRuntimeDao: SyncRuntimeDao = mock(SyncRuntimeDao::class.java)
        val pages: SyncPagedSnapshotStore = mock(SyncPagedSnapshotStore::class.java)
        val syncGenesisDao: SyncGenesisDao = mock(SyncGenesisDao::class.java)
        val groupDao: GroupDao = mock(GroupDao::class.java)
        val feedDao: FeedDao = mock(FeedDao::class.java)
        val articleDao: ArticleDao = mock(ArticleDao::class.java)
        val syncIdentityMappingDao: SyncIdentityMappingDao = mock(SyncIdentityMappingDao::class.java)
        val syncAliasDao: SyncAliasDao = mock(SyncAliasDao::class.java)
        val syncInboxDao: SyncInboxDao = mock(SyncInboxDao::class.java)
        val syncOutboxDao: SyncOutboxDao = mock(SyncOutboxDao::class.java)
        val syncOperationDao: SyncOperationDao = mock(SyncOperationDao::class.java)
        val syncBlobDao: SyncBlobDao = mock(SyncBlobDao::class.java)
        val syncAuthLedgerDao: SyncAuthLedgerDao = mock(SyncAuthLedgerDao::class.java)
        val filterRepo: ArticleFilterRepository = mock(ArticleFilterRepository::class.java)
        val websiteRuleRepo: WebsiteRuleRepository = mock(WebsiteRuleRepository::class.java)
        val jsonRuleRepo: JsonRuleRepository = mock(JsonRuleRepository::class.java)
        val rssHubSettingsRepo: RssHubSettingsRepository = mock(RssHubSettingsRepository::class.java)
        val rssHubSubscriptionRepo: RssHubSubscriptionRepository = mock(RssHubSubscriptionRepository::class.java)
        val websiteParsePreferenceRepo: WebsiteParsePreferenceRepository =
            mock(WebsiteParsePreferenceRepository::class.java)

        val insertedGroups = mutableListOf<Group>()
        val insertedFeeds = mutableListOf<Feed>()
        val insertedArticles = mutableListOf<Article>()
        val insertedMappings = mutableListOf<SyncIdentityMappingEntity>()
        val insertedCoverages = mutableListOf<SyncCoverageEntity>()
        val insertedFieldVersions = mutableListOf<SyncFieldVersionEntity>()
        val insertedFieldCandidates = mutableListOf<SyncFieldVersionEntity>()
        val insertedRecoveryCapsules = mutableListOf<SyncRecoveryCapsuleEntity>()
        val captureBusiness = mock(AndroidSyncBusinessApplier::class.java)
        val builder = mock(ReaderOperationBuilder::class.java)
        val signer = mock(SyncOperationSigner::class.java)
        var remote = mock(SyncRemoteApplyCoordinator::class.java)

        var binding = SyncLocalSpaceBindingEntity(
            syncSpaceId = syncSpaceId,
            localAccountId = accountId,
            lifecycleState = "JOINING",
            createdAt = 100L,
            updatedAt = 100L,
        )

        init {
            `when`(database.syncProjectionMutex).thenReturn(kotlinx.coroutines.sync.Mutex())
            `when`(database.syncRuntimeDao()).thenReturn(syncRuntimeDao)
            `when`(database.syncGenesisDao()).thenReturn(syncGenesisDao)
            `when`(database.syncOutboxDao()).thenReturn(syncOutboxDao)
            `when`(database.syncOperationDao()).thenReturn(syncOperationDao)
            `when`(database.groupDao()).thenReturn(groupDao)
            `when`(database.feedDao()).thenReturn(feedDao)
            `when`(database.articleDao()).thenReturn(articleDao)
            `when`(database.syncIdentityMappingDao()).thenReturn(syncIdentityMappingDao)
            `when`(database.syncAliasDao()).thenReturn(syncAliasDao)
            `when`(database.syncInboxDao()).thenReturn(syncInboxDao)
            `when`(database.syncBlobDao()).thenReturn(syncBlobDao)
            `when`(database.syncAuthLedgerDao()).thenReturn(syncAuthLedgerDao)

            runBlocking {
                val payloadJson = "{}"
                val payloadHash = SyncOperationCanonicalizer.sha256Hex(payloadJson)
                val rootWithId =
                    SyncAuthProtocolObject(
                        authObjectId =
                            SyncAuthWireCodec.authObjectId(
                                syncSpaceId = syncSpaceId,
                                authEpoch = 0L,
                                objectType = SyncAuthObjectType.SPACE_ROOT,
                                authorDeviceId = "device-1",
                                payloadHash = payloadHash,
                                authSequence = 0L,
                            ),
                        syncSpaceId = syncSpaceId,
                        authEpoch = 0L,
                        authSequence = 0L,
                        objectType = SyncAuthObjectType.SPACE_ROOT,
                        authorDeviceId = "device-1",
                        ownerDeviceId = "device-1",
                        payloadJson = payloadJson,
                        payloadHash = payloadHash,
                        signingDigest = "",
                        authorSignature = "fixture-signature",
                    )
                val root = rootWithId.copy(signingDigest = SyncAuthWireCodec.signingDigest(rootWithId))
                `when`(syncAuthLedgerDao.list(syncSpaceId)).thenReturn(
                    listOf(
                        SyncAuthLedgerEntity(
                            authObjectId = root.authObjectId,
                            syncSpaceId = syncSpaceId,
                            authEpoch = root.authEpoch,
                            authObjectJson = Json.encodeToString(root),
                            updatedAt = 1L,
                        )
                    )
                )
                `when`(
                    syncBlobDao.listReferencesForLane(
                        org.mockito.kotlin.eq(syncSpaceId),
                        org.mockito.kotlin.any(),
                    ),
                ).thenReturn(emptyList())
                `when`(syncInboxDao.listCoverage(syncSpaceId)).thenReturn(emptyList())
                `when`(syncInboxDao.listPendingPage(org.mockito.kotlin.any())).thenReturn(emptyList())
                `when`(builder.buildPending(org.mockito.kotlin.any(), org.mockito.kotlin.any(), org.mockito.kotlin.any())).thenReturn(0)
                `when`(signer.signPending(org.mockito.kotlin.any(), org.mockito.kotlin.any(), org.mockito.kotlin.any())).thenReturn(0)
                `when`(captureBusiness.buildExtensionPendingOperations(
                    org.mockito.kotlin.any(), org.mockito.kotlin.any(), org.mockito.kotlin.any(),
                )).thenReturn(0)
                `when`(articleDao.queryFilterMetadataByAccountId(accountId)).thenReturn(emptyList())
                `when`(syncInboxDao.markAuthorizationStable(org.mockito.kotlin.any(), org.mockito.kotlin.any())).thenReturn(1)
                `when`(syncInboxDao.markApplied(org.mockito.kotlin.any(), org.mockito.kotlin.any())).thenReturn(1)
                `when`(syncRuntimeDao.findBinding(accountId)).thenAnswer { binding }
                `when`(syncRuntimeDao.findBindingBySpace(syncSpaceId)).thenAnswer { binding }
                `when`(syncOutboxDao.listPending(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(emptyList())
                // 此隔离库没有其他设备占用 actor；suspend EXISTS 必须返回布尔值而不是 Mockito 的 null。
                `when`(syncOperationDao.hasOtherActorAuthor(
                    org.mockito.kotlin.eq(syncSpaceId), org.mockito.kotlin.any(), org.mockito.kotlin.any(),
                )).thenReturn(false)
                `when`(syncOperationDao.listRecoveryWithState(syncSpaceId)).thenReturn(emptyList())
                `when`(groupDao.queryAll(accountId)).thenAnswer { insertedGroups.toList() }
                `when`(feedDao.queryAll(accountId)).thenAnswer { insertedFeeds.toList() }
                `when`(articleDao.queryAllByAccountId(accountId)).thenAnswer { insertedArticles.toList() }
                `when`(syncIdentityMappingDao.findByType(syncSpaceId, SyncEntityType.GROUP.wireName)).thenReturn(emptyList())
                `when`(syncIdentityMappingDao.findByType(syncSpaceId, SyncEntityType.FEED.wireName)).thenReturn(emptyList())
                `when`(syncIdentityMappingDao.findByType(syncSpaceId, SyncEntityType.ARTICLE.wireName)).thenReturn(emptyList())
                `when`(
                    syncIdentityMappingDao.findByType(
                        org.mockito.kotlin.eq(syncSpaceId),
                        org.mockito.kotlin.any(),
                    ),
                ).thenAnswer { invocation ->
                    val entityType = invocation.getArgument<String>(1)
                    insertedMappings.filter {
                        it.syncSpaceId == syncSpaceId && it.entityType == entityType
                    }.sortedBy { it.localId }
                }
                `when`(syncInboxDao.listFieldVersions(syncSpaceId)).thenReturn(emptyList())
                `when`(syncInboxDao.listFieldCandidates(syncSpaceId)).thenAnswer {
                    insertedFieldCandidates.toList()
                }
                `when`(syncInboxDao.listRollbackBaselines(syncSpaceId)).thenReturn(emptyList())
                `when`(syncInboxDao.listTombstones(syncSpaceId)).thenReturn(emptyList())
                `when`(syncAliasDao.listEdges(syncSpaceId)).thenReturn(emptyList())
                `when`(filterRepo.exportRules()).thenReturn("{\"schemaVersion\":1,\"rules\":[]}")
                `when`(rssHubSettingsRepo.current()).thenReturn(
                    me.ash.reader.infrastructure.rsshub.RssHubSettings(instances = emptyList()))
                `when`(
                    syncIdentityMappingDao.findBySyncId(
                        org.mockito.kotlin.eq(syncSpaceId),
                        org.mockito.kotlin.any(),
                        org.mockito.kotlin.any(),
                    ),
                ).thenAnswer { invocation ->
                    val entityType = invocation.getArgument<String>(1)
                    val syncId = invocation.getArgument<String>(2)
                    insertedMappings.lastOrNull {
                        it.syncSpaceId == syncSpaceId &&
                            it.entityType == entityType &&
                            it.syncId == syncId
                    }
                }
                `when`(
                    syncIdentityMappingDao.findByLocalId(
                        org.mockito.kotlin.eq(syncSpaceId),
                        org.mockito.kotlin.any(),
                        org.mockito.kotlin.any(),
                    ),
                ).thenAnswer { invocation ->
                    val entityType = invocation.getArgument<String>(1)
                    val localId = invocation.getArgument<String>(2)
                    insertedMappings.lastOrNull {
                        it.syncSpaceId == syncSpaceId &&
                            it.entityType == entityType &&
                            it.localId == localId
                    }
                }
                `when`(groupDao.queryById(org.mockito.kotlin.any())).thenAnswer { invocation ->
                    insertedGroups.lastOrNull { it.id == invocation.getArgument<String>(0) }
                }
                `when`(feedDao.queryById(org.mockito.kotlin.any())).thenAnswer { invocation ->
                    insertedFeeds.lastOrNull { it.id == invocation.getArgument<String>(0) }
                }

                org.mockito.Mockito.doAnswer { invocation ->
                    binding = invocation.getArgument(0)
                    Unit
                }.`when`(syncRuntimeDao).upsertBinding(org.mockito.kotlin.any())

                org.mockito.Mockito.doAnswer { invocation ->
                    insertedGroups.addAll(invocation.getArgument(0))
                    Unit
                }.`when`(groupDao).insertAll(org.mockito.ArgumentMatchers.anyList())

                org.mockito.Mockito.doAnswer { invocation ->
                    insertedFeeds.addAll(invocation.getArgument(0))
                    Unit
                }.`when`(feedDao).insertAll(org.mockito.ArgumentMatchers.anyList())

                org.mockito.Mockito.doAnswer { invocation ->
                    insertedArticles.addAll(invocation.getArgument(0))
                    Unit
                }.`when`(articleDao).insertList(org.mockito.ArgumentMatchers.anyList())

                org.mockito.Mockito.doAnswer { invocation ->
                    insertedMappings.add(invocation.getArgument(0))
                    Unit
                }.`when`(syncIdentityMappingDao).insert(org.mockito.kotlin.any())

                org.mockito.Mockito.doAnswer { invocation ->
                    insertedCoverages.add(invocation.getArgument(0))
                    Unit
                }.`when`(syncInboxDao).upsertCoverage(org.mockito.kotlin.any())

                org.mockito.Mockito.doAnswer { invocation ->
                    insertedFieldVersions.addAll(invocation.getArgument<List<SyncFieldVersionEntity>>(0))
                    Unit
                }.`when`(syncInboxDao).upsertFieldVersionRows(org.mockito.kotlin.any())

                org.mockito.Mockito.doAnswer { invocation ->
                    val batch = invocation.getArgument<List<SyncFieldCandidateEntity>>(0)
                    insertedFieldCandidates.addAll(batch.map { it.version })
                    Unit
                }.`when`(syncInboxDao).upsertFieldCandidates(org.mockito.kotlin.any())

                `when`(syncGenesisDao.listPublishedBaselines(syncSpaceId)).thenReturn(emptyList())
                `when`(syncGenesisDao.listInstalledLegacyObservations(syncSpaceId)).thenReturn(emptyList())
                `when`(syncGenesisDao.listPagedBundleIds(syncSpaceId, PAGED_SNAPSHOT_FORMAT)).thenReturn(emptyList())
                `when`(syncGenesisDao.listRecoveryCapsules(syncSpaceId)).thenAnswer { insertedRecoveryCapsules.toList() }
                `when`(syncGenesisDao.findRecoveryCapsule(org.mockito.kotlin.eq(syncSpaceId), org.mockito.kotlin.any())).thenAnswer { call ->
                    insertedRecoveryCapsules.firstOrNull { it.capsuleId == call.getArgument<String>(1) }
                }
                org.mockito.Mockito.doAnswer { invocation ->
                    val capsule = invocation.getArgument<SyncRecoveryCapsuleEntity>(0)
                    insertedRecoveryCapsules.removeAll { it.capsuleId == capsule.capsuleId }
                    insertedRecoveryCapsules.add(capsule)
                    Unit
                }.`when`(syncGenesisDao).upsertRecoveryCapsule(org.mockito.kotlin.any())
            }
        }

        /** 仅在产品仓库与底层数据库处隔离依赖，投影、恢复和寄存器使用正式实现。 */
        fun createInstaller(
            signingKeys: SyncDeviceSigningKeyStore = SyncDeviceSigningKeyStore(),
            extensions: Set<SyncBusinessProjectionExtension> = emptySet(),
            applier: AndroidSyncBusinessApplier = mock(AndroidSyncBusinessApplier::class.java),
        ): AndroidSnapshotInstallService {
            val config = SyncLegacyConfig(
                database, SyncLegacyRuleStore(filterRepo, websiteRuleRepo, jsonRuleRepo),
                SyncLegacyFeedStore(rssHubSettingsRepo, rssHubSubscriptionRepo, websiteParsePreferenceRepo),
            )
            val trust = SyncLegacySnapshotTrust(database, signingKeys)
            val capsules = SyncLegacyRecoveryCapsules(database, config)
            val rebase = SyncLegacyRebase(database, capsules, SyncPagedInstallCoverage(database))
            return AndroidSnapshotInstallService(database, trust, rebase).also { service ->
                service.pages = pages
                service.capture = SyncLocalCapture(builder, captureBusiness, signer)
                val authority = SyncOperationAuthority(database, SyncValidatedAuthObjects(), signingKeys)
                val sources = SyncLegacySourceAuthority(database, remote, authority).also {
                    it.signer = SyncOperationSigner(database, signingKeys)
                }
                service.projections = SyncLegacyProjections(database, extensions, sources)
                service.reader = SyncLegacyReader(database, config, SyncBlobStateService(database)).also {
                    it.trust = trust
                    it.applier = applier
                }
            }
        }
    }

    @Test
    fun installsSnapshotWithLocalIdIsolationAndCorrectCoverage() = runBlocking {
        val fixture = DatabaseFixture(accountId = 1, syncSpaceId = "space-1")
        val (bundle, shards) = createValidBundleAndShards(syncSpaceId = "space-1")

        val installer = fixture.createInstaller()
        installer.transactionRunner = { it() }
        val result = installer.install(SnapshotInstallTarget(fixture.accountId, now = 2000L), bundle, shards)

        // 1. 验证物化数量与通道
        assertEquals(3, result.materializedEntities) // group, feed, article
        assertTrue(result.rebasedLanes.containsAll(listOf("CORE_META", "LIBRARY", "ARTICLE_STATE")))

        // 2. 验证 Local ID 隔离：分配的本地 ID 是随机 UUID，不是远端 syncId
        assertEquals(1, fixture.insertedGroups.size)
        val group = fixture.insertedGroups.single()
        assertEquals("Tech", group.name)
        assertNotEquals("group-sync-1", group.id)

        assertEquals(1, fixture.insertedFeeds.size)
        val feed = fixture.insertedFeeds.single()
        assertEquals("Hacker News", feed.name)
        assertNotEquals("feed-sync-1", feed.id)
        assertEquals(group.id, feed.groupId) // feed 挂载到了本地生成的全新 group id

        assertEquals(1, fixture.insertedArticles.size)
        val article = fixture.insertedArticles.single()
        assertEquals("Cool News", article.title)
        assertNotEquals("article-sync-1", article.id)
        assertEquals(feed.id, article.feedId) // article 挂载到了本地生成的全新 feed id

        // 3. 验证 Mapping 表写入
        val groupMapping = fixture.insertedMappings.find { it.entityType == SyncEntityType.GROUP.wireName }
        assertNotNull(groupMapping)
        assertEquals(group.id, groupMapping!!.localId)
        assertEquals("group-sync-1", groupMapping.syncId)

        // 4. 验证 Coverage 语义：严禁虚高 retainedPrefix
        assertTrue(fixture.insertedCoverages.isNotEmpty())
        for (coverage in fixture.insertedCoverages) {
            assertEquals(10L, coverage.snapshotPrefix)
            assertEquals(0L, coverage.retainedPrefix) // 绝不虚高！
            assertEquals(10L, coverage.receivedPrefix)
            assertEquals(10L, coverage.appliedPrefix)
        }

        // 5. 验证字段版本恢复
        val groupFieldVersion = fixture.insertedFieldVersions.find { it.fieldId == "name" && it.entitySyncId == "group-sync-1" }
        assertNotNull(groupFieldVersion)
        assertEquals("\"Tech\"", groupFieldVersion!!.valueJson)
        assertEquals(listOf(groupFieldVersion), fixture.insertedFieldCandidates)
        org.mockito.Mockito.verify(fixture.syncInboxDao, org.mockito.Mockito.never()).listFieldCandidates("space-1")
        org.mockito.Mockito.verify(fixture.syncGenesisDao, org.mockito.Mockito.times(shards.size))
            .upsertShard(org.mockito.kotlin.any())

        // Snapshot 只是 baseline；Tail 尚未确认前保持 STAGING。
        assertEquals(SyncSpaceLifecycleState.STAGING.name, fixture.binding.lifecycleState)
        `when`(fixture.syncGenesisDao.findBundle(bundle.snapshotBundleId)).thenReturn(bundle)
        `when`(fixture.syncInboxDao.listPending(syncSpaceId = "space-1", limit = 1)).thenReturn(emptyList())
        installer.activateAfterTail(SnapshotActivation(fixture.accountId, now = 2001L), bundle.snapshotBundleId)
        assertEquals(SyncSpaceLifecycleState.ACTIVE.name, fixture.binding.lifecycleState)
    }

    /** CORE 已观察后，FULL 的 STARTED 和 READY 都不能被 CORE 的迟到 tail 激活。 */
    @Test fun staleTailCannotActivateAnotherInstall(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val core = createValidBundleAndShards().first.copy(schemaVersion = PAGED_SNAPSHOT_FORMAT)
        val full = core.copy(snapshotBundleId = "full", rootHash = "full-root")
        val installer = f.createInstaller().also { it.transactionRunner = { block -> block() } }
        `when`(f.syncGenesisDao.findBundle(core.snapshotBundleId)).thenReturn(core)
        `when`(f.syncGenesisDao.findBundle(full.snapshotBundleId)).thenReturn(full)
        `when`(f.syncInboxDao.listPending("space-1", 1)).thenReturn(emptyList())
        val lanes = setOf("CORE_META", "AUTH", "AI_HISTORY")
        SyncSnapshotInstallJournal.Target(full, lanes, 1L).start(f.database, f.pages, SyncCoverageVector())
        f.binding = f.binding.copy(lifecycleState = "REBASE_PREPARE")
        assertThrows(IllegalStateException::class.java) {
            runBlocking { installer.activateAfterTail(SnapshotActivation(1), core.snapshotBundleId) }
        }
        assertEquals("REBASE_PREPARE", f.binding.lifecycleState)
        SyncSnapshotInstallJournal.Target(full, lanes, 2L).record(f.database)
        f.binding = f.binding.copy(lifecycleState = "STAGING")
        assertThrows(IllegalStateException::class.java) {
            runBlocking { installer.activateAfterTail(SnapshotActivation(1), core.snapshotBundleId) }
        }
        assertEquals("STAGING", f.binding.lifecycleState)
        installer.activateAfterTail(SnapshotActivation(1), full.snapshotBundleId)
        assertEquals("ACTIVE", f.binding.lifecycleState)
    }

    @Test fun completedStagingInstallDoesNotRematerializeConfig(): Unit = runBlocking {
        val fixture = DatabaseFixture(1, "space-1")
        val (bundle, shards) = createValidBundleAndShards()
        val installer = fixture.createInstaller().also { it.transactionRunner = { block -> block() } }
        installer.install(SnapshotInstallTarget(1, now = 1999, selectedLanes = setOf("CORE_META", "AUTH")), bundle, shards)
        `when`(fixture.syncGenesisDao.findBundle(bundle.snapshotBundleId)).thenReturn(bundle)
        org.mockito.Mockito.clearInvocations(fixture.rssHubSettingsRepo)
        installer.install(SnapshotInstallTarget(1, now = 2000), bundle, shards)
        assertTrue(org.mockito.Mockito.mockingDetails(fixture.rssHubSettingsRepo).invocations.isNotEmpty())
        fixture.binding = fixture.binding.copy(lifecycleState = "STAGING")
        `when`(fixture.syncRuntimeDao.findBinding(1)).thenReturn(fixture.binding)
        `when`(fixture.syncGenesisDao.findBundle(bundle.snapshotBundleId)).thenReturn(bundle)
        `when`(fixture.syncGenesisDao.listShards(bundle.snapshotBundleId)).thenReturn(shards)
        `when`(fixture.syncGenesisDao.listRecoveryCapsules("space-1")).thenAnswer { fixture.insertedRecoveryCapsules.toList() }
        org.mockito.Mockito.clearInvocations(fixture.rssHubSettingsRepo)
        installer.install(SnapshotInstallTarget(1, now = 2001), bundle, shards)
        org.mockito.Mockito.verifyNoInteractions(fixture.rssHubSettingsRepo)
    }

    @Test fun interruptedMainCommitPreservesExactInstallScope(): Unit = runBlocking {
        val fixture = DatabaseFixture(1, "space-1")
        val (bundle, shards) = createValidBundleAndShards()
        val installer = fixture.createInstaller()
        installer.transactionRunner = { block ->
            block()
            if (fixture.insertedCoverages.isNotEmpty()) error("process stopped after main commit")
        }
        val scope = setOf("CORE_META", "AUTH")
        val failure = runCatching { installer.install(SnapshotInstallTarget(1, selectedLanes = scope), bundle, shards) }.exceptionOrNull()
        assertEquals("process stopped after main commit", failure?.message)
        assertEquals("REBASE_PREPARE", fixture.binding.lifecycleState)
        val attempt = fixture.insertedRecoveryCapsules.single { it.capsuleId == "snapshot-install:space-1" }
        assertEquals("SNAPSHOT_INSTALL_STARTED", attempt.reason)
        assertEquals(scope, SyncSnapshotInstallJournal.scope(attempt).installedLanes.toSet())
        val retry = fixture.createInstaller().also { it.transactionRunner = { block -> block() } }
        val wrongScope = runCatching { retry.install(SnapshotInstallTarget(1), bundle, shards) }.exceptionOrNull()
        assertTrue(wrongScope?.message.orEmpty().contains("finish the persisted Snapshot install scope"))
        retry.install(SnapshotInstallTarget(1, selectedLanes = scope), bundle, shards)
        assertEquals("STAGING", fixture.binding.lifecycleState)
        val ready = SyncSnapshotInstallJournal.read(fixture.database, "space-1")!!
        assertEquals(scope, SyncSnapshotInstallJournal.scope(ready).installedLanes.toSet())
    }

    /** 仅为物理 SQL 游标提供本机成员行，建图和字段裁决使用正式实现。 */
    private fun DatabaseFixture.aliasMembers(members: List<String>) {
        val helper = mock(androidx.sqlite.db.SupportSQLiteOpenHelper::class.java)
        val sql = mock(androidx.sqlite.db.SupportSQLiteDatabase::class.java)
        `when`(database.openHelper).thenReturn(helper)
        `when`(helper.writableDatabase).thenReturn(sql)
        `when`(sql.query(
            org.mockito.ArgumentMatchers.startsWith("SELECT aliasSyncId FROM sync_entity_alias"),
            org.mockito.kotlin.any<Array<Any?>>(),
        )).thenAnswer {
            var index = -1
            val cursor = mock(android.database.Cursor::class.java)
            `when`(cursor.moveToNext()).thenAnswer { ++index < members.size }
            `when`(cursor.getString(0)).thenAnswer { members[index] }
            cursor
        }
    }

    /** 交错写入不能丢尾部，重试时仍需用原包证明旧墓碑对应的会话已重建。 */
    @Test fun interruptedProjectionReplaysNewLocalOperations(): Unit = runBlocking {
        val fixture = DatabaseFixture(1, "space-1")
        fixture.aliasMembers(emptyList())
        val (bundle, shards) = createValidBundleAndShards(includeAi = true)
        var failProjection = true
        var projected = false
        val expected = SyncProjectionDeletion(space = "space-1", type = "conversation", id = "conversation-1",
            generation = 0L, liveGeneration = 1L)
        val applied = mutableListOf<SyncProjectionDeletion>()
        val extension = object : SyncBusinessProjectionExtension {
            override fun owns(entityType: String) = entityType == "conversation"
            override suspend fun apply(operation: SyncOperationEntity) = Unit
            // 预检和真正的跨库恢复均须来自同一包中的 ENTITY，不能把旧墓碑当成现存代次。
            override suspend fun validateSnapshotTombstone(deletion: SyncProjectionDeletion) {
                assertEquals(expected, deletion)
            }
            override suspend fun materializeSnapshotTombstone(deletion: SyncProjectionDeletion, versionToken: String, deletedAt: Long) =
                applied.add(deletion)
            override suspend fun materializeSnapshotEntity(syncSpaceId: String, entity: SyncGenesisProjectionEntity, now: Long): Boolean {
                if (failProjection) error("LLM database interrupted")
                projected = true
                return true
            }
        }
        val applier = mock(AndroidSyncBusinessApplier::class.java)
        val first = fixture.createInstaller(extensions = setOf(extension), applier = applier)
            .also { it.transactionRunner = { block -> block() } }
        assertEquals("LLM database interrupted", runCatching { first.install(SnapshotInstallTarget(1), bundle, shards) }.exceptionOrNull()?.message)
        // 单包先处理墓碑再写实体。中断前必须已校验一次；重启后仍按同一见证重放一次。
        assertEquals(listOf(expected), applied)
        applied.clear()
        assertEquals("REBASE_PREPARE", fixture.binding.lifecycleState)
        assertTrue(fixture.insertedCoverages.isNotEmpty())
        val lateOperation = SyncOperationEntity(
            "new-local-operation", "space-1", "local", "actor-1", "CONFIG", 11, 11, "{}", "[]",
            "rsshub_settings", "settings", 0, "FIELD_SET", 1, "{}", 1,
            createdWallClock = 2, payloadHash = "hash", signingDigest = "digest", authorSignature = "signature",
            buildStatus = "SIGNED", createdAt = 2, updatedAt = 2,
        )
        `when`(fixture.syncOperationDao.listRecoveryWithState("space-1")).thenReturn(listOf(SyncRecoveryOperation(lateOperation, null)))
        failProjection = false
        val retry = fixture.createInstaller(extensions = setOf(extension), applier = applier)
            .also { it.transactionRunner = { block -> block() } }
        retry.install(SnapshotInstallTarget(1), bundle, shards)
        assertTrue(projected)
        assertEquals(listOf(expected), applied)
        verify(applier).apply(lateOperation)
        assertEquals("STAGING", fixture.binding.lifecycleState)
    }

    @Test
    fun installsAuthenticatedRichWireSnapshot() = runBlocking {
        val fixture = DatabaseFixture(accountId = 1, syncSpaceId = "space-1")
        val (bundle, shards) = createValidBundleAndShards(syncSpaceId = "space-1")
        val keys = SyncDeviceSigningKeyStore()
        val wire = SyncSnapshotWireCodec.toWire(SyncSnapshotWireCodec.Export(bundle, shards), keys)
        assertEquals(SyncSnapshotWireCodec.coverageFromShards(wire.shards), wire.coverage)
        val installer = fixture.createInstaller(keys)
        installer.transactionRunner = { it() }
        val result = installer.installWire(
            SnapshotInstallTarget(fixture.accountId, now = 2000L),
            wire,
            SyncPeerKey(keys.publicKeySpkiBase64("device-1")),
        )
        assertEquals(bundle.snapshotBundleId, result.snapshotBundleId)
        assertEquals(3, result.materializedEntities)
    }

    /** 流式安装只读当前分片。验签之后替换同名分片，必须保留 STARTED，不能发布篡改后的业务数据。 */
    @Test fun streamedShardRecheckedAfterPrepare(): Unit = runBlocking {
        val fixture = DatabaseFixture(1, "space-1")
        val (bundle, shards) = createValidBundleAndShards()
        val keys = SyncDeviceSigningKeyStore()
        val coverage = shards.associate { it.replicationLaneId to mapOf("actor-1" to 10L) }
        val wire = SyncSnapshotWireCodec.toWire(SyncSnapshotWireCodec.Export(bundle, shards), keys)
        assertEquals(coverage, wire.coverage)
        val manifest = SyncSnapshotWireCodec.toStreamManifest(wire)
        val author = SyncPeerKey(keys.publicKeySpkiBase64("device-1"))
        val byLane = wire.shards.associateBy { it.replicationLaneId }
        val installer = fixture.createInstaller(keys).also { it.transactionRunner = { block -> block() } }
        val target = SnapshotInstallTarget(1)
        val changed = SnapshotStreamInput(manifest, author) { lane ->
            val row = byLane.getValue(lane)
            if (lane == "CORE_META" && fixture.binding.lifecycleState == "REBASE_PREPARE") row.copy(entityStateJson = "{}")
            else row
        }
        val failure = runCatching { installer.installStream(target, changed) }.exceptionOrNull()
        assertTrue(failure.toString(), failure is SnapshotCorruptedError)
        assertEquals("REBASE_PREPARE", fixture.binding.lifecycleState)
        assertTrue(fixture.insertedArticles.isEmpty())
        val input = SnapshotStreamInput(manifest, author) { byLane.getValue(it) }
        assertEquals(wire, installer.recoveryTarget(input))
        val substituted = SnapshotStreamInput(manifest, author) { id -> byLane.getValue(id).copy(entityStateJson = "{}") }
        assertTrue(runCatching { installer.recoveryTarget(substituted) }.exceptionOrNull() is SnapshotCorruptedError)
        val result = installer.installStream(target, input)
        assertEquals(3, result.materializedEntities)
        assertEquals("STAGING", fixture.binding.lifecycleState)
    }

    /** 稳定前缀超过目标时保留可恢复实体、配置及附件代次，不能将请求降级为普通安装失败。 */
    @Test fun staleWirePreservesLocalRecoveryEvidence(): Unit = runBlocking {
        val fixture = DatabaseFixture(1, "space-1")
        val (bundle, shards) = createValidBundleAndShards()
        val keys = SyncDeviceSigningKeyStore()
        val installer = fixture.createInstaller(keys).also { it.transactionRunner = { block -> block() } }
        installer.install(SnapshotInstallTarget(1), bundle, shards)
        fixture.binding = fixture.binding.copy(lifecycleState = "ACTIVE")
        val coverage = shards.associate { it.replicationLaneId to mapOf("actor-1" to 10L) }
        val wire = SyncSnapshotWireCodec.toWire(SyncSnapshotWireCodec.Export(bundle, shards), keys)
        assertEquals(coverage, wire.coverage)
        val frontier = SyncCoverageEntity("space-1", "ARTICLE_STATE", "actor-1", stableGcPrefix = 11L, updatedAt = 3)
        `when`(fixture.syncInboxDao.listCoverage("space-1")).thenReturn(listOf(frontier))
        val ref = SyncBlobReferenceEntity(
            syncSpaceId = "space-1", replicationLaneId = "ARTICLE_STATE", ownerEntityType = "article",
            ownerEntitySyncId = "article-sync-1", ownerEntityGeneration = 0, referenceKind = SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND,
            hash = "current", createdAt = 2,
        )
        `when`(fixture.syncBlobDao.listReferencesForLane("space-1", "ARTICLE_STATE")).thenReturn(
            listOf(ref.copy(ownerEntityGeneration = 1, hash = "different-generation"), ref),
        )
        val failure = runCatching {
            installer.installWire(SnapshotInstallTarget(1), wire, SyncPeerKey(keys.publicKeySpkiBase64("device-1")))
        }.exceptionOrNull()
        assertTrue(failure.toString(), failure is SyncLocalRecoverySnapshotRequiredException)
        val capsule = fixture.insertedRecoveryCapsules.single { it.reason == "LOCAL_RECOVERY_SNAPSHOT_REQUIRED" }
        val state = json.decodeFromString<LocalRecoveryStateSnapshot>(capsule.recoveryStateJson)
        assertEquals("current", state.articleState.articles.single().fullContentHash)
        assertEquals("group-sync-1", state.libraryState.feeds.single().groupSyncId)
        assertTrue(state.configStateJson.contains("rsshub_settings"))
        assertEquals(11L, state.coverage.stableGc["ARTICLE_STATE"]?.get("actor-1"))
        assertEquals("ACTIVE", fixture.binding.lifecycleState)
    }

    @Test
    fun corruptedShardHashIsRejected() = runBlocking {
        val fixture = DatabaseFixture(accountId = 1, syncSpaceId = "space-1")
        val (bundle, shards) = createValidBundleAndShards(syncSpaceId = "space-1")
        // 篡改其中一个 Shard 的哈希
        val corruptedShards = shards.mapIndexed { idx, shard ->
            if (idx == 0) shard.copy(shardHash = "tampered-hash") else shard
        }

        val installer = fixture.createInstaller()
        installer.transactionRunner = { it() }
        val error = assertThrows(SnapshotCorruptedError::class.java) {
            runBlocking { installer.install(SnapshotInstallTarget(fixture.accountId), bundle, corruptedShards) }
        }
        assertTrue(error.message!!.contains("Shard hash mismatch"))
    }

    @Test fun historicalCheckpointStillAuthorizesItsSnapshot(): Unit = runBlocking {
        val fixture = DatabaseFixture(1, "space-1")
        val (bundle, shards) = createValidBundleAndShards()
        val keys = SyncDeviceSigningKeyStore()
        val coverage = shards.associate { it.replicationLaneId to mapOf("actor-1" to 10L) }
        fun checkpoint(sequence: Long) = SyncAuthWireCodec.sign(authRoot("space-1").copy(
            authSequence = sequence, objectType = SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT,
            payloadJson = "{\"acceptedPrefixByActorLane\":${json.encodeToString(coverage)}}"), keys)
        val c1 = checkpoint(1)
        val c2 = checkpoint(2)
        `when`(fixture.syncAuthLedgerDao.list("space-1")).thenReturn(listOf(authRoot("space-1"), c1, c2).map {
            SyncAuthLedgerEntity(it.authObjectId, it.syncSpaceId, it.authEpoch, json.encodeToString(it), 1L)
        })
        val stable = bundle.copy(snapshotClass = "GC_BASELINE", authStabilityCheckpointId = c1.authObjectId)
        val wire = SyncSnapshotWireCodec.toWire(SyncSnapshotWireCodec.Export(stable, shards), keys)
        assertEquals(coverage, wire.coverage)
        val installer = fixture.createInstaller(keys).also { it.transactionRunner = { block -> block() } }
        val result = installer.installWire(SnapshotInstallTarget(1), wire, SyncPeerKey(keys.publicKeySpkiBase64("device-1")))
        assertEquals(3, result.materializedEntities)
    }

    @Test
    fun corruptedRootHashIsRejected() = runBlocking {
        val fixture = DatabaseFixture(accountId = 1, syncSpaceId = "space-1")
        val (bundle, shards) = createValidBundleAndShards(syncSpaceId = "space-1")
        val corruptedBundle = bundle.copy(rootHash = "corrupted-root-hash")

        val installer = fixture.createInstaller()
        installer.transactionRunner = { it() }
        val error = assertThrows(SnapshotCorruptedError::class.java) {
            runBlocking { installer.install(SnapshotInstallTarget(fixture.accountId), corruptedBundle, shards) }
        }
        assertTrue(error.message!!.contains("Bundle rootHash mismatch"))
    }

    @Test
    fun missingDependentFeedFailsAtomically() = runBlocking {
        val fixture = DatabaseFixture(accountId = 1, syncSpaceId = "space-1")
        // 构造孤儿文章（feedSyncId 不存在）
        val (bundle, shards) = createValidBundleAndShards(syncSpaceId = "space-1", includeOrphanArticle = true)

        val installer = fixture.createInstaller()
        installer.transactionRunner = { it() }
        val error = assertThrows(SnapshotDependencyMissingError::class.java) {
            runBlocking { installer.install(SnapshotInstallTarget(fixture.accountId), bundle, shards) }
        }
        assertTrue(error.message!!.contains("missing dependent feed mapping"))
    }

    @Test
    fun rejectsUnsafeRebaseWhenRootHashOrPolicyHashIsBlank(): Unit = runBlocking {
        val fixture = DatabaseFixture(accountId = 1, syncSpaceId = "space-1")
        val (bundle, shards) = createValidBundleAndShards(syncSpaceId = "space-1")
        val unsafeBundle = bundle.copy(rootHash = "")

        val installer = fixture.createInstaller()
        installer.transactionRunner = { it() }
        assertThrows(SyncRebaseUnsafeException::class.java) {
            runBlocking { installer.install(SnapshotInstallTarget(fixture.accountId), unsafeBundle, shards) }
        }
    }

    @Test
    fun emptyConfigNeverWritesOutsideTheDatabaseTransaction(): Unit = runBlocking {
        val fixture = DatabaseFixture(accountId = 1, syncSpaceId = "space-1")
        val (bundle, shards) = createValidBundleAndShards(syncSpaceId = "space-1")

        org.mockito.Mockito.`when`(fixture.filterRepo.importRules(org.mockito.kotlin.any()))
            .thenThrow(IllegalStateException("Corrupted rule syntax"))

        val installer = fixture.createInstaller()
        installer.transactionRunner = { it() }
        installer.install(SnapshotInstallTarget(fixture.accountId), bundle, shards)
        org.mockito.Mockito.verify(fixture.filterRepo, org.mockito.Mockito.never()).importRules(org.mockito.kotlin.any())
    }

    @Test fun existingLocalRowsAloneDoNotRejectRebase(): Unit = runBlocking {
        val fixture = DatabaseFixture(1, "space-1")
        val (bundle, shards) = createValidBundleAndShards()
        `when`(fixture.groupDao.queryAll(1)).thenReturn(listOf(Group("local", "Tech", 1)))
        val installer = fixture.createInstaller()
        installer.transactionRunner = { it() }
        val result = installer.install(SnapshotInstallTarget(1), bundle, shards)
        assertEquals(bundle.snapshotBundleId, result.snapshotBundleId)
        assertTrue(fixture.insertedGroups.any { it.name == "Tech" })
        assertTrue(fixture.insertedCoverages.isNotEmpty())
        assertTrue(fixture.insertedRecoveryCapsules.all { it.reason == "SNAPSHOT_INSTALL_READY" })
        assertEquals(SyncSpaceLifecycleState.STAGING.name, fixture.binding.lifecycleState)
    }

    @Test fun foreignShardIsRejectedBeforeMaterialization(): Unit = runBlocking {
        val fixture = DatabaseFixture(1, "space-1")
        val (bundle, shards) = createValidBundleAndShards()
        val installer = fixture.createInstaller()
        assertThrows(IllegalArgumentException::class.java) { runBlocking {
            installer.install(SnapshotInstallTarget(1), bundle, shards.map { it.copy(syncSpaceId = "other") })
        } }
        assertTrue(fixture.insertedGroups.isEmpty())
    }

    /** Desktop 核心见证不能变成本机身份；历史空数组是合法的无订阅、无文章基线。 */
    @Test fun desktopCoreAndExplicitEmptyReaderLanes(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val fields = """{"localAccountId":99,"syncSpaceId":"space-1","lifecycleState":"ACTIVE","deviceId":"remote","witnessId":null}"""
        val tokens = ReaderFieldPayload.parse(fields).mapValues { (field, _) ->
            SyncVersionToken.genesis(SyncVersionToken.Genesis("desktop", "CORE_META"), "space-1:core", field)
        }
        val (bundle, shards) = adjusted { row ->
            when (row.replicationLaneId) {
                "CORE_META" -> row.copy(
                    entityStateJson = """{"entities":[{"entityType":"sync_core","entitySyncId":"space-1:core","generation":0,"fields":$fields}]}""",
                    fieldVersionStateJson = json.encodeToString(mapOf("sync_core:space-1:core" to tokens)),
                )
                "LIBRARY", "ARTICLE_STATE" -> row.copy(entityStateJson = """{"entities":[]}""", fieldVersionStateJson = "[]")
                else -> row
            }
        }
        val installer = f.createInstaller().also { it.transactionRunner = { work -> work() } }
        val result = installer.install(SnapshotInstallTarget(1), bundle, shards)
        assertEquals(0, result.materializedEntities)
        assertTrue(f.insertedFieldCandidates.isEmpty())
        assertEquals(1, f.binding.localAccountId)
        assertEquals("STAGING", f.binding.lifecycleState)
        val malformed = shards.first { it.replicationLaneId == "LIBRARY" }.copy(entityStateJson = "{}")
        assertThrows(SnapshotCorruptedError::class.java) { LegacySnapshotLane(malformed).library }
    }

    /** 跨域墓碑、冲突 token 和本机较高代次均在触及 STARTED 前失败。 */
    @Test fun preflightRefusalsLeaveNoInstallJournal(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val installer = f.createInstaller().also { it.transactionRunner = { work -> work() } }
        val badLane = adjusted { row ->
            if (row.replicationLaneId == "CONFIG") row.copy(
                deletionSummaryJson = """[{"entityType":"article","entitySyncId":"article-sync-1","generation":0}]""",
            ) else row
        }
        val target = SnapshotInstallTarget(1)
        val error = runCatching { installer.install(target, badLane.first, badLane.second) }.exceptionOrNull()
        assertTrue(error.toString(), error is SnapshotCorruptedError)
        val duplicate = adjusted { row ->
            if (row.replicationLaneId != "LIBRARY") return@adjusted row
            val version = json.decodeFromString<List<GenesisFieldVersionSnapshot>>(row.fieldVersionStateJson).single()
            row.copy(fieldVersionStateJson = json.encodeToString(listOf(version, version.copy(valueJson = "null"))))
        }
        val collision = runCatching { installer.install(target, duplicate.first, duplicate.second) }.exceptionOrNull()
        assertTrue(collision.toString(), collision is SyncGenesisVersionCollisionException)
        val (bundle, shards) = createValidBundleAndShards()
        val config = SyncCanonicalIdentity.configRuleSyncId(SyncEntityType.RSSHUB_SETTINGS, "rsshub-settings")
        for ((type, id) in listOf("article" to "article-sync-1", "rsshub_settings" to config)) {
            f.insertedMappings.clear()
            f.insertedMappings += SyncIdentityMappingEntity(
                syncSpaceId = "space-1", entityType = type, localId = "local", syncId = id,
                generation = 3, createdAt = 1, updatedAt = 1,
            )
            val failure = runCatching { installer.install(target, bundle, shards) }.exceptionOrNull()
            assertTrue(failure.toString(), failure is SyncLocalRecoverySnapshotRequiredException)
        }
        assertTrue(f.insertedRecoveryCapsules.isEmpty())
        assertTrue(f.insertedCoverages.isEmpty())
        assertEquals("JOINING", f.binding.lifecycleState)
    }

    /** 即使 retained 为零，已应用但缺日志的前缀仍要求恢复。 */
    @Test fun appliedGapRefusesBaselineBeforeStart(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val (bundle, shards) = createValidBundleAndShards()
        val applied = SyncCoverageEntity("space-1", "ARTICLE_STATE", "actor-1", appliedPrefix = 15L, updatedAt = 1L)
        `when`(f.syncInboxDao.listCoverage("space-1")).thenReturn(listOf(applied))
        val installer = f.createInstaller().also { it.transactionRunner = { work -> work() } }
        val failure = runCatching { installer.install(SnapshotInstallTarget(1), bundle, shards) }.exceptionOrNull()
        assertTrue(failure.toString(), failure is SyncLocalRecoverySnapshotRequiredException)
        assertTrue(f.insertedRecoveryCapsules.isEmpty())
        assertTrue(f.insertedCoverages.isEmpty())
    }

    /** 未安装文章域时仍存在本机子行，不能依赖级联删除完成 Feed 墓碑。 */
    @Test fun pausedArticleChildrenPreventFeedDelete(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val (bundle, shards) = adjusted { row ->
            if (row.replicationLaneId == "LIBRARY") row.copy(
                deletionSummaryJson = """[{"entityType":"feed","entitySyncId":"feed-sync-1","generation":0}]""",
            ) else row
        }
        `when`(f.articleDao.countByFeedId(org.mockito.kotlin.eq(1), org.mockito.kotlin.any())).thenReturn(1)
        val target = SnapshotInstallTarget(1, selectedLanes = setOf("AUTH", "CORE_META", "LIBRARY"))
        val installer = f.createInstaller().also { it.transactionRunner = { work -> work() } }
        val failure = runCatching { installer.install(target, bundle, shards) }.exceptionOrNull()
        assertTrue(failure.toString(), failure?.message.orEmpty().contains("live child entities"))
        org.mockito.kotlin.verify(f.feedDao, org.mockito.kotlin.never()).delete(org.mockito.kotlin.any<Feed>())
        assertEquals("REBASE_PREPARE", f.binding.lifecycleState)
    }

    /** 两个逻辑身份复用已绑定的同代行，胜者按成员联合裁决，而不是按最后写入者决定。 */
    @Test fun aliasesSharePhysicalFeedWithoutMovingMemberTokens(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val ids = listOf("alias-a", "feed-sync-1")
        f.aliasMembers(ids)
        val edge = SyncAliasEdgePayloadV1("feed", ids.first(), 0, ids.last(), 0)
        val stored = SyncAliasEdgeEntity("space-1", "feed", ids.first(), 0, ids.last(), 0, createdAt = 1)
        `when`(f.syncAliasDao.listEdges("space-1")).thenReturn(listOf(stored))
        `when`(f.syncAliasDao.listEdges("space-1", "feed")).thenReturn(listOf(stored))
        val versions = ids.mapIndexed { position, id ->
            GenesisFieldVersionSnapshot(
                entityType = "feed", entitySyncId = id, entityGeneration = 0, fieldId = "name",
                valueJson = json.encodeToString(if (position == 0) "winner" else "loser"),
                versionToken = SyncVersionToken.genesis(SyncVersionToken.Genesis(if (position == 0) "z" else "a", "LIBRARY"), id, "name"),
            )
        }
        val (bundle, shards) = adjusted { row ->
            when (row.replicationLaneId) {
                "CORE_META" -> row.copy(causalMergeMetadataJson = json.encodeToString(mapOf("aliasEdges" to listOf(edge))))
                "LIBRARY" -> {
                    val state = json.decodeFromString<GenesisLibraryState>(row.entityStateJson)
                    val alias = state.feeds.single().copy(syncId = ids.first(), name = "winner")
                    row.copy(entityStateJson = json.encodeToString(state.copy(feeds = state.feeds + alias)),
                        fieldVersionStateJson = json.encodeToString(versions))
                }
                else -> row
            }
        }
        val installer = f.createInstaller().also { it.transactionRunner = { work -> work() } }
        installer.install(SnapshotInstallTarget(1), bundle, shards)
        assertEquals("winner", f.insertedFeeds.single().name)
        assertEquals(f.insertedFeeds.single().id, f.insertedArticles.single().feedId)
        assertEquals(versions.associate { it.entitySyncId to it.versionToken },
            f.insertedFieldVersions.associate { it.entitySyncId to it.versionToken })
        verify(f.syncAliasDao).upsertProjection(org.mockito.kotlin.argThat { size == 2 })
    }

    /** 即使 URL 一样，其他已绑定身份的产品行也不能被另一条未关联订阅认领。 */
    @Test fun sameUrlDoesNotStealMappedFeed(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        f.insertedFeeds += Feed(id = "old", name = "prior", url = "https://news.ycombinator.com/rss",
            groupId = "old-group", accountId = 1)
        f.insertedMappings += SyncIdentityMappingEntity(
            syncSpaceId = "space-1", entityType = "feed", localId = "old", syncId = "prior", createdAt = 1, updatedAt = 1,
        )
        val (bundle, shards) = createValidBundleAndShards()
        val installer = f.createInstaller().also { it.transactionRunner = { work -> work() } }
        installer.install(SnapshotInstallTarget(1), bundle, shards)
        assertEquals(2, f.insertedFeeds.size)
        assertNotEquals("old", f.insertedArticles.single().feedId)
    }

    /** 已提交聊天基线的尾部重入，锁内拒绝撤销的来源；成功时不得继承 Reader 事务。 */
    @Test fun externalTailRechecksAuthorityBeforeCallingChat(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val (bundle, shards) = createValidBundleAndShards(includeAi = true)
        val lanes = shards.map { it.replicationLaneId }.toSet()
        SyncSnapshotInstallJournal.Target(bundle, lanes, 1L).start(f.database, f.pages, SyncCoverageVector())
        SyncSnapshotInstallJournal.baselineReady(f.database, bundle, 2L)
        f.binding = f.binding.copy(lifecycleState = "REBASE_PREPARE")
        val op = SyncOperationEntity(
            "chat-tail", "space-1", "peer", "actor-1", "AI_HISTORY", 11, 11, "{}", "[]",
            "conversation", "conversation-1", 1, "FIELD_SET", 1, "{}", 1, createdWallClock = 2,
            payloadHash = "hash", signingDigest = "digest", authorSignature = "signature",
            buildStatus = "SIGNED", createdAt = 2, updatedAt = 2,
        )
        `when`(f.syncOperationDao.listRecoveryWithState("space-1")).thenReturn(listOf(SyncRecoveryOperation(op, "APPLIED")))
        val applier = mock(AndroidSyncBusinessApplier::class.java)
        `when`(applier.hasExternalProjection("conversation")).thenReturn(true)
        val installer = f.createInstaller(applier = applier)
        var inside = false
        installer.transactionRunner = { work -> inside = true; work(); inside = false }
        `when`(f.syncInboxDao.findState(op.operationId)).thenReturn("REJECTED")
        val target = SnapshotInstallTarget(1)
        val error = runCatching { installer.install(target, bundle, shards) }.exceptionOrNull()
        assertTrue(error.toString(), error?.message.orEmpty().startsWith("AUTH_REVOKED"))
        org.mockito.kotlin.verify(applier, org.mockito.kotlin.never()).apply(op)
        `when`(f.syncInboxDao.findState(op.operationId)).thenReturn("APPLIED")
        org.mockito.Mockito.doAnswer {
            assertTrue(!inside && f.database.syncProjectionMutex.isLocked)
            Unit
        }.`when`(applier).apply(op)
        installer.install(target, bundle, shards)
        verify(applier).apply(op)
        assertEquals("STAGING", f.binding.lifecycleState)
        verify(f.syncInboxDao).upsertApplyJournal(org.mockito.kotlin.argThat { state == "COMMITTED" })
    }

    /** 用实际签名与授权器核验历史 FIELD_SET；只替换磁盘证据缓存、持久库和产品应用边界。 */
    private suspend fun DatabaseFixture.memberOperation(keys: SyncDeviceSigningKeyStore): SyncOperationEntity {
        val root = authRoot(syncSpaceId)
        val grant = SyncAuthWireCodec.sign(root.copy(
            authSequence = 1, objectType = SyncAuthObjectType.MEMBER_GRANT, targetDeviceId = "member",
            payloadJson = """{"publicKeySpkiBase64":"${keys.publicKeySpkiBase64("member")}"}""",
        ), keys)
        `when`(syncAuthLedgerDao.list(syncSpaceId)).thenReturn(listOf(root, grant).map {
            SyncAuthLedgerEntity(it.authObjectId, syncSpaceId, it.authEpoch, json.encodeToString(it), 1L)
        })
        val payload = """{"field":"name","value":"new"}"""
        val unsigned = SyncOperationEntity(
            operationId = SyncOperationCanonicalizer.operationId(syncSpaceId, "actor-1", "LIBRARY", 2L),
            syncSpaceId = syncSpaceId, actorIncarnationId = "actor-1", authorDeviceId = "member",
            replicationLaneId = "LIBRARY", sequence = 2, logicalClock = 2, entityType = "group",
            entitySyncId = "group-sync-1", entityGeneration = 0, operationType = "FIELD_SET",
            payloadJson = payload, payloadSchemaVersion = 1, schemaVersion = 1,
            dependencyDotsJson = "[]", causalContextJson = """{"lanes":[],"schemaVersion":1}""",
            authGrantId = grant.authObjectId, authEpoch = grant.authEpoch, createdWallClock = 2,
            payloadHash = SyncOperationCanonicalizer.sha256Hex(payload), signingDigest = "",
            buildStatus = "SIGNED", createdAt = 2, updatedAt = 2,
        )
        val op = unsigned.resign(keys)
        val store = mock(SyncPagedSnapshotStore::class.java)
        val sql = mock(android.database.sqlite.SQLiteDatabase::class.java)
        val cursor = mock(android.database.Cursor::class.java)
        val integrity = mock(SyncIntegrityDao::class.java)
        `when`(store.database).thenReturn(sql)
        `when`(sql.rawQuery(org.mockito.kotlin.any(), org.mockito.kotlin.any<Array<String>>())).thenReturn(cursor)
        `when`(database.syncIntegrityDao()).thenReturn(integrity)
        val applier = mock(AndroidSyncBusinessApplier::class.java)
        `when`(applier.canApplyProvisionally(org.mockito.kotlin.any())).thenReturn(true)
        val authority = SyncOperationAuthority(database, SyncValidatedAuthObjects(), keys)
        remote = SyncRemoteApplyCoordinator(database, authority, applier).also { it.verifiedDecoder = SyncVerifiedOperationDecoder(keys, store) }
        return op
    }

    /** 旧成员包不能仅凭作者签名抬高覆盖。真实原操作先行到达后才恢复来源、业务值和可撤销前任。 */
    @Test fun provisionalMemberFieldRequiresSignedSourceAndPredecessor(): Unit = runBlocking {
        for (state in listOf("PENDING", "APPLIED")) {
            val f = DatabaseFixture(1, "space-1")
            val keys = SyncDeviceSigningKeyStore()
            val op = f.memberOperation(keys)
            val (bundle, shards) = memberSnapshot(op)
            val coverage = shards.associate { it.replicationLaneId to mapOf("actor-1" to 10L) }
            val wire = SyncSnapshotWireCodec.toWire(SyncSnapshotWireCodec.Export(bundle, shards), keys)
            assertEquals(coverage, wire.coverage)
            val author = SyncPeerKey(keys.publicKeySpkiBase64("device-1"))
            val target = SnapshotInstallTarget(1, 1234L)
            val installer = f.createInstaller(keys).also { it.transactionRunner = { work -> work() } }
            val error = runCatching { installer.installWire(target, wire, author) }.exceptionOrNull()
            assertTrue(error.toString(), error is SyncRebaseUnsafeException)
            assertTrue(f.insertedRecoveryCapsules.isEmpty() && f.insertedCoverages.isEmpty())
            `when`(f.syncOperationDao.listRecoveryWithState("space-1")).thenReturn(listOf(SyncRecoveryOperation(op, state)))
            `when`(f.syncInboxDao.findState(op.operationId)).thenReturn(state)
            installer.installWire(target, wire, author)
            assertEquals("new", f.insertedGroups.single().name)
            assertEquals(op.operationId, f.insertedFieldVersions.single().sourceOperationId)
            assertEquals(2, f.insertedFieldCandidates.size)
            verify(f.syncInboxDao).markApplied(op.operationId, target.now)
            verify(f.syncInboxDao).upsertRollbackBaseline(org.mockito.kotlin.argThat {
                ReaderRollbackBaseline.decode(valueJson).valueJson == json.encodeToString("Tech")
            })
        }
    }

    /** 同一同步键可出现在不同业务类型中，旧式 type:id 必须保留冒号前的类型。 */
    @Test fun legacyFieldMapKeepsExplicitType(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val token = SyncVersionToken.genesis(SyncVersionToken.Genesis("legacy", "LIBRARY"), "group-sync-1", "name")
        val (bundle, shards) = adjusted { row ->
            if (row.replicationLaneId != "LIBRARY") return@adjusted row
            val state = json.decodeFromString<GenesisLibraryState>(row.entityStateJson)
            val feed = state.feeds.single().copy(syncId = "group-sync-1")
            row.copy(
                entityStateJson = json.encodeToString(state.copy(feeds = listOf(feed))),
                fieldVersionStateJson = json.encodeToString(mapOf("feed:group-sync-1" to mapOf("name" to token))),
            )
        }
        val installer = f.createInstaller().also { it.transactionRunner = { work -> work() } }
        val target = SnapshotInstallTarget(1, selectedLanes = setOf("CORE_META", "AUTH", "LIBRARY"))
        installer.install(target, bundle, shards)
        assertEquals("feed", f.insertedFieldVersions.single().entityType)
        assertEquals(token, f.insertedFieldVersions.single().versionToken)
    }

    /** 无成员历史的唯一 OWNER 或已稳定 Dot 允许原始日志被压缩，但成员临时值缺少前任时不能续装。 */
    @Test fun onlyOwnerOrStableHistoryCanOmitOriginalOperation(): Unit = runBlocking {
        val keys = SyncDeviceSigningKeyStore()
        val candidate = GenesisFieldVersionSnapshot(
            entityType = "group", entitySyncId = "group-sync-1", entityGeneration = 0,
            fieldId = "name", valueJson = json.encodeToString("confirmed"),
            versionToken = SyncVersionToken.operation("actor-1", "LIBRARY", 2),
        )
        val (bundle, shards) = adjusted { row ->
            if (row.replicationLaneId == "LIBRARY") row.copy(fieldVersionStateJson = json.encodeToString(listOf(candidate))) else row
        }
        val coverage = shards.associate { it.replicationLaneId to mapOf("actor-1" to 10L) }
        val wire = SyncSnapshotWireCodec.toWire(SyncSnapshotWireCodec.Export(bundle, shards), keys)
        assertEquals(coverage, wire.coverage)
        val author = SyncPeerKey(keys.publicKeySpkiBase64("device-1"))
        val root = authRoot("space-1")
        val grant = SyncAuthWireCodec.sign(root.copy(
            authSequence = 1L, objectType = SyncAuthObjectType.MEMBER_GRANT, targetDeviceId = "member",
        ), keys)
        val checkpoint = SyncAuthWireCodec.sign(root.copy(
            authSequence = 2L, objectType = SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT,
            payloadJson = """{"acceptedPrefixByActorLane":{"LIBRARY":{"actor-1":2}}}""",
        ), keys)
        for (history in listOf(listOf(root), listOf(root, grant), listOf(root, grant, checkpoint))) {
            val f = DatabaseFixture(1, "space-1")
            `when`(f.syncAuthLedgerDao.list("space-1")).thenReturn(history.map {
                SyncAuthLedgerEntity(it.authObjectId, "space-1", it.authEpoch, json.encodeToString(it), 1L)
            })
            val installer = f.createInstaller(keys).also { it.transactionRunner = { work -> work() } }
            val result = runCatching { installer.installWire(SnapshotInstallTarget(1), wire, author) }
            if (grant in history && checkpoint !in history) {
                assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("predecessor evidence"))
                assertTrue(f.insertedRecoveryCapsules.isEmpty() && f.insertedCoverages.isEmpty())
            } else {
                assertEquals(3, result.getOrThrow().materializedEntities)
                assertEquals("confirmed", f.insertedGroups.single().name)
            }
        }
    }

    /** 旧 Desktop 的可空字段保留寄存器 null；Reader 的非空列复用通用实体转换。 */
    @Test fun desktopNullsSurviveAsEvidenceNotNullReaderColumns(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val fields = listOf("url", "publishedAt", "contentHtml")
        val versions = fields.map { field ->
            GenesisFieldVersionSnapshot(
                entityType = "article", entitySyncId = "a", entityGeneration = 0L, fieldId = field, valueJson = "null",
                versionToken = SyncVersionToken.genesis(SyncVersionToken.Genesis("desktop", "ARTICLE_STATE"), "a", field),
            )
        }
        val (bundle, shards) = adjusted { row ->
            if (row.replicationLaneId != "ARTICLE_STATE") return@adjusted row
            row.copy(
                entityStateJson = """{"entities":[{"entitySyncId":"a","entityType":"article","generation":0,
                    "fields":{"feedSyncId":"feed-sync-1","url":null,"publishedAt":null,"contentHtml":null}}]}""",
                fieldVersionStateJson = json.encodeToString(versions),
            )
        }
        f.createInstaller().also { it.transactionRunner = { work -> work() } }.install(SnapshotInstallTarget(1), bundle, shards)
        val article = f.insertedArticles.single()
        assertEquals("", article.link)
        assertEquals(0L, article.date.time)
        assertEquals("", article.rawDescription)
        assertEquals(fields.associateWith { "null" }, f.insertedFieldCandidates.filter { it.entityType == "article" }
            .associate { it.fieldId to it.valueJson })
    }

    /** 重启时旧墓碑不能覆盖本包已经落库的新代，单独的墓碑汇总不构成复活证明。 */
    @Test fun readerRevivalCanResumeWithOlderTombstone(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        f.aliasMembers(emptyList())
        val (bundle, shards) = adjusted { row ->
            if (row.replicationLaneId != "ARTICLE_STATE") return@adjusted row
            row.copy(
                entityStateJson = """{"entities":[{"entitySyncId":"a","entityType":"article","generation":1,
                    "fields":{"feedSyncId":"feed-sync-1","title":"alive"}}]}""",
                deletionSummaryJson = """[{"entityType":"article","entitySyncId":"a","generation":0}]""",
            )
        }
        val first = f.createInstaller()
        first.transactionRunner = { work ->
            work()
            if (f.insertedCoverages.isNotEmpty()) error("interrupted after Reader")
        }
        val failure = runCatching { first.install(SnapshotInstallTarget(1), bundle, shards) }.exceptionOrNull()
        assertEquals("interrupted after Reader", failure?.message)
        val id = f.insertedMappings.single { it.entityType == "article" }
        assertEquals(1L, id.generation)
        val second = f.createInstaller().also { it.transactionRunner = { work -> work() } }
        second.install(SnapshotInstallTarget(1), bundle, shards)
        assertEquals("STAGING", f.binding.lifecycleState)
        assertEquals(id, f.insertedMappings.single { it.entityType == "article" })
    }

    /** 构造具有真实成员字段承诺的工作快照。 */
    private fun memberSnapshot(op: SyncOperationEntity): Pair<SyncSnapshotBundleEntity, List<SyncSnapshotShardEntity>> {
        val candidate = GenesisFieldVersionSnapshot(
            entityType = op.entityType, entitySyncId = op.entitySyncId, entityGeneration = op.entityGeneration,
            fieldId = "name", valueJson = json.encodeToString("new"), logicalClock = op.logicalClock,
            causalContextJson = op.causalContextJson,
            versionToken = SyncVersionToken.operation(op.actorIncarnationId, op.replicationLaneId, op.sequence),
        )
        return adjusted { row ->
            if (row.replicationLaneId != "LIBRARY") return@adjusted row
            val prior = json.decodeFromString<List<GenesisFieldVersionSnapshot>>(row.fieldVersionStateJson)
            row.copy(fieldVersionStateJson = json.encodeToString(prior + candidate))
        }
    }

    /** 插入真实 OWNER 的后续授权事件，不替换之前已经验证的历史。 */
    private suspend fun DatabaseFixture.appendAuth(event: SyncAuthProtocolObject) {
        val rows = syncAuthLedgerDao.list(syncSpaceId)
        val row = SyncAuthLedgerEntity(event.authObjectId, syncSpaceId, event.authEpoch, json.encodeToString(event), 2L)
        `when`(syncAuthLedgerDao.list(syncSpaceId)).thenReturn(rows + row)
    }

    /** 稳定操作即使因前序缺口仍为 PENDING，也要核对实际字段后在同一事务核销；缺少效果不得越过。 */
    @Test fun coveredStablePendingRequiresRealEffect(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val keys = SyncDeviceSigningKeyStore()
        val op = f.memberOperation(keys)
        val checkpoint = SyncAuthWireCodec.sign(authRoot(f.syncSpaceId).copy(
            authSequence = 2L, objectType = SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT,
            payloadJson = """{"acceptedPrefixByActorLane":{"LIBRARY":{"actor-1":2}}}""",
        ), keys)
        f.appendAuth(checkpoint)
        `when`(f.syncOperationDao.listRecoveryWithState(f.syncSpaceId)).thenReturn(listOf(SyncRecoveryOperation(op, "PENDING")))
        `when`(f.syncInboxDao.findState(op.operationId)).thenReturn("PENDING")
        val installer = f.createInstaller(keys).also { it.transactionRunner = { work -> work() } }
        val (emptyBundle, emptyShards) = createValidBundleAndShards()
        val failed = runCatching { installer.install(SnapshotInstallTarget(1), emptyBundle, emptyShards) }.exceptionOrNull()
        assertTrue(failed.toString(), failed?.message.orEmpty().contains("would skip pending"))
        assertTrue(f.insertedCoverages.isEmpty() && f.insertedRecoveryCapsules.isEmpty())
        val (bundle, shards) = memberSnapshot(op)
        installer.install(SnapshotInstallTarget(1, 42), bundle, shards)
        verify(f.syncInboxDao).markAuthorizationStable(op.operationId, checkpoint.authObjectId)
        verify(f.syncInboxDao).markApplied(op.operationId, 42)
        assertEquals("new", f.insertedGroups.single().name)
        assertEquals("STAGING", f.binding.lifecycleState)
    }

    /** STARTED 之后撤回成员授权，尚未应用的 Inbox 不会被撤销器写成 REJECTED；必须重查账本。 */
    @Test fun pendingSourceRevokedBetweenPreflightAndCommit(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val keys = SyncDeviceSigningKeyStore()
        val op = f.memberOperation(keys)
        val (bundle, shards) = memberSnapshot(op)
        `when`(f.syncOperationDao.listRecoveryWithState(f.syncSpaceId)).thenReturn(listOf(SyncRecoveryOperation(op, "PENDING")))
        `when`(f.syncInboxDao.findState(op.operationId)).thenReturn("PENDING")
        val revoked = SyncAuthWireCodec.sign(authRoot(f.syncSpaceId).copy(
            authSequence = 2L, objectType = SyncAuthObjectType.MEMBER_REVOKE,
            targetDeviceId = "member", revokeCutoffByActorLane = emptyMap(),
        ), keys)
        val installer = f.createInstaller(keys)
        installer.transactionRunner = { work ->
            work()
            if (f.binding.lifecycleState == "REBASE_PREPARE") f.appendAuth(revoked)
        }
        val failure = runCatching { installer.install(SnapshotInstallTarget(1), bundle, shards) }.exceptionOrNull()
        assertTrue(failure.toString(), failure?.message.orEmpty().startsWith("AUTH_REVOKED"))
        assertTrue(f.insertedGroups.isEmpty() && f.insertedCoverages.isEmpty())
        assertEquals("REBASE_PREPARE", f.binding.lifecycleState)
    }

    /** 本机已签名的合法字段没有 Inbox；作者、签名及同空间 actor 同时匹配后可参与裁决。 */
    @Test fun locallySignedFieldDoesNotRequireInbox(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val keys = SyncDeviceSigningKeyStore()
        val op = f.memberOperation(keys)
        val (bundle, shards) = memberSnapshot(op)
        `when`(f.syncOperationDao.listRecoveryWithState(f.syncSpaceId)).thenReturn(listOf(SyncRecoveryOperation(op, null)))
        `when`(f.syncRuntimeDao.findDeviceIdentity()).thenReturn(
            SyncDeviceIdentityEntity(deviceId = op.authorDeviceId, witnessId = "w", createdAt = 0, updatedAt = 1),
        )
        `when`(f.syncRuntimeDao.findActor(op.actorIncarnationId)).thenReturn(
            SyncActorIncarnationEntity(op.actorIncarnationId, op.syncSpaceId, op.authorDeviceId, "ACTIVE", 1),
        )
        val installer = f.createInstaller(keys).also { it.transactionRunner = { work -> work() } }
        installer.install(SnapshotInstallTarget(1), bundle, shards)
        assertEquals(op.operationId, f.insertedFieldVersions.single().sourceOperationId)
        assertEquals("new", f.insertedGroups.single().name)
        org.mockito.kotlin.verify(f.syncInboxDao, org.mockito.kotlin.never()).markApplied(org.mockito.kotlin.any(), org.mockito.kotlin.any())
    }

    /** 已拒绝的正文标题来源即使是非临时字段也不能被快照重新引入。 */
    @Test fun rejectedNonReversibleDotCannotBeRestored(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val keys = SyncDeviceSigningKeyStore()
        val op = f.memberOperation(keys).copy(
            replicationLaneId = "ARTICLE_STATE", entityType = "article", entitySyncId = "article-sync-1",
        )
        `when`(f.syncOperationDao.listRecoveryWithState(f.syncSpaceId)).thenReturn(listOf(SyncRecoveryOperation(op, "REJECTED")))
        val field = GenesisFieldVersionSnapshot(
            entityType = op.entityType, entitySyncId = op.entitySyncId, entityGeneration = 0L,
            fieldId = "title", valueJson = json.encodeToString("new"),
            versionToken = SyncVersionToken.operation(op.actorIncarnationId, op.replicationLaneId, op.sequence),
        )
        val (bundle, shards) = adjusted { row ->
            if (row.replicationLaneId == op.replicationLaneId) row.copy(fieldVersionStateJson = json.encodeToString(listOf(field))) else row
        }
        val installer = f.createInstaller(keys).also { it.transactionRunner = { work -> work() } }
        val error = runCatching { installer.install(SnapshotInstallTarget(1), bundle, shards) }.exceptionOrNull()
        assertTrue(error.toString(), error?.message.orEmpty().startsWith("AUTH_REVOKED"))
        assertTrue(f.insertedRecoveryCapsules.isEmpty() && f.insertedCoverages.isEmpty())
    }

    /** 原始配置身份和父代次不改写，两个配置候选以相反的数组顺序携带。 */
    private fun feedPreferences(ids: List<String>): Pair<SyncSnapshotBundleEntity, List<SyncSnapshotShardEntity>> {
        val type = SyncEntityType.WEBSITE_PARSE_PREFERENCE
        val versions = ids.map { id ->
            val syncId = SyncCanonicalIdentity.configRuleSyncId(type, id)
            val value = """{"feedSyncId":"$id","feedGeneration":0,"dynamicRenderingEnabled":${id == "feed-b"}}"""
            GenesisFieldVersionSnapshot(
                entityType = type.wireName, entitySyncId = syncId, entityGeneration = 0L,
                fieldId = "preference", valueJson = value,
                versionToken = SyncVersionToken.genesis(SyncVersionToken.Genesis(if (id == "feed-b") "z" else "a", "CONFIG"), syncId, "preference"),
            )
        }
        val entities = versions.joinToString(",") { row ->
            """{"entityType":"${row.entityType}","entitySyncId":"${row.entitySyncId}","generation":0,
                "fields":{"preference":${row.valueJson}}}"""
        }
        return adjusted { row ->
            if (row.replicationLaneId != "CONFIG") return@adjusted row
            row.copy(
                entityStateJson = row.entityStateJson.replaceFirst("[{", "[$entities,{"),
                fieldVersionStateJson = json.encodeToString(versions),
            )
        }
    }

    /** A 的设置已缺席时，B 对同一本地订阅的设置不能被误删；A、B 都存在时共同裁决。 */
    @Test fun aliasPreferencesApplyOnePhysicalWinner(): Unit = runBlocking {
        val ids = listOf("feed-b", "feed-sync-1")
        for (incoming in listOf(ids, ids.take(1))) {
            val f = DatabaseFixture(1, "space-1")
            f.aliasMembers(ids)
            val edge = SyncAliasEdgeEntity("space-1", "feed", ids.first(), 0, ids.last(), 0, createdAt = 1)
            `when`(f.syncAliasDao.listEdges("space-1")).thenReturn(listOf(edge))
            // 只有旧 A 的真实产品行，B 通过同代组件复用它。
            f.insertedFeeds += Feed(id = "local", name = "Feed", url = "url", groupId = "group", accountId = 1)
            val type = SyncEntityType.WEBSITE_PARSE_PREFERENCE
            f.insertedMappings += SyncIdentityMappingEntity(
                syncSpaceId = "space-1", entityType = "feed", syncId = ids.last(), localId = "local",
                generation = 0, createdAt = 1, updatedAt = 1,
            )
            f.insertedMappings += SyncIdentityMappingEntity(
                syncSpaceId = "space-1", entityType = type.wireName, localId = ids.last(),
                syncId = SyncCanonicalIdentity.configRuleSyncId(type, ids.last()), createdAt = 1, updatedAt = 1,
            )
            val (bundle, shards) = feedPreferences(incoming)
            val target = SnapshotInstallTarget(1, selectedLanes = setOf("CORE_META", "AUTH", "CONFIG"))
            f.createInstaller().also { it.transactionRunner = { work -> work() } }.install(target, bundle, shards)
            val repo = f.websiteParsePreferenceRepo
            verify(repo).applyUserSyncState(org.mockito.kotlin.eq("local"), org.mockito.kotlin.argThat { dynamicRenderingEnabled })
            org.mockito.kotlin.verify(repo, org.mockito.kotlin.never()).applyUserSyncState("local", null)
            assertEquals(incoming.size, f.insertedFieldCandidates.size)
        }
    }

    /** 恢复胶囊包含本机 RSSHub 设置，与真实配置保存一样先建立同步身份。 */
    private fun DatabaseFixture.seedSettingsIdentity() {
        val type = SyncEntityType.RSSHUB_SETTINGS
        insertedMappings += SyncIdentityMappingEntity(
            syncSpaceId = syncSpaceId, entityType = type.wireName, localId = "rsshub-settings",
            syncId = SyncCanonicalIdentity.configRuleSyncId(type, "rsshub-settings"), createdAt = 1, updatedAt = 1,
        )
    }

    /** 初次安装时本地 BUILT 的 Outbox 不再位于 pending 列表；签名和读取真实尾部必须共用业务锁。 */
    @Test fun firstInstallPreservesBuiltLocalOperationBeforeTakingTail(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val keys = SyncDeviceSigningKeyStore()
        val signed = f.memberOperation(keys)
        f.seedSettingsIdentity()
        var current = signed.copy(authorSignature = null, buildStatus = "AWAITING_SIGNATURE")
        `when`(f.syncOperationDao.listRecoveryWithState(f.syncSpaceId)).thenAnswer {
            assertTrue(f.database.syncProjectionMutex.isLocked)
            listOf(SyncRecoveryOperation(current, null))
        }
        val (bundle, shards) = adjusted { row ->
            if (row.replicationLaneId != "LIBRARY") return@adjusted row
            val frontier = SyncGenesisCodec.encodeFrontiers(mapOf("LIBRARY" to mapOf("actor-1" to 1L)))
            row.copy(frontierByActorJson = frontier, receivedCoverageSummaryJson = frontier)
        }
        val applier = mock(AndroidSyncBusinessApplier::class.java)
        val installer = f.createInstaller(keys, applier = applier).also { it.transactionRunner = { work -> work() } }
        val target = SnapshotInstallTarget(1)
        val failure = runCatching { installer.install(target, bundle, shards) }.exceptionOrNull()
        assertTrue(failure.toString(), failure?.message.orEmpty().contains("awaiting signature"))
        assertTrue(f.insertedRecoveryCapsules.isEmpty())
        `when`(f.signer.signPending(org.mockito.kotlin.any(), org.mockito.kotlin.any(), org.mockito.kotlin.any())).thenAnswer {
            assertTrue(f.database.syncProjectionMutex.isLocked)
            if (current == signed) return@thenAnswer 0
            assertTrue(SyncOperationSigner(f.database, keys).verify(keys.publicKeySpkiBase64("member"), signed))
            current = signed
            1
        }
        installer.install(target, bundle, shards)
        verify(applier).apply(signed)
        assertEquals("STAGING", f.binding.lifecycleState)
    }

    /** 变更 Dot、依赖或字段后重签实际信封，安装器必须独立核对其承诺。 */
    private fun SyncOperationEntity.resign(keys: SyncDeviceSigningKeyStore): SyncOperationEntity {
        val canonical = SyncOperationCanonicalizer.canonicalJson(payloadJson)
        val unsigned = copy(
            operationId = SyncOperationCanonicalizer.operationId(syncSpaceId, actorIncarnationId, replicationLaneId, sequence),
            payloadJson = canonical, payloadHash = SyncOperationCanonicalizer.sha256Hex(canonical),
            signingDigest = "", authorSignature = null,
        )
        return unsigned.copy(
            signingDigest = SyncOperationCanonicalizer.signingDigest(unsigned),
            authorSignature = keys.signBase64(authorDeviceId, SyncOperationCanonicalizer.signingMaterial(unsigned).toByteArray()),
        )
    }

    /** 已收取但尚未投影的操作与其实际 Inbox 行同属一个 Dot。 */
    private suspend fun DatabaseFixture.pending(rows: List<SyncOperationEntity>) {
        `when`(syncOperationDao.listRecoveryWithState(syncSpaceId)).thenReturn(rows.map { SyncRecoveryOperation(it, "PENDING") })
        rows.forEach { `when`(syncInboxDao.findState(it.operationId)).thenReturn("PENDING") }
    }

    /** 旧包不能把当前客户端尚不理解的版本核销成 APPLIED。 */
    @Test fun pendingSnapshotRequiresSupportedOperationAndPayload(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val keys = SyncDeviceSigningKeyStore()
        val base = f.memberOperation(keys)
        val (bundle, shards) = memberSnapshot(base)
        val installer = f.createInstaller(keys).also { it.transactionRunner = { work -> work() } }
        for (op in listOf(base.copy(schemaVersion = 2), base.copy(payloadSchemaVersion = 2))) {
            f.pending(listOf(op.resign(keys)))
            val failure = runCatching { installer.install(SnapshotInstallTarget(1), bundle, shards) }.exceptionOrNull()
            assertTrue(failure.toString(), failure is SyncApplyDeferredException && failure.message.orEmpty().contains("schema"))
        }
        assertTrue(f.insertedRecoveryCapsules.isEmpty() && f.insertedCoverages.isEmpty())
    }

    /** 快照证明与已应用前缀可共同满足依赖；没有证明或中间被拒绝时不能写断点。 */
    @Test fun pendingSnapshotDependenciesStopAtFirstRejection(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val keys = SyncDeviceSigningKeyStore()
        val dependencies = listOf(SyncDotWire("other", "LIBRARY", 3L), SyncDotWire("actor-1", "CONFIG", 5L))
        val op = f.memberOperation(keys).copy(dependencyDotsJson = json.encodeToString(dependencies)).resign(keys)
        f.pending(listOf(op))
        val installer = f.createInstaller(keys).also { it.transactionRunner = { work -> work() } }
        val (bundle, shards) = memberSnapshot(op)
        val target = SnapshotInstallTarget(1, 333L)
        `when`(f.syncRuntimeDao.readerCutPrefixes(f.syncSpaceId)).thenReturn(emptyList())
        `when`(f.syncOperationDao.firstRejectedForSnapshot(f.syncSpaceId)).thenReturn(emptyList())
        val missing = runCatching { installer.install(target, bundle, shards) }.exceptionOrNull()
        assertTrue(missing.toString(), missing is SyncApplyDeferredException && missing.message.orEmpty().contains("dependencies"))
        `when`(f.syncRuntimeDao.readerCutPrefixes(f.syncSpaceId)).thenReturn(listOf(SyncReaderCutPrefix("LIBRARY", "other", 3L)))
        `when`(f.syncOperationDao.firstRejectedForSnapshot(f.syncSpaceId)).thenReturn(listOf(SyncReaderCutPrefix("CONFIG", "actor-1", 4L)))
        val rejected = runCatching { installer.install(target, bundle, shards) }.exceptionOrNull()
        assertTrue(rejected.toString(), rejected is SyncApplyDeferredException && rejected.message.orEmpty().contains("dependencies"))
        assertTrue(f.insertedRecoveryCapsules.isEmpty() && f.insertedCoverages.isEmpty())
        `when`(f.syncOperationDao.firstRejectedForSnapshot(f.syncSpaceId)).thenReturn(emptyList())
        installer.install(target, bundle, shards)
        verify(f.syncInboxDao).markApplied(op.operationId, target.now)
    }

    /** 应用范围不含文章时，AUTH 不能夹带业务实体或借账本字段建立寄存器。 */
    @Test fun authOnlyAcceptsAnIsolatedLedger(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val installer = f.createInstaller().also { it.transactionRunner = { work -> work() } }
        val target = SnapshotInstallTarget(1, selectedLanes = setOf("AUTH", "CORE_META"))
        val article = """{"entityType":"article","entitySyncId":"x","generation":0,"fields":{"title":"hidden"}}"""
        val token = SyncVersionToken.genesis(SyncVersionToken.Genesis("baseline-1", "AUTH"), "space-1:auth", "objects")
        for (mixed in listOf(true, false)) {
            val (bundle, shards) = adjusted { row ->
                if (row.replicationLaneId != "AUTH") return@adjusted row
                if (mixed) row.copy(entityStateJson = row.entityStateJson.removeSuffix("]}") + ",$article]}")
                else row.copy(fieldVersionStateJson = json.encodeToString(mapOf("auth_ledger:space-1:auth" to mapOf("objects" to token))))
            }
            val failure = runCatching { installer.install(target, bundle, shards) }.exceptionOrNull()
            assertTrue(failure.toString(), failure is SnapshotCorruptedError)
            assertTrue(f.insertedRecoveryCapsules.isEmpty() && f.insertedFieldVersions.isEmpty())
        }
    }

    /** 触发反向发布时，旧表的时钟必须来自已核验原操作，不能在转成显式候选时丢失。 */
    @Test fun recoveryConvertsVerifiedTokenTableToCompleteHistory(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        f.seedSettingsIdentity()
        val keys = SyncDeviceSigningKeyStore()
        val op = f.memberOperation(keys)
        f.appendAuth(SyncAuthWireCodec.sign(authRoot(f.syncSpaceId).copy(
            authSequence = 2L, objectType = SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT,
            payloadJson = """{"acceptedPrefixByActorLane":{"LIBRARY":{"actor-1":2}}}""",
        ), keys))
        f.pending(listOf(op))
        val token = SyncVersionToken.operation(op.actorIncarnationId, op.replicationLaneId, op.sequence)
        val (bundle, shards) = adjusted { row ->
            if (row.replicationLaneId != "LIBRARY") return@adjusted row
            row.copy(entityStateJson = row.entityStateJson.replace("Tech", "new"),
                fieldVersionStateJson = json.encodeToString(mapOf("group:group-sync-1" to mapOf("name" to token))))
        }
        val frontier = SyncCoverageEntity(f.syncSpaceId, "LIBRARY", "actor-1", stableGcPrefix = 11L, updatedAt = 3L)
        `when`(f.syncInboxDao.listCoverage(f.syncSpaceId)).thenReturn(listOf(frontier))
        val installer = f.createInstaller(keys).also { it.transactionRunner = { work -> work() } }
        val target = SyncSnapshotWireCodec.toWire(SyncSnapshotWireCodec.Export(bundle, shards), keys)
        val failure = runCatching {
            installer.installWire(SnapshotInstallTarget(1), target, SyncPeerKey(keys.publicKeySpkiBase64("device-1")))
        }.exceptionOrNull()
        assertTrue(failure.toString(), failure is SyncLocalRecoverySnapshotRequiredException)
        val verified = (failure as SyncLocalRecoverySnapshotRequiredException).verified
        val (origin, rows) = createValidBundleAndShards()
        val local = SyncSnapshotWireCodec.toWire(SyncSnapshotWireCodec.Export(origin, rows), keys)
        val scope = SyncSnapshotRecoveryMergeEngine.Selection(setOf("LIBRARY"), 4321L, verified)
        val merged = SyncSnapshotRecoveryMergeEngine.merge(local, target, scope).shards.single()
        val candidates = json.decodeFromString<List<GenesisFieldVersionSnapshot>>(merged.fieldVersionStateJson)
        val stored = candidates.single { it.versionToken == token }
        assertEquals(op.logicalClock, stored.logicalClock)
        assertEquals(op.causalContextJson, stored.causalContextJson)
    }

    /** 令牌表只带字段值和 Dot；列表中伪造的时钟不能因同值被原始操作覆盖。 */
    @Test fun tokenMapRestoresSignedClockWithoutOverridingExplicitConflict(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val keys = SyncDeviceSigningKeyStore()
        val op = f.memberOperation(keys)
        f.appendAuth(SyncAuthWireCodec.sign(authRoot(f.syncSpaceId).copy(
            authSequence = 2L, objectType = SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT,
            payloadJson = """{"acceptedPrefixByActorLane":{"LIBRARY":{"actor-1":2}}}""",
        ), keys))
        f.pending(listOf(op))
        val installer = f.createInstaller(keys).also { it.transactionRunner = { work -> work() } }
        val target = SnapshotInstallTarget(1, 4321)
        val (bad, inconsistent) = memberSnapshot(op.copy(logicalClock = 12L))
        val failure = runCatching { installer.install(target, bad, inconsistent) }.exceptionOrNull()
        assertTrue(failure.toString(), failure?.message.orEmpty().contains("causal metadata differs"))
        assertTrue(f.insertedRecoveryCapsules.isEmpty() && f.insertedCoverages.isEmpty())
        val token = SyncVersionToken.operation(op.actorIncarnationId, op.replicationLaneId, op.sequence)
        val (bundle, shards) = adjusted { row ->
            if (row.replicationLaneId != "LIBRARY") return@adjusted row
            row.copy(entityStateJson = row.entityStateJson.replace("Tech", "new"),
                fieldVersionStateJson = json.encodeToString(mapOf("group:group-sync-1" to mapOf("name" to token))))
        }
        installer.install(target, bundle, shards)
        val stored = f.insertedFieldVersions.single()
        assertEquals(op.logicalClock, stored.logicalClock)
        assertEquals(op.causalContextJson, stored.causalContextJson)
        assertEquals(op.operationId, stored.sourceOperationId)
        assertEquals("new", f.insertedGroups.single().name)
        verify(f.syncInboxDao).markApplied(op.operationId, target.now)
    }

    /** 测试分片只引用原始签名载荷已承诺的字段与因果记录。 */
    private fun SyncOperationEntity.snapshotField(): GenesisFieldVersionSnapshot {
        val (name, value) = readerFields().entries.single()
        return GenesisFieldVersionSnapshot(
            entityType = entityType, entitySyncId = entitySyncId, entityGeneration = entityGeneration,
            fieldId = name, valueJson = value.toString(), logicalClock = logicalClock,
            causalContextJson = causalContextJson,
            versionToken = SyncVersionToken.operation(actorIncarnationId, replicationLaneId, sequence),
        )
    }

    /** 配置候选须与实际产品行同代同值；后继胜者真实生效时，不能误拒同字段的合法败者。 */
    @Test fun pendingConfigRequiresProjectedWinnerNotEveryCandidate(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val keys = SyncDeviceSigningKeyStore()
        val type = SyncEntityType.RSSHUB_SETTINGS
        val older = f.memberOperation(keys).copy(
            replicationLaneId = "CONFIG", entityType = type.wireName,
            entitySyncId = SyncCanonicalIdentity.configRuleSyncId(type, "rsshub-settings"),
            payloadJson = """{"field":"settings","value":{"enabled":false,"instances":[]}}""",
        ).resign(keys)
        val recent = older.copy(sequence = 3L, logicalClock = 3L,
            payloadJson = older.payloadJson.replace("false", "true")).resign(keys)
        f.appendAuth(SyncAuthWireCodec.sign(authRoot(f.syncSpaceId).copy(
            authSequence = 2L, objectType = SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT,
            payloadJson = """{"acceptedPrefixByActorLane":{"CONFIG":{"actor-1":3}}}""",
        ), keys))
        val installer = f.createInstaller(keys).also { it.transactionRunner = { work -> work() } }
        val target = SnapshotInstallTarget(1, 915)
        for (ops in listOf(listOf(older), listOf(recent, older))) {
            f.pending(ops)
            val (bundle, shards) = adjusted { row ->
                if (row.replicationLaneId != "CONFIG") return@adjusted row
                row.copy(fieldVersionStateJson = json.encodeToString(ops.map { it.snapshotField() }))
            }
            val result = runCatching { installer.install(target, bundle, shards) }
            if (ops.size > 1) {
                result.getOrThrow()
                continue
            }
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("projected winner"))
            assertTrue(f.insertedRecoveryCapsules.isEmpty() && f.insertedCoverages.isEmpty())
        }
        verify(f.rssHubSettingsRepo).replaceSyncSettings(org.mockito.kotlin.argThat { enabled })
        verify(f.syncInboxDao).markApplied(older.operationId, target.now)
        verify(f.syncInboxDao).markApplied(recent.operationId, target.now)
    }

    /** 跨库会话只有 FIELD_VERSION 而实体未携带 title 时，主库也不能先写入安装断点。 */
    @Test fun pendingChatCannotClaimAbsentProductField(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val keys = SyncDeviceSigningKeyStore()
        val op = f.memberOperation(keys).copy(
            replicationLaneId = "AI_HISTORY", entityType = "conversation", entitySyncId = "conversation-1",
            entityGeneration = 1, payloadJson = """{"field":"title","value":"new"}""",
        ).resign(keys)
        f.stablePending(op, keys)
        val (bundle, shards) = adjusted(includeAi = true) { row ->
            if (row.replicationLaneId != "AI_HISTORY") return@adjusted row
            row.copy(fieldVersionStateJson = json.encodeToString(listOf(op.snapshotField())))
        }
        val installer = f.createInstaller(keys).also { it.transactionRunner = { work -> work() } }
        val failure = runCatching { installer.install(SnapshotInstallTarget(1), bundle, shards) }.exceptionOrNull()
        assertTrue(failure.toString(), failure?.message.orEmpty().contains("projected winner"))
        assertTrue(f.insertedRecoveryCapsules.isEmpty() && f.insertedCoverages.isEmpty())
    }

    /** Standard 的扩展集合为空，即便会话与已签名字段完全一致也无权确认跨库写入。 */
    @Test fun pendingChatCannotCommitWithoutInstalledWriter(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val keys = SyncDeviceSigningKeyStore()
        val op = f.memberOperation(keys).copy(
            replicationLaneId = "AI_HISTORY", entityType = "conversation", entitySyncId = "conversation-1",
            entityGeneration = 1, payloadJson = """{"field":"title","value":"new"}""",
        ).resign(keys)
        f.stablePending(op, keys)
        val (bundle, shards) = adjusted(includeAi = true) { row ->
            if (row.replicationLaneId != "AI_HISTORY") return@adjusted row
            row.copy(entityStateJson = row.entityStateJson.replace("{}", """{"title":"new"}"""),
                fieldVersionStateJson = json.encodeToString(listOf(op.snapshotField())))
        }
        val installer = f.createInstaller(keys, extensions = emptySet()).also { it.transactionRunner = { work -> work() } }
        val failure = runCatching { installer.install(SnapshotInstallTarget(1), bundle, shards) }.exceptionOrNull()
        assertTrue(failure.toString(), failure?.message.orEmpty().contains("no installed projection"))
        assertTrue(f.insertedRecoveryCapsules.isEmpty() && f.insertedCoverages.isEmpty())
    }

    /** 高序号的孤立代次不能替换同源关系。订阅引用已复活的分组，文章引用未复活的订阅。 */
    @Test fun readerRelationshipsPinParentGenerationToWinningOrigin(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val id = "feed-sync-1"
        val group = GenesisFieldVersionSnapshot(
            entityType = "feed", entitySyncId = id, fieldId = "groupSyncId", valueJson = json.encodeToString("group-sync-1"),
            versionToken = SyncVersionToken.genesis(SyncVersionToken.Genesis("a", "LIBRARY"), id, "groupSyncId"),
        )
        val generation = group.copy(fieldId = "groupGeneration", valueJson = "1",
            versionToken = SyncVersionToken.genesis(SyncVersionToken.Genesis("a", "LIBRARY"), id, "groupGeneration"))
        val orphan = generation.copy(valueJson = "8", versionToken = SyncVersionToken.genesis(SyncVersionToken.Genesis("z", "LIBRARY"), id, "groupGeneration"))
        val feed = GenesisFieldVersionSnapshot(
            entityType = "article", entitySyncId = "article-sync-1", fieldId = "feedSyncId", valueJson = json.encodeToString(id),
            versionToken = SyncVersionToken.operation("actor-1", "ARTICLE_STATE", 2),
        )
        val unpaired = feed.copy(fieldId = "feedGeneration", valueJson = "7",
            versionToken = SyncVersionToken.operation("actor-1", "ARTICLE_STATE", 3))
        val (bundle, shards) = adjusted { row ->
            when (row.replicationLaneId) {
                "LIBRARY" -> row.copy(generationSummaryJson = """{"group:group-sync-1":1}""",
                    fieldVersionStateJson = json.encodeToString(listOf(orphan, group, generation)))
                "ARTICLE_STATE" -> row.copy(fieldVersionStateJson = json.encodeToString(listOf(unpaired, feed)))
                else -> row
            }
        }
        f.createInstaller().also { it.transactionRunner = { work -> work() } }.install(SnapshotInstallTarget(1), bundle, shards)
        assertEquals(f.insertedGroups.single().id, f.insertedFeeds.single().groupId)
        assertEquals(f.insertedFeeds.single().id, f.insertedArticles.single().feedId)
        assertEquals(5, f.insertedFieldCandidates.size)
    }

    /** 使用 OWNER 稳定证明，确保拒绝未知字段时确实由业务写端能力决定。 */
    private suspend fun DatabaseFixture.stablePending(op: SyncOperationEntity, keys: SyncDeviceSigningKeyStore) {
        val coverage = mapOf(op.replicationLaneId to mapOf(op.actorIncarnationId to op.sequence))
        appendAuth(SyncAuthWireCodec.sign(authRoot(syncSpaceId).copy(
            authSequence = 2L, objectType = SyncAuthObjectType.AUTH_STABILITY_CHECKPOINT,
            payloadJson = """{"acceptedPrefixByActorLane":${json.encodeToString(coverage)}}""",
        ), keys))
        pending(listOf(op))
    }

    /** 既有订阅图标只在未下发键时保留。实体显式 null 和获胜的清空操作都要清掉原值。 */
    @Test fun feedIconDistinguishesOmittedEntityAndSignedClear(): Unit = runBlocking {
        for (mode in listOf("missing", "explicit", "pending")) {
            val f = DatabaseFixture(1, "space-1")
            val keys = SyncDeviceSigningKeyStore()
            val local = Feed(id = "local", name = "Feed", url = "url", groupId = "group", accountId = 1, icon = "old")
            f.insertedFeeds += local
            f.insertedMappings += SyncIdentityMappingEntity(
                syncSpaceId = "space-1", entityType = "feed", syncId = "feed-sync-1", localId = local.id,
                generation = 0, createdAt = 1, updatedAt = 1,
            )
            val clear = f.memberOperation(keys).copy(entityType = "feed", entitySyncId = "feed-sync-1",
                payloadJson = """{"field":"icon","value":null}""").resign(keys)
            if (mode == "pending") f.stablePending(clear, keys)
            val (bundle, shards) = adjusted { row ->
                if (row.replicationLaneId != "LIBRARY") return@adjusted row
                val library = json.decodeFromString<GenesisLibraryState>(row.entityStateJson)
                when (mode) {
                    "missing" -> row.copy(entityStateJson = Json.encodeToString(library))
                    "pending" -> row.copy(
                        entityStateJson = json.encodeToString(library.copy(feeds = listOf(library.feeds.single().copy(icon = "obsolete")))),
                        fieldVersionStateJson = json.encodeToString(listOf(clear.snapshotField())),
                    )
                    else -> row
                }
            }
            val target = SnapshotInstallTarget(1, 132)
            f.createInstaller(keys).also { it.transactionRunner = { work -> work() } }.install(target, bundle, shards)
            val expected = if (mode == "missing") local.icon else null
            verify(f.feedDao).updateAll(org.mockito.kotlin.argThat { single().id == local.id && single().icon == expected })
            if (mode == "pending") {
                verify(f.syncInboxDao).markApplied(clear.operationId, target.now)
                assertEquals("null", f.insertedFieldVersions.single().valueJson)
            }
        }
    }

    /** 单包始终携带 A 的完整字段和附件；只有原作者也声明相同正文引用才可核销。 */
    @Test fun pendingArticleBodyRequiresSignedReference(): Unit = runBlocking {
        val body = SyncBlobPayloadCodec.articleFullContentReference("正文 A")
        val other = SyncBlobPayloadCodec.articleFullContentReference("正文 B")
        for (mutation in listOf("FIELD_SET", "UPSERT")) {
            for (ref in listOf(null, other, body.copy(referenceKind = "other"), body.copy(field = "other"), body)) {
                verifyArticleProof(mutation, body, ref)
            }
        }
    }

    /** 每组输入重新签名并安装稳定检查点，避免在权限或签名层提前失败。 */
    private suspend fun verifyArticleProof(mutation: String, body: SyncPayloadBlobRefWire, ref: SyncPayloadBlobRefWire?) {
        val f = DatabaseFixture(1, "space-1")
        val keys = SyncDeviceSigningKeyStore()
        val hash = body.manifest.hash
        val refs = ref?.let { ""","blobRefs":${json.encodeToString(listOf(it))}""" }.orEmpty()
        val payload = if (mutation == "UPSERT") {
            """{"fields":{"title":"Cool News","fullContentHtml":"$hash"}$refs}"""
        } else {
            """{"field":"fullContentHtml","value":"$hash"$refs}"""
        }
        val op = f.memberOperation(keys).copy(replicationLaneId = "ARTICLE_STATE", entityType = "article",
            entitySyncId = "article-sync-1", operationType = mutation, payloadJson = payload).resign(keys)
        f.stablePending(op, keys)
        val (bundle, shards) = articleBodySnapshot(op, body)
        val scope = LegacyInstallScope(LegacySnapshotInput.memory(bundle, shards), SnapshotInstallTarget(1), f.binding)
        val projection = f.createInstaller(keys).projections
        val history = LegacyLocalHistory(listOf(SyncRecoveryOperation(op, "PENDING")), false)
        val result = runCatching { projection.prepare(scope, history, projection.evidence(scope)) }
        if (ref == body) {
            result.getOrThrow().evidence.complete(f.syncInboxDao, scope.lanes)
            verify(f.syncInboxDao).markApplied(op.operationId, scope.now)
            return
        }
        val failure = result.exceptionOrNull()
        val expected = if (ref != null && ref.manifest.hash != hash)
            "Article full-content field hash does not match Blob manifest"
        else "Article full-content operation has no Blob reference"
        assertEquals(expected, failure?.message)
        org.mockito.kotlin.verify(f.syncInboxDao, org.mockito.kotlin.never()).markApplied(op.operationId, scope.now)
    }

    /** 重算分片及根摘要，候选与原签名完全一致，唯一变量是原操作的外层引用。 */
    private fun articleBodySnapshot(op: SyncOperationEntity, body: SyncPayloadBlobRefWire) = adjusted { row ->
        if (row.replicationLaneId != op.replicationLaneId) return@adjusted row
        val state = json.decodeFromString<GenesisArticleState>(row.entityStateJson)
        val article = state.articles.single().copy(fullContentHash = body.manifest.hash)
        val reference = SyncBlobReferenceWire(op.replicationLaneId, op.entityType, op.entitySyncId,
            op.entityGeneration, body.referenceKind, body.manifest.hash)
        val versions = op.readerFields().map { (field, value) ->
            GenesisFieldVersionSnapshot(entityType = op.entityType, entitySyncId = op.entitySyncId,
                entityGeneration = op.entityGeneration, fieldId = field, valueJson = value.toString(),
                logicalClock = op.logicalClock, causalContextJson = op.causalContextJson,
                versionToken = SyncVersionToken.operation(op.actorIncarnationId, op.replicationLaneId, op.sequence))
        }
        row.copy(entityStateJson = json.encodeToString(state.copy(articles = listOf(article))),
            fieldVersionStateJson = json.encodeToString(versions),
            blobManifestIndexJson = json.encodeToString(listOf(body.manifest)),
            blobReferenceIndexJson = json.encodeToString(listOf(reference)))
    }

    /** 支持的协议版本和稳定授权无法替代产品字段支持。未知字段不得推进回执，也不能写断点。 */
    @Test fun stableUnknownArticleFieldRemainsPending(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val keys = SyncDeviceSigningKeyStore()
        val op = f.memberOperation(keys).copy(
            replicationLaneId = "ARTICLE_STATE", entityType = "article", entitySyncId = "article-sync-1",
            payloadJson = """{"field":"futureField","value":"new"}""",
        ).resign(keys)
        f.stablePending(op, keys)
        val (bundle, shards) = adjusted { row ->
            if (row.replicationLaneId != "ARTICLE_STATE") return@adjusted row
            row.copy(fieldVersionStateJson = json.encodeToString(listOf(op.snapshotField())))
        }
        val installer = f.createInstaller(keys).also { it.transactionRunner = { work -> work() } }
        val target = SnapshotInstallTarget(1, 802L)
        val failure = runCatching { installer.install(target, bundle, shards) }.exceptionOrNull()
        assertTrue(failure.toString(), failure is SyncApplyDeferredException)
        assertEquals("Article field projection unavailable: futureField", failure?.message)
        assertTrue(f.insertedRecoveryCapsules.isEmpty() && f.insertedCoverages.isEmpty())
        org.mockito.kotlin.verify(f.syncInboxDao, org.mockito.kotlin.never()).markApplied(op.operationId, target.now)
    }

    /** 旧 title 是合法订阅名称，原始字段、正式业务列与待办回执须同时保留。 */
    @Test fun stableLegacyFeedTitleUsesCanonicalWriterField(): Unit = runBlocking {
        val f = DatabaseFixture(1, "space-1")
        val keys = SyncDeviceSigningKeyStore()
        val op = f.memberOperation(keys).copy(
            entityType = "feed", entitySyncId = "feed-sync-1", payloadJson = """{"field":"title","value":"new"}""",
        ).resign(keys)
        f.stablePending(op, keys)
        val (bundle, shards) = adjusted { row ->
            if (row.replicationLaneId != "LIBRARY") return@adjusted row
            row.copy(fieldVersionStateJson = json.encodeToString(listOf(op.snapshotField().copy(fieldId = "title"))))
        }
        val target = SnapshotInstallTarget(1, 831L)
        f.createInstaller(keys).also { it.transactionRunner = { work -> work() } }.install(target, bundle, shards)
        assertEquals("new", f.insertedFeeds.single().name)
        assertEquals("title", f.insertedFieldVersions.single().fieldId)
        verify(f.syncInboxDao).markApplied(op.operationId, target.now)
    }

    /** 同一签名 Dot 的全部关系端点随旧包到达；缺一端点时保留待办。 */
    private fun chatRelationSnapshot(op: SyncOperationEntity, omitLast: Boolean = false):
        Pair<SyncSnapshotBundleEntity, List<SyncSnapshotShardEntity>> {
        val fields = json.decodeFromString<kotlinx.serialization.json.JsonObject>(op.payloadJson)
        val versions = fields.map { (field, value) ->
            GenesisFieldVersionSnapshot(
                entityType = op.entityType, entitySyncId = op.entitySyncId, entityGeneration = op.entityGeneration,
                fieldId = field, valueJson = value.toString(), logicalClock = op.logicalClock,
                causalContextJson = op.causalContextJson,
                versionToken = SyncVersionToken.operation(op.actorIncarnationId, op.replicationLaneId, op.sequence),
            )
        }
        return adjusted(includeAi = true) { row ->
            if (row.replicationLaneId != "AI_HISTORY") return@adjusted row
            val entity = """{"entityType":"${op.entityType}","entitySyncId":"${op.entitySyncId}",
                "generation":${op.entityGeneration},"fields":${op.payloadJson}}"""
            row.copy(entityStateJson = """{"entities":[$entity]}""", deletionSummaryJson = "[]",
                fieldVersionStateJson = json.encodeToString(if (omitLast) versions.dropLast(1) else versions))
        }
    }

    /** 隔离 Chat 库写入，记录真正交给扩展的关系和提交时点；签名及待办核验仍使用正式安装器。 */
    private class ChatRelationWriter(private val expected: SyncOperationEntity) : SyncBusinessProjectionExtension {
        var interrupt = true
        var validated = false
        val committed = mutableListOf<SyncGenesisProjectionEntity>()

        override fun owns(entityType: String) = entityType == expected.entityType

        override suspend fun apply(operation: SyncOperationEntity): Unit = error("Snapshot must not replay the original operation")

        override fun requireSnapshotOperation(operation: SyncOperationEntity) {
            assertEquals(expected, operation)
            validated = true
        }

        override suspend fun materializeSnapshotEntity(syncSpaceId: String, entity: SyncGenesisProjectionEntity, now: Long): Boolean {
            assertTrue(validated)
            assertEquals(expected.entitySyncId, entity.entitySyncId)
            assertEquals(expected.payloadJson, entity.fieldsJson)
            if (interrupt) error("Chat interrupted before commit")
            return committed.add(entity)
        }
    }

    /** 会话文章与注解引用都是 RELATION_SET，但端点不是 Feed 分组。跨库中断不得提前确认。 */
    @Test fun pendingChatRelationsRequireBothEndpointsAndExternalCommit(): Unit = runBlocking {
        val relations = mapOf(
            "conversation_article" to """{"conversationSyncId":"conversation-1","articleSyncId":"article-sync-1"}""",
            "citation_annotation_ref" to """{"annotationSyncId":"annotation-1","citationRefSyncId":"ref-1"}""",
        )
        for ((type, payload) in relations) {
            val f = DatabaseFixture(1, "space-1")
            val keys = SyncDeviceSigningKeyStore()
            val op = f.memberOperation(keys).copy(
                replicationLaneId = "AI_HISTORY", entityType = type, entitySyncId = "relation-1",
                operationType = "RELATION_SET", payloadJson = payload,
            ).resign(keys)
            f.stablePending(op, keys)
            val writer = ChatRelationWriter(op)
            val target = SnapshotInstallTarget(1, 831L, setOf("CORE_META", "AUTH", "AI_HISTORY"))
            val installer = f.createInstaller(keys, setOf(writer)).also { it.transactionRunner = { work -> work() } }
            val (bad, incomplete) = chatRelationSnapshot(op, omitLast = true)
            val rejected = runCatching { installer.install(target, bad, incomplete) }.exceptionOrNull()
            assertTrue(rejected.toString(), rejected?.message.orEmpty().contains("complete field evidence"))
            assertTrue(f.insertedRecoveryCapsules.isEmpty() && f.insertedCoverages.isEmpty())
            val (bundle, shards) = chatRelationSnapshot(op)
            val interrupted = runCatching { installer.install(target, bundle, shards) }.exceptionOrNull()
            assertEquals("Chat interrupted before commit", interrupted?.message)
            assertTrue(writer.committed.isEmpty() && f.insertedCoverages.none { it.replicationLaneId == "AI_HISTORY" })
            org.mockito.kotlin.verify(f.syncInboxDao, org.mockito.kotlin.never()).markApplied(op.operationId, target.now)
            writer.interrupt = false
            installer.install(target, bundle, shards)
            assertEquals(type, writer.committed.single().entityType)
            verify(f.syncInboxDao).markApplied(op.operationId, target.now)
            assertTrue(f.insertedCoverages.any { it.replicationLaneId == "AI_HISTORY" && it.snapshotPrefix == 10L })
        }
    }
}
