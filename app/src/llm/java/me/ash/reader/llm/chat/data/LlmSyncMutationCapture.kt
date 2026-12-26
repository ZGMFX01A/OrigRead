package me.ash.reader.llm.chat.data

import javax.inject.Inject
import javax.inject.Singleton
import me.ash.reader.domain.service.AccountService
import me.ash.reader.infrastructure.sync.core.SyncActorRollbackDetectedException
import me.ash.reader.infrastructure.sync.core.SyncMutationType
import me.ash.reader.infrastructure.sync.core.SyncRuntimeCoordinator
import me.ash.reader.infrastructure.sync.identity.SyncEntityType

data class LlmSyncMutationDraft(
    val entityType: SyncEntityType,
    val localId: String,
    val mutationType: SyncMutationType,
    val payloadJson: String,
)

/** 只在本地业务入口捕获变更，远端投影直接写 Chat，不能形成回声。 */
@Singleton
class LlmSyncMutationCapture @Inject constructor(
    private val accountService: AccountService,
    private val coordinator: SyncRuntimeCoordinator,
    private val journal: LlmOutboxJournal,
) {
    /** 无同步草稿的业务沿用原始写入路径。 */
    suspend fun <T> capture(drafts: List<LlmSyncMutationDraft>, mutate: suspend () -> T): T {
        if (drafts.isEmpty()) return mutate()
        return captureCurrent({ drafts }, mutate)
    }

    /** 在同一投影屏障内读取旧关系、确定删除集合并写入新集合，避免并发覆盖漏记删除。 */
    internal suspend fun <T> captureCurrent(
        prepare: suspend () -> List<LlmSyncMutationDraft>,
        mutate: suspend () -> T,
    ): T {
        val accountId = accountService.getCurrentAccountId()
        suspend fun attempt(): T = coordinator.withLocalMutation(accountId) { context ->
            if (context == null) mutate() else journal.commit(context, prepare(), mutate)
        }
        return try {
            attempt()
        } catch (error: SyncActorRollbackDetectedException) {
            // 见证领先时原 Dot 不能再分配；换用新 actor 后重新读取当前关系，其他失败原样传播。
            coordinator.rotateActor(accountId, "ai-history-outbox-witness-mismatch")
            attempt()
        }
    }
}
