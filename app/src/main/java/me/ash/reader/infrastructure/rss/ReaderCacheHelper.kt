package me.ash.reader.infrastructure.rss

import androidx.annotation.CheckResult
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import me.ash.reader.domain.model.article.Article
import me.ash.reader.infrastructure.content.FullContentCacheException
import me.ash.reader.infrastructure.content.FullContentException
import me.ash.reader.infrastructure.content.FullContentFailureReason
import me.ash.reader.infrastructure.di.IODispatcher
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.core.LibrarySyncMutationCapture
import me.ash.reader.infrastructure.sync.core.SyncArticleBodySelection
import me.ash.reader.infrastructure.sync.core.SyncBlobAvailabilityState
import me.ash.reader.infrastructure.sync.core.SyncBlobStateService
import me.ash.reader.infrastructure.sync.core.SyncFrozenSourceContext
import me.ash.reader.infrastructure.sync.core.SyncLocalBlobStore
import me.ash.reader.infrastructure.sync.core.SyncOperationCanonicalizer
import timber.log.Timber

@Singleton
class ReaderCacheHelper @Inject constructor(
    private val contentCache: ReaderContentCache,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
    private val rssHelper: RssHelper,
    private val syncMutations: LibrarySyncMutationCapture,
    private val database: AndroidDatabase,
    private val syncBlobStore: SyncLocalBlobStore,
    private val bodySelection: SyncArticleBodySelection,
) {
    private val blobState = SyncBlobStateService(database)

    /** 严格写入入口：只有原子发布完成才算缓存成功，存储异常继续传播。 */
    suspend fun writeContentToCache(content: String, article: Article) =
        syncMutations.captureArticleFullContent(LibrarySyncMutationCapture.ArticleContent(article.accountId, article.id, content)) {
            contentCache.write(content, article)
        }

    /** 回放调用方已持投影屏障或旧单包 Room 写事务；这里仅取文件锁，不能逆序再取投影锁。 */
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

    /** 用户读取与缺失回填共用同一投影顺序，不能在检查驱逐与发布缓存之间插入删除。 */
    @CheckResult
    suspend fun readFullContent(article: Article): Result<String> = database.syncProjectionMutex.withLock {
        val result = readFullContentForAccount(article.accountId, article.id)
        if (result.exceptionOrNull() !is ReaderCacheMissException) return@withLock result
        try {
            restoreSyncedFullContent(article.accountId, article.id) ?: result
        } catch (cancelled: CancellationException) {
            // 用户取消不得转为可重试的缓存失败。
            throw cancelled
        } catch (failure: Exception) {
            // 本机元数据、校验或写盘失败都要交给阅读页展示，不能按普通未命中重新抓取来源。
            Result.failure(failure)
        }
    }

    /** 快照可在既有屏障内只读缓存，不重入投影锁；冻结转换必须使用同一份冻结库的驱逐事实。 */
    suspend fun readFullContentForAccount(accountId: Int, articleId: String): Result<String> {
        return try {
            val content = contentCache.read(articleId, accountId)
            val source = SyncFrozenSourceContext.database(database)
            if (source.syncBlobDao().isArticleBodyEvicted(accountId, articleId)) {
                throw ReaderCacheMissException("全文已在本机清除：account=$accountId article=$articleId")
            }
            if (staleBody(accountId, articleId, content)) {
                throw ReaderCacheMissException("当前正文尚未物化：account=$accountId article=$articleId")
            }
            Result.success(content)
        } catch (error: CancellationException) {
            // 切换文章或取消 Worker 必须终止上层请求。
            throw error
        } catch (error: Exception) {
            // 未命中由抓取入口处理，存储故障保留具体异常类型。
            Result.failure(error)
        }
    }

    /** 同一 hash 下可能只有一篇失败；其余已写完的文章仍可读，快照也不得把旧文件当作当前正文。 */
    private suspend fun staleBody(accountId: Int, articleId: String, content: String): Boolean {
        val dao = SyncFrozenSourceContext.database(database).syncBlobDao()
        if (!dao.pendingArticleBody(accountId, null)) return false
        return withContext(ioDispatcher) {
            val hash = bodySelection.activeHash(accountId, articleId) ?: return@withContext false
            dao.pendingArticleBody(accountId, hash) && SyncOperationCanonicalizer.sha256Hex(content) != hash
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

    /** 本机主动清除或没有绑定时允许按原策略从来源重新抓取；同步元数据已到但文件缺失则等待补齐。 */
    private suspend fun restoreSyncedFullContent(accountId: Int, articleId: String): Result<String>? {
        val hash = withContext(ioDispatcher) { bodySelection.activeHash(accountId, articleId) } ?: return null
        val manifest = checkNotNull(database.syncBlobDao().findManifest(hash)) {
            "Synced article body reference has no manifest: $hash"
        }
        val bytes = withContext(ioDispatcher) { syncBlobStore.readVerified(hash) }
        if (bytes != null && bytes.size.toLong() == manifest.totalBytes) {
            val content = bytes.toString(Charsets.UTF_8)
            if (content.isNotBlank()) {
                // 按需恢复只确认当前文章，不能清掉同一 hash 下其他拥有者未完成的补齐状态。
                contentCache.write(content, articleId, accountId)
                return Result.success(content)
            }
        }
        if (manifest.availabilityState == SyncBlobAvailabilityState.READY.name) blobState.markMissing(hash)
        return Result.failure(
            FullContentException(
                reason = FullContentFailureReason.SYNC_PENDING,
                message = "Synced full content metadata is available but Blob bytes are not ready",
            )
        )
    }

    /** 归档和重解析均沿用目标文章的账户；未绑定账户仍只删除本机文件，返回真实删除结果。 */
    suspend fun deleteCacheFor(articleId: String, accountId: Int): Boolean =
        syncMutations.evictArticleFullContent(accountId, articleId) { contentCache.delete(articleId, accountId) }
}
