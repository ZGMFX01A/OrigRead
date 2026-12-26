package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** 只为最终存活的同代实体重建引用计数。共享同一哈希不能合并互相矛盾的清单。 */
internal class RecoveryBlobIndex(private val lane: RecoveryLanePair, private val members: Map<String, RecoveryMember>) {
    private data class Link(val owner: ReaderEntityKey, val kind: String, val hash: String)
    private val expected = members.values.flatMapTo(mutableSetOf()) { links(it.entity) }
    private val manifests = mutableMapOf<String, JsonObject>()
    private val references = sortedMapOf<String, JsonObject>()

    /** 原始两侧的计数都只描述各自历史，不能简单相加。 */
    fun merge(): SyncBlobSnapshotIndexes {
        for (source in listOf(lane.local, lane.target)) {
            read(source.source.shard.blobManifestIndexJson).forEach(::manifest)
            read(source.source.shard.blobReferenceIndexJson).forEach(::reference)
        }
        check(references.size == expected.size) { "SNAPSHOT_CORRUPTED: recovery winner has no matching Blob reference" }
        val counts = references.values.groupingBy { it.getValue("hash").jsonPrimitive.content }.eachCount()
        val current = counts.keys.sorted().map { hash ->
            val manifest = manifests[hash] ?: error("Snapshot Blob reference has no manifest: $hash")
            JsonObject(manifest + ("referenceCount" to JsonPrimitive(counts.getValue(hash))))
        }
        return SyncBlobSnapshotIndexes(
            manifestIndexJson = SyncOperationCanonicalizer.canonicalValue(JsonArray(current)),
            referenceIndexJson = SyncOperationCanonicalizer.canonicalValue(JsonArray(references.values.toList())),
        )
    }

    /** 只有历史明确的空索引可以按无附件处理，结构损坏须中止。 */
    private fun read(raw: String): List<JsonObject> {
        if (raw.isBlank()) return emptyList()
        return legacySnapshotJson.parseToJsonElement(raw).jsonArray.map { it.jsonObject }
    }

    /** 同一内容只忽略依赖当前视图的引用次数，其他声明必须等价。 */
    private fun manifest(row: JsonObject) {
        val hash = requireNotNull(row.stringValue("hash"))
        val facts = JsonObject(row.filterKeys { it != "referenceCount" })
        val prior = manifests.putIfAbsent(hash, facts)
        require(prior == null || prior == facts) { "Snapshot Blob manifest collision for hash $hash" }
    }

    /** 旧候选保留作撤销证据，但只有当前正文和聊天字段引用的内容才出现在新视图中。 */
    private fun links(entity: RecoveryEntity): List<Link> = buildList {
        val body = entity.fields["fullContentHash"]
        if (entity.key.type == "article" && body is JsonPrimitive && body.isString) {
            add(Link(entity.key, SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND, body.content))
        }
        for (ref in recoveryBlobReferences(entity.fields)) add(Link(entity.key, ref.referenceKind, ref.manifest.hash))
    }

    /** 按 owner、类型和引用种类去重；父删除导致实体消失时自动剔除其全部附件。 */
    private fun reference(row: JsonObject) {
        val type = requireNotNull(row.stringValue("ownerEntityType"))
        val id = requireNotNull(row.stringValue("ownerEntitySyncId"))
        val generation = row.getValue("ownerEntityGeneration").jsonPrimitive.long
        val kind = requireNotNull(row.stringValue("referenceKind"))
        val hash = requireNotNull(row.stringValue("hash"))
        require(row.stringValue("replicationLaneId") == lane.name) { "Snapshot Blob owner belongs to another lane" }
        val owner = members["$type:$id"]?.entity?.key ?: return
        if (owner.generation != generation || Link(owner, kind, hash) !in expected) return
        val identity = listOf(lane.name, type, id, generation.toString(), kind, hash).joinToString("\u0000")
        references[identity] = row
    }
}
