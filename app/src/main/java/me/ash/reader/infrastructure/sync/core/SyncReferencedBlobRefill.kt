package me.ash.reader.infrastructure.sync.core

import me.ash.reader.infrastructure.sync.identity.SyncEntityType

/** 只处理已应用且仍被引用的缺件。文章与扩展域共享字节，但分别拥有业务投影。 */
internal class SyncReferencedBlobRefill(
    private val resources: SyncBlobResources,
    private val io: SyncSessionBlobIO,
) {
    private val business = resources.business

    /** 游标跳过仍物理缺失的无效引用；同一哈希尝试后即使访问时间改变也不能重复消耗预算。 */
    suspend fun run(peer: SyncSessionPeer, view: SyncRemoteWindow) {
        val attempted = mutableSetOf<String>()
        var after: SyncBlobRetryCandidate? = null
        while (attempted.size < peer.limit) {
            val remaining = peer.limit - attempted.size
            val page = resources.state.listRetryableReferencedBlobs(peer.space, remaining, after)
            for (candidate in page) {
                val hash = candidate.manifest.hash
                if (hash !in attempted && attempt(peer, view, candidate)) attempted += hash
            }
            if (page.size < remaining) return
            after = page.last()
        }
    }

    /** 文章按当前引用查找全部拥有者，扩展域仍只允许补齐可独立应用的附件。 */
    private suspend fun attempt(peer: SyncSessionPeer, view: SyncRemoteWindow, candidate: SyncBlobRetryCandidate): Boolean {
        val enabled = candidate.references.filter { view.policy.enabled(it.replicationLaneId) }
        val articles = enabled.any {
            it.replicationLaneId == SyncReplicationLane.ARTICLE_STATE.wireName &&
                it.ownerEntityType == SyncEntityType.ARTICLE.wireName && it.referenceKind == SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND
        }
        val attempted = articles && io.fetchArticle(candidate.manifest, optional = true)
        val extensions = enabled.filter { business.canApplyWithoutBlob(it.ownerEntityType, it.referenceKind) }
        if (extensions.isNotEmpty()) refill(peer, candidate.copy(references = extensions))
        return attempted || extensions.isNotEmpty()
    }

    /** 复用校验副本或下载一次；物化失败不能把未完成的附件误标为可用。 */
    private suspend fun refill(peer: SyncSessionPeer, candidate: SyncBlobRetryCandidate) {
        val manifest = candidate.manifest
        val lanes = candidate.references.mapTo(mutableSetOf()) { it.replicationLaneId }
        val request = io.downloadRequest(manifest, lanes)
        val publish: suspend (ByteArray) -> Unit = { bytes ->
            io.publishOwners(request, candidate.references) { owner ->
                business.refillExtension(owner, manifest, bytes)
            }
        }
        val local = candidate.references.firstNotNullOfOrNull { business.readLocalBlob(it.ownerEntityType, manifest.hash) }
        if (local != null && local.size.toLong() == manifest.totalBytes) {
            try {
                request.authorize()
                publish(local)
                resources.state.markReadyVerified(manifest.hash, manifest.totalBytes, peer.now)
            } catch (error: Throwable) {
                // 保留具体投影错误和可重入状态。
                resources.transfer.failTransfer(manifest.hash, error, peer.now)
            }
        } else if (peer.capabilities.blobTransfer) {
            io.downloadBytes(request, optional = true, persist = publish)
        }
    }
}
