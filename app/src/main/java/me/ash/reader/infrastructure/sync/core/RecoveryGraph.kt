package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put

/** 一个域的两个已验输入只共享实体身份和代次；不把远端 AUTH 内容转签为本机声明。 */
internal class RecoveryLanePair(val local: RecoveryLane, val target: RecoveryLane, val now: Long) {
    val name = local.name
    val core = name == "AUTH" || name == "CORE_META"
    val deletions = local.source.recoveryDeletions(now) + target.source.recoveryDeletions(now)
    val observed = (local.observed + target.observed +
        listOfNotNull(local.bundle.genesisBaselineId, target.bundle.genesisBaselineId)).toSortedSet()

    /** 同一实体只读它自己的寄存器；高代次直接替代旧代，墓碑优先于同代。 */
    fun members(deleted: Map<String, SyncTombstoneEntity>): Map<String, RecoveryMember> {
        val left = RecoveryMemberIndex(local, now).read(core)
        if (core) return left
        val right = RecoveryMemberIndex(target, now).read(false)
        return buildMap {
            for (identity in left.keys + right.keys) {
                val first = left[identity]
                val second = right[identity]
                val generation = maxOf(first?.entity?.key?.generation ?: 0L, second?.entity?.key?.generation ?: 0L)
                if (deleted[identity]?.entityGeneration?.let { it >= generation } == true) continue
                put(identity, surviving(first, second))
            }
        }
    }

    /** 单边新代次完整保留所有候选，包括字段的并发败者。 */
    private fun surviving(left: RecoveryMember?, right: RecoveryMember?): RecoveryMember {
        if (left == null) return resolve(checkNotNull(right), null)
        if (right == null || left.entity.key.generation > right.entity.key.generation) return resolve(left, null)
        if (right.entity.key.generation > left.entity.key.generation) return resolve(right, null)
        return resolve(left, right)
    }

    /** 先确定各字段的真实胜者，再按同源关系修正外键代次；不重复展开整个域的版本列表。 */
    private fun resolve(left: RecoveryMember, right: RecoveryMember?): RecoveryMember {
        val type = left.entity.key.type
        val fields = left.versions.toMutableMap()
        for ((field, candidates) in right?.versions.orEmpty()) {
            val previous = fields[field]
            fields[field] = if (previous == null) candidates else RecoveryVersions.unique(previous + candidates, name)
        }
        val logical = fields.values.flatten().groupBy { legacyEntityField(type, it.fieldId) }
        val winners = logical.mapValues { RecoveryVersions.winner(RecoveryVersions.unique(it.value, name)) }
        val values = (left.entity.fields + right?.entity?.fields.orEmpty())
            .filterKeys { legacyEntityField(type, it) == it }.toMutableMap()
        for ((field, winner) in winners) {
            values[field] = legacySnapshotJson.parseToJsonElement(winner.valueJson)
        }
        val relation = pairedGeneration(type, winners, logical)
        val member = left.entity.copy(fields = JsonObject(values + relation))
        return RecoveryMember(member, fields)
    }

    /** 不能将另一作者写入的父代次与胜出的父 ID 拼接。 */
    private fun pairedGeneration(
        type: String,
        winners: Map<String, SyncFieldVersionEntity>,
        fields: Map<String, List<SyncFieldVersionEntity>>,
    ): Map<String, JsonElement> {
        val parent = when (type) {
            "feed" -> "group"
            "article", "filter_rule" -> "feed"
            else -> return emptyMap()
        }
        val id = winners[parent + "SyncId"] ?: return emptyMap()
        val generation = parent + "Generation"
        val paired = fields[generation]?.firstOrNull { SyncVersionToken.sameOrigin(it.versionToken, id.versionToken) }
        val value = paired?.let { legacySnapshotJson.parseToJsonElement(it.valueJson) } ?: JsonNull
        return mapOf(generation to value)
    }
}

/** 整个选区共用一份关系图。旧包和分页沿用相同的强依赖与父优先顺序。 */
internal class RecoveryGraph(private val lanes: List<RecoveryLanePair>) {
    private val selected = lanes.mapTo(mutableSetOf()) { it.name }
    private val history = lanes.flatMap { it.deletions }.groupBy { "${it.row.entityType}:${it.row.entitySyncId}" }
    private val deleted = history.mapValues { (_, rows) -> rows.map { it.row }.maxWith(deletionOrder) }.toMutableMap()
    private val witnessed = history.mapValues { (_, rows) -> rows.filter { it.witnessed }.map { it.row } }.toMutableMap()
    private val live = lanes.associate { it.name to it.members(deleted).toMutableMap() }

    /** 父域不在本次协商范围内时保留原关系；只有确切删除证据才能删除当前子代。 */
    fun reconcile() {
        for (type in SyncPagedEntityDependencies.order) {
            val members = live[SyncSnapshotRecordLane.entityLane(type)] ?: continue
            val iterator = members.values.iterator()
            while (iterator.hasNext()) {
                val row = iterator.next().entity
                if (row.key.type != type) continue
                val proof = parentDeletion(row) ?: continue
                val removal = proof.copy(entityType = type, entitySyncId = row.key.id, entityGeneration = row.key.generation)
                deleted[row.identity] = removal
                witnessed[row.identity] = witnessed[row.identity].orEmpty() + removal
                iterator.remove()
            }
        }
    }

    /** 首版单包使用 groupId/feedId；Reader 缺失父代次只可能引用初代，不能误接到复活的新父实体。 */
    private fun parents(row: RecoveryEntity): List<SyncPagedEntityDependencies.Parent> {
        val type = row.key.type
        val parent = when (type) {
            "feed" -> "group"
            "article" -> "feed"
            else -> null
        }
        val values = row.fields
        val old = parent?.let { values[it + "Id"] }
        val fields = if (parent != null && old != null && values[parent + "SyncId"] == null) {
            JsonObject(values + (parent + "SyncId" to old))
        } else values
        return SyncPagedEntityDependencies.parents(type, fields).map { ref ->
            if (ref.type == "feed" || ref.type == "group") ref.copy(generation = ref.generation ?: 0L) else ref
        }
    }

    /** 缺少父实体不等于已删除；同 ID 已复用时只能引用原代次的真实墓碑。 */
    private fun parentDeletion(row: RecoveryEntity): SyncTombstoneEntity? {
        for (ref in parents(row)) {
            val lane = SyncSnapshotRecordLane.entityLane(ref.type)
            if (lane !in selected) continue
            val key = "${ref.type}:${ref.id}"
            val parent = live.getValue(lane)[key]?.entity
            if (parent != null && (ref.generation == null || ref.generation == parent.key.generation)) continue
            return witnessed[key]?.filter { ref.generation == null || it.entityGeneration == ref.generation }?.maxWithOrNull(deletionOrder)
                ?: throw SnapshotDependencyMissingError("Snapshot recovery missing parent or matching deletion: $key")
        }
        return null
    }

    fun members(lane: String): Map<String, RecoveryMember> = live.getValue(lane)

    /** 恢复包只复述原始证据。由可信父删除派生的记录具有完整代次和令牌。 */
    private fun original(row: SyncTombstoneEntity): LegacySnapshotLane.Deletion {
        val id = "${row.entityType}:${row.entitySyncId}"
        val records = history[id].orEmpty().filter { it.row == row }
        if (records.isEmpty()) return LegacySnapshotLane.Deletion(row, true)
        return records.firstOrNull { it.witnessed } ?: records.first()
    }

    /** 只将当前域自身的删除及由父删除传播而来的见证序列化。 */
    fun tombstones(lane: String) = deleted.values.filter { SyncSnapshotRecordLane.entityLane(it.entityType) == lane }
        .sortedWith(compareBy(SyncTombstoneEntity::entityType, SyncTombstoneEntity::entitySyncId)).map(::original)

    companion object {
        /** 同代删除时间及令牌决定稳定顺序，不能按设备输入顺序覆盖。 */
        private val deletionOrder = compareBy(SyncTombstoneEntity::entityGeneration, SyncTombstoneEntity::updatedAt,
            SyncTombstoneEntity::versionToken)
    }
}
