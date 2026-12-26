package me.ash.reader.infrastructure.sync.core

import kotlinx.coroutines.CancellationException

/** Cloud 单包与流式恢复共用验证及安装规则；仅获取/暂存方式不同。 */
internal class SyncLegacyBaselineRecovery(
    private val peer: SyncSessionPeer,
    private val input: Input,
    private val publication: SyncLegacyPublication,
) : SyncSnapshotExchange {
    class Input(
        val remote: SyncRemoteApplyCoordinator,
        val installer: AndroidSnapshotInstallService,
        val staging: SyncStreamStaging,
        val blobs: SyncSnapshotBlobs,
        val progress: SyncSessionProgressLog,
        val admission: SyncSnapshotInstallJournal.Admission,
    )

    /** 按协商能力读取对应格式；没有远端目标时直接走本机历史补齐。 */
    override suspend fun baseline(lanes: Set<String>): String? {
        if (peer.capabilities.streamingSnapshots) {
            val manifest = peer.session.getLatestSnapshotStreamManifest("GC_BASELINE", lanes.toList())
                ?: peer.session.getLatestSnapshotStreamManifest("WORKING", lanes.toList())
            if (manifest != null) return stream(manifest, lanes)
        } else {
            val snapshot = peer.session.getLatestSnapshot("GC_BASELINE", lanes.toList())
                ?: peer.session.getLatestSnapshot("WORKING", lanes.toList())
            if (snapshot != null) return wire(snapshot, lanes)
        }
        return rewind(lanes)
    }

    /** 流式安装拒绝覆盖本机事实时，重新取得完全相同的目标用于因果合并。 */
    private suspend fun stream(manifest: SyncSnapshotStreamManifestWire, lanes: Set<String>): String? {
        requireScope(manifest.syncSpaceId, manifest.shardDescriptors.map { it.replicationLaneId }, lanes)
        val author = trustedAuthor(manifest.authorDeviceId)
        input.progress.report("SYNCING_SNAPSHOT")
        val result = try {
            val loader = input.staging.stage(manifest, lanes)
            SyncSnapshotInstallJournal.withSource(SyncInstallSource.outbound(peer), input.admission) {
                input.installer.installStream(peer.account, manifest, author, loader, peer.now, lanes)
            }
        } catch (failure: SyncLocalRecoverySnapshotRequiredException) {
            // 不能用移动中的新远端头替代已经暂存的目标。
            val target = peer.session.getLatestSnapshot(manifest.snapshotClass, lanes.toList())
                ?: throw SyncRebaseUnsafeException("REBASE_UNSAFE: recovery target disappeared while streamed baseline was staged")
            check(target.snapshotBundleId == manifest.snapshotBundleId && target.rootHash == manifest.rootHash) {
                "REBASE_UNSAFE: recovery target changed while streamed baseline was staged"
            }
            publication.recover(lanes, target)
            return null
        } catch (failure: Exception) {
            // 保留安装阶段与底层异常，取消原样交还上层。
            throw installationError(failure)
        }
        input.staging.complete(manifest.snapshotBundleId)
        input.progress.report("SYNCING_SNAPSHOT")
        return result.snapshotBundleId
    }

    /** 单包仅处理选择域内的正文，再将原包交给正式安装器。 */
    private suspend fun wire(snapshot: SyncSnapshotBundleWire, lanes: Set<String>): String? {
        requireScope(snapshot.syncSpaceId, snapshot.shards.map { it.replicationLaneId }, lanes)
        val author = trustedAuthor(snapshot.authorDeviceId)
        input.progress.report("SYNCING_SNAPSHOT")
        val result = try {
            for (shard in snapshot.shards) {
                if (shard.replicationLaneId in lanes) input.blobs.fetch(SyncSnapshotBlobIndex.fromShard(shard))
            }
            SyncSnapshotInstallJournal.withSource(SyncInstallSource.outbound(peer), input.admission) {
                input.installer.installWire(peer.account, snapshot, author, peer.now, lanes)
            }
        } catch (failure: SyncLocalRecoverySnapshotRequiredException) {
            // 旧协议只发布本地恢复视图，未发生本机安装，不产生待激活 ID。
            publication.recover(lanes, snapshot)
            return null
        } catch (failure: Exception) {
            // 普通安装失败不得退化为成功结果。
            throw installationError(failure)
        }
        input.progress.report("SYNCING_SNAPSHOT")
        return result.snapshotBundleId
    }

    /** 保留取消语义，普通错误保留原因供端点历史展示。 */
    private fun installationError(error: Exception): Exception =
        if (error is CancellationException) error
        else SyncSessionSnapshotInstallException("Failed to install baseline snapshot: ${error.message}", error)

    /** 作者通过当前空间信任记录查找，不能接受清单自报公钥。 */
    private fun trustedAuthor(author: String?): SyncPeerKey {
        val id = author ?: throw SyncSessionBaselineMissingException("Baseline snapshot has no author")
        return input.remote.trustedPeer(peer.space, id)
            ?: throw SyncSessionBaselineMissingException("Baseline snapshot author is not trusted")
    }

    /** 部分范围不能冒充完整安装。 */
    private fun requireScope(space: String, available: List<String>, lanes: Set<String>) {
        check(space == peer.space && available.containsAll(lanes)) { "Snapshot is outside the negotiated space or lane policy" }
    }

    /** 仅在服务端需要历史时反向发布，本机没有新增安装。 */
    override suspend fun rewind(lanes: Set<String>): String? {
        publication.recover(lanes, null)
        return null
    }

    /** Cloud 晋升和发送使用同一份已选定的持久化清单。 */
    override suspend fun publishGc(working: String, lanes: Set<String>, checkpoint: String): String =
        publication.publishGc(working, lanes, checkpoint)
}
