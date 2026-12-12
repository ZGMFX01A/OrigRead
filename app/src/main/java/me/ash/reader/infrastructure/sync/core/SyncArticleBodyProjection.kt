package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.coroutines.sync.withLock
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.rss.ReaderCacheMissException
import me.ash.reader.infrastructure.rss.ReaderContentCache
import me.ash.reader.infrastructure.sync.identity.SyncEntityType

/** 已安装的分页正文和失败补齐共用同一个投影入口；正文文件存在不代表阅读缓存已更新。 */
class SyncArticleBodyProjection @Inject constructor(
    private val database: AndroidDatabase,
    private val store: SyncLocalBlobStore,
    private val cache: ReaderContentCache,
) {
    @Inject lateinit var selection: SyncArticleBodySelection
    @Inject lateinit var policies: SyncLocalLanePolicy
    @Inject lateinit var state: SyncBlobStateService

    /** 下载前先排除已删除、被新版本取代或全部主动驱逐的引用。 */
    internal suspend fun needed(peer: SyncSessionPeer, hash: String): Boolean =
        database.syncProjectionMutex.withLock { targets(peer.binding, hash).isNotEmpty() }

    /** 连接只提供已协商的账户和时间，本机补齐不依赖远端连接。 */
    internal suspend fun publish(peer: SyncSessionPeer, manifest: SyncBlobManifestWire): Boolean =
        publish(peer.binding, manifest, peer.now)

    /** 文件只解码一次，网络等待后重新按当前引用确定全部拥有者；写缓存不占 Reader 事务。 */
    internal suspend fun publish(binding: SyncLocalSpaceBindingEntity, manifest: SyncBlobManifestWire, now: Long): Boolean {
        val account = binding.localAccountId
        val bytes = checkNotNull(store.readVerified(manifest.hash)) { "BLOB_MISSING: ${manifest.hash}" }
        check(bytes.size.toLong() == manifest.totalBytes) { "Article Blob size differs from its manifest" }
        val content = bytes.toString(Charsets.UTF_8)
        // 与本地抓取、撤销、域切换和业务投影互斥，避免校验后又被旧任务覆盖。
        return database.syncProjectionMutex.withLock {
            val ids = targets(binding, manifest.hash)
            try {
                for (id in ids) {
                    if (!matches(id, account, content)) cache.write(content, id, account)
                }
                // 只在完整投影后消除本空间的义务，不能代其他账户或未完成的拥有者确认。
                if (ids.isNotEmpty()) state.markArticlesProjected(binding.syncSpaceId, manifest, now)
            } catch (failure: Throwable) {
                // 已校验文件仍供其它账户使用；本空间的缓存失败须独立可重入。
                state.recordArticleFailure(binding.syncSpaceId, manifest.hash, failure)
                throw failure
            }
            ids.isNotEmpty()
        }
    }

    /** 命中相同内容无需重复原子写入；已有旧正文必须替换，真实存储错误直接上抛。 */
    private suspend fun matches(id: String, account: Int, content: String): Boolean = try {
        cache.read(id, account) == content
    } catch (missing: ReaderCacheMissException) {
        // 仅缓存未命中需要初次发布。
        false
    }

    /** 快照引用只是下载线索；现有空间、账户、策略和已提交的引用才决定可以写入哪些本地文件。 */
    private suspend fun targets(binding: SyncLocalSpaceBindingEntity, hash: String): Set<String> {
        val space = binding.syncSpaceId
        check(database.syncRuntimeDao().findBindingBySpace(space)?.localAccountId == binding.localAccountId) {
            "REBASE_UNSAFE: Sync Space account binding changed during article projection"
        }
        val lane = SyncReplicationLane.ARTICLE_STATE.wireName
        check(policies.read(space).enabled(lane)) { "LANE_POLICY_BLOCKED: article projection paused" }
        val owners = database.syncBlobDao().listReferencesForBlob(space, hash)
        val ids = owners.filter { it.replicationLaneId == lane && it.ownerEntityType == SyncEntityType.ARTICLE.wireName &&
            it.referenceKind == SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND }
            .mapNotNullTo(linkedSetOf()) { selection.currentArticle(it) }
        // 驱逐、墓碑或新胜者已使本空间的任务失效；不改变全局文件可用性。
        if (ids.isEmpty()) database.syncBlobDao().completeArticleProjection(space, hash)
        return ids
    }
}
