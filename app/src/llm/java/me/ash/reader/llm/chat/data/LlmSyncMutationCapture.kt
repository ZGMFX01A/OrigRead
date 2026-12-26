package me.ash.reader.llm.chat.data

import javax.inject.Inject
import javax.inject.Singleton
import me.ash.reader.domain.service.AccountService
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
        // 写者授权已在回调前比对见证；回调中的任何失败都不能重放业务或关系准备逻辑。
        return coordinator.withLocalMutation(accountId) { context ->
            if (context == null) mutate() else journal.commit(context, prepare(), mutate)
        }
    }
}
