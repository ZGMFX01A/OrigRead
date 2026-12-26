package me.ash.reader.infrastructure.sync.core

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import me.ash.reader.infrastructure.rss.ReaderCacheHelper
import me.ash.reader.infrastructure.rss.ReaderContentCache

/** 隔离设备通过正式图生成正文操作、签名并安装同一份真实分页快照。 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface ReaderBodyTestGraph {
    fun readerCache(): ReaderCacheHelper
    fun files(): ReaderContentCache
    fun blobs(): SyncBlobStateService
    fun localBlobs(): SyncLocalBlobStore
    fun articleProjection(): SyncArticleBodyProjection
    fun capture(): ReaderOperationBuilder
    fun signing(): SyncOperationSigner
    fun pages(): SyncPagedSnapshotStore
    fun export(): SyncPagedSnapshotExport
    fun installer(): SyncPagedSnapshotInstaller
    fun legacyInstaller(): AndroidSnapshotInstallService
    fun applier(): AndroidSyncBusinessApplier
    fun aliasProjection(): SyncPagedAliasProjection
}
