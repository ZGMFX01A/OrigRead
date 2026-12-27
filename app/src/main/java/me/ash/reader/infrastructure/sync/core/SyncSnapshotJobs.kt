package me.ash.reader.infrastructure.sync.core

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/** 真实执行器持有空间所有权；请求断开不取消作业，取消也必须等 finally 执行完才释放。 */
@Singleton
class SyncSnapshotJobs @Inject constructor(@ApplicationContext context: Context) {
    private val database = SyncSnapshotJobsDatabase(context).writableDatabase
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** 仅 LAN 入站提交持有独立执行代次；主动恢复随当前出站会话停止，不能按旧提交凭据推断。 */
    private data class Owner(val job: Job, val submissionId: String?, val inboundGeneration: Long?)
    private val owners = mutableMapOf<String, Owner>()
    private val admission = ReentrantLock()
    @Inject lateinit var spaceOwners: SyncSnapshotSpaceOwner
    private data class Transition(val space: String, val generation: Long, val state: String,
        val phase: String, val error: String? = null)

    init {
        // 新进程没有旧执行器，保留原输入与断点，将未退出的运行标记为可恢复暂停。
        database.execSQL("UPDATE snapshot_job SET state='PAUSED',phase='PROCESS_RESTARTED' WHERE state IN ('RUNNING','CANCELLING')")
    }

    /** 原子受理同一固定输入，重复 POST 返回同一代次，不启动第二个写入者。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal fun submit(input: SyncSnapshotJobInput, action: suspend () -> Unit): SyncSnapshotJobStatus = admission.withLock {
        val current = matching(input)
        val owner = owners[input.space]
        if (owner != null) {
            check(current != null && current.state in ACTIVE_STATES) { "SNAPSHOT_JOB_BUSY: Space has another executor" }
            return@withLock current.copy(submissionId = owner.submissionId)
        }
        if (current?.state == "COMPLETED") return@withLock current
        val generation = (current?.generation ?: latestGeneration(input.space)) + 1L
        saveRunning(input, generation)
        // 首次调度前被取消也必须进入 runClaimed 的 finally；终态持同一准入锁提交。
        val executor = scope.launch(start = CoroutineStart.ATOMIC) { execute(input, generation, action) }
        owners[input.space] = Owner(executor, input.submissionId, inboundGeneration = generation)
        checkNotNull(matching(input)).copy(submissionId = input.submissionId)
    }

    /** 来源约束来自已经认证的 transport peer，不访问 Reader/Chat 或重型页库。 */
    internal fun status(space: String, peer: String, bundle: String): SyncSnapshotJobStatus = admission.withLock {
        database.rawQuery("SELECT peer,bundle,root,generation,state,phase,error FROM snapshot_job WHERE space=?", arrayOf(space)).use {
            check(it.moveToFirst() && it.getString(0) == peer && it.getString(1) == bundle) { "SNAPSHOT_CONFLICT: job has another transport source" }
            SyncSnapshotJobStatus(it.getString(1), it.getString(2), it.getLong(3), it.getString(4), it.getString(5),
                it.getString(6), owners[space]?.submissionId)
        }
    }

    /** 同端点主动观察时，等待已经受理的同根提交。不能在持有空间锁时等待安装执行器。 */
    internal suspend fun awaitCommit(input: SyncSnapshotJobInput) {
        val active = admission.withLock {
            val owner = owners[input.space] ?: return
            val target = input.manifest
            val ownsTarget = database.rawQuery(
                """SELECT 1 FROM snapshot_job WHERE space=? AND peer=? AND bundle=? AND root=?""",
                arrayOf(input.space, input.peer, target.snapshotBundleId, target.rootHash),
            ).use { it.moveToFirst() }
            if (ownsTarget) owner.job else null
        }
        // join 只同步执行器退出，不把它当作成功回执；调用者仍必须重读正式绑定与每个域的观察。
        active?.join()
    }

    /** 核对与发出取消共用受理锁；旧空请求只有在此空间从未换代时才无歧义。 */
    internal fun cancel(source: SyncPagedSnapshotJournal.Source, expected: SyncSnapshotJobIdentity?): SyncSnapshotJobStatus =
        admission.withLock {
            val current = status(source.space, source.peer, source.bundleId)
            val matches = if (expected == null) current.generation == FIRST_GENERATION && current.submissionId == null
                else current.rootHash == expected.rootHash && current.generation == expected.generation
            check(matches) { "SNAPSHOT_JOB_CONFLICT: cancellation does not identify this executor" }
            if (current.state != "RUNNING") return@withLock current
            cancelRunning(source.space, current.generation)
            status(source.space, source.peer, source.bundleId)
        }

    /** 持锁写入请求后才通知执行器，直到其 finally 退出才允许重领。 */
    private fun cancelRunning(space: String, generation: Long) {
        val owner = checkNotNull(owners[space]) { "SNAPSHOT_JOB_OWNER_MISSING: running job has no executor" }
        update(Transition(space, generation, "CANCELLING", "CANCEL_REQUESTED"))
        owner.job.cancel()
    }

    /** 在受理锁内只通知被动 LAN 作业；锁外等候真实退出，避免阻塞终态提交。 */
    internal fun cancelLanSubmissions(): List<Job> = admission.withLock {
        owners.mapNotNull { (space, owner) ->
            val generation = owner.inboundGeneration ?: return@mapNotNull null
            if (owner.job.isActive) cancelRunning(space, generation)
            owner.job
        }
    }

    /** 记录当前阶段；取消请求不会被阶段更新重新改回 RUNNING。 */
    internal fun phase(space: String, generation: Long, phase: String) {
        database.execSQL("UPDATE snapshot_job SET phase=?,updated_at=? WHERE space=? AND generation=? AND state='RUNNING'",
            arrayOf(phase, System.currentTimeMillis(), space, generation))
    }

    /** 在空间作业已经退出、控制库还来不及写 COMPLETED 时，按原作业识别待收口的接收记录。 */
    internal fun interruptedBundle(space: String): String? = admission.withLock {
        database.rawQuery("SELECT bundle FROM snapshot_job WHERE space=? AND state IN ('PAUSED','FAILED')",
            arrayOf(space)).use { if (it.moveToFirst()) it.getString(0) else null }
    }

    /** 由主动会话恢复被动提交时，沿用原传输身份、流水线、代次管理和取消入口。 */
    internal suspend fun <T> resume(
        input: SyncSnapshotJobInput,
        expected: SyncSnapshotSpaceOwner.Record,
        action: suspend () -> T,
    ): T {
        val executor = checkNotNull(currentCoroutineContext()[Job])
        val generation = admission.withLock {
            val previous = matching(input) ?: return@withLock null
            check(previous.state in setOf("PAUSED", "FAILED") && input.space !in owners) {
                "SNAPSHOT_JOB_CONFLICT: original receive job already resumed or completed"
            }
            val next = previous.generation + 1L
            saveRunning(input, next)
            owners[input.space] = Owner(executor, null, inboundGeneration = null)
            next
        }
        val owner = SyncSnapshotSpaceOwner.Input(space = input.space, identity = expected.identity,
            phase = expected.phase, expected = expected)
        if (generation == null) return spaceOwners.run(owner, action)
        return runClaimed(input.space, generation) { spaceOwners.run(owner, action) }
    }

    /** 后台提交向状态轮询方报告错误；主动恢复则将同一个错误交还会话。 */
    private suspend fun execute(input: SyncSnapshotJobInput, generation: Long, action: suspend () -> Unit) {
        try {
            runClaimed(input.space, generation) {
                spaceOwners.run(SyncSnapshotSpaceOwner.Input(input.space,
                    "install:${input.manifest.rootHash}:${lanes(input)}", "VERIFY_AND_INSTALL")) { action() }
            }
        } catch (cancelled: CancellationException) {
            // 暂停已持久化，继续传播结构化取消。
            throw cancelled
        } catch (error: Exception) {
            // 异步请求已返回受理状态，完整错误还保留在独立作业库。
            Log.e(TAG, "Snapshot job ${input.space}/$generation failed", error)
        }
    }

    /** 两种执行器都必须等安装、接收回执与空间 owner 真正退出后才能写终态。 */
    private suspend fun <T> runClaimed(space: String, generation: Long, action: suspend () -> T): T {
        var state = "COMPLETED"
        var failure: String? = null
        try {
            currentCoroutineContext().ensureActive()
            return action()
        } catch (error: Exception) {
            // 暂停、预算不足可重入，其他失败保留堆栈，均不可冒充完成。
            state = if (error is CancellationException ||
                error.message?.let { it.startsWith("INSUFFICIENT_SPACE:") || it.startsWith("MORE_WORK:") } == true) "PAUSED" else "FAILED"
            failure = error.stackTraceToString()
            throw error
        } finally {
            withContext(NonCancellable) {
                admission.withLock {
                    update(Transition(space, generation, state, "EXECUTOR_EXITED", failure))
                    owners.remove(space)
                }
            }
        }
    }

    /** 当前作业必须同时绑定 root、lane scope 和流水线版本。 */
    private fun matching(input: SyncSnapshotJobInput): SyncSnapshotJobStatus? {
        val manifest = input.manifest
        return database.rawQuery("SELECT peer,bundle,root,scope,pipeline,generation,state,phase,error FROM snapshot_job WHERE space=?", arrayOf(input.space)).use {
            if (!it.moveToFirst()) return@use null
            val same = it.getString(0) == input.peer && it.getString(1) == manifest.snapshotBundleId &&
                it.getString(2) == manifest.rootHash && it.getString(3) == lanes(input) && it.getInt(4) == PIPELINE_VERSION
            check(same || it.getString(6) == "COMPLETED") { "SNAPSHOT_JOB_CONFLICT: resume requires original root and scope" }
            if (!same) null else SyncSnapshotJobStatus(it.getString(1), it.getString(2), it.getLong(5), it.getString(6), it.getString(7), it.getString(8))
        }
    }

    /** 保存受理身份和代次，主键提供持久化的单空间作业所有权。 */
    private fun saveRunning(input: SyncSnapshotJobInput, generation: Long) {
        database.execSQL("INSERT OR REPLACE INTO snapshot_job VALUES(?,?,?,?,?,?,?,'RUNNING','ACCEPTED',NULL,?)",
            arrayOf(input.space, input.peer, input.manifest.snapshotBundleId, input.manifest.rootHash,
                lanes(input), PIPELINE_VERSION, generation, System.currentTimeMillis()))
    }

    /** 仅当前代次可以更新状态，旧完成回调不能释放后继作业。 */
    private fun update(value: Transition) {
        database.execSQL("UPDATE snapshot_job SET state=?,phase=?,error=?,updated_at=? WHERE space=? AND generation=?",
            arrayOf(value.state, value.phase, value.error, System.currentTimeMillis(), value.space, value.generation))
    }

    private fun latestGeneration(space: String): Long = database.rawQuery("SELECT generation FROM snapshot_job WHERE space=?", arrayOf(space)).use {
        if (it.moveToFirst()) it.getLong(0) else 0L
    }

    private fun lanes(input: SyncSnapshotJobInput): String = input.manifest.lanes.map { it.replicationLaneId }.sorted().joinToString(",")

    companion object {
        /** 空间代次持久单调递增，只有首代不可能收到更早的空取消请求。 */
        private const val FIRST_GENERATION = 1L
        /** 原始输入、派生来源池和恢复状态的处理版本。 */
        internal const val PIPELINE_VERSION = 2
        /** 活动状态只在真正执行器退出后解除。 */
        private val ACTIVE_STATES = setOf("RUNNING", "CANCELLING")
        /** 后台错误的诊断标签。 */
        private const val TAG = "SyncSnapshotJobs"
    }
}
