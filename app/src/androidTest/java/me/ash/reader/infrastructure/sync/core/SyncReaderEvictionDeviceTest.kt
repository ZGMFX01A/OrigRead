package me.ash.reader.infrastructure.sync.core

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 用实际 Reader 表验证本机清除只匹配当前绑定、实体类型和代次；归档后业务行已不存在。 */
class SyncReaderEvictionDeviceTest {
    /** 上一页已结案但物理缺件仍存在，按原时间和哈希继续，不得跳过下一条。 */
    @Test fun retryCursorPassesPersistentMissingAndFailedRows(): Unit = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AndroidDatabase::class.java).build()
        try {
            val state = SyncBlobStateService(db)
            val binding = SyncLocalSpaceBindingEntity(1, "one", "ACTIVE", createdAt = 1, updatedAt = 1)
            db.syncRuntimeDao().upsertBinding(binding)
            val first = SyncBlobPayloadCodec.articleFullContentReference("已驱逐").manifest
            val second = SyncBlobPayloadCodec.articleFullContentReference("缺件").manifest
            state.registerManifest(first, SyncBlobAvailabilityState.BLOB_FAILED, 1L)
            state.registerManifest(second, SyncBlobAvailabilityState.BLOB_MISSING, 2L)
            for (manifest in listOf(first, second)) {
                state.addReference("one", SyncBlobReferenceWire(
                    "ARTICLE_STATE", "article", manifest.hash, 1L,
                    SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND, manifest.hash,
                ))
            }
            val dao = db.syncBlobDao()
            dao.requireArticleProjection("one", first.hash)
            assertTrue(dao.pendingArticleBody(1, null))
            assertTrue(dao.pendingArticleBody(1, first.hash))
            assertFalse(dao.pendingArticleBody(1, second.hash))
            assertFalse(dao.pendingArticleBody(2, first.hash))
            db.syncRuntimeDao().upsertBinding(binding.copy(lifecycleState = "PAUSED"))
            assertFalse(dao.pendingArticleBody(1, first.hash))
            db.syncRuntimeDao().upsertBinding(binding)
            val head = state.listRetryableReferencedBlobs("one", 1).single()
            assertTrue(head.manifest.hash == first.hash)
            dao.completeArticleProjection("one", first.hash)
            assertFalse(dao.pendingArticleBody(1, null))
            assertTrue(state.listRetryableReferencedBlobs("one", 1, head).single().manifest.hash == second.hash)
        } finally {
            db.close()
        }
    }

    /** 同本地主键的其他账户、下一代文章以及未绑定账户不能继承旧标记。 */
    @Test fun markersFollowCurrentBindingAndGeneration(): Unit = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AndroidDatabase::class.java).build()
        try {
            val dao = db.syncBlobDao()
            val identities = db.syncIdentityMappingDao()
            val first = SyncIdentityMappingEntity("one", "article", "local", "sync", createdAt = 1, updatedAt = 1)
            identities.insert(first)
            identities.insert(first.copy(syncSpaceId = "two"))
            identities.insert(first.copy(localId = "other", syncId = "other"))
            identities.insert(first.copy(entityType = "feed"))
            dao.evictArticleBody(1, "local", 1L)
            db.syncRuntimeDao().upsertBinding(SyncLocalSpaceBindingEntity(1, "one", "ACTIVE", createdAt = 1, updatedAt = 1))
            db.syncRuntimeDao().upsertBinding(SyncLocalSpaceBindingEntity(2, "two", "ACTIVE", createdAt = 1, updatedAt = 1))
            assertFalse(dao.isArticleBodyEvicted(1, "local"))
            dao.evictArticleBody(1, "local", 2L)
            assertTrue(dao.isArticleBodyEvicted(1, "local"))
            assertFalse(dao.isArticleBodyEvicted(1, "other"))
            assertFalse(dao.isArticleBodyEvicted(2, "local"))
            identities.update(first.copy(generation = 1L))
            assertFalse(dao.isArticleBodyEvicted(1, "local"))
            dao.evictArticleBodies(1, 3L)
            assertTrue(dao.isArticleBodyEvicted(1, "local"))
            assertTrue(dao.isArticleBodyEvicted(1, "other"))
            assertFalse(dao.isArticleBodyEvicted(2, "local"))
            assertFalse(db.syncAliasDao().isLocallyEvicted("one", "feed", "sync", 0L, SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND))
        } finally {
            db.close()
        }
    }

    /** 本机字节变为 READY 后，另一空间仍能独立补齐；单篇失败、解绑或失去引用按自身范围收口。 */
    @Test fun sharedBytesDoNotClearAnotherSpaceProjection(): Unit = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AndroidDatabase::class.java).build()
        try {
            val dao = db.syncBlobDao()
            val state = SyncBlobStateService(db)
            val manifest = SyncBlobPayloadCodec.articleFullContentReference("同一份内容").manifest
            state.registerManifest(manifest, SyncBlobAvailabilityState.BLOB_FAILED)
            for ((account, space) in listOf(1 to "one", 2 to "two")) {
                db.syncRuntimeDao().upsertBinding(SyncLocalSpaceBindingEntity(account, space, "ACTIVE", createdAt = 1, updatedAt = 1))
                state.addReference(space, SyncBlobReferenceWire(
                    "ARTICLE_STATE", "article", "id", 1L, SYNC_ARTICLE_FULL_CONTENT_REFERENCE_KIND, manifest.hash,
                ))
            }
            state.markArticlesProjected("one", manifest, 2L)
            assertTrue(dao.listRetryableReferencedManifests("one", 1).isEmpty())
            assertTrue(dao.hasArticleProjection("two", manifest.hash))
            state.markReadyVerified(manifest.hash, manifest.totalBytes)
            assertTrue(dao.listRetryableReferencedManifests("two", 1).single().availabilityState == "READY")
            state.markArticlesProjected("two", manifest, 3L)
            assertFalse(dao.hasArticleProjection("two", manifest.hash))
            state.recordArticleFailure("two", manifest.hash, IllegalStateException("disk full"))
            state.markReadyVerified(manifest.hash, manifest.totalBytes)
            assertTrue(dao.listRetryableReferencedManifests("two", 1).isNotEmpty())
            assertTrue(dao.listRetryableReferencedManifests("one", 1).isEmpty())
            state.removeReference(dao.listReferencesForBlob("two", manifest.hash).single())
            assertFalse(dao.hasArticleProjection("two", manifest.hash))
            dao.requireArticleProjection("one", manifest.hash)
            val actor = SyncActorAuthority(db.syncRuntimeDao(), AndroidSyncRollbackWitnessStore(context), setOf(db.syncOutboxDao()))
            SyncRuntimeCoordinator(db, actor).detachLocalAccount(1) { Unit }
            assertFalse(dao.hasArticleProjection("one", manifest.hash))
        } finally {
            db.close()
        }
    }
}
