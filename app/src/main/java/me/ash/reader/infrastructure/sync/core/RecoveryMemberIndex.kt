package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

/** 每个版本寄存器的候选只在本实体内并集。单侧存活的实体同样保留败者，供后续撤销。 */
internal data class RecoveryMember(
    val entity: RecoveryEntity,
    val versions: Map<String, List<SyncFieldVersionEntity>>,
) {
    /** 只传输协议声明的字段，不传播 Room 行号、本机投影时间或本机回执。 */
    fun wireRows() = versions.toSortedMap().values.flatMap { rows ->
        rows.sortedBy { it.versionToken }.map { row ->
            GenesisFieldVersionSnapshot(
                entityType = row.entityType, entitySyncId = row.entitySyncId, entityGeneration = row.entityGeneration,
                fieldId = row.fieldId, valueJson = row.valueJson, versionToken = row.versionToken,
                causalContextJson = row.causalContextJson, logicalClock = row.logicalClock,
            )
        }
    }
}

/** 复用安装器的类型推导和历史 token 表解码，按同一代次一次建立索引。 */
internal class RecoveryMemberIndex(private val input: RecoveryLane, private val now: Long) {
    /** 每一侧都只遍历一次候选；同类型与 ID 重复不能由 Map 覆盖。 */
    fun read(core: Boolean): Map<String, RecoveryMember> {
        val decoder = LegacyFieldDecoder(input.bundle.syncSpaceId, now)
        val decoded = decoder.decode(input.source)
        val byEntity = if (input.source.tokenTable) {
            decoded.groupBy({ ReaderEntityKey(it) }, input.evidence.verified::attach)
        } else decoded.groupBy { ReaderEntityKey(it) }
        val members = linkedMapOf<String, RecoveryMember>()
        for (entity in input.entities()) {
            val declared = byEntity[entity.key].orEmpty().groupBy { it.fieldId }
            val fields = if (core) declared else completed(entity, declared)
            val row = RecoveryMember(entity, fields.mapValues { RecoveryVersions.unique(it.value, input.name) })
            check(members.putIfAbsent(entity.identity, row) == null) { "SNAPSHOT_CORRUPTED: duplicate recovery entity" }
        }
        return members
    }

    /** 旧版本只有实际存在而没有寄存器的列才能补初始来源。无正文不等于一次主动清除正文的操作。 */
    private fun completed(entity: RecoveryEntity, declared: Map<String, List<SyncFieldVersionEntity>>)
        : Map<String, List<SyncFieldVersionEntity>> {
        val result = declared.toMutableMap()
        val represented = declared.keys.mapTo(mutableSetOf()) { legacyEntityField(entity.key.type, it) }
        // 同代别名的必填显示列可能来自另一成员；只有各自声明的候选才可参与可撤销字段裁决。
        val shared = if (entity.key in input.evidence.aliases) ReaderFieldPayload.provisionalFields(entity.key.type) else emptySet()
        for ((name, value) in entity.fields) {
            val logical = legacyEntityField(entity.key.type, name)
            if (logical in shared || logical in represented) continue
            val body = entity.key.type == "article" && name == "fullContentHash"
            if (body && value == JsonNull) continue
            val field = if (body) SYNC_ARTICLE_FULL_CONTENT_FIELD else name
            result[field] = listOf(initial(entity.key, field, value))
        }
        return result
    }

    /** 补齐字段仍绑定原始基线、域和实体，不能让本机新生成的包冒充原作者。 */
    private fun initial(key: ReaderEntityKey, field: String, value: JsonElement) = SyncFieldVersionEntity(
        syncSpaceId = key.space, entityType = key.type, entitySyncId = key.id, entityGeneration = key.generation,
        fieldId = field, valueJson = SyncOperationCanonicalizer.canonicalValue(value), updatedAt = now,
        versionToken = SyncVersionToken.genesis(SyncVersionToken.Genesis(input.baseline(), input.name),
            entitySyncId = key.id, fieldId = field),
    )
}

/** 只有同一个 Dot 或同一 Genesis 才可共用因果证据；同 token 的冲突不能靠选首行消解。 */
internal object RecoveryVersions {
    /** 证明缺列的老版本可以和同 token 的完整记录互补；两端已提供的列必须一致。 */
    fun unique(rows: List<SyncFieldVersionEntity>, lane: String): List<SyncFieldVersionEntity> {
        val versions = linkedMapOf<String, SyncFieldVersionEntity>()
        for (row in rows) {
            val token = row.versionToken
            val value = SyncOperationCanonicalizer.canonicalJson(row.valueJson)
            val canonical = row.copy(valueJson = value)
            validate(canonical, lane)
            versions[token] = versions[token]?.let { combine(it, canonical) } ?: canonical
        }
        return versions.values.toList()
    }

    /** 约束旧格式缺失的时钟与明确的非法时钟；操作来源不能跨域使用。 */
    private fun validate(row: SyncFieldVersionEntity, lane: String) {
        require(row.logicalClock == null || row.logicalClock >= 0L) { "Snapshot field-version logicalClock is invalid" }
        if (SyncVersionToken.source(row.versionToken) == SyncVersionSource.GENESIS) {
            val fields = row.versionToken.split('|')
            require(fields.size == GENESIS_TOKEN_PARTS && row.versionToken ==
                SyncVersionToken.genesis(SyncVersionToken.Genesis(fields[1], lane), row.entitySyncId, row.fieldId)) {
                "SNAPSHOT_CORRUPTED: invalid recovery Genesis source"
            }
            return
        }
        if (SyncVersionToken.parseOperationDot(row.versionToken)?.replicationLaneId != lane) {
            throw SyncRebaseUnsafeException("REBASE_UNSAFE: Snapshot field winner belongs to another replication lane")
        }
    }

    /** 规范化仅用于比较，不改写因果上下文中的原始 JSON。 */
    private fun combine(a: SyncFieldVersionEntity, b: SyncFieldVersionEntity): SyncFieldVersionEntity {
        if (a.valueJson != b.valueJson) throw SyncGenesisVersionCollisionException("Same VersionToken carries different values for ${a.fieldId}")
        val left = a.causalContextJson
        val right = b.causalContextJson
        val same = left == null || right == null ||
            SyncOperationCanonicalizer.canonicalJson(left) == SyncOperationCanonicalizer.canonicalJson(right)
        if (!same || a.logicalClock != null && b.logicalClock != null && a.logicalClock != b.logicalClock) {
            throw SyncRebaseUnsafeException("REBASE_UNSAFE: conflicting evidence for the same field version")
        }
        return a.copy(causalContextJson = left ?: right, logicalClock = a.logicalClock ?: b.logicalClock)
    }

    /** 旧操作缺失因果列时才需要逐一证明可比性；完整历史交给分页路径相同的向量索引。 */
    fun winner(rows: List<SyncFieldVersionEntity>): SyncFieldVersionEntity {
        if (rows.size == 1) return rows.single()
        val candidates = rows.map { it.asLegacyCandidate() }
        val operations = candidates.filter { it.source == SyncVersionSource.OPERATION }
        val incomplete = rows.filter { it.logicalClock == null || it.causalContextJson == null }.mapTo(hashSetOf()) { it.versionToken }
        for (candidate in operations) {
            if (candidate.token in incomplete) requireComparable(candidate, operations)
        }
        val index = SyncFieldCausalIndex()
        candidates.forEach { index.add(it) }
        val maximal = candidates.filterNot(index::dominated)
        val winner = SyncVersionResolver.selectMaximal(maximal, SyncVersionResolver.policy(rows.first().fieldId))
        return rows.first { it.versionToken == winner.token }
    }

    /** 不同作者且缺乏完整信息时，必须有一方的真实向量能证明先后次序。 */
    private fun requireComparable(left: SyncFieldCandidate, operations: List<SyncFieldCandidate>) {
        val actor = requireNotNull(SyncVersionToken.parseOperationDot(left.token)).actorIncarnationId
        for (right in operations) {
            if (SyncVersionToken.parseOperationDot(right.token)?.actorIncarnationId == actor) continue
            if (SyncVersionToken.happensBefore(left, right) || SyncVersionToken.happensBefore(right, left)) continue
            throw SyncRebaseUnsafeException("REBASE_UNSAFE: incomparable legacy Snapshot Operation winners lack merge-complete causal metadata")
        }
    }

    /** Genesis 的协议结构为类型、基线、域、实体、字段、承诺。 */
    private const val GENESIS_TOKEN_PARTS = 6
}

/** 老令牌表不存时钟，转成候选列表前必须用安装预检核实过的同身份、同字段、同值来源。 */
internal class VerifiedRecoveryFields(
    private val fields: Map<String, Map<String, SyncFieldVersionEntity>> = emptyMap(),
) {
    /** 仅目标旧表使用这份证据；本机捕获和远端明文列表均不能被覆盖。 */
    fun attach(row: SyncFieldVersionEntity): SyncFieldVersionEntity {
        val proof = fields[row.versionToken]?.get(row.fieldId) ?: return row
        check(ReaderEntityKey(proof) == ReaderEntityKey(row) && proof.valueJson == row.valueJson) {
            "SNAPSHOT_CORRUPTED: verified recovery field differs from target"
        }
        return proof
    }
}
