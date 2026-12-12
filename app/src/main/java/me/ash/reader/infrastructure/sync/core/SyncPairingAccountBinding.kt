package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import javax.inject.Singleton
import me.ash.reader.domain.model.account.AccountType
import me.ash.reader.domain.service.AccountService
import me.ash.reader.infrastructure.db.AndroidDatabase

// 保留握手发起时的原空间和设备身份，目标空间由另一端协商。
internal data class PairingOrigin(val binding: SyncLocalSpaceBindingEntity, val deviceId: String, val accountGeneration: Long)

/** 配对始终绑定发起时的本地账户，禁止任取其他账户的 ACTIVE 空间。 */
@Singleton
class SyncPairingAccountBinding @Inject constructor(
    private val database: AndroidDatabase,
    private val accountService: AccountService,
) {
    internal val selection get() = accountService.committedSelection

    /** 进入异步握手前先捕获原账号，IO 调度后再次验证。 */
    internal fun accountId(): Int = accountService.getCurrentAccountId()

    /** 同时固定账号、绑定及安装身份，禁止网络期间切换到另一设备密钥。 */
    internal suspend fun capture(expected: Int): PairingOrigin {
        val generation = selection.value.generation
        val binding = current()
        check(binding.localAccountId == expected) { "PAIRING_ACCOUNT_CHANGED" }
        val device = requireNotNull(database.syncRuntimeDao().findDeviceIdentity()) {
            "Sync Device Identity is not initialized"
        }
        check(generation == selection.value.generation && expected == accountId()) { "PAIRING_ACCOUNT_CHANGED" }
        return PairingOrigin(binding, device.deviceId, generation)
    }

    /** 会话发布和事务提交都需匹配发起时的原始绑定，防止同账户在途换空间。 */
    internal suspend fun requireOrigin(origin: PairingOrigin) {
        check(capture(origin.binding.localAccountId) == origin) { "PAIRING_BINDING_CHANGED" }
    }

    /** 读取当前账户的有效绑定；远端账户和未初始化账户必须明确拒绝配对。 */
    suspend fun current(): SyncLocalSpaceBindingEntity {
        val accountId = accountService.getCurrentAccountId()
        val account = requireNotNull(database.accountDao().queryById(accountId)) {
            "PAIRING_ACCOUNT_MISSING: Current account does not exist"
        }
        // Room 类型转换会创建新对象，账户类型必须比较稳定 ID。
        check(account.type.id == AccountType.Local.id) { "PAIRING_LOCAL_ACCOUNT_REQUIRED" }
        return requireNotNull(database.syncRuntimeDao().findBinding(accountId)) {
            "PAIRING_SPACE_NOT_INITIALIZED: Initialize Sync for the current account first"
        }.also {
            check(it.lifecycleState == SyncSpaceLifecycleState.ACTIVE.name) {
                "PAIRING_SPACE_NOT_ACTIVE: Current account Sync Space is not active"
            }
        }
    }

    /** 空间在本机只属于一份账户资料，不能由 REPLACE 隐式抢占其他账户的绑定。 */
    suspend fun validateTarget(localAccountId: Int, syncSpaceId: String) {
        val existing = database.syncRuntimeDao().findBindingBySpace(syncSpaceId)
        check(existing == null || existing.localAccountId == localAccountId) {
            "PAIRING_SPACE_ALREADY_BOUND: Target Sync Space belongs to another local account"
        }
    }
}
