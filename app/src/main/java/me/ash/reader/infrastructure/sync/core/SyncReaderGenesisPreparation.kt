package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import me.ash.reader.infrastructure.sync.identity.LibraryGenesisIdentityBackfill

/** 两种格式均在写屏障外完成旧库身份和正文缓存迁移，切点内只读取已登记的真实引用。 */
class SyncReaderGenesisPreparation @Inject constructor(
    private val repair: SyncFeedIconRepair,
    private val backfill: LibraryGenesisIdentityBackfill,
    private val content: SyncSnapshotArticleContent,
) {
    /** 缺映射和冲突不能靠省略整条业务行掩盖。 */
    suspend fun prepare(input: SyncSnapshotArticleContent.Preparation) {
        repair.repair(input.space)
        val report = backfill.backfill(input.space, input.accountId, input.now)
        check(report.conflicts.isEmpty()) {
            "Genesis identity conflicts must be resolved before Snapshot: ${report.conflicts.take(CONFLICT_EXAMPLES)}"
        }
        content.prepare(input)
    }

    private companion object {
        /** 错误消息只展示少量冲突，完整列表由身份回填保留。 */
        const val CONFLICT_EXAMPLES = 3
    }
}
