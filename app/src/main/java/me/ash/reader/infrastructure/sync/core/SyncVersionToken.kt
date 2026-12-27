package me.ash.reader.infrastructure.sync.core

/** The two version sources share one comparison surface after Genesis cutover. */
enum class SyncVersionSource {
    GENESIS,
    OPERATION,
}

enum class SyncGenesisMergePolicy {
    DETERMINISTIC,
    READ_WINS,
    STARRED_WINS,
    SET_WINS,
}

data class SyncFieldCandidate(
    val fieldId: String,
    val valueJson: String,
    val token: String,
    val source: SyncVersionSource,
    val observedGenesisBaselines: Set<String> = emptySet(),
    val causalContextJson: String? = null,
    val logicalClock: Long = 0L,
)

data class SyncOperationDot(
    val actorIncarnationId: String,
    val replicationLaneId: String,
    val sequence: Long,
)

class SyncGenesisVersionCollisionException(message: String) : IllegalStateException(message)

/**
 * R10 unified VersionToken primitive.
 *
 * The token is deliberately a stable string at this layer so it can be embedded in snapshot JSON and
 * later carried by a wire merge engine without coupling the snapshot schema to Kotlin sealed classes.
 */
object SyncVersionToken {
    /** Genesis 的来源由版本、基线、域和实体四部分组成，整串还含字段和承诺。 */
    private const val GENESIS_TOKEN_PARTS = 6
    private const val ORIGIN_PARTS = 4
    /** 快照和真实日志使用不同来源类型。 */
    internal const val GENESIS_PREFIX = "GENESIS_V1"
    /** 只有日志候选携带作者链上的 Dot。 */
    private const val OPERATION_PREFIX = "OPERATION_V1"

    /** 同一关系的父 ID 和代次必须来自同一个 Dot，或同一基线的同一实体。 */
    fun sameOrigin(left: String, right: String): Boolean {
        if (left == right) return true
        if (!left.startsWith("$GENESIS_PREFIX|") || !right.startsWith("$GENESIS_PREFIX|")) return false
        val first = left.split('|')
        val second = right.split('|')
        return first.size == GENESIS_TOKEN_PARTS && second.size == GENESIS_TOKEN_PARTS &&
            first.take(ORIGIN_PARTS) == second.take(ORIGIN_PARTS)
    }

    /** 不同域可以引用同一基线；二者共同确定该实体字段所属的固定视图。 */
    data class Genesis(val id: String, val lane: String)

    /** 按既有跨端顺序编码切点、域与真实字段身份。 */
    fun genesis(
        origin: Genesis,
        entitySyncId: String,
        fieldId: String,
    ): String {
        val (genesisBaselineId, replicationLaneId) = origin
        require(genesisBaselineId.isNotBlank()) { "genesisBaselineId must not be blank" }
        require(replicationLaneId.isNotBlank()) { "replicationLaneId must not be blank" }
        require(entitySyncId.isNotBlank()) { "entitySyncId must not be blank" }
        require(fieldId.isNotBlank()) { "fieldId must not be blank" }
        val stamp =
            SyncOperationCanonicalizer.sha256Hex(
                framed("genesisBaselineId", genesisBaselineId, "replicationLaneId", replicationLaneId, "entitySyncId", entitySyncId, "fieldId", fieldId),
            )
        return "$GENESIS_PREFIX|$genesisBaselineId|$replicationLaneId|$entitySyncId|$fieldId|$stamp"
    }

    fun operation(actorIncarnationId: String, replicationLaneId: String, sequence: Long): String {
        require(actorIncarnationId.isNotBlank()) { "actorIncarnationId must not be blank" }
        require(replicationLaneId.isNotBlank()) { "replicationLaneId must not be blank" }
        require(sequence > 0) { "sequence must be positive" }
        return "$OPERATION_PREFIX|$actorIncarnationId|$replicationLaneId|$sequence"
    }

    fun source(token: String): SyncVersionSource =
        when {
            token.startsWith("$GENESIS_PREFIX|") -> SyncVersionSource.GENESIS
            token.startsWith("$OPERATION_PREFIX|") -> SyncVersionSource.OPERATION
            else -> error("Unknown Sync VersionToken: $token")
        }

    fun parseOperationDot(token: String): SyncOperationDot? {
        if (!token.startsWith("$OPERATION_PREFIX|")) return null
        val parts = token.split('|')
        if (parts.size != 4) return null
        val actor = parts[1]
        val lane = parts[2]
        val seq = parts[3].toLongOrNull() ?: return null
        if (actor.isBlank() || lane.isBlank() || !parts[3].matches(Regex("[0-9]+")) || seq <= 0L || seq > 9_007_199_254_740_991L) return null
        return SyncOperationDot(actor, lane, seq)
    }

    /** 跨类型只有操作能观察快照；业务偏好不能代替真实先后关系。 */
    fun happensBefore(candidateA: SyncFieldCandidate, candidateB: SyncFieldCandidate): Boolean {
        if (candidateB.source != SyncVersionSource.OPERATION) return false
        if (candidateA.source == SyncVersionSource.GENESIS) return observed(candidateA.token, candidateB)
        val first = parseOperationDot(candidateA.token) ?: return false
        val second = parseOperationDot(candidateB.token) ?: return false
        if (first.actorIncarnationId == second.actorIncarnationId &&
            first.replicationLaneId == second.replicationLaneId && first.sequence < second.sequence) return true
        return SyncCausalContextCodec.covers(candidateB.causalContextJson, first.replicationLaneId,
            first.actorIncarnationId, first.sequence)
    }

    /** 早期无分域候选和正式逐域因果向量都保留原来的观察语义。 */
    private fun observed(token: String, operation: SyncFieldCandidate): Boolean {
        val parts = token.split('|')
        if (parts.size != GENESIS_TOKEN_PARTS) return false
        val known = operation.causalContextJson?.let(SyncCausalContextCodec::decode)
            ?.observedGenesisBaselinesByLane?.get(parts[2]).orEmpty()
        return parts[1] in known || parts[1] in operation.observedGenesisBaselines
    }

    private fun framed(vararg fields: String): String =
        buildString {
            require(fields.size % 2 == 0)
            fields.asList().chunked(2).forEach { (name, value) ->
                append(name)
                append('=')
                append(value.toByteArray(Charsets.UTF_8).size)
                append(':')
                append(value)
                append('\n')
            }
        }
}

object SyncVersionResolver {
    /** 旧包、分页和恢复合并对同一字段使用一致的偏好。 */
    internal fun policy(field: String) = when (field) {
        "isUnread" -> SyncGenesisMergePolicy.READ_WINS
        "isStarred" -> SyncGenesisMergePolicy.STARRED_WINS
        else -> SyncGenesisMergePolicy.DETERMINISTIC
    }

    /**
     * Resolve conflicting field versions using causal ordering, merge policy, and deterministic tie-breaking.
     */
    fun resolve(
        candidates: List<SyncFieldCandidate>,
        policy: SyncGenesisMergePolicy,
    ): SyncFieldCandidate {
        require(candidates.isNotEmpty()) { "At least one field candidate is required" }
        val duplicateTokens = candidates.groupBy(SyncFieldCandidate::token)
        duplicateTokens.values.forEach { sameToken ->
            if (sameToken.map(SyncFieldCandidate::valueJson).distinct().size > 1) {
                throw SyncGenesisVersionCollisionException(
                    "Same VersionToken carries different values for ${sameToken.first().fieldId}",
                )
            }
        }

        // 去重候选
        val unique = duplicateTokens.values.map { it.first() }

        // 1. 因果消解：过滤掉被因果覆盖的陈旧候选（若 A happens-before B 则 A 被裁决淘汰）
        val causalMaximal = unique.filter { candidate ->
            unique.none { other -> other !== candidate && SyncVersionToken.happensBefore(candidate, other) }
        }

        return selectMaximal(causalMaximal, policy)
    }

    /** 并发极大值已由因果索引确定；只在全部来自初始快照时采用已读和收藏的业务偏好。 */
    internal fun selectMaximal(causalMaximal: List<SyncFieldCandidate>, policy: SyncGenesisMergePolicy): SyncFieldCandidate {
        require(causalMaximal.isNotEmpty()) { "SNAPSHOT_CORRUPTED: field has no causally maximal candidate" }
        if (causalMaximal.size == 1) {
            return causalMaximal.first()
        }

        val preferred = if (causalMaximal.all { it.source == SyncVersionSource.GENESIS })
            when (policy) {
                SyncGenesisMergePolicy.READ_WINS -> causalMaximal.filter { it.valueJson == "false" }.maxByOrNull { it.token }
                SyncGenesisMergePolicy.STARRED_WINS,
                SyncGenesisMergePolicy.SET_WINS,
                -> causalMaximal.filter { it.valueJson == "true" }.maxByOrNull { it.token }
                SyncGenesisMergePolicy.DETERMINISTIC -> null
            } else null
        return preferred ?: causalMaximal.maxWithOrNull(
            compareBy<SyncFieldCandidate> { if (it.source == SyncVersionSource.OPERATION) 1 else 0 }
                .thenBy { it.logicalClock }
                .thenBy { SyncVersionToken.parseOperationDot(it.token)?.actorIncarnationId.orEmpty() }
                .thenBy { SyncVersionToken.parseOperationDot(it.token)?.replicationLaneId.orEmpty() }
                .thenBy { SyncVersionToken.parseOperationDot(it.token)?.sequence ?: 0L }
                .thenBy { it.token },
        )!!
    }
}
