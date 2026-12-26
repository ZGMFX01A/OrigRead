package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.filter.ArticleFilterRepository
import me.ash.reader.infrastructure.json.JsonRule
import me.ash.reader.infrastructure.json.JsonRuleRepository
import me.ash.reader.infrastructure.rss.ReaderCacheHelper
import me.ash.reader.infrastructure.rsshub.RssHubSettingsRepository
import me.ash.reader.infrastructure.rsshub.RssHubSubscriptionRepository
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import me.ash.reader.infrastructure.website.WebsiteParsePreferenceRepository
import me.ash.reader.infrastructure.website.WebsiteRule
import me.ash.reader.infrastructure.website.WebsiteRuleRepository

/**
 * 当操作依赖的实体、空间映射或数据库前置行尚未就绪时抛出此异常。
 *
 * 协调器捕获后会将该操作置为 DEFERRED 状态，保留在 Ingestion 待处理列表中，
 * 绝不会误将未完全应用的操作推进至 AppliedCoverage。
 */
class SyncApplyDeferredException(message: String) : IllegalStateException(message)

/**
 * Reader 业务数据库的 Received -> Applied 业务投影执行器。
 *
 * 协议层操作仅携带跨端稳定的 Sync ID，本地主键严格通过 sync_identity_mapping 表解析；
 * 写入本地业务表前必须完成确定性版本（VersionToken）裁决并记录字段版本胜者，
 * 确保即使网络乱序或重试也不会用旧值覆盖新值或绑定到错误的本地记录。
 */
@Singleton
class AndroidSyncBusinessApplier @Inject constructor(
    private val database: AndroidDatabase,
    private val localBlobStore: SyncLocalBlobStore,
    private val blobState: SyncBlobStateService,
    private val localEviction: SyncLocalEvictionService,
    private val readerCacheHelper: ReaderCacheHelper,
    private val articleFilterRepository: ArticleFilterRepository,
    private val websiteRuleRepository: WebsiteRuleRepository,
    private val jsonRuleRepository: JsonRuleRepository,
    private val rssHubSettingsRepository: RssHubSettingsRepository,
    private val rssHubSubscriptionRepository: RssHubSubscriptionRepository,
    private val websiteParsePreferenceRepository: WebsiteParsePreferenceRepository,
    private val projectionExtensions: Set<@JvmSuppressWildcards SyncBusinessProjectionExtension> = emptySet(),
) : SyncRemoteApplyHandler {
    @Inject lateinit var articleBodies: SyncArticleBodySelection
    @Inject lateinit var boundedArticles: SyncBoundedArticleRows
    @Inject lateinit var fieldRows: SyncFieldStateRows
    @Inject lateinit var retainedFields: SyncRetainedFieldMerge
    private val json = Json { ignoreUnknownKeys = true }
    private val aliasResolver =
        AndroidSyncAliasResolver(database).withFeedDeleteCleanup { localFeedId ->
            articleFilterRepository.deleteByFeed(localFeedId)
            websiteParsePreferenceRepository.delete(localFeedId)
            rssHubSubscriptionRepository.replaceSyncSource(localFeedId, null)
        }

    private val identities = ReaderIdentityRows(database, aliasResolver)
    // Hilt 的成员注入在构造之后完成；投影器只保留无状态依赖，不缓存事务行。
    private val registers by lazy { ReaderFieldRegisters(database, fieldRows, retainedFields) }
    private val subscriptions by lazy { ReaderSubscriptionProjection(database, registers, identities) }
    private val articles by lazy { ReaderArticleProjection(database, boundedArticles, registers, identities) }
    private val config by lazy {
        ReaderConfigProjection(
            database = database,
            identities = identities,
            registers = registers,
            filterRules = articleFilterRepository,
            websites = ReaderRuleSet(WebsiteRule.serializer(), WebsiteRule::id,
                websiteRuleRepository::listSyncRules, websiteRuleRepository::replaceSyncRules),
            jsonRules = ReaderRuleSet(JsonRule.serializer(), JsonRule::id,
                jsonRuleRepository::listSyncRules, jsonRuleRepository::replaceSyncRules),
            rss = ReaderRssSettings(rssHubSettingsRepository),
            preferences = ReaderFeedPreferences(identities, websiteParsePreferenceRepository, rssHubSubscriptionRepository),
        )
    }

    /** 读取 Blob 时不能将扩展库的内容误作 Reader 正文。 */
    internal fun readLocalBlob(entityType: String, hash: String): ByteArray? =
        if (entityType == SyncEntityType.ARTICLE.wireName) {
            localBlobStore.readVerified(hash)
        } else {
            projectionExtensions.firstOrNull { it.owns(entityType) }?.readLocalBlob(hash)
        }

    /** 仅返回已经通过校验、可以直接分块上传的文件。 */
    internal fun localBlobFile(entityType: String, hash: String): java.io.File? =
        if (entityType == SyncEntityType.ARTICLE.wireName) {
            localBlobStore.getBlobFile(hash)?.takeIf { localBlobStore.verifyFile(hash, it) }
        } else {
            projectionExtensions.firstOrNull { it.owns(entityType) }?.localBlobFile(hash)
        }

    internal fun createArticleBlobStagingFile(hash: String): java.io.File =
        localBlobStore.createStagingFile(hash)

    internal fun installFetchedArticleBlob(hash: String, stagedFile: java.io.File): Long =
        localBlobStore.installVerifiedFile(hash, stagedFile)

    internal fun hasProjectionForEntity(entityType: String): Boolean =
        entityType == SyncEntityType.ARTICLE.wireName || projectionExtensions.any { it.owns(entityType) }

    internal fun canApplyWithoutBlob(entityType: String, referenceKind: String): Boolean =
        projectionExtensions.firstOrNull { it.owns(entityType) }
            ?.canApplyWithoutBlob(entityType, referenceKind)
            ?: false

    internal data class FetchedBlob(val space: String, val owner: SyncBlobReferenceWire, val manifest: SyncBlobManifestWire)

    /** 已获取字节按所有者分流；扩展域仍在自己的事务内物化。 */
    internal suspend fun persistFetchedBlob(input: FetchedBlob, bytes: ByteArray) {
        val (space, owner, manifest) = input
        if (owner.ownerEntityType == SyncEntityType.ARTICLE.wireName) {
            localBlobStore.putVerified(manifest.hash, bytes)
            return
        }
        val extension = projectionExtensions.firstOrNull { it.owns(owner.ownerEntityType) }
            ?: throw SyncApplyDeferredException("No Blob materializer for entity type " + owner.ownerEntityType)
        extension.persistFetchedBlob(space, owner.ownerEntityType, owner.ownerEntitySyncId, owner.ownerEntityGeneration,
            owner.referenceKind, manifest, bytes)
    }

    /** 延迟的扩展域内容到达时重新核对实体代次；已失效引用仅保留字节，不覆盖扩展投影。 */
    internal suspend fun refillExtension(owner: SyncBlobReferenceEntity, manifest: SyncBlobManifestWire, bytes: ByteArray) {
        val current = database.syncBlobDao().listReferencesForBlob(owner.syncSpaceId, manifest.hash)
        if (current.none { it.replicationLaneId == owner.replicationLaneId &&
                it.ownerEntityType == owner.ownerEntityType && it.ownerEntitySyncId == owner.ownerEntitySyncId &&
                it.ownerEntityGeneration == owner.ownerEntityGeneration && it.referenceKind == owner.referenceKind }) {
            localBlobStore.putVerified(manifest.hash, bytes)
            return
        }
        val reference = SyncBlobReferenceWire(owner.replicationLaneId, owner.ownerEntityType, owner.ownerEntitySyncId,
            owner.ownerEntityGeneration, owner.referenceKind, owner.hash)
        persistFetchedBlob(FetchedBlob(owner.syncSpaceId, reference, manifest), bytes)
    }

    /** 主动驱逐只作用于该拥有者的正文，不影响其他引用的共享字节。 */
    internal suspend fun shouldFetchBlob(space: String, owner: SyncBlobReferenceWire): Boolean {
        if (owner.ownerEntityType != SyncEntityType.ARTICLE.wireName ||
            owner.referenceKind != SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND) return true
        return !localEviction.isEvicted(space, owner.ownerEntityType, owner.ownerEntitySyncId,
            owner.ownerEntityGeneration, owner.referenceKind)
    }

    /** 每个扩展只构建自己负责的待发操作。 */
    internal suspend fun buildExtensionPendingOperations(
        syncSpaceId: String,
        limit: Int,
        now: Long,
    ): Int =
        projectionExtensions.sumOf { extension ->
            extension.buildPendingOperations(syncSpaceId, limit, now)
        }

    internal suspend fun hasExtensionPendingOutbox(syncSpaceId: String): Boolean =
        projectionExtensions.any { it.hasPendingOutbox(syncSpaceId) }

    /** 临时授权只允许可逐字段恢复的改名和文章状态。 */
    override fun canApplyProvisionally(operation: SyncOperationEntity): Boolean {
        if (operation.operationType != SyncMutationType.FIELD_SET.name) return false
        val field = ReaderFieldPayload.parse(operation.payloadJson)["field"]?.jsonPrimitive?.content
        return field in ReaderFieldPayload.provisionalFields(operation.entityType)
    }

    /** Edition 投影可能提交 Chat，快照尾部必须在 Reader 事务退出后调用。 */
    internal fun hasExternalProjection(entityType: String): Boolean = projectionExtensions.any { it.owns(entityType) }

    /** Reader 操作在调用方持有的业务事务中完成；缺少依赖必须交回协调器延迟。 */
    override suspend fun apply(operation: SyncOperationEntity) {
        if (operation.schemaVersion != READER_SCHEMA || operation.payloadSchemaVersion != READER_SCHEMA) {
            throw SyncApplyDeferredException("Unsupported operation schema; retained for a compatible client")
        }
        when (operation.entityType) {
            SyncEntityType.ALIAS_EDGE.wireName -> {
                require(operation.operationType == SyncMutationType.UPSERT.name) { "alias_edge only supports UPSERT" }
                aliasResolver.applyEdge(operation.syncSpaceId, json.decodeFromString<SyncAliasEdgePayloadV1>(operation.payloadJson),
                    operation.operationId)
            }
            "group", "feed", "article" -> library(operation)
            in CONFIG_TYPES -> config.apply(operation)
            else -> external(operation)
        }
    }

    /** 扩展域独立处理自己的关系，未知实体不能冒用 Feed 寄存器。 */
    private suspend fun external(operation: SyncOperationEntity) {
        val extension = projectionExtensions.firstOrNull { it.owns(operation.entityType) }
        if (extension != null) return extension.apply(operation)
        throw SyncApplyDeferredException("Entity projection unavailable: ${operation.entityType}")
    }

    /** 拆分关系、正文和元数据，保证单个操作只解析一次主身份。 */
    private suspend fun library(operation: SyncOperationEntity) {
        val target = identities.target(operation) ?: return
        when (operation.entityType) {
            "group" -> subscriptions.group(operation, target)
            "feed" -> subscriptions.feed(operation, target)
            "article" -> {
                val payload = ReaderFieldPayload.parse(operation.payloadJson)
                if (operation.operationType == SyncMutationType.FIELD_SET.name &&
                    payload["field"]?.jsonPrimitive?.content == SYNC_ARTICLE_FULL_CONTENT_FIELD) {
                    return applyArticleFullContent(operation, payload, target)
                }
                articles.apply(operation, target, ReaderFieldPayload.fields(ReaderEntityKey(operation), operation.operationType, payload))
            }
        }
    }

    /** 授权撤销重裁所有受影响字段，包括被拒操作败选但曾淘汰其他候选的情况。 */
    suspend fun rollbackField(scope: SyncFieldStateRows.Candidates, revoked: Set<String>) {
        val field = scope.field
        try {
            registers.rollback(scope, revoked) { patch ->
                val target = identities.restore(patch.entity) ?: return@rollback
                when (field.entityType) {
                    "article" -> articles.restore(target, patch)
                    "group", "feed" -> subscriptions.restore(target, patch)
                    in CONFIG_TYPES -> config.restore(patch, target)
                    else -> throw SyncRebaseUnsafeException("REBASE_UNSAFE: unknown rollback entity ${field.entityType}")
                }
            }
        } catch (invalid: IllegalArgumentException) {
            // 损坏的候选或基线不能降级为旧业务值并继续推进授权覆盖。
            throw SyncRebaseUnsafeException("REBASE_UNSAFE: malformed ${field.entityType} rollback field ${field.fieldId}")
                .also { it.initCause(invalid) }
        } catch (missing: SyncApplyDeferredException) {
            // 撤销不是普通增量；当前依赖不完整时不得完成撤销事务。
            throw SyncRebaseUnsafeException("REBASE_UNSAFE: ${missing.message}").also { it.initCause(missing) }
        }
    }

    /** 先登记候选并裁决，只有胜者可替换当前引用，避免晚到败者破坏下次恢复。 */
    private suspend fun applyArticleFullContent(
        operation: SyncOperationEntity,
        payload: JsonObject,
        owner: ReaderIdentityRows.Target,
    ) {
        val reference = articleBodyReference(operation, payload)
        val mapping = owner.mapping ?: throw SyncApplyDeferredException("Missing article identity mapping")
        articles.article(owner) ?: throw SyncApplyDeferredException("Missing article row")
        if (!winsArticleBody(operation, reference.manifest.hash)) return

        val hash = reference.manifest.hash
        val bytes = localBlobStore.readVerified(hash)
        blobState.registerManifest(reference.manifest,
            if (bytes == null) SyncBlobAvailabilityState.BLOB_MISSING else SyncBlobAvailabilityState.READY)
        blobState.replaceOwnerReference(
            syncSpaceId = operation.syncSpaceId, lane = operation.replicationLaneId,
            ownerEntityType = operation.entityType, ownerEntitySyncId = operation.entitySyncId,
            ownerEntityGeneration = operation.entityGeneration, referenceKind = reference.referenceKind, hash = hash,
        )
        // 身份自身的胜者仍可保留引用；只有组件胜者可以写入共享业务行。
        val target = articleBodies.currentArticle(mapping, operation.entitySyncId, hash) ?: return
        if (bytes == null || bytes.size.toLong() != reference.manifest.totalBytes) {
            blobState.markMissing(hash)
            throw SyncApplyDeferredException("BLOB_MISSING:$hash")
        }
        // 单篇只能写这一篇缓存，不代表其他空间或同一哈希的全部引用已经物化。
        if (!readerCacheHelper.writeContentToCacheFromSync(owner.account, bytes.toString(Charsets.UTF_8), target)) {
            throw SyncApplyDeferredException("Unable to materialize synced article full content")
        }
    }

    /** 核对协议字段和值指向同一篇正文，缺失依赖仍按原操作语义等待。 */
    private fun articleBodyReference(operation: SyncOperationEntity, payload: JsonObject): SyncPayloadBlobRefWire {
        val hash = payload["value"]?.jsonPrimitive?.content
            ?: throw SyncApplyDeferredException("Article full-content operation has no Blob hash")
        val reference = SyncBlobPayloadCodec.references(operation.payloadJson).singleOrNull {
            it.field == SYNC_ARTICLE_FULL_CONTENT_FIELD && it.referenceKind == SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND
        } ?: throw SyncApplyDeferredException("Article full-content operation has no Blob reference")
        require(reference.manifest.hash == hash) { "Article full-content field hash does not match Blob manifest" }
        return reference
    }

    /** 正文也经过同一历史裁决，但物化前仍须核对当前别名组件胜者。 */
    private suspend fun winsArticleBody(operation: SyncOperationEntity, hash: String): Boolean {
        val token = SyncVersionToken.operation(operation.actorIncarnationId, operation.replicationLaneId, operation.sequence)
        val patch = registers.merge(operation, mapOf(SYNC_ARTICLE_FULL_CONTENT_FIELD to JsonPrimitive(hash)))
        return patch.tokens[SYNC_ARTICLE_FULL_CONTENT_FIELD] == token
    }

    internal data class ArticleAttachment(
        val syncSpaceId: String, val entitySyncId: String, val generation: Long,
        val localAccountId: Int, val localArticleId: String, val hash: String,
    )

    /** 单包由外层事务保护，分页由外层投影屏障保护；单篇无权确认共享内容已经全部投影。 */
    internal suspend fun materializeSnapshotArticleFullContent(input: ArticleAttachment) {
        if (localEviction.isEvicted(input.syncSpaceId, SyncEntityType.ARTICLE.wireName, input.entitySyncId,
                input.generation, SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND)) return
        try {
            val manifest = database.syncBlobDao().findManifest(input.hash)
                ?: throw SnapshotCorruptedError("Snapshot article has no Blob manifest: ${input.hash}")
            val bytes = localBlobStore.readVerified(input.hash)
            if (bytes == null) {
                blobState.markArticleMissing(input.syncSpaceId, input.hash)
                return
            }
            // 文件已按内容哈希校验；长度仍不一致说明清单矛盾，不能作为普通缺件反复下载。
            if (bytes.size.toLong() != manifest.totalBytes) {
                throw SnapshotCorruptedError("Snapshot article Blob size differs from its manifest: ${input.hash}")
            }
            check(readerCacheHelper.writeContentToCacheFromSync(input.localAccountId, bytes.toString(Charsets.UTF_8), input.localArticleId)) {
                "Unable to materialize snapshot article full content"
            }
        } catch (failure: Throwable) {
            // 单包回滚由外层 journal 继续；分页已提交的引用必须保留可补齐事实。
            if (!database.inTransaction()) blobState.recordArticleFailure(input.syncSpaceId, input.hash, failure)
            throw failure
        }
    }

    private companion object {
        /** Reader 支持的操作及载荷版本。 */
        const val READER_SCHEMA = 1
        /** CONFIG 业务类型；订阅本体仍归 Library。 */
        val CONFIG_TYPES = setOf("filter_rule", "website_rule", "json_rule", "rsshub_settings",
            "website_parse_preference", "rsshub_subscription_source")
    }
}
