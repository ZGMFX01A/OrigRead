package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** 旧包恢复合并使用真实签名投影结构，覆盖跨域级联和字段历史。 */
class LegacyRecoveryGraphTest {
    private val group = """{"entityType":"group","entitySyncId":"g","generation":0,"fields":{"name":"News"}}"""
    private val feed = """{"entityType":"feed","entitySyncId":"f","generation":0,"fields":{"groupSyncId":"g","url":"https://example.org/feed","name":"News"}}"""
    private val article = """{"entityType":"article","entitySyncId":"x","generation":0,"fields":{"feedSyncId":"f","feedGeneration":0,"title":"new","fullContentHash":"body"}}"""
    private val deleted = """[{"entityType":"feed","entitySyncId":"f","generation":0,"versionToken":"deleted-feed","deletedAt":10}]"""
    private val link = """[{"replicationLaneId":"ARTICLE_STATE","ownerEntityType":"article","ownerEntitySyncId":"x","ownerEntityGeneration":0,"referenceKind":"body","hash":"body"}]"""

    /** 本机删源、远端并发新建文章。父墓碑传播到子行，并在输出摘要前清空候选和引用。 */
    @Test fun feedDeleteAlsoRemovesConcurrentChildAndBlob() {
        val retired = shard("LIBRARY", group).copy(deletionSummaryJson = deleted)
        val old = shard("LIBRARY", "$group,$feed")
        val item = shard("ARTICLE_STATE", article).copy(
            blobManifestIndexJson = """[{"hash":"body","referenceCount":1}]""", blobReferenceIndexJson = link,
        )
        val merged = merge(listOf(retired, shard("ARTICLE_STATE", "")), listOf(old, item))
        val result = merged.single { it.replicationLaneId == "ARTICLE_STATE" }
        val witness = Json.parseToJsonElement(requireNotNull(result.deletionSummaryJson)).jsonArray.single().jsonObject
        assertEquals("x", witness.getValue("entitySyncId").jsonPrimitive.content)
        assertEquals("deleted-feed", witness.getValue("versionToken").jsonPrimitive.content)
        assertEquals("[]", Json.parseToJsonElement(result.entityStateJson).jsonObject.getValue("entities").toString())
        assertEquals("[]", result.fieldVersionStateJson)
        assertEquals("[]", result.blobManifestIndexJson)
        assertEquals("[]", result.blobReferenceIndexJson)
        assertEquals(result.contentHash, SyncSnapshotWireCodec.richShardHash(result))
    }

    /** 缺少父代删除见证不能静默删掉有效文章。 */
    @Test fun missingParentWithoutDeletionIsAnError() {
        val library = shard("LIBRARY", group)
        assertThrows(SnapshotDependencyMissingError::class.java) {
            merge(listOf(library, shard("ARTICLE_STATE", "")), listOf(library, shard("ARTICLE_STATE", article)))
        }
    }

    /** 只有一端存在该逻辑行时，也必须保留所有已签候选而非仅最后一个。 */
    @Test fun keepsCompetingVersionsOnOneSidedEntity() {
        val candidates = listOf("before", "after").map { id -> candidate(id) }
        val source = shard("LIBRARY", group).copy(fieldVersionStateJson = Json.encodeToString(candidates))
        val result = merge(listOf(source), listOf(shard("LIBRARY", ""))).single()
        val rows = Json.decodeFromString<List<GenesisFieldVersionSnapshot>>(result.fieldVersionStateJson)
        assertEquals(candidates.toSet(), rows.toSet())
    }

    /** 同 token 两端都提供时钟时，发现冲突必须拒绝；缺列时保留现有完整证据。 */
    @Test fun duplicateOperationCannotInventASecondClock() {
        val op = candidate("before").copy(versionToken = SyncVersionToken.operation("writer", "LIBRARY", 1L))
        fun side(clock: Long?) = listOf(shard("LIBRARY", group).copy(
            fieldVersionStateJson = Json.encodeToString(listOf(op.copy(logicalClock = clock))),
        ))
        assertThrows(SyncRebaseUnsafeException::class.java) { merge(side(1L), side(2L)) }
        val result = merge(side(null), side(2L)).single()
        val rows = Json.decodeFromString<List<GenesisFieldVersionSnapshot>>(result.fieldVersionStateJson)
        assertEquals(2L, rows.single().logicalClock)
    }

    /** 旧版只有父删除记录，没有可引用的删除令牌；本机补写值不能冒充删除子项的来源。 */
    @Test fun syntheticDeletionDoesNotAuthorizeChildRemoval() {
        val unproven = deleted.replace(""""versionToken":"deleted-feed",""", "")
        val retired = shard("LIBRARY", group).copy(deletionSummaryJson = unproven)
        val source = listOf(shard("LIBRARY", "$group,$feed"), shard("ARTICLE_STATE", article))
        val first = merge(listOf(retired), listOf(shard("LIBRARY", group))).single()
        val forwarded = Json.parseToJsonElement(requireNotNull(first.deletionSummaryJson)).jsonArray.single().jsonObject
        assertEquals(null, forwarded["versionToken"])
        for (head in listOf(retired, first)) {
            assertThrows(SnapshotDependencyMissingError::class.java) {
                merge(listOf(head, shard("ARTICLE_STATE", "")), source)
            }
        }
    }

    /** 第一次合并已经解释出旧删除代次，之后的复活摘要不能让它在重读时自动增长。 */
    @Test fun inferredDeletionCannotCatchUpToRevivedParent() {
        val old = shard("LIBRARY", group).copy(
            deletionSummaryJson = """[{"entityType":"feed","entitySyncId":"f","versionToken":"old-delete"}]""",
            generationSummaryJson = """{"feed:f":1}""",
        )
        val revived = feed.replace("\"generation\":0", "\"generation\":2")
        val latest = shard("LIBRARY", "$group,$revived").copy(generationSummaryJson = """{"feed:f":2}""")
        val first = merge(listOf(old), listOf(latest)).single()
        val second = merge(listOf(first), listOf(shard("LIBRARY", ""))).single()
        for (head in listOf(first, second)) {
            val deleted = Json.parseToJsonElement(requireNotNull(head.deletionSummaryJson)).jsonArray.single().jsonObject
            assertEquals("1", deleted.getValue("generation").jsonPrimitive.content)
            assertEquals(null, deleted["versionToken"])
            val entities = Json.parseToJsonElement(head.entityStateJson).jsonObject.getValue("entities").jsonArray
            val live = entities.single { it.jsonObject.getValue("entityType").jsonPrimitive.content == "feed" }.jsonObject
            assertEquals("2", live.getValue("generation").jsonPrimitive.content)
        }
    }

    /** 经过安装、再捕获与再次合并，原始令牌若缺少明确的代次不能升级为级联见证。 */
    @Test fun unprovenDeletionRetainsOnlyItsOwnGeneration() {
        val input = shard("LIBRARY", group).copy(
            deletionSummaryJson = """[{"entityType":"feed","entitySyncId":"f","versionToken":"writer"}]""",
            generationSummaryJson = """{"f":3}""",
        )
        val lane = LegacySnapshotLane(SyncSnapshotWireCodec.toInternalShard("cut", "space", input))
        val installed = lane.deletions(1L).single()
        assertEquals(3L, installed.entityGeneration)
        assertEquals(false, installed.hasDeleteWitness)
        val real = input.copy(deletionSummaryJson = deleted.replace("\"generation\":0", "\"generation\":3"))
        val merged = merge(listOf(input), listOf(real)).single()
        val row = Json.parseToJsonElement(requireNotNull(merged.deletionSummaryJson)).jsonArray.single().jsonObject
        assertEquals("deleted-feed", row.getValue("versionToken").jsonPrimitive.content)
    }

    /** 相同 Dot 从两个设备转发，较晚物化时间使两种到达顺序生成相同摘要。 */
    @Test fun deleteTimestampIsIndependentOfInputOrder() {
        val first = shard("LIBRARY", group).copy(deletionSummaryJson = deleted)
        val second = first.copy(deletionSummaryJson = deleted.replace("\"deletedAt\":10", "\"deletedAt\":20"))
        val forward = merge(listOf(first), listOf(second)).single()
        val reverse = merge(listOf(second), listOf(first)).single()
        assertEquals(forward.deletionSummaryJson, reverse.deletionSummaryJson)
        val row = Json.parseToJsonElement(requireNotNull(forward.deletionSummaryJson)).jsonArray.single().jsonObject
        assertEquals("20", row.getValue("deletedAt").jsonPrimitive.content)
    }

    /** 同一裸 ID 可分别代表订阅和分组。旧表的取值必须与声明的实体类型一致。 */
    @Test fun legacyTokenTableRespectsTypeWhenIdsCollide() {
        val g = group.replace("\"g\"", "\"f\"").replace("News", "Group")
        val f = feed.replace("\"g\"", "\"f\"")
        val writer = SyncVersionToken.operation("author", "LIBRARY", 1L)
        for (entities in listOf("$f,$g", "$g,$f")) {
            val side = shard("LIBRARY", entities).copy(
                fieldVersionStateJson = Json.encodeToString(mapOf("feed:f" to mapOf("name" to writer))),
            )
            val result = merge(listOf(side), listOf(shard("LIBRARY", ""))).single()
            val rows = Json.decodeFromString<List<GenesisFieldVersionSnapshot>>(result.fieldVersionStateJson)
            assertEquals("\"News\"", rows.single { it.versionToken == writer }.valueJson)
        }
    }

    /** 同代别名 B 只提交已读；其共享显示的临时收藏不能补签为 B 的永久 Genesis。 */
    @Test fun aliasDisplayDoesNotBecomeAnotherMembersPermanentField() {
        val edge = SyncAliasEdgePayloadV1("article", "x", 0, "y", 0)
        val core = shard("CORE_META", "").copy(causalMetadataJson = Json.encodeToString(mapOf("aliasEdges" to listOf(edge))))
        val first = article.replace(""""fullContentHash":"body"""", """"isStarred":true,"isUnread":false""")
        val second = first.replace("\"x\"", "\"y\"")
        val tokens = mapOf(
            "article:x" to mapOf("isStarred" to SyncVersionToken.operation("a", "ARTICLE_STATE", 1L)),
            "article:y" to mapOf("isUnread" to SyncVersionToken.operation("b", "ARTICLE_STATE", 1L)),
        )
        val source = shard("ARTICLE_STATE", "$first,$second").copy(fieldVersionStateJson = Json.encodeToString(tokens))
        val result = merge(listOf(core, source), listOf(shard("CORE_META", ""), shard("ARTICLE_STATE", "")))
        val fields = result.single { it.replicationLaneId == "ARTICLE_STATE" }.fieldVersionStateJson
        val rows = Json.decodeFromString<List<GenesisFieldVersionSnapshot>>(fields)
        assertEquals("x", rows.single { it.fieldId == "isStarred" }.entitySyncId)
        assertEquals("y", rows.single { it.fieldId == "isUnread" }.entitySyncId)
    }

    /** 旧 groupId 操作胜过新键 Genesis，已删除的旧组不能再把迁移后的订阅一并删除。 */
    @Test fun legacyParentKeyCompetesWithCanonicalField() {
        val moved = feed.replace(""""groupSyncId":"g"""", """"groupId":"next"""")
        val writer = SyncVersionToken.operation("author", "LIBRARY", 1L)
        val old = shard("LIBRARY", "${group.replace("\"g\"", "\"next\"")},$moved").copy(
            fieldVersionStateJson = Json.encodeToString(mapOf("feed:f" to mapOf("groupId" to writer))),
            deletionSummaryJson = """[{"entityType":"group","entitySyncId":"g","generation":0,"versionToken":"removed"}]""",
        )
        val result = merge(listOf(shard("LIBRARY", "$group,$feed")), listOf(old)).single()
        val rows = Json.parseToJsonElement(result.entityStateJson).jsonObject.getValue("entities").jsonArray
        val fields = rows.single { it.jsonObject.getValue("entityType").jsonPrimitive.content == "feed" }.jsonObject
            .getValue("fields").jsonObject
        assertEquals("next", fields.getValue("groupSyncId").jsonPrimitive.content)
        assertEquals(null, fields["groupId"])
    }

    /** 只有正文胜者继续占用附件。保留历史候选但不得将旧正文索引再次发给接收端。 */
    @Test fun losingBodyNoLongerOwnsBlob() {
        fun side(hash: String, sequence: Long): List<SyncSnapshotShardWire> {
            val token = SyncVersionToken.operation("author", "ARTICLE_STATE", sequence)
            val row = candidate(hash).copy(entityType = "article", entitySyncId = "x",
                fieldId = SYNC_ARTICLE_FULL_CONTENT_FIELD, versionToken = token)
            return listOf(shard("ARTICLE_STATE", article.replace("body", hash)).copy(
                fieldVersionStateJson = Json.encodeToString(listOf(row)),
                blobManifestIndexJson = """[{"hash":"$hash","referenceCount":3}]""",
                blobReferenceIndexJson = link.replace(""""body","hash":"body"""", """"article_full_content","hash":"$hash""""),
            ))
        }
        val left = side("previous", 1L)
        val right = side("current", 2L)
        val result = merge(left, right).single()
        val manifest = Json.parseToJsonElement(requireNotNull(result.blobManifestIndexJson)).jsonArray.single().jsonObject
        assertEquals("current", manifest.getValue("hash").jsonPrimitive.content)
        assertEquals("1", manifest.getValue("referenceCount").jsonPrimitive.content)
        val refs = Json.parseToJsonElement(requireNotNull(result.blobReferenceIndexJson)).jsonArray
        assertEquals("current", refs.single().jsonObject.getValue("hash").jsonPrimitive.content)
        assertThrows(IllegalStateException::class.java) {
            merge(left, listOf(right.single().copy(blobReferenceIndexJson = "[]")))
        }
    }

    private fun candidate(id: String) = GenesisFieldVersionSnapshot(
        entityType = "group", entitySyncId = "g", entityGeneration = 0L, fieldId = "name",
        versionToken = SyncVersionToken.genesis(SyncVersionToken.Genesis(id, "LIBRARY"), entitySyncId = "g", fieldId = "name"),
        valueJson = Json.encodeToString(id),
    )

    private fun shard(lane: String, entities: String) = SyncSnapshotShardWire(
        replicationLaneId = lane, frontierJson = "[]", entityStateJson = """{"entities":[$entities]}""",
        fieldVersionStateJson = "[]", causalMetadataJson = "{}", genesisCoverageJson = "[]",
        deletionGenerationSummaryJson = "{}", contentHash = "", deletionSummaryJson = "[]",
        generationSummaryJson = "{}", blobManifestIndexJson = "[]", blobReferenceIndexJson = "[]",
    )

    /** 计算真实分片承诺；该纯函数接收的是经过传输层验证后的固定输入。 */
    private fun bundle(id: String, shards: List<SyncSnapshotShardWire>) = SyncSnapshotBundleWire(
        snapshotBundleId = id, syncSpaceId = "space", snapshotClass = "WORKING", genesisBaselineId = id,
        rootHash = id, policyHash = "policy", capturedAt = 1L, crossDbCutId = id, authorDeviceId = id,
        shards = shards.map { it.copy(contentHash = SyncSnapshotWireCodec.richShardHash(it)) },
    )

    private fun merge(left: List<SyncSnapshotShardWire>, right: List<SyncSnapshotShardWire>): List<SyncSnapshotShardWire> {
        val input = SyncSnapshotRecoveryMergeEngine.Selection(left.mapTo(mutableSetOf()) { it.replicationLaneId }, 1L)
        return SyncSnapshotRecoveryMergeEngine.merge(bundle("local", left), bundle("remote", right), input).shards
    }
}
