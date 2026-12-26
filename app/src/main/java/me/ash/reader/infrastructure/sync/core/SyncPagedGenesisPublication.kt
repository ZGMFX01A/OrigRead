package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import me.ash.reader.infrastructure.db.AndroidDatabase

/** Reader journal 是跨库发布 authority；已验证页面先持久化，再提交可发送的快照身份。 */
class SyncPagedGenesisPublication @Inject constructor(
    private val database: AndroidDatabase,
    private val store: SyncPagedSnapshotStore,
    private val join: SyncSpaceJoinBaselineCapture,
) {
    @Inject lateinit var commit: SyncReaderGenesisCommit
    @Inject lateinit var extensions: Set<@JvmSuppressWildcards SyncBusinessProjectionExtension>
    data class Options(val accountId: Int, val session: SyncGenesisSessionEntity,
        val cut: SyncGenesisCut, val manifest: SyncPagedSnapshotManifest)
    private val json = Json { encodeDefaults = true }

    /** 扩展 inclusion 可幂等重试；Reader 的 bundle、入组尾部和完成标志在同一事务发布。 */
    suspend fun publish(options: Options) {
        val manifest = options.manifest
        check(store.find(manifest.snapshotBundleId)?.state == "VERIFIED") { "Snapshot pages are not verified for publication" }
        extensions.forEach { it.markPagedGenesisIncluded(SyncProjectionGenesisInclusion(manifest.syncSpaceId,
            options.cut.laneFrontiers, manifest.capturedAt)) }
        if (options.session.genesisSessionId.startsWith("join-")) captureJoin(options)
        val bundle = SyncSnapshotBundleEntity(snapshotBundleId = manifest.snapshotBundleId,
                syncSpaceId = manifest.syncSpaceId, snapshotClass = manifest.snapshotClass, schemaVersion = manifest.formatVersion,
                snapshotEpoch = INITIAL_SNAPSHOT_EPOCH, crossDbCutId = manifest.crossDbCutId, replicationPolicyHash = manifest.policyHash,
                requiredCoreShardIdsJson = json.encodeToString(manifest.requiredCoreShardIds), shardDescriptorsJson = json.encodeToString(manifest.lanes),
                authStabilityCheckpointId = manifest.authStabilityCheckpoint, rootHash = manifest.rootHash,
                createdByDeviceId = manifest.authorDeviceId, createdAt = manifest.capturedAt)
        val source = SyncGenesisExecution.Capture(options.accountId, options.session, options.cut)
        commit.publish(source, bundle)
    }

    /** 按实体生成新空间操作；AI 完成 journal 使用稳定实体 key，Reader 回滚不会重复分配 Chat dot。 */
    internal suspend fun captureJoin(options: Options) {
        val manifest = options.manifest
        val actor = requireNotNull(database.syncRuntimeDao().findActiveActor(manifest.syncSpaceId))
        val context = SyncWritableActorContext(localAccountId = options.accountId, syncSpaceId = manifest.syncSpaceId,
            deviceId = manifest.authorDeviceId, actorIncarnationId = actor.actorIncarnationId,
            lifecycleState = SyncSpaceLifecycleState.GENESIS_CAPTURING)
        for (record in joinRecords(manifest)) {
            val type = record.value.getValue("entityType").jsonPrimitive.content
            if (type == "sync_core") continue
            val lane = SyncReplicationLane.entries.single { it.wireName == SyncSnapshotRecordLane.entityLane(type) }
            val id = record.value.getValue("entitySyncId").jsonPrimitive.content
            val generation = record.value.getValue("generation").jsonPrimitive.long
            val versions = record.value.getValue("fields").jsonObject.mapNotNull { (field, value) ->
                if (type == "article" && field == "fullContentHash" && value == JsonNull) return@mapNotNull null
                val register = if (type == "article" && field == "fullContentHash") SYNC_ARTICLE_FULL_CONTENT_FIELD else field
                GenesisFieldVersionSnapshot(entitySyncId = id, fieldId = register, valueJson = value.toString(),
                    versionToken = SyncVersionToken.genesis(SyncVersionToken.Genesis(manifest.genesisBaselineId, lane.wireName), id, register),
                    entityType = type, entityGeneration = generation)
            }
            join.capture(SyncSpaceJoinBaselineCapture.JoinBaselineLane(context = context, lane = lane,
                baselineId = "${options.session.genesisSessionId}:${SyncOperationCanonicalizer.sha256Hex(record.key)}", winners = versions))
        }
    }

    /** 同一写者按连续前缀入站。分组须先于订阅，会话须先于消息；断点仍按原记录键识别。 */
    private fun joinRecords(manifest: SyncPagedSnapshotManifest): Sequence<SyncSnapshotRecord> = sequence {
        for (lane in manifest.lanes.map { it.replicationLaneId }.sorted()) {
            val filter = SyncPagedSnapshotStore.RecordFilter(manifest.snapshotBundleId, lane, kind = "ENTITY")
            val types = when (lane) {
                SyncReplicationLane.AI_HISTORY.wireName -> CHAT_DEPENDENCIES.keys
                SyncReplicationLane.LIBRARY.wireName -> listOf("group", "feed")
                else -> null
            }
            if (types == null) yieldAll(store.records(filter))
            else for (type in types) yieldAll(store.records(filter.copy(entityType = type)))
        }
    }

    companion object {
        /** 初次快照 epoch 与历史协议一致，分页 formatVersion 另行声明。 */
        private const val INITIAL_SNAPSHOT_EPOCH = 1L
    }
}
