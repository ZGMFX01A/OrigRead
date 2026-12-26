package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.ash.reader.domain.service.AccountService
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 设置操作固定使用发起时的本机账户、绑定空间和选择代次。 */
internal data class AndroidSyncSettingsScope(
    val localAccountId: Int,
    val syncSpaceId: String?,
    val selectionGeneration: Long,
) {
    /** 同账户切出再切回仍是新的选择，旧操作不得发布或提交。 */
    fun isCurrent(accounts: AccountService): Boolean =
        accounts.committedSelection.value.generation == selectionGeneration &&
            accounts.getCurrentAccountId() == localAccountId

    /** 与持久绑定比较，未绑定时也必须保持原样，不能把初始化误用到新加入的空间。 */
    suspend fun requireBinding(database: AndroidDatabase, accounts: AccountService) {
        val binding = database.syncRuntimeDao().findBinding(localAccountId)
        check(isCurrent(accounts) && binding?.syncSpaceId == syncSpaceId) { "Sync account or binding changed" }
    }
}

/** 设备的授权快照随点击一起传递，同设备跨空间以及撤销后重新配对不可复用旧操作。 */
internal data class SyncSettingsDevice(val scope: AndroidSyncSettingsScope, val device: SyncTrustedDeviceEntity)

/** 信任变更的事务归属：在投影锁内同时复核原绑定、授权记录并处理该空间的 LAN 端点。 */
class SyncSettingsTrust @Inject constructor(
    private val database: AndroidDatabase,
    private val accounts: AccountService,
    private val registry: AndroidSyncEndpointRegistry,
) {
    /** 只有本机 OWNER 可以签发撤销；账本、信任投影与端点在一个事务内提交。 */
    internal suspend fun revoke(target: SyncSettingsDevice, ledger: AndroidSyncAuthLedgerService) {
        database.syncProjectionMutex.withLock {
            // 等锁时允许页面取消；一旦开始写入，必须在释放投影锁前把已提交的授权发布给 LAN。
            withContext(NonCancellable) {
                val space = target.device.syncSpaceId
                database.withTransaction {
                    requireTarget(target, "TRUSTED")
                    ledger.revokeMemberLocked(space, target.device.deviceId)
                    removeEndpoint(target)
                }
                ledger.refreshPeerAuthorizationCache(space)
            }
        }
        // NonCancellable 未切换调度器时不会自动在返回点抛出取消，不再继续已退出页面的刷新。
        currentCoroutineContext().ensureActive()
    }

    /** 遗忘仅移除已撤销的本地投影，不能删除等待过程中刚重新取得授权的设备。 */
    internal suspend fun forget(target: SyncSettingsDevice) {
        database.syncProjectionMutex.withLock {
            database.withTransaction {
                requireTarget(target, "REVOKED")
                database.syncTrustedDeviceDao().delete(target.device.syncSpaceId, target.device.deviceId)
                removeEndpoint(target)
            }
        }
    }

    /** 忽略发现带来的最后在线时间变化，仅比较本次授权所对应的配对身份。 */
    private suspend fun requireTarget(target: SyncSettingsDevice, trust: String) {
        target.scope.requireBinding(database, accounts)
        val device = target.device
        check(device.syncSpaceId == target.scope.syncSpaceId) { "Device belongs to another Sync Space" }
        val current = database.syncTrustedDeviceDao().find(device.syncSpaceId, device.deviceId)
        check(current != null && current.trustState == trust && current.staticPublicKey == device.staticPublicKey &&
            current.authEpoch == device.authEpoch && current.pairedAt == device.pairedAt
        ) { "Trusted device authorization changed" }
    }

    /** 按完整 LAN 键移除原空间端点及游标，提交前再次确认异步期间未切换账户。 */
    private suspend fun removeEndpoint(target: SyncSettingsDevice) {
        val key = SyncLanEndpointKey(target.device.syncSpaceId, target.device.deviceId)
        for (endpoint in registry.list().filter { key.matches(it) }) registry.remove(endpoint.endpointId)
        check(target.scope.isCurrent(accounts)) { "Sync account changed while updating trust" }
    }
}
