package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** V1 必须显式写入默认字段；实体、字段及分片签名均使用相同的序列化配置。 */
internal val legacyJson = Json { encodeDefaults = true; ignoreUnknownKeys = true }

/** 保留现有单包版本与快照 epoch，不能用安装数据库版本替代。 */
internal const val LEGACY_SNAPSHOT_VERSION = 1
/** 单包和流式输出均沿用初始基线任期。 */
internal const val LEGACY_SNAPSHOT_EPOCH = 1L

/** 按格式仅解析一次扩展字段：实体与字段候选使用同一份 JSON 事实。 */
internal class LegacyEntity(source: SyncGenesisProjectionEntity) {
    val type = source.entityType
    val id = source.entitySyncId
    val generation = source.generation
    val fields = legacyJson.parseToJsonElement(source.fieldsJson).jsonObject

    /** 本机配置中的鉴权参数禁止沿旧格式导出，失败时不能删除字段后继续发布。 */
    fun record(): JsonObject {
        SyncConfigExport.requireExportable(type, fields)
        return buildJsonObject {
            put("entityType", type)
            put("entitySyncId", id)
            put("generation", generation)
            put("fields", fields)
        }
    }
}

/** 同一 cut 内 CONFIG、扩展库和 AUTH 的协议记录。 */
class LegacySnapshotDomains @Inject constructor(
    private val config: SyncConfigSnapshotSource,
    private val extensions: Set<@JvmSuppressWildcards SyncBusinessProjectionExtension>,
    private val ledger: AndroidSyncAuthLedgerService,
) {
    /** 复用分页配置映射，同时保持旧包按类型和本地规则 ID、父 Feed 同步 ID 排列。 */
    internal suspend fun configuration(input: SyncGenesisExecution.Capture, mappings: LegacyMappings): List<LegacyEntity> {
        val rows = mutableListOf<LegacyEntity>()
        config.forEach(SyncConfigSnapshotSource.Options(
            space = input.cut.syncSpaceId, accountId = input.accountId, legacy = mappings,
        ) { rows.add(LegacyEntity(it)) })
        return rows.sortedWith(compareBy<LegacyEntity> { CONFIG_ORDER.getValue(it.type) }
            .thenBy { mappings.localId(it.type, it.id) })
    }

    /** 读取扩展库在此切点给出的真实代次与身份，按跨库稳定顺序排序。 */
    internal suspend fun history(cut: SyncGenesisCut, now: Long): List<LegacyEntity> = extensions.flatMap { extension ->
        extension.prepareGenesis(cut.syncSpaceId, cut.genesisBaselineId, now).map(::LegacyEntity)
    }.sortedWith(compareBy(LegacyEntity::type, LegacyEntity::id))

    /** 先提交扩展库回执，不在 Reader 事务内等待 Chat 写锁。 */
    internal suspend fun markIncluded(cut: SyncGenesisCut, now: Long) {
        for (extension in extensions) extension.markGenesisIncluded(cut.syncSpaceId, cut.laneFrontiers, now)
    }

    /** 留存完整已验证的签名历史，不从本机信任缓存重建授权。 */
    internal suspend fun auth(space: String): String {
        val page = ledger.getAuthLedger(space)
        check(page.objects.firstOrNull()?.objectType == SyncAuthObjectType.SPACE_ROOT) {
            "Genesis AUTH shard requires a verified SPACE_ROOT"
        }
        val entry = buildJsonObject {
            put("entityType", "auth_ledger")
            put("entitySyncId", "$space:auth")
            put("generation", page.authEpoch)
            put("fields", buildJsonObject { put("objects", legacyJson.encodeToJsonElement(page.objects)) })
        }
        return encode(SyncReplicationLane.AUTH, listOf(entry))
    }

    /** CONFIG 的旧实体包无 lane 键，AUTH 和 AI_HISTORY 保留原有 lane 名。 */
    internal fun encode(lane: SyncReplicationLane, entities: List<JsonObject>): String {
        val state = buildJsonObject {
            put("schemaVersion", LEGACY_SNAPSHOT_VERSION)
            if (lane != SyncReplicationLane.CONFIG) put("lane", lane.wireName)
            put("entities", JsonArray(entities))
        }
        return SyncOperationCanonicalizer.canonicalJson(state.toString())
    }

    private companion object {
        /** 旧格式确定性顺序参与分片摘要。 */
        val CONFIG_ORDER = listOf("filter_rule", "website_rule", "json_rule", "rsshub_settings",
            "website_parse_preference", "rsshub_subscription_source").withIndex().associate { it.value to it.index }
    }
}
