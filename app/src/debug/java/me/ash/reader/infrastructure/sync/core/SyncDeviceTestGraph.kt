package me.ash.reader.infrastructure.sync.core

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import me.ash.reader.infrastructure.json.JsonRuleRepository
import me.ash.reader.infrastructure.json.JsonSourceHelper

/** 仅调试设备回归使用，与正式应用共用签名、授权和快照执行器，不另建测试同步内核。 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface SyncDeviceTestGraph {
    /** 设备联调在正式协议进度回调内切换 LAN，精确复现同一轮 Cloud 会话。 */
    fun registry(): AndroidSyncEndpointRegistry
    fun operationBuilder(): ReaderOperationBuilder
    fun runtime(): SyncRuntimeCoordinator
    fun sessions(): AndroidSyncSessionCoordinator
    fun allocator(): SyncOutboxAllocator
    fun lanSpaces(): SyncLanSpaceRoutes
    fun signer(): SyncOperationSigner
    fun ledger(): AndroidSyncAuthLedgerService
    fun exporter(): SyncPagedSnapshotExport
    fun promotion(): SyncPagedSnapshotPromotion
    fun pages(): SyncPagedSnapshotStore
    fun keys(): SyncDeviceSigningKeyStore
    fun gc(): SyncStableGcCoordinator
    fun jsonSources(): JsonSourceHelper
    fun jsonRules(): JsonRuleRepository
}
