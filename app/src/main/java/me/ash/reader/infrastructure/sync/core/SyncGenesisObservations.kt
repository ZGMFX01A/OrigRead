package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/** 单包可包含未启用域，分片存在本身不能证明当前账户已安装它。 */
data class SyncLegacyObservationRow(
    val lane: String,
    val coverage: String,
    val root: String,
    val receipt: String,
)

/** 操作依赖和新快照共用同一份逐域基线知识。捕获从调用方提供的冻结 DAO 读取，不回查活库。 */
internal object SyncGenesisObservations {
    /** 只保存历史知识，不持有原始分页的恢复租约。 */
    const val ARCHIVE = "GENESIS_OBSERVATIONS"

    /** 每空间仅有一条逐域集合。旧 READY 仍受保护，必须在替换安装槽的事务内收齐知识。 */
    suspend fun archive(dao: SyncGenesisDao, ready: SyncRecoveryCapsuleEntity, store: SyncPagedSnapshotStore) {
        val space = ready.syncSpaceId
        val facts = read(dao, space) { store }
        dao.upsertRecoveryCapsule(ready.copy(
            capsuleId = archiveKey(space), reason = ARCHIVE,
            recoveryStateJson = Json.encodeToString(facts),
        ))
    }

    private fun archiveKey(space: String) = "snapshot-observed:$space"

    /** 在生成封口之前观察的前缀，即使该域没有任何操作也不能遗失。 */
    suspend fun read(dao: SyncGenesisDao, space: String, pages: () -> SyncPagedSnapshotStore): Map<String, List<String>> {
        val published = dao.listPublishedBaselines(space)
        val known = SyncReplicationLane.entries.associate { it.wireName to published.toSortedSet() }
        val retained = dao.findRecoveryCapsule(space, archiveKey(space))
        if (retained != null) {
            val earlier = Json.decodeFromString<Map<String, List<String>>>(retained.recoveryStateJson)
            for ((lane, ids) in earlier) known.getValue(lane).addAll(ids)
        }
        for (row in dao.listInstalledLegacyObservations(space)) {
            val scope = Json.decodeFromString<SyncSnapshotInstalledScope>(row.receipt)
            if (scope.rootHash == row.root && row.lane in scope.installedLanes) {
                known.getValue(row.lane).addAll(baselines(row.coverage))
            }
        }
        for (bundle in dao.listPagedBundleIds(space, PAGED_SNAPSHOT_FORMAT)) {
            for ((lane, ids) in known) {
                val records = pages().records(SyncPagedSnapshotStore.RecordFilter(bundle, lane, "GENESIS"))
                records.mapTo(ids) { it.value.getValue("genesisBaselineId").jsonPrimitive.content }
            }
        }
        return known.filterValues { it.isNotEmpty() }.mapValues { it.value.toList() }
    }

    /** 当前 Genesis 属于新切点，不提前计入 Outbox 依赖。 */
    fun including(previous: Map<String, List<String>>, current: String): Map<String, List<String>> =
        SyncReplicationLane.entries.associate { lane ->
            lane.wireName to (previous[lane.wireName].orEmpty() + current).toSortedSet().toList()
        }

    /** Android 旧数组、Desktop 原生单个 ID 和恢复合并数组都是已发布的格式。 */
    fun baselines(encoded: String): List<String> {
        if (encoded.isBlank()) return emptyList()
        val ids = when (val value = Json.parseToJsonElement(encoded)) {
            is JsonArray -> value
            is JsonObject -> value["genesisBaselines"]?.jsonArray
                ?: JsonArray(listOfNotNull(value["genesisBaselineId"]))
            else -> error("SNAPSHOT_CORRUPTED: invalid genesis coverage")
        }
        return ids.map { raw ->
            check(raw is JsonPrimitive && raw.isString && raw.content.isNotBlank()) {
                "SNAPSHOT_CORRUPTED: invalid genesis baseline"
            }
            raw.content
        }
    }
}
