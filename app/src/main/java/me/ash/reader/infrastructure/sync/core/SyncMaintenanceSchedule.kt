package me.ash.reader.infrastructure.sync.core

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.db.LocalConfigStateEntity

/** 同一空间的离线、LAN、Cloud 维护互斥；网络与快照阶段不占用数据库事务。 */
@Singleton
class SyncMaintenanceSchedule @Inject constructor(private val database: AndroidDatabase) {
    private val spaces = SyncPeerSessions()

    internal data class Window(val space: String, val now: Long, val local: Boolean = false, val forced: Boolean = false) {
        val key = if (local) "sync-maintenance:local:$space" else "sync-maintenance:$space"
    }

    internal enum class Outcome {
        /** 已完成本次维护，可以记录每日机会。 */
        COMPLETED,
        /** 未取得稳定证明，下一次实际同步仍可检查。 */
        PENDING,
        /** 无所需范围、工作未清空或尚未到期。 */
        SKIPPED,
    }

    /** 仅完成全部必要步骤才提交时间；失败、取消和等待证明均保留机会。 */
    internal suspend fun run(window: Window, work: suspend () -> Outcome): Outcome = spaces.run(window.space) locked@{
        val dao = database.localConfigStateDao()
        val last = dao.read(window.key)?.toLong() ?: 0L
        if (!window.forced && last != 0L && window.now - last < MAINTENANCE_INTERVAL_MS) {
            return@locked Outcome.SKIPPED
        }
        val outcome = work()
        currentCoroutineContext().ensureActive()
        if (outcome == Outcome.COMPLETED && !window.forced) {
            dao.write(LocalConfigStateEntity(window.key, window.now.toString()))
        }
        outcome
    }

    companion object {
        /** 原每日机会窗口，LAN 和 Cloud 共用在线键。 */
        private const val MAINTENANCE_INTERVAL_MS = 24L * 60L * 60L * 1000L
    }
}
