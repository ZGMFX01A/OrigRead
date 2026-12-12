package me.ash.reader.infrastructure.rss

import androidx.annotation.CheckResult
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.ash.reader.domain.model.article.Article
import me.ash.reader.infrastructure.content.FullContentCacheException
import me.ash.reader.infrastructure.content.FullContentException
import me.ash.reader.infrastructure.content.FullContentFailureReason
import me.ash.reader.infrastructure.di.IODispatcher
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.core.LibrarySyncMutationCapture
import me.ash.reader.infrastructure.sync.core.SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND
import me.ash.reader.infrastructure.sync.core.SyncBlobAvailabilityState
import me.ash.reader.infrastructure.sync.core.SyncBlobStateService
import me.ash.reader.infrastructure.sync.core.SyncLocalBlobStore
import me.ash.reader.infrastructure.sync.core.SyncLocalEvictionService
import me.ash.reader.infrastructure.sync.core.SyncReplicationLane
import me.ash.reader.infrastructure.sync.identity.SyncEntityType
import timber.log.Timber

class ReaderCacheHelper @Inject constructor(
    private val contentCache: ReaderContentCache,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
    private val rssHelper: RssHelper,
    private val syncMutations: LibrarySyncMutationCapture,
    private val database: AndroidDatabase,
    private val syncBlobStore: SyncLocalBlobStore,
    private val localEviction: SyncLocalEvictionService,
) {
    private val blobState = SyncBlobStateService(database)

    /** 严格写入入口：只有原子发布完成才算缓存成功，存储异常继续传播。 */
    suspend fun writeContentToCache(content: String, article: Article) =
        syncMutations.captureArticleFullContent(article.accountId, article.id, content) {
            contentCache.write(content, article)
        }

    /** 回放只写本地缓存，不重新分配操作序号。 */
    suspend fun writeContentToCacheFromSync(accountId: Int, content: String, articleId: String): Boolean {
        contentCache.write(content, articleId, accountId)
        return true
    }

    /** 分开返回有效正文与缓存写入失败；仅存储失败允许前台继续阅读。 */
    suspend fun cacheFullContent(content: String, article: Article): ReaderFullContentResult {
        return try {
            writeContentToCache(content, article)
            currentCoroutineContext().ensureActive()
            ReaderFullContentResult(content)
        } catch (error: FullContentCacheException) {
            // 已提取的正文继续交给前台；失败原因既返回给调用者，也保留完整日志。
            currentCoroutineContext().ensureActive()
            Timber.w(error, "全文未能保存离线缓存：account=%s article=%s", article.accountId, article.id)
            ReaderFullContentResult(content, cacheWriteFailure = error)
        }
    }

    /** 缓存缺失保持未命中语义；真实存储失败与取消分别交回上层。 */
    @CheckResult
    suspend fun readFullContent(article: Article): Result<String> {
        val result = readFullContentForAccount(article.accountId, article.id)
        if (result.exceptionOrNull() !is ReaderCacheMissException) return result
        return restoreSyncedFullContent(article.accountId, article.id) ?: result
    }

    /** 快照在固定视图中仅读取本地已发布的缓存，不触发恢复或回写。 */
    suspend fun readFullContentForAccount(accountId: Int, articleId: String): Result<String> {
        return try {
            Result.success(contentCache.read(articleId, accountId))
        } catch (error: CancellationException) {
            // 切换文章或取消 Worker 必须终止上层请求。
            throw error
        } catch (error: Exception) {
            // 未命中由抓取入口处理，存储故障保留具体异常类型。
            Result.failure(error)
        }
    }

    /** 抓取结果携带独立的离线保存状态，前台和后台按各自契约消费。 */
    private suspend fun fetchFullContentInternal(
        article: Article,
        allowDynamicFallback: Boolean,
    ): Result<ReaderFullContentResult> = withContext(ioDispatcher) {
        try {
            // 后台批量预取禁止启动 WebView，前台仍使用已有动态正文提取流程。
            val content = rssHelper.parseFullContent(
                link = article.link,
                title = article.title,
                allowDynamicFallback = allowDynamicFallback,
            )
            if (content.isBlank()) {
                throw FullContentException(FullContentFailureReason.NO_CONTENT, "未提取到有效正文")
            }
            Result.success(cacheFullContent(content, article))
        } catch (error: CancellationException) {
            // 取消不能被包装为下载失败或已有正文成功。
            throw error
        } catch (error: Exception) {
            // 网络及提取故障仍是真实失败，只有明确的缓存写入故障有独立结果。
            Result.failure(error)
        }
    }

    /** 阅读页获得正文与离线保存状态；仅缺失或空缓存触发重新抓取。 */
    @CheckResult
    suspend fun readOrFetchFullContentForReading(article: Article): Result<ReaderFullContentResult> {
        val cached = readFullContent(article)
        if (cached.isSuccess) return cached.map { ReaderFullContentResult(it) }
        val failure = cached.exceptionOrNull()
        if (failure !is ReaderCacheMissException) return Result.failure(requireNotNull(failure))
        return fetchFullContentInternal(article, allowDynamicFallback = true)
    }

    /** AI 附件消费正文文本；离线写入状态由结构化读取入口和缓存日志保留。 */
    @CheckResult
    suspend fun readOrFetchFullContent(article: Article): Result<String> =
        readOrFetchFullContentForReading(article).map { it.content }

    /** 后台成功必须有有效缓存；读写、抓取失败均记录真实原因并返回失败。 */
    suspend fun checkOrFetchFullContent(article: Article): Boolean {
        val cached = readFullContent(article)
        if (cached.isSuccess) return true
        val failure = cached.exceptionOrNull()
        if (failure !is ReaderCacheMissException) {
            Timber.w(failure, "全文缓存读取失败：account=%s article=%s", article.accountId, article.id)
            return false
        }
        return fetchFullContentInternal(article, allowDynamicFallback = false).fold(
            onSuccess = { it.cacheWriteFailure == null },
            onFailure = {
                Timber.w(it, "后台全文抓取失败：account=%s article=%s", article.accountId, article.id)
                false
            },
        )
    }

    /**
     * Recover a synced full-content Blob before falling back to the source URL.
     *
     * null means there is no active Sync Blob reference for this article (or the user explicitly
     * LOCAL_EVICTed it), so normal source fetching may proceed. A failed Result means metadata says
     * the synced full content exists but its bytes are not ready yet.
     */
    private suspend fun restoreSyncedFullContent(
        accountId: Int,
        articleId: String,
    ): Result<String>? {
        val binding = database.syncRuntimeDao().findBinding(accountId) ?: return null
        val mapping =
            database.syncIdentityMappingDao().findByLocalId(
                binding.syncSpaceId,
                SyncEntityType.ARTICLE.wireName,
                articleId,
            ) ?: return null
        if (
            localEviction.isEvicted(
                binding.syncSpaceId,
                SyncEntityType.ARTICLE.wireName,
                mapping.syncId,
                mapping.generation,
                SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND,
            )
        ) {
            return null
        }
        val reference =
            database.syncBlobDao()
                .listReferencesForOwner(
                    binding.syncSpaceId,
                    SyncReplicationLane.ARTICLE_STATE.wireName,
                    SyncEntityType.ARTICLE.wireName,
                    mapping.syncId,
                    mapping.generation,
                )
                .firstOrNull { it.referenceKind == SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND }
                ?: return null
        val manifest = database.syncBlobDao().findManifest(reference.hash) ?: return null
        val bytes = syncBlobStore.readVerified(reference.hash)
        if (bytes != null && bytes.size.toLong() == manifest.totalBytes) {
            blobState.markReadyVerified(reference.hash, bytes.size.toLong())
            val content = bytes.toString(Charsets.UTF_8)
            if (content.isNotBlank()) {
                contentCache.write(content, articleId, accountId)
                return Result.success(content)
            }
        }
        if (manifest.availabilityState == SyncBlobAvailabilityState.READY.name) {
            blobState.markMissing(reference.hash)
        }
        return Result.failure(
            FullContentException(
                reason = FullContentFailureReason.SYNC_PENDING,
                message = "Synced full content metadata is available but Blob bytes are not ready",
            )
        )
    }

    /** 归档后仍按被归档文章的账户删除，使用与读写一致的互斥入口。 */
    suspend fun deleteCacheFor(articleId: String, accountId: Int): Boolean {
        val deleted = contentCache.delete(articleId, accountId)
        syncMutations.markArticleFullContentEvicted(accountId, articleId)
        return deleted
    }
}
