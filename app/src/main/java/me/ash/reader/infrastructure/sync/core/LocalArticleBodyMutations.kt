package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** 全文文件、引用及本机驱逐标记按同一投影顺序发布，文件删除不生成远端操作。 */
class LocalArticleBodyMutations @Inject constructor(
    private val database: AndroidDatabase,
    private val store: SyncLocalBlobStore,
    private val eviction: SyncLocalEvictionService,
) {
    @Inject lateinit var identities: LocalMutationIdentities
    @Inject lateinit var blobState: SyncBlobStateService
    @Inject lateinit var journal: LocalMutationJournal
    @Inject lateinit var selection: SyncArticleBodySelection

    /** 暂停和准备阶段只保存本机文件；不能清除写入期间新绑定或换代后的标记。 */
    internal suspend fun <T> local(input: LibrarySyncMutationCapture.ArticleContent, mutate: suspend () -> T): T {
        val space = database.syncRuntimeDao().findBinding(input.accountId)?.syncSpaceId
        val owner = space?.let { database.syncIdentityMappingDao().findByLocalId(it, "article", input.articleId) }
        val result = mutate()
        if (owner != null) clear(owner)
        return result
    }

    /** 先发布已校验的正文文件；业务缓存保存失败则回滚元数据，绝不重放文件写入。 */
    internal suspend fun <T> publish(
        context: SyncWritableActorContext, input: LibrarySyncMutationCapture.ArticleContent, mutate: suspend () -> T,
    ): T {
        val reference = SyncBlobPayloadCodec.articleFullContentReference(input.content)
        store.putUtf8Text(reference, input.content)
        return database.withTransaction {
            val owner = identities.articles(context, setOf(input.articleId)).getValue(input.articleId)
            val hash = reference.manifest.hash
            val published = selection.publishedOwner(owner, hash)
            register(published ?: owner.localKey(), reference)
            if (published == null) {
                val fields = buildJsonObject { put(SYNC_ARTICLE_FULL_CONTENT_FIELD, hash) }
                val change = LocalMutation(owner = owner.localKey(), lane = SyncReplicationLane.ARTICLE_STATE,
                    type = SyncMutationType.FIELD_SET, fields = fields, body = reference)
                journal.append(context, listOf(change))
            }
            val result = mutate()
            clear(owner)
            result
        }
    }

    /** 相同内容仍须恢复缺件以及本机引用；只有该代次当前胜者相同时才省略新的字段操作。 */
    private suspend fun register(owner: ReaderEntityKey, reference: SyncPayloadBlobRefWire) {
        val hash = reference.manifest.hash
        blobState.registerManifest(reference.manifest, SyncBlobAvailabilityState.READY)
        blobState.markReadyVerified(hash, reference.manifest.totalBytes)
        blobState.replaceOwnerReference(syncSpaceId = owner.space, lane = SyncReplicationLane.ARTICLE_STATE.wireName,
            ownerEntityType = owner.type, ownerEntitySyncId = owner.id, ownerEntityGeneration = owner.generation,
            referenceKind = reference.referenceKind, hash = hash)
    }

    /** 仅已发布正文对应的代次可解除本机驱逐。 */
    private suspend fun clear(owner: SyncIdentityMappingEntity) {
        eviction.clearEvicted(owner.syncSpaceId, owner.entityType, owner.syncId,
            owner.generation, SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND)
    }
}
