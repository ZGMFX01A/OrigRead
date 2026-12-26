package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.encodeToString
import me.ash.reader.infrastructure.db.AndroidDatabase

/** V1 旧包以活库逻辑切点为单位捕获。每个域只生成一次实体与候选，不按每个字段重扫全部历史。 */
class LegacyGenesisBuilder @Inject constructor(
    private val database: AndroidDatabase,
    private val reader: LegacyReaderCapture,
    private val domains: LegacySnapshotDomains,
) {
    @Inject lateinit var blobs: SyncBlobStateService
    @Inject lateinit var commit: SyncReaderGenesisCommit
    @Inject lateinit var pages: SyncPagedSnapshotStore
    @Inject lateinit var join: SyncSpaceJoinBaselineCapture

    private data class Contents(
        val state: String,
        val winners: List<GenesisFieldVersionSnapshot> = emptyList(),
    )

    /** 跨库扩展先提交自己的回执。入组变更在切点之外，只有最终主库提交后方可发布。 */
    suspend fun build(source: SyncGenesisExecution.Capture, now: Long): String {
        val cut = source.cut
        val fields = LegacySnapshotFields.capture(database, cut)
        val mappings = reader.mappings(cut.syncSpaceId)
        val history = domains.history(cut, now)
        val metadata = metadata(cut, mappings, history)
        val contents = contents(source, mappings, fields) + (SyncReplicationLane.AI_HISTORY to projection(
            SyncReplicationLane.AI_HISTORY, history, fields,
        ))
        val writer = LegacyShardWriter(cut, metadata)
        val shards = LEGACY_SNAPSHOT_LANES.map { lane ->
            val part = contents.getValue(lane)
            val state = LegacyShardWriter.State(part.state, fields.encode(part.winners),
                blobs.snapshotIndexes(cut.syncSpaceId, lane.wireName))
            writer.shard(lane, state)
        }
        val device = checkNotNull(database.syncRuntimeDao().findDeviceIdentity()).deviceId
        val bundle = LegacyShardWriter.bundle(shards, source.cut, LegacyShardWriter.Author(device, now))
        domains.markIncluded(cut, now)
        if (cut.genesisSessionId.startsWith("join-")) captureJoin(source, device, contents)
        commit.publish(source, bundle, shards)
        return bundle.snapshotBundleId
    }

    /** 读取与业务状态相同切点的别名和墓碑，保留边两端真实代次。 */
    private suspend fun metadata(cut: SyncGenesisCut, ids: LegacyMappings, history: List<LegacyEntity>): LegacyShardMetadata {
        val edges = database.syncAliasDao().listEdges(cut.syncSpaceId).map { edge ->
            SyncAliasEdgePayloadV1(
                targetEntityType = edge.entityType, leftSyncId = edge.leftSyncId, leftGeneration = edge.leftGeneration,
                rightSyncId = edge.rightSyncId, rightGeneration = edge.rightGeneration,
            )
        }
        val deleted = database.syncInboxDao().listTombstones(cut.syncSpaceId)
        val previous = SyncGenesisObservations.read(database.syncGenesisDao(), cut.syncSpaceId) { pages }
        val facts = LegacyShardMetadata.State(aliases = edges, tombstones = deleted, extensions = history,
            observed = SyncGenesisObservations.including(previous, cut.genesisBaselineId))
        return LegacyShardMetadata(cut, ids, facts)
    }

    /** V1 的 Reader 域使用强类型结构，配置、授权和扩展使用原协议各自的字段布局。 */
    private suspend fun contents(input: SyncGenesisExecution.Capture, ids: LegacyMappings, fields: LegacySnapshotFields)
        : Map<SyncReplicationLane, Contents> {
        val core = GenesisCoreState(genesisBaselineId = input.cut.genesisBaselineId, mappings = ids.snapshots)
        val library = reader.library(input.accountId, ids)
        val articles = reader.articles(input, ids, fields)
        val config = domains.configuration(input, ids)
        return mapOf(
            SyncReplicationLane.CORE_META to Contents(legacyJson.encodeToString(core)),
            SyncReplicationLane.LIBRARY to Contents(legacyJson.encodeToString(library), fields.library(library, ids)),
            SyncReplicationLane.ARTICLE_STATE to Contents(legacyJson.encodeToString(articles), fields.articles(articles, ids)),
            SyncReplicationLane.CONFIG to projection(SyncReplicationLane.CONFIG, config, fields),
            SyncReplicationLane.AUTH to Contents(domains.auth(input.cut.syncSpaceId)),
        )
    }

    /** 只序列化一次各配置和扩展记录，按原始 JSON 字段保留因果证据。 */
    private fun projection(lane: SyncReplicationLane, rows: List<LegacyEntity>, fields: LegacySnapshotFields) =
        Contents(domains.encode(lane, rows.map(LegacyEntity::record)), fields.projection(lane.wireName, rows))

    /** 入组写入由各数据库独立持久化；不把历史败者伪装成本次入组的新值。 */
    private suspend fun captureJoin(source: SyncGenesisExecution.Capture, device: String, contents: Map<SyncReplicationLane, Contents>) {
        val cut = source.cut
        val actor = requireNotNull(database.syncRuntimeDao().findActiveActor(cut.syncSpaceId))
        val context = SyncWritableActorContext(
            localAccountId = source.accountId, syncSpaceId = cut.syncSpaceId, deviceId = device,
            actorIncarnationId = actor.actorIncarnationId, lifecycleState = SyncSpaceLifecycleState.GENESIS_CAPTURING,
        )
        for (lane in LEGACY_SNAPSHOT_LANES) {
            val winners = contents.getValue(lane).winners
            if (winners.isNotEmpty()) join.capture(SyncSpaceJoinBaselineCapture.JoinBaselineLane(
                context = context, lane = lane, baselineId = cut.genesisSessionId, winners = winners,
            ))
        }
    }
}
