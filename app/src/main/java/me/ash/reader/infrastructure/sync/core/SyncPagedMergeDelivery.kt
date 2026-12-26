package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 合并 preview 的安装、发布和正文义务跨会话保留到双方消费真正完成。 */
class SyncPagedMergeDelivery @Inject constructor(
    private val database: AndroidDatabase,
    private val store: SyncPagedSnapshotStore,
) {
    @Serializable
    private data class Commitment(val identity: SyncPagedMergeOwnerIdentity, val previewRootHash: String)

    data class Pending(
        val capsuleId: String,
        val identity: SyncPagedMergeOwnerIdentity,
        val preview: SyncPagedSnapshotManifest,
        val target: SyncPagedSnapshotManifest,
        val published: Boolean,
    )

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = false }

    /** 合并 owner 退出前固定待发布 preview 和原 target，不让恢复改读新头。 */
    suspend fun record(identity: SyncPagedMergeOwnerIdentity, preview: SyncPagedSnapshotManifest, now: Long) {
        require(identity.space == preview.syncSpaceId && identity.localBundleId != preview.snapshotBundleId) {
            "SNAPSHOT_JOB_CONFLICT: merge delivery identity changed"
        }
        val capsuleId = deliveryId(preview.snapshotBundleId, identity.peerDeviceId)
        val commitment = Commitment(identity, preview.rootHash)
        database.withTransaction {
            val existing = database.syncGenesisDao().findRecoveryCapsule(identity.space, capsuleId)
            if (existing == null) {
                database.syncGenesisDao().upsertRecoveryCapsule(capsule(capsuleId, preview, commitment, "MERGE_PREVIEW", now))
            } else {
                require(existing.targetSnapshotBundleId == preview.snapshotBundleId &&
                    json.decodeFromString<Commitment>(existing.recoveryStateJson) == commitment &&
                    existing.reason in DELIVERY_REASONS) { "SNAPSHOT_JOB_CONFLICT: merge delivery input changed" }
            }
        }
    }

    /** 只恢复当前 peer 的原义务；账户、端点、根和域均不能随新会话变更。 */
    suspend fun pending(session: SyncPagedMergeSession): List<Pending> =
        database.syncGenesisDao().listRecoveryCapsules(session.space)
            .filter { it.reason in DELIVERY_REASONS }
            .mapNotNull { row -> readPending(row, session) }

    /** 仅在同一 preview 的远端 commit 成功后标记发布，重复标记不倒退。 */
    suspend fun published(pending: Pending) {
        database.withTransaction {
            val current = requireNotNull(database.syncGenesisDao().findRecoveryCapsule(
                pending.preview.syncSpaceId, pending.capsuleId,
            )) { "SNAPSHOT_JOB_CONFLICT: merge delivery disappeared before publication" }
            require(matches(current, pending) && current.reason in DELIVERY_REASONS) {
                "SNAPSHOT_JOB_CONFLICT: merge delivery changed before publication"
            }
            if (current.reason != "MERGE_PUBLISHED") {
                database.syncGenesisDao().upsertRecoveryCapsule(current.copy(reason = "MERGE_PUBLISHED"))
            }
        }
    }

    /** 正文上传、原 target 下载和 coverage 刷新完成后才解除输入保护。 */
    fun completed(pending: Pending, uploads: Set<String>, downloads: Set<String>) {
        check(pending.published && pending.preview.snapshotBundleId in uploads && pending.target.snapshotBundleId in downloads) {
            "SNAPSHOT_JOB_CONFLICT: merge delivery is not fully consumed"
        }
        store.lifecycle.completed(pending.preview.snapshotBundleId)
        val deleted = database.openHelper.writableDatabase.delete(
            "sync_recovery_capsule", "syncSpaceId=? AND capsuleId=? AND reason='MERGE_PUBLISHED'",
            arrayOf(pending.preview.syncSpaceId, pending.capsuleId),
        )
        check(deleted == 1) { "SNAPSHOT_JOB_CONFLICT: published merge delivery disappeared during cleanup" }
    }

    /** 同步库 GC 也保护 recovery capsule 记录的双方根，防止跨库清理顺序丢输入。 */
    fun protectedRoots(): Set<String> = database.openHelper.writableDatabase.rawQuery(
        "SELECT targetSnapshotBundleId,recoveryStateJson FROM sync_recovery_capsule WHERE reason IN ('MERGE_PREVIEW','MERGE_PUBLISHED')",
        null,
    ).use { cursor ->
        buildSet {
            while (cursor.moveToNext()) {
                add(cursor.getString(0))
                val identity = json.decodeFromString<Commitment>(cursor.getString(1)).identity
                add(identity.localBundleId)
                add(identity.targetBundleId)
            }
        }
    }

    /** 已保存的 delivery 必须精确匹配当前会话和两份本地签名清单。 */
    private fun readPending(row: SyncRecoveryCapsuleEntity, session: SyncPagedMergeSession): Pending? {
        val commitment = json.decodeFromString<Commitment>(row.recoveryStateJson)
        val identity = commitment.identity
        if (identity.peerDeviceId != session.peerDeviceId) return null
        check(identity.space == session.space && identity.accountId == session.accountId &&
            identity.endpointId == session.endpointId && identity.lanes.toSet() == session.lanes) {
            "SNAPSHOT_JOB_CONFLICT: original merge session or scope changed"
        }
        val preview = readVerified(row.targetSnapshotBundleId, session.space)
        val target = readVerified(identity.targetBundleId, session.space)
        require(row.capsuleId == deliveryId(preview.snapshotBundleId, session.peerDeviceId) &&
            preview.rootHash == commitment.previewRootHash && target.rootHash == identity.targetRootHash &&
            preview.lanes.map { it.replicationLaneId }.toSet() == session.lanes &&
            target.lanes.map { it.replicationLaneId }.toSet() == session.lanes) {
            "SNAPSHOT_JOB_CONFLICT: durable merge delivery roots or scope changed"
        }
        return Pending(row.capsuleId, identity, preview, target, row.reason == "MERGE_PUBLISHED")
    }

    /** 发布只接受完整 VERIFIED 根，不能把远端头或部分 staging 当作恢复输入。 */
    private fun readVerified(bundleId: String, space: String): SyncPagedSnapshotManifest {
        val stored = checkNotNull(store.find(bundleId)) { "REBASE_UNSAFE: merge delivery input is missing" }
        check(stored.state == "VERIFIED" && stored.syncSpaceId == space) {
            "SNAPSHOT_JOB_CONFLICT: merge delivery input is not verified in this space"
        }
        return json.decodeFromString(stored.manifestJson).also {
            check(it.snapshotBundleId == bundleId && it.syncSpaceId == space && SyncPagedSnapshotWire.rootHash(it) == it.rootHash) {
                "SNAPSHOT_JOB_CONFLICT: merge delivery root commitment changed"
            }
        }
    }

    private fun matches(row: SyncRecoveryCapsuleEntity, pending: Pending): Boolean =
        row.capsuleId == pending.capsuleId && row.targetSnapshotBundleId == pending.preview.snapshotBundleId &&
            json.decodeFromString<Commitment>(row.recoveryStateJson) == Commitment(pending.identity, pending.preview.rootHash)

    private fun capsule(
        id: String,
        preview: SyncPagedSnapshotManifest,
        commitment: Commitment,
        reason: String,
        now: Long,
    ) = SyncRecoveryCapsuleEntity(
        capsuleId = id, syncSpaceId = preview.syncSpaceId, targetSnapshotBundleId = preview.snapshotBundleId,
        coverageJson = "{}", operationIdsJson = "[]", pendingOutboxIdsJson = "[]",
        recoveryStateJson = json.encodeToString(commitment), reason = reason, createdAt = now,
    )

    private fun deliveryId(bundleId: String, peer: String): String =
        DELIVERY_PREFIX + SyncOperationCanonicalizer.sha256Hex(json.encodeToString(listOf(bundleId, peer)))

    private companion object {
        /** 本地恢复 capsule 状态只区分待发布与已发布两阶段。 */
        val DELIVERY_REASONS = setOf("MERGE_PREVIEW", "MERGE_PUBLISHED")
        /** peer-specific delivery id 与普通安装 journal 分开。 */
        const val DELIVERY_PREFIX = "paged-delivery:"
    }
}

/** 一次已认证会话提供 recovery 所需的稳定身份，不保存 token 或 URL。 */
internal data class SyncPagedMergeSession(
    val space: String,
    val accountId: Int,
    val peerDeviceId: String,
    val endpointId: String?,
    val lanes: Set<String>,
)
