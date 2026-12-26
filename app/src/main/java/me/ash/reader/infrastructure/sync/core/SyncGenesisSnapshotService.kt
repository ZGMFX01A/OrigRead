package me.ash.reader.infrastructure.sync.core

import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

data class SyncGenesisCutoverResult(
    val syncSpaceId: String,
    val genesisSessionId: String,
    val genesisBaselineId: String,
    val crossDbCutId: String,
    val snapshotBundleId: String,
    val tailOperationsBuilt: Int,
)

/** 两种传输协商可能先后使用同一空间；必须先按持久格式完成旧会话，再开始请求的格式。 */
@Singleton
class SyncGenesisSnapshotService @Inject constructor(
    private val execution: SyncGenesisExecution,
    private val paged: SyncPagedGenesisBuilder,
    private val legacy: LegacyGenesisBuilder,
) {
    @Inject lateinit var reader: SyncReaderGenesisPreparation

    data class PagedRunOptions(val localAccountId: Int, val syncSpaceId: String? = null,
        val genesisSessionId: String = UUID.randomUUID().toString(), val now: Long = System.currentTimeMillis())

    /** 分页先冻结真实双库切点，再异步复制编码。 */
    suspend fun runPaged(options: PagedRunOptions): SyncGenesisCutoverResult =
        execution.run(plan(options, SyncGenesisExecution.Source.FROZEN)) { source -> plan(options, source) }

    /** 单包和流式格式读取活库，发布完全部分片前不能释放写屏障。 */
    suspend fun run(localAccountId: Int, syncSpaceId: String, now: Long): SyncGenesisCutoverResult {
        val options = PagedRunOptions(localAccountId, syncSpaceId, now = now)
        return execution.run(plan(options, SyncGenesisExecution.Source.LIVE)) { source -> plan(options, source) }
    }

    /** 准备旧库所需的缓存与映射；只有分页才创建、转换冻结副本。 */
    private fun plan(options: PagedRunOptions, source: SyncGenesisExecution.Source): SyncGenesisExecution.Options {
        val account = options.localAccountId
        return SyncGenesisExecution.Options(
            accountId = account, space = options.syncSpaceId, sessionId = options.genesisSessionId, now = options.now,
            source = source,
            prepare = { space ->
                val input = SyncSnapshotArticleContent.Preparation(account, space, options.now)
                reader.prepare(input)
                if (source == SyncGenesisExecution.Source.FROZEN) paged.prepare(input)
            },
            capture = { cut -> paged.capture(SyncPagedGenesisBuilder.Options(account, cut.session, cut.cut)) },
        ) { input ->
            when (source) {
                SyncGenesisExecution.Source.FROZEN -> paged.build(SyncPagedGenesisBuilder.Options(account, input.session, input.cut))
                SyncGenesisExecution.Source.LIVE -> legacy.build(input, options.now)
            }
        }
    }
}
