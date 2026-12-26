package me.ash.reader.infrastructure.sync.core

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.ConcurrentHashMap

/** capture/merge/install 共用持久空间所有权，嵌套步骤继承当前真实执行器，不另开写入者。 */
@Singleton
class SyncSnapshotSpaceOwner @Inject constructor(@ApplicationContext context: Context) {
    private val database = SyncSnapshotJobsDatabase(context).writableDatabase
    private val current = SyncSnapshotAccess.ownedSpace
    // 本机维护与远端提交走同一条按空间排队的入口，等待时不持有 SQLite 或业务锁。
    private val admissions = SyncPeerSessions()
    private data class Executor(val generation: Long, val job: Job)
    private val executors = ConcurrentHashMap<String, Executor>()
    data class Input(val space: String, val identity: String, val phase: String, val expected: Record? = null)
    data class Record(val space: String, val identity: String, val phase: String, val generation: Long, val state: String)
    data class InstallFence(val accountId: Int, val rootHash: String, val scope: String, val generation: Long)

    /** 重启恢复先读取原 owner 身份，不能先创建新 capture 再尝试覆盖它。 */
    fun current(space: String): Record? = database.rawQuery(
        "SELECT identity,phase,generation,state FROM snapshot_space_owner WHERE space=?", arrayOf(space),
    ).use { cursor ->
        if (cursor.moveToFirst()) Record(space, cursor.getString(0), cursor.getString(1), cursor.getLong(2), cursor.getString(3)) else null
    }

    /** 安装 fence 早于 Reader STARTED journal 写入，崩溃后必须保留可恢复的原根。 */
    fun installFence(space: String): InstallFence? = database.rawQuery(
        "SELECT account,root,scope,generation FROM snapshot_install_fence WHERE space=?", arrayOf(space),
    ).use { cursor ->
        if (cursor.moveToFirst()) InstallFence(cursor.getInt(0), cursor.getString(1), cursor.getString(2), cursor.getLong(3)) else null
    }

    /** 其他账户尚未完成的安装会保护全局配置，不能据此冻结本空间独立的日志传输。 */
    internal fun hasOtherFence(space: String): Boolean = database.rawQuery(
        "SELECT 1 FROM snapshot_install_fence WHERE space<>? LIMIT 1", arrayOf(space),
    ).use { it.moveToFirst() }

    init {
        database.execSQL("UPDATE snapshot_space_owner SET state='PAUSED' WHERE state IN ('RUNNING','CANCELLING')")
    }

    /** 异步调用者返回或取消不能提前释放拥有权；finally 等事务及子工作实际退出。 */
    suspend fun <T> run(input: Input, action: suspend () -> T): T {
        if (current.get() == input.space) return action()
        // 每一代使用独立的协程 Job；上一代迟到的取消不能传递给复用同一会话的下一次安装。
        return admissions.run(input.space) { coroutineScope { execute(input, action) } }
    }

    /** 与已排队的安装共享准入顺序，仅读取发布结果或提交尾部状态，不占用作业代次和安装权限。 */
    internal suspend fun <T> afterPending(space: String, read: suspend () -> T): T =
        if (current.get() == space) read() else admissions.run(space, read)

    /** 真正取得执行权后再检查持久恢复身份，上一代写完终态才会唤醒下一位。 */
    private suspend fun <T> execute(input: Input, action: suspend () -> T): T {
        val generation = claim(input)
        val job = checkNotNull(currentCoroutineContext()[Job]) { "SNAPSHOT_JOB_OWNER_MISSING" }
        executors[input.space] = Executor(generation, job)
        var state = "COMPLETED"
        try {
            val digest = SyncOperationCanonicalizer.sha256Hex(input.identity)
            return SyncSnapshotTrace.owned(SyncSnapshotTrace.Run("$digest:$generation", generation, digest)) {
                withContext(current.asContextElement(input.space)) { SyncSnapshotCancellation.run { action() } }
            }
        } catch (error: CancellationException) {
            // 保留固定输入及断点，下一代执行器只能恢复同一作业。
            state = "PAUSED"
            throw error
        } catch (error: Exception) {
            // 错误不释放持久恢复身份，实际执行器退出以后才登记 FAILED。
            state = if (error.message?.let { it.startsWith("INSUFFICIENT_SPACE:") || it.startsWith("MORE_WORK:") } == true) "PAUSED" else "FAILED"
            throw error
        } finally {
            try {
                withContext(NonCancellable) {
                    database.execSQL("UPDATE snapshot_space_owner SET state=? WHERE space=? AND generation=?",
                        arrayOf(state, input.space, generation))
                }
            } finally { executors.remove(input.space) }
        }
    }

    /** 控制库原子受理，只包含小型 SQL；不持有 Reader/Chat/Page 锁或 JVM monitor。 */
    private fun claim(input: Input): Long {
        database.beginTransaction()
        try {
            val previous = current(input.space)
            check(input.expected == null || input.expected == previous) {
                "SNAPSHOT_JOB_CONFLICT: another installation has superseded the selected recovery"
            }
            check(previous?.state !in setOf("RUNNING", "CANCELLING")) { "SNAPSHOT_JOB_BUSY: Space has a live capture/merge/install executor" }
            check(previous == null || previous.state == "COMPLETED" || previous.identity == input.identity) {
                "SNAPSHOT_JOB_CONFLICT: resume the original fixed input before replacing the Space job"
            }
            if (previous != null && previous.state != "COMPLETED" && previous.phase.startsWith("INSTALL:")) {
                check(previous.phase == input.phase) { "SNAPSHOT_JOB_CONFLICT: original installation source changed" }
            }
            val generation = (previous?.generation ?: 0L) + 1L
            // 同一安装重领后可能在进入 installer 前再次被取消，fence 和 owner 必须同时换代。
            installFence(input.space)?.let { fence ->
                check(input.identity == "install:${fence.rootHash}:${fence.scope}" && previous?.generation == fence.generation) {
                    "SNAPSHOT_JOB_CONFLICT: install fence does not belong to the previous owner"
                }
                database.execSQL("UPDATE snapshot_install_fence SET generation=? WHERE space=?", arrayOf(generation, input.space))
            }
            database.execSQL("INSERT OR REPLACE INTO snapshot_space_owner VALUES(?,?,?,?,'RUNNING')",
                arrayOf(input.space, input.identity, input.phase, generation))
            database.setTransactionSuccessful()
            return generation
        } finally {
            // 所有受理失败都回滚，旧执行器身份不会被覆盖。
            database.endTransaction()
        }
    }

    /** 显式暂停通知真正拥有者；等待者退出与取消请求都不立即释放空间。 */
    fun requestCancel(space: String) {
        val executor = executors[space] ?: return
        // 迟到的请求只能通知自己读到的那一代；暂停后仍须按原业务阶段恢复。
        if (markCancelling(space, executor.generation)) {
            executor.job.cancel(CancellationException("Snapshot paused by user"))
        }
    }

    /** SQL 同时约束代次和运行态，避免取消已退出作业或误伤下一代。 */
    internal fun markCancelling(space: String, generation: Long): Boolean {
        val sql = "UPDATE snapshot_space_owner SET state='CANCELLING' WHERE space=? AND generation=? AND state='RUNNING'"
        return database.compileStatement(sql).use {
            it.bindString(1, space)
            it.bindLong(2, generation)
            it.executeUpdateDelete() == 1
        }
    }

    /** 开始破坏性安装之前持久化围栏，重试只能使用相同 root 与 scope。 */
    suspend fun fence(account: Int, manifest: SyncPagedSnapshotManifest) {
        check(current.get() == manifest.syncSpaceId) { "SNAPSHOT_JOB_OWNER_MISSING" }
        val scope = manifest.lanes.map { it.replicationLaneId }.sorted().joinToString(",")
        val generation = database.rawQuery("SELECT generation FROM snapshot_space_owner WHERE space=? AND state='RUNNING'", arrayOf(manifest.syncSpaceId))
            .use { check(it.moveToFirst()); it.getLong(0) }
        installFence(manifest.syncSpaceId)?.let { previous ->
            check(previous.accountId == account && previous.rootHash == manifest.rootHash && previous.scope == scope) {
                "SNAPSHOT_JOB_CONFLICT: unfinished install fence differs"
            }
        }
        database.execSQL("INSERT OR REPLACE INTO snapshot_install_fence VALUES(?,?,?,?,?)",
            arrayOf(manifest.syncSpaceId, account, manifest.rootHash, scope, generation))
    }

    /** READY、尾部、正文与来源完成回执全部成立以后解除围栏。 */
    fun releaseFence(manifest: SyncPagedSnapshotManifest) {
        database.delete("snapshot_install_fence", "space=? AND root=?", arrayOf(manifest.syncSpaceId, manifest.rootHash))
    }
}
