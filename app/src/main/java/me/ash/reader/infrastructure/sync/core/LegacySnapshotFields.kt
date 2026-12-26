package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonPrimitive
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 一次真实 cut 的历史索引。分片顺序仍由协议排序决定，与 DAO 的行顺序无关。 */
internal class LegacySnapshotFields(
    private val cut: SyncGenesisCut,
    versions: List<SyncFieldVersionEntity>,
    candidates: List<SyncFieldVersionEntity>,
) {
    private data class Identity(val type: String, val id: String, val generation: Long)
    private data class Key(val entity: Identity, val field: String)

    private val current = versions.associateBy(::key)
    private val prior = candidates.groupBy(::key)
    val space get() = cut.syncSpaceId

    /** 历史与当前寄存器共用完整的类型、同步身份、代次和字段键。 */
    private fun key(value: SyncFieldVersionEntity) =
        Key(Identity(value.entityType, value.entitySyncId, value.entityGeneration), value.fieldId)

    /** 只读成员自己的证据。旧库没有胜者行时从同代历史裁决，不用共享业务值代签。 */
    fun owned(owner: ReaderEntityKey, field: String): GenesisFieldVersionSnapshot? {
        val key = Key(Identity(owner.type, owner.id, owner.generation), field)
        val history = prior[key].orEmpty()
        val register = current[key]
        val version = if (register == null) {
            if (history.isEmpty()) return null
            legacyFieldWinner(history)
        } else history.firstOrNull { it.versionToken == register.versionToken } ?: register
        check(SyncVersionToken.source(version.versionToken) == SyncVersionSource.GENESIS ||
            version.causalContextJson != null && version.logicalClock != null) {
            "REBASE_UNSAFE: incomplete alias field evidence ${owner.type}/$field"
        }
        return candidate(version)
    }

    /** 只给真实的无版本旧值签发 Genesis；已有来源必须保留原身份的令牌与因果信息。 */
    fun predecessor(owner: ReaderEntityKey, field: String, baseline: ReaderRollbackBaseline): GenesisFieldVersionSnapshot {
        val key = Key(Identity(owner.type, owner.id, owner.generation), field)
        val original = baseline.token
        if (original != null) {
            // 同代候选已批量读取，V2 的旧值可能被另一成员污染，精确 token 的原始证据优先。
            prior[key]?.firstOrNull { it.versionToken == original }?.let { return candidate(it) }
            check(SyncVersionToken.source(original) == SyncVersionSource.GENESIS) {
                "REBASE_UNSAFE: missing rollback operation evidence ${owner.type}/$field"
            }
        }
        val token = original ?: SyncVersionToken.genesis(
            SyncVersionToken.Genesis(cut.genesisBaselineId, SyncSnapshotRecordLane.entityLane(owner.type)), owner.id, field,
        )
        return GenesisFieldVersionSnapshot(
            entityType = owner.type, entitySyncId = owner.id, entityGeneration = owner.generation,
            fieldId = field, valueJson = SyncOperationCanonicalizer.canonicalJson(baseline.valueJson), versionToken = token,
        )
    }

    /** 按同一实体代次、字段及 token 归并。先写历史事实，已保留的原始签名不得由当前投影替代。 */
    fun encode(
        winners: List<GenesisFieldVersionSnapshot>,
        predecessors: Map<SyncFieldStateRows.Candidates, GenesisFieldVersionSnapshot> = emptyMap(),
    ): String {
        val result = buildList {
            for (winner in winners) {
                val identity = Identity(requireNotNull(winner.entityType), winner.entitySyncId, requireNotNull(winner.entityGeneration))
                val history = prior[Key(identity, winner.fieldId)].orEmpty()
                for (entry in history) add(candidate(entry))
                if (history.none { it.versionToken == winner.versionToken }) add(winner)
                // 临时操作的未签旧值只作为候选，不能进入入组操作使用的 winners。
                if (predecessors.isEmpty()) continue
                val owner = ReaderEntityKey(space, identity.type, identity.id, identity.generation)
                val older = predecessors[owner.candidates(winner.fieldId)] ?: continue
                if (older.versionToken != winner.versionToken && history.none { it.versionToken == older.versionToken }) add(older)
            }
        }
        // 同一 token 的历史值优先于当前投影，必须按最终入包的原始候选检查。
        for (entry in result) {
            SyncConfigExport.checkCandidate(requireNotNull(entry.entityType), entry.fieldId, entry.valueJson)
        }
        return legacyJson.encodeToString(result.sortedWith(ORDER))
    }

    /** 直接身份沿用原有正文寄存器，保持非别名文章的编码不变。 */
    fun body(owner: SyncIdentityMappingEntity, hashes: List<String>): String? {
        val entity = Identity(owner.entityType, owner.syncId, owner.generation)
        val version = current[Key(entity, SYNC_ARTICLE_FULL_CONTENT_FIELD)]
        return registeredHash(version?.valueJson, hashes)
    }

    /** 无行成员优先保留自己已签的 Dot；只有旧库唯一引用、没有版本时才为该成员签发 Genesis。 */
    fun aliasBody(owner: ReaderEntityKey, hashes: List<String>): GenesisFieldVersionSnapshot? {
        val version = owned(owner, SYNC_ARTICLE_FULL_CONTENT_FIELD)
        val hash = registeredHash(version?.valueJson, hashes)
        if (version != null || hash == null) return version
        val key = Key(Identity(owner.type, owner.id, owner.generation), SYNC_ARTICLE_FULL_CONTENT_FIELD)
        return field(key, SyncReplicationLane.ARTICLE_STATE.wireName, JsonPrimitive(hash))
    }

    /** 旧库可能同时留有多个正文引用。无寄存器时只能采用唯一引用，不能按哈希排序猜胜者。 */
    private fun registeredHash(raw: String?, hashes: List<String>): String? {
        if (raw == null) return if (hashes.isEmpty()) null else hashes.single()
        val value = legacyJson.parseToJsonElement(raw)
        if (value == JsonNull) return null
        val hash = value.jsonPrimitive.content
        check(hash in hashes) { "REBASE_UNSAFE: Article winner has no matching owner reference" }
        return hash
    }

    /** 候选保留来源的原时钟与因果向量，不能把字段时钟换成本次捕获时间。 */
    private fun candidate(entry: SyncFieldVersionEntity) = GenesisFieldVersionSnapshot(
        entitySyncId = entry.entitySyncId, fieldId = entry.fieldId, valueJson = entry.valueJson,
        versionToken = entry.versionToken, entityType = entry.entityType, entityGeneration = entry.entityGeneration,
        causalContextJson = entry.causalContextJson, logicalClock = entry.logicalClock,
    )

    /** 原值与版本证据齐备才能沿用 Dot；其余字段由这次基线签发 Genesis。 */
    private fun field(key: Key, lane: String, value: JsonElement): GenesisFieldVersionSnapshot {
        val canonical = SyncOperationCanonicalizer.canonicalJson(value.toString())
        val entry = current[key]?.takeIf {
            SyncOperationCanonicalizer.canonicalJson(it.valueJson) == canonical
        }?.takeIf {
            SyncVersionToken.source(it.versionToken) == SyncVersionSource.GENESIS ||
                (it.causalContextJson != null && it.logicalClock != null)
        }
        val token = entry?.versionToken ?: SyncVersionToken.genesis(
            SyncVersionToken.Genesis(cut.genesisBaselineId, lane),
            entitySyncId = key.entity.id, fieldId = key.field,
        )
        return GenesisFieldVersionSnapshot(
            entityType = key.entity.type, entitySyncId = key.entity.id, entityGeneration = key.entity.generation,
            fieldId = key.field, valueJson = canonical, versionToken = token,
            causalContextJson = entry?.causalContextJson, logicalClock = entry?.logicalClock,
        )
    }

    /** 配置和扩展的载荷取自已编码实体，避免整套状态按字段再次序列化和解析。 */
    fun projection(lane: String, rows: List<LegacyEntity>): List<GenesisFieldVersionSnapshot> =
        rows.flatMap { row ->
            val entity = Identity(row.type, row.id, row.generation)
            row.fields.map { (name, value) -> field(Key(entity, name), lane, value) }
        }.sortedWith(ORDER)

    /** 分组与订阅只附加协议声明的字段；本机行主键不作为同步标识导出。 */
    fun library(value: GenesisLibraryState, mappings: LegacyMappings): List<GenesisFieldVersionSnapshot> = buildList {
        for (group in value.groups) {
            val entity = Identity("group", group.syncId, mappings.generation("group", group.syncId))
            addReader(entity, mappings) { mapOf("name" to JsonPrimitive(group.name)) }
        }
        for (feed in value.feeds) {
            val entity = Identity("feed", feed.syncId, mappings.generation("feed", feed.syncId))
            addReader(entity, mappings) { feedFields(feed) }
        }
    }

    /** V1 的别名字段必须保持旧 wire 名称：link→url、date→publishedAt，正文为独立的 Blob 字段。 */
    fun articles(value: GenesisArticleState, mappings: LegacyMappings): List<GenesisFieldVersionSnapshot> = buildList {
        for (article in value.articles) {
            val entity = Identity("article", article.syncId, mappings.generation("article", article.syncId))
            addReader(entity, mappings) { articleFields(article) }
        }
    }

    /** 强类型旧实体的必填显示列不等同于字段证据。无行成员只输出自身版本，直接成员再补自身未受影响的字段。 */
    private inline fun MutableList<GenesisFieldVersionSnapshot>.addReader(
        entity: Identity,
        mappings: LegacyMappings,
        values: () -> Map<String, JsonElement>,
    ) {
        val alias = mappings.members[entity.type to entity.id]
        if (alias != null) {
            addAll(alias.versions)
            if (alias.physicalId != entity.id) return
        }
        val lane = SyncSnapshotRecordLane.entityLane(entity.type)
        for ((name, data) in values()) {
            if (alias == null || name !in alias.affected) add(field(Key(entity, name), lane, data))
        }
    }

    /** 订阅源父键和父代次成对生成，图标显式为空表示清除。 */
    private fun feedFields(feed: GenesisFeedSnapshot) = buildJsonObject {
        put("groupSyncId", feed.groupSyncId)
        put("groupGeneration", JsonPrimitive(feed.groupGeneration))
        put("name", feed.name)
        put("icon", JsonPrimitive(feed.icon))
        put("url", feed.url)
        put("sourceType", feed.sourceType)
        put("isNotification", feed.isNotification)
        put("isFullContent", feed.isFullContent)
        put("isBrowser", feed.isBrowser)
    }

    /** nullable 元数据保留 JSON null，未选中正文则不制造新正文版本。 */
    private fun articleFields(article: GenesisArticleSnapshot) = buildJsonObject {
        put("feedSyncId", article.feedSyncId)
        put("feedGeneration", JsonPrimitive(article.feedGeneration))
        put("title", article.title)
        put("url", article.link)
        put("author", JsonPrimitive(article.author))
        put("publishedAt", article.date)
        put("description", article.description)
        put("contentHtml", article.contentHtml)
        put("imageUrl", JsonPrimitive(article.imageUrl))
        put("isUnread", article.isUnread)
        put("isStarred", article.isStarred)
        put("isReadLater", article.isReadLater)
        article.fullContentHash?.let { put(SYNC_ARTICLE_FULL_CONTENT_FIELD, it) }
    }

    companion object {
        /** 原有分片哈希依赖此候选序，不能按运行时集合顺序编码。 */
        private val ORDER = compareBy(
            GenesisFieldVersionSnapshot::entityType, GenesisFieldVersionSnapshot::entitySyncId,
            GenesisFieldVersionSnapshot::fieldId, GenesisFieldVersionSnapshot::versionToken,
        )

        /** 同一条联查完成前沿一致性检查及旧库缺失候选的物化，不再逐操作读取 Inbox。 */
        suspend fun capture(database: AndroidDatabase, cut: SyncGenesisCut): LegacySnapshotFields {
            val history = database.syncOperationDao().listRecoveryWithState(cut.syncSpaceId)
            for ((op, state) in history) {
                if (state == "APPLIED") requireInsideCut(cut, op)
            }
            val inbox = database.syncInboxDao()
            for ((op, state) in history) {
                if (op.buildStatus == "REJECTED" || (state != null && state != "APPLIED")) continue
                val entries = recoveredFields(cut, op)
                if (entries.isNotEmpty()) inbox.upsertFieldCandidates(entries)
            }
            return LegacySnapshotFields(cut, inbox.listFieldVersions(cut.syncSpaceId), inbox.listFieldCandidates(cut.syncSpaceId))
        }

        /** 已应用日志超出声明切点时不能发布混入未来值的快照。 */
        private fun requireInsideCut(cut: SyncGenesisCut, op: SyncOperationEntity) {
            val frontier = cut.laneFrontiers[op.replicationLaneId]?.get(op.actorIncarnationId) ?: 0L
            if (op.sequence <= frontier) return
            throw SyncRebaseUnsafeException(
                "REBASE_UNSAFE: Snapshot materialized state contains applied Operation " +
                    "${op.replicationLaneId}/${op.actorIncarnationId}/${op.sequence} beyond declared cut frontier $frontier",
            )
        }

        /** 只按原始操作的签名事实重建可合并字段；不把已拒绝或等待的操作当成本机胜者。 */
        private fun recoveredFields(cut: SyncGenesisCut, op: SyncOperationEntity) =
            SyncPayloadMerge.candidates(listOf(op)).flatMap { (field, candidates) ->
                candidates.map { candidate ->
                    SyncFieldCandidateEntity(SyncFieldVersionEntity(
                        syncSpaceId = cut.syncSpaceId, entityType = op.entityType, entitySyncId = op.entitySyncId,
                        fieldId = field, entityGeneration = op.entityGeneration, versionToken = candidate.token,
                        sourceOperationId = op.operationId, valueJson = candidate.valueJson, updatedAt = cut.capturedAt,
                        causalContextJson = candidate.causalContextJson, logicalClock = candidate.logicalClock,
                    ))
                }
            }
    }
}
