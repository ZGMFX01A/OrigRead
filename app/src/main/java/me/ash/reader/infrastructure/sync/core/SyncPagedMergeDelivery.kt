package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 合并的独立回执不会被下一次安装覆盖；断线后只重做未完成的交付阶段。 */
class SyncPagedMergeDelivery @Inject constructor(
    private val database: AndroidDatabase,
    private val store: SyncPagedSnapshotStore,
) {
    @Serializable
    private data class Commitment(val identity: SyncPagedMergeOwnerIdentity, val previewRootHash: String)

    /** 状态名写入本机恢复表，依次等待安装、远端提交和双方正文交付。 */
    internal enum class Stage { MERGE_PREVIEW, MERGE_INSTALLED, MERGE_PUBLISHED }

    internal data class Pending(
        val capsuleId: String,
        val identity: SyncPagedMergeOwnerIdentity,
        val local: SyncPagedSnapshotManifest,
        val preview: SyncPagedSnapshotManifest,
        val target: SyncPagedSnapshotManifest,
        val stage: Stage,
    )

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = false }

    /** 与验证证明复核同一 Reader 事务，只固定 preview，不提前把它列为已安装的出站快照。 */
    internal suspend fun record(identity: SyncPagedMergeOwnerIdentity, preview: SyncPagedSnapshotManifest) {
        check(database.inTransaction()) { "Merge delivery must be recorded in the publication transaction" }
        val id = deliveryId(preview.snapshotBundleId, identity.peerDeviceId)
        val commitment = Commitment(identity, preview.rootHash)
        val dao = database.syncGenesisDao()
        val existing = dao.findRecoveryCapsule(identity.space, id)
        if (existing != null) {
            check(existing.targetSnapshotBundleId == preview.snapshotBundleId &&
                json.decodeFromString<Commitment>(existing.recoveryStateJson) == commitment &&
                Stage.entries.any { it.name == existing.reason }) { "SNAPSHOT_JOB_CONFLICT: merge delivery input changed" }
            return
        }
        val ready = SyncSnapshotInstallJournal.read(database, identity.space)
        val installed = ready?.targetSnapshotBundleId == preview.snapshotBundleId &&
            SyncSnapshotInstallJournal.scope(ready).rootHash == preview.rootHash
        dao.upsertRecoveryCapsule(SyncRecoveryCapsuleEntity(
            capsuleId = id, syncSpaceId = identity.space, targetSnapshotBundleId = preview.snapshotBundleId,
            coverageJson = "{}", operationIdsJson = "[]", pendingOutboxIdsJson = "[]",
            recoveryStateJson = json.encodeToString(commitment), createdAt = preview.capturedAt,
            reason = if (installed) Stage.MERGE_INSTALLED.name else Stage.MERGE_PREVIEW.name,
        ))
    }

    /** 与安装 READY 同事务提交，避免其他设备安装新根后把旧 preview 再安装一次。 */
    internal fun installed(manifest: SyncPagedSnapshotManifest) {
        check(database.inTransaction()) { "Merge receipt must commit with the installed Snapshot" }
        database.openHelper.writableDatabase.execSQL(
            "UPDATE sync_recovery_capsule SET reason='MERGE_INSTALLED' " +
                "WHERE syncSpaceId=? AND targetSnapshotBundleId=? AND reason='MERGE_PREVIEW'",
            arrayOf(manifest.syncSpaceId, manifest.snapshotBundleId),
        )
    }

    /** 只读取交付承诺；历史回退 capsule 的大段业务状态不进入分页会话。 */
    private fun commitments(space: String): List<Receipt> = database.openHelper.writableDatabase.query(
        "SELECT capsuleId,targetSnapshotBundleId,recoveryStateJson,reason FROM sync_recovery_capsule " +
            "WHERE syncSpaceId=? AND reason IN ('MERGE_PREVIEW','MERGE_INSTALLED','MERGE_PUBLISHED') ORDER BY createdAt,capsuleId",
        arrayOf(space),
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(Receipt(
                id = cursor.getString(0), bundle = cursor.getString(1),
                commitment = json.decodeFromString(cursor.getString(2)), stage = Stage.valueOf(cursor.getString(3)),
            ))
        }
    }

    private data class Receipt(val id: String, val bundle: String, val commitment: Commitment, val stage: Stage)

    /** 本机 preview 不能借新连接绕过原传输对端和端点的授权。 */
    internal fun requireInstallSession(session: SyncPagedMergeSession, manifest: SyncPagedSnapshotManifest) {
        if (!manifest.snapshotBundleId.startsWith(SyncPagedMergeOwnerIdentityCodec.BUNDLE_PREFIX)) return
        val id = deliveryId(manifest.snapshotBundleId, session.peerDeviceId)
        val row = commitments(session.space).singleOrNull { it.id == id && it.bundle == manifest.snapshotBundleId }
        check(row != null && row.commitment.previewRootHash == manifest.rootHash) {
            "SNAPSHOT_JOB_CONFLICT: original merge preview delivery is missing or changed"
        }
        row.commitment.identity.requireSession(session)
    }

    /** 其他设备的交付不能由本轮完成；同设备的原账户、端点、范围和三份固定根必须完全匹配。 */
    internal fun pending(session: SyncPagedMergeSession): List<Pending> = commitments(session.space).mapNotNull { row ->
        val identity = row.commitment.identity
        if (identity.peerDeviceId != session.peerDeviceId) return@mapNotNull null
        identity.requireSession(session)
        val local = store.verifiedInput(session.space, identity.localBundleId)
        val preview = store.verifiedInput(session.space, row.bundle)
        val target = store.verifiedInput(session.space, identity.targetBundleId)
        check(row.id == deliveryId(row.bundle, session.peerDeviceId) && preview.rootHash == row.commitment.previewRootHash &&
            local.rootHash == identity.localRootHash && target.rootHash == identity.targetRootHash) {
            "SNAPSHOT_JOB_CONFLICT: durable merge delivery roots changed"
        }
        check(listOf(local, target, preview).all { manifest ->
            manifest.lanes.map { it.replicationLaneId }.sorted() == identity.lanes
        }) { "SNAPSHOT_JOB_CONFLICT: durable merge delivery scope changed" }
        Pending(row.id, identity, local, preview, target, row.stage)
    }

    /** 仅在同一 preview 的远端 commit 成功后标记发布，重复标记不倒退。 */
    internal suspend fun published(pending: Pending) = database.withTransaction {
        val dao = database.syncGenesisDao()
        val current = checkNotNull(dao.findRecoveryCapsule(pending.identity.space, pending.capsuleId)) {
            "SNAPSHOT_JOB_CONFLICT: merge delivery disappeared before publication"
        }
        check(current.targetSnapshotBundleId == pending.preview.snapshotBundleId &&
            json.decodeFromString<Commitment>(current.recoveryStateJson) == Commitment(pending.identity, pending.preview.rootHash) &&
            current.reason in setOf(Stage.MERGE_INSTALLED.name, Stage.MERGE_PUBLISHED.name)) {
            "SNAPSHOT_JOB_CONFLICT: merge delivery changed before publication"
        }
        if (current.reason != Stage.MERGE_PUBLISHED.name) dao.upsertRecoveryCapsule(current.copy(reason = Stage.MERGE_PUBLISHED.name))
    }

    /** 正文与 coverage 都收口后才清掉原承诺；跨库中断时 capsule 仍会保护双方输入。 */
    internal fun completed(pending: Pending, uploads: Set<String>, downloads: Set<String>) {
        check(pending.stage == Stage.MERGE_PUBLISHED && pending.preview.snapshotBundleId in uploads &&
            pending.target.snapshotBundleId in downloads) { "SNAPSHOT_JOB_CONFLICT: merge delivery is not fully consumed" }
        val deleted = database.openHelper.writableDatabase.delete(
            "sync_recovery_capsule", "syncSpaceId=? AND capsuleId=? AND reason='MERGE_PUBLISHED' AND recoveryStateJson=?",
            arrayOf(pending.identity.space, pending.capsuleId, json.encodeToString(Commitment(pending.identity, pending.preview.rootHash))),
        )
        check(deleted == 1) { "SNAPSHOT_JOB_CONFLICT: published merge delivery changed during cleanup" }
    }

    /** 安装器可在交付前释放页库 job_input，因此主库还要独立保护三份原根。 */
    internal fun protectedRoots(space: String): Set<String> = buildSet {
        for (row in commitments(space)) {
            add(row.bundle)
            add(row.commitment.identity.localBundleId)
            add(row.commitment.identity.targetBundleId)
        }
    }

    /** 同一根发给不同设备时各自拥有提交和正文回执。 */
    private fun deliveryId(bundleId: String, peer: String): String =
        "paged-delivery:" + SyncOperationCanonicalizer.sha256Hex(json.encodeToString(listOf(bundleId, peer)))
}

/** 一次已认证会话提供恢复所需的稳定身份，不保存 token 或 URL。 */
data class SyncPagedMergeSession(
    val space: String,
    val accountId: Int,
    val peerDeviceId: String,
    val endpointId: String?,
    val lanes: Set<String>,
) {
    /** 长时间同步后须复核账户双向绑定、端点启用状态以及 LAN 设备归属。 */
    internal suspend fun requireBinding(database: AndroidDatabase) {
        val runtime = database.syncRuntimeDao()
        check(runtime.findBinding(accountId)?.syncSpaceId == space &&
            runtime.findBindingBySpace(space)?.localAccountId == accountId) {
            "SPACE_MISMATCH: paged session binding changed"
        }
        if (endpointId != null) requireEndpoint(database.syncEndpointDao())
    }

    /** 端点可能在排队期间被删除、禁用或换绑；不以旧连接仍能收发作为授权。 */
    internal suspend fun requireEndpoint(dao: SyncEndpointDao) {
        val id = endpointId ?: return
        val row = dao.findEnabled(id)
        check(row?.syncSpaceId == space) { "SNAPSHOT_JOB_CONFLICT: original endpoint is no longer enabled" }
        if (row.transport.equals("LAN", ignoreCase = true)) {
            check(lanDeviceId(space, id) == peerDeviceId) { "SNAPSHOT_JOB_CONFLICT: original LAN endpoint identifies another peer" }
        }
    }
}
