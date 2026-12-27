package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncSnapshotConfigExportTest {
    private val clean = "http://nas.example/reader/sub/rss?id=42"
    private val blocked = "$clean&access_key=private-marker"
    private val winner = GenesisFieldVersionSnapshot(
        entityType = "feed", entitySyncId = "feed-1", entityGeneration = 0,
        fieldId = "url", valueJson = JsonPrimitive(clean).toString(),
        versionToken = SyncVersionToken.genesis(SyncVersionToken.Genesis("new", "LIBRARY"), "feed-1", "url"),
    )

    /** 订阅已更换地址，历史败者与同 token 的原始值都不能随新地址导出。 */
    @Test fun legacyCaptureChecksEmittedHistory() {
        val cut = SyncGenesisCut("space", "session", "new", "cut", 1L, emptyMap())
        val history = SyncFieldVersionEntity(
            syncSpaceId = cut.syncSpaceId, entityType = "feed", entitySyncId = winner.entitySyncId,
            entityGeneration = 0, fieldId = winner.fieldId, valueJson = JsonPrimitive(blocked).toString(),
            versionToken = SyncVersionToken.genesis(SyncVersionToken.Genesis("old", "LIBRARY"), "feed-1", "url"), updatedAt = 1,
        )
        val fields = LegacySnapshotFields(cut, emptyList(), listOf(history))
        rejected { fields.encode(listOf(winner)) }
        rejected { fields.encode(listOf(winner.copy(versionToken = history.versionToken))) }
        val unrelated = history.copy(entityGeneration = 1)
        assertEquals(legacyJson.encodeToString(listOf(winner)),
            LegacySnapshotFields(cut, emptyList(), listOf(unrelated)).encode(listOf(winner)))
    }

    /** 已发布 V1 的早期 token 表只从实体取值；无类型候选按原 syncId 找回所属订阅。 */
    @Test fun publishedLegacyShardChecksNativeAndGenericLayouts() {
        val old = winner.copy(entityType = null, entityGeneration = null, valueJson = JsonPrimitive(blocked).toString())
        val tokens = """{"fields":{"feed:feed-1":{"url":"${winner.versionToken}"}}}"""
        val shard = SyncSnapshotShardEntity(
            snapshotBundleId = "bundle", syncSpaceId = "space", replicationLaneId = "LIBRARY",
            frontierByActorJson = "{}", receivedCoverageSummaryJson = "{}",
            entityStateJson = """{"groups":[],"feeds":[{"syncId":"feed-1","url":"$clean"}]}""",
            fieldVersionStateJson = tokens, causalMergeMetadataJson = "{}", genesisCoverageJson = "[]",
            deletionSummaryJson = "[]", generationSummaryJson = "{}", blobManifestIndexJson = "[]",
            blobReferenceIndexJson = "[]", shardHash = "unused",
        )
        LegacyConfigExport.checkShard(shard)
        rejected { LegacyConfigExport.checkShard(shard.copy(fieldVersionStateJson = Json.encodeToString(listOf(old)))) }
        val generic = """[{"entityType":"feed","entitySyncId":"feed-1","fields":{"url":"$blocked"}}]"""
        rejected { LegacyConfigExport.checkShard(shard.copy(entityStateJson = generic)) }
    }

    /** 回滚前值既有裸 JSON 也有 V2 封装，两种格式都必须以 url 为键复核。 */
    @Test fun pagedRollbackAndDetachedCandidatesUseTheirOwnFieldNames() {
        val input = SyncSnapshotRollbackCandidate.Input("space", "LIBRARY", version(winner))
        val address = JsonPrimitive(blocked).toString()
        val wrapped = buildJsonObject { put("__syncRollbackBaselineV2", true); put("valueJson", address) }
        for (raw in listOf(address, wrapped.toString())) {
            val predecessor = SyncSnapshotRollbackCandidate.capture(input, raw)
            rejected { inspectPages(predecessor) }
        }
        rejected { SyncConfigExport.checkCandidate("rsshub_subscription_source", "source", """{"sourceUrl":"$blocked"}""") }
        rejected { SyncConfigExport.checkCandidate("json_rule", "rule", """{"endpoint":"/rss?token=private-marker"}""") }
        SyncConfigExport.checkCandidate("json_rule", "rule", """{"endpoint":"/rss?id=42"}""")
    }

    /** 原操作的 name 是干净的，随附 UPSERT 中另一个字段仍带凭据，不能在转发时删改签名。 */
    @Test fun verifiedPagesCheckCompleteSignedOperationAcrossPageBoundaries() {
        val unsafe = signed("""{"fields":{"name":"订阅","url":"$blocked"}}""")
        val name = winner.copy(fieldId = "name", valueJson = JsonPrimitive("订阅").toString(),
            versionToken = SyncVersionToken.operation("actor", "LIBRARY", 1))
        val source = SyncOperationWireCodec.toWire(unsafe)
        val original = SyncOperationWireCodec.encode(source)
        val field = JsonObject(version(name) + ("sourceOperation" to Json.parseToJsonElement(original)))
        rejected { inspectPages(field) }
        assertEquals(original, field.getValue("sourceOperation").toString())
        val legal = signed("""{"fields":{"name":"订阅","url":"$clean"}}""")
        assertEquals(SyncOperationWireCodec.toWire(legal), SyncConfigExport.envelope(legal))
        rejected { SyncConfigExport.checkSigned("feed", "FIELD_SET", """{"field":"url","value":"$blocked"}""") }
    }

    /** RSSHub 原始地址是逻辑路由，协议大小写、转义和普通查询参数都属于签名载荷。 */
    @Test fun logicalRssHubRoutesKeepSignedInputAndRejectCredentials() {
        val type = "rsshub_subscription_source"
        for (url in listOf("rsshub://zhihu/hot", "RSSHub://github/trending/daily?filter=a@b&tag=a%2Fb")) {
            val source = """{"feedGeneration":0,"feedSyncId":"feed-1","sourceUrl":"$url"}"""
            SyncConfigExport.checkCandidate(type, "source", source)
            val original = signed("""{"fields":{"source":$source}}""", type)
            assertEquals(SyncOperationWireCodec.toWire(original), SyncConfigExport.envelope(original))
        }
        val unsafe = listOf("rsshub://user:private-marker@zhihu/hot", "rsshub://zhihu/hot?%6Bey=private-marker",
            "rsshub://zhihu/hot?code=&code=private-marker", "rsshub://zhihu/hot?access_token=private-marker")
        for (url in unsafe) {
            rejected { SyncConfigExport.checkCandidate(type, "source", """{"sourceUrl":"$url"}""") }
            rejected { SyncConfigExport.checkSigned(type, "FIELD_SET", """{"field":"originalInput","value":"$url"}""") }
        }
        val invalid = assertThrows(IllegalArgumentException::class.java) {
            SyncConfigExport.checkCandidate(type, "source", """{"sourceUrl":"rsshub://zhihu/../hot"}""")
        }
        assertTrue(invalid is SyncConfigExportFailure)
        assertEquals("CONFIG_INVALID: invalid URL field sourceUrl", invalid.message)
    }

    /** 非配置域不解析正文中的认证示例；损坏的配置报错也不带原文。 */
    @Test fun unrelatedContentIsNotInspectedAndMalformedConfigIsNotEchoed() {
        for (lane in listOf("ARTICLE_STATE", "AI_HISTORY")) {
            SyncVerifiedConfigPages.check(SyncSnapshotLanePages(lane, "{}", listOf("page"), 1)) {
                error("non-config lane read")
            }
        }
        for (type in listOf("article", "message")) {
            SyncConfigExport.checkCandidate(type, "url", JsonPrimitive(blocked).toString())
            SyncConfigExport.checkSigned(type, "UPSERT", """{"fields":{"url":"$blocked"}}""")
        }
        val failure = assertThrows(IllegalStateException::class.java) { SyncConfigExport.checkCandidate("feed", "url", blocked) }
        assertTrue(failure is SyncConfigExportFailure)
        assertTrue(failure.message.orEmpty().startsWith("CONFIG_INVALID:"))
        assertFalse(failure.message.orEmpty().contains("private-marker"))
    }

    /** 用真实字段序列化方式构建分页候选。 */
    private fun version(field: GenesisFieldVersionSnapshot): JsonObject =
        Json.parseToJsonElement(legacyJson.encodeToString(field)).jsonObject

    /** 将同一记录拆成两页，覆盖请求从中段续传的情况。 */
    private fun inspectPages(value: JsonObject) {
        val key = SyncSnapshotRecordCodec.key("FIELD_VERSION", value)
        val bytes = (Json.encodeToString(SyncSnapshotRecord("FIELD_VERSION", key, value)) + "\n").toByteArray()
        val split = bytes.size / 2
        val pages = listOf(bytes.copyOfRange(0, split), bytes.copyOfRange(split, bytes.size))
        val lane = SyncSnapshotLanePages("LIBRARY", "{}", pages.map(SyncPagedSnapshotWire::hashBytes), 1)
        SyncVerifiedConfigPages.check(lane, pages::get)
    }

    /** 模拟升级前已签名的配置，生产导出器不能重新签发或修改它。 */
    private fun signed(payload: String, type: String = "feed"): SyncOperationEntity {
        val keys = SyncDeviceSigningKeyStore()
        val lane = SyncSnapshotRecordLane.entityLane(type)
        val op = SyncOperationEntity(
            operationId = SyncOperationCanonicalizer.operationId("space", SyncOperationDot("actor", lane, 1)),
            syncSpaceId = "space", authorDeviceId = "device", actorIncarnationId = "actor",
            replicationLaneId = lane, sequence = 1, logicalClock = 1, causalContextJson = """{"lanes":[],"schemaVersion":1}""",
            dependencyDotsJson = "[]", entityType = type, entitySyncId = winner.entitySyncId, entityGeneration = 0,
            operationType = "UPSERT", payloadSchemaVersion = 1, payloadJson = payload, schemaVersion = 1,
            createdWallClock = 1, payloadHash = SyncOperationCanonicalizer.sha256Hex(payload), signingDigest = "",
            buildStatus = "SIGNED", createdAt = 1, updatedAt = 1,
        )
        val material = SyncOperationCanonicalizer.signingMaterial(op).toByteArray()
        return op.copy(signingDigest = SyncOperationCanonicalizer.signingDigest(op),
            authorSignature = keys.signBase64(op.authorDeviceId, material))
    }

    /** 只接受明确的凭据拒绝，不能把解析故障或回显原地址当作通过。 */
    private fun rejected(action: () -> Unit) {
        val failure = assertThrows(IllegalStateException::class.java) { action() }
        assertTrue(failure is SyncConfigExportFailure)
        assertTrue(failure.message.orEmpty().startsWith("CREDENTIAL_REQUIRED:"))
        assertFalse(failure.message.orEmpty().contains("private-marker"))
    }
}
