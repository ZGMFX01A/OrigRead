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
        val key = keyFor(space, local)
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
        /** 维护时间属于指定空间，不属于所有账户共享的业务配置。 */
        private const val KEY_PREFIX = "sync-maintenance:"
        /** 补查位置与日常维护时钟独立；空间 ID 作为完整后缀，不按冒号切分。 */
        private const val JOIN_PREFIX = "sync-join-attachments:"
        internal fun joinKey(space: String) = JOIN_PREFIX + space

        /** 保留已有键格式；空间 ID 自身可含冒号，不能按分隔符推算归属。 */
        private fun keyFor(space: String, local: Boolean) = if (local) "${KEY_PREFIX}local:$space" else "$KEY_PREFIX$space"

        /** 未识别的配置键仍按全局业务数据保护，维护键仅受实际所属空间的围栏约束。 */
        internal fun protectedBy(key: String?, space: String): Boolean = when {
            key == null -> true
            key.startsWith(KEY_PREFIX) -> key == keyFor(space, true) || key == keyFor(space, false)
            key.startsWith(JOIN_PREFIX) -> key == joinKey(space)
            else -> true
        }

        /** 原每日机会窗口，LAN 和 Cloud 共用在线键。 */
        private const val MAINTENANCE_INTERVAL_MS = 24L * 60L * 60L * 1000L
    }
}
