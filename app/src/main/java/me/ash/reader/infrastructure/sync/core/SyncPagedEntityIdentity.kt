package me.ash.reader.infrastructure.sync.core

import java.util.UUID
import javax.inject.Inject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** 快照身份只按空间与 sync ID 寻址，不接受远端本地行 ID。 */
class SyncPagedEntityIdentity @Inject constructor(private val database: AndroidDatabase) {
    @Inject lateinit var aliases: AndroidSyncAliasResolver
    data class Options(val space: String, val value: JsonObject, val now: Long,
        val localId: String? = null, val canonicalKey: String? = null)
    data class Parent(val space: String, val fields: JsonObject, val type: String)

    /** 只预检当前小批实体的直接映射，同一 ID 在输入中出现多代时逐一核对。 */
    internal suspend fun validate(space: String, keys: List<SyncSnapshotFieldIdentity>) {
        for ((type, group) in keys.groupBy { it.type }) {
            SyncSnapshotCancellation.checkpoint()
            val ids = group.map { it.id }.distinct()
            val known = database.syncInboxDao().mappedAliases(space, type, ids).associateBy { it.syncId }
            for (key in group) requireGeneration(known[key.id], key.generation)
        }
    }

    /** 安装前检查和写事务内复核使用同一条代次规则。 */
    private fun requireGeneration(existing: SyncIdentityMappingEntity?, generation: Long) {
        check(existing == null || existing.generation <= generation) {
            "LOCAL_RECOVERY_REQUIRED: Snapshot entity generation is behind the local identity"
        }
    }

    /** 身份写入保持原本地行；配置的固定 ID 改变必须显式失败。 */
    suspend fun materialize(options: Options): SyncIdentityMappingEntity {
        val type = options.value.getValue("entityType").jsonPrimitive.content
        val id = options.value.getValue("entitySyncId").jsonPrimitive.content
        val generation = options.value.getValue("generation").jsonPrimitive.long
        val existing = database.syncIdentityMappingDao().findBySyncId(options.space, type, id)
            ?: aliases.resolveMapping(options.space, type, id, generation)
        if (existing != null && existing.syncId != id) return existing
        val mapping = direct(options, existing)
        if (existing == null) database.syncIdentityMappingDao().insert(mapping) else database.syncIdentityMappingDao().update(mapping)
        return mapping
    }

    /** 直接映射保留原始本地 ID 和候选键；批量安装在事务内传入当前已知映射。 */
    internal fun direct(options: Options, existing: SyncIdentityMappingEntity?): SyncIdentityMappingEntity {
        val generation = options.value.getValue("generation").jsonPrimitive.long
        requireGeneration(existing, generation)
        check(existing == null || options.localId == null || existing.localId == options.localId) {
            "REBASE_UNSAFE: Snapshot CONFIG identity changed its fixed product ID"
        }
        return SyncIdentityMappingEntity(syncSpaceId = options.space,
            entityType = options.value.getValue("entityType").jsonPrimitive.content,
            localId = existing?.localId ?: options.localId ?: UUID.randomUUID().toString(),
            syncId = options.value.getValue("entitySyncId").jsonPrimitive.content,
            // 快照覆盖业务字段而非身份；已映射的弱身份即使为 null 也保持不变。
            canonicalKey = if (existing == null) options.canonicalKey else existing.canonicalKey,
            generation = generation, createdAt = existing?.createdAt ?: options.now, updatedAt = options.now)
    }

    /** 正文只归本次已验证根中的物理行；单独调用没有根证据时不得推断旧代已被覆盖。 */
    data class ArticleRoot(val manifest: SyncPagedSnapshotManifest, val store: SyncPagedSnapshotStore, val account: Int)

    /** 优先保留同代别名的投影。没有同代映射时，只有本次实际提交的更高代可使旧附件失效。 */
    internal suspend fun attachment(key: ReaderEntityKey, root: ArticleRoot?): SyncIdentityMappingEntity? {
        aliases.resolveMapping(key.space, key.type, key.id, key.generation)?.let { return it }
        val latest = database.syncIdentityMappingDao().findBySyncId(key.space, key.type, key.id)
        check(root != null && latest != null && latest.generation > key.generation && committed(root, key, latest)) {
            "REBASE_UNSAFE: article attachment identity or generation changed"
        }
        return null
    }

    /** 本地代次本身不是快照证据。按完整身份核对该根、该账户的业务行及同事务提交的游标。 */
    private suspend fun committed(root: ArticleRoot, key: ReaderEntityKey, latest: SyncIdentityMappingEntity): Boolean {
        val manifest = root.manifest
        if (manifest.syncSpaceId != latest.syncSpaceId || !root.store.reusable(manifest)) return false
        val progress = database.snapshotInstallProgressDao().find(manifest.snapshotBundleId, "entity:article") ?: return false
        if (progress.rootHash != manifest.rootHash) return false
        val generations = arrayOf(key.generation.toString(), latest.generation.toString())
        val query = """SELECT COUNT(DISTINCT generation) FROM sync_paged_snapshot_record
            WHERE snapshot_bundle_id=? AND replication_lane_id='ARTICLE_STATE' AND kind='ENTITY'
            AND entity_type='article' AND entity_sync_id=? AND generation IN (?,?) AND record_key<=?"""
        val args = arrayOf(manifest.snapshotBundleId, latest.syncId, *generations, progress.cursor)
        val seen = root.store.database.rawQuery(query, args).use { cursor ->
            check(cursor.moveToFirst())
            cursor.getInt(0)
        }
        if (seen != generations.size) return false
        return database.openHelper.readableDatabase.query("SELECT 1 FROM article WHERE id=? AND accountId=?",
            arrayOf(latest.localId, root.account)).use { it.moveToFirst() }
    }

    /** 跨实体引用必须指向真实父身份的同一代次，缺失不创建空父实体。 */
    suspend fun parent(options: Parent): SyncIdentityMappingEntity {
        val id = options.fields.getValue("${options.type}SyncId").jsonPrimitive.content
        val generation = options.fields.getValue("${options.type}Generation").jsonPrimitive.long
        val mapping = aliases.resolveMapping(options.space, options.type, id, generation)
            ?: throw SnapshotDependencyMissingError("Snapshot parent is missing: ${options.type}/$id")
        check(mapping.generation == generation) { "SNAPSHOT_CORRUPTED: Snapshot parent generation mismatch" }
        return mapping
    }
}
