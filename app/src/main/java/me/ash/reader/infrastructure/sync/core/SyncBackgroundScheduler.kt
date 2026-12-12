package me.ash.reader.infrastructure.sync.core

import android.content.Context
import androidx.hilt.work.HiltWorker
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.NetworkType
import java.util.concurrent.TimeUnit

/** R13 background policy: opportunity based, resumable and never a permanent foreground socket. */
object SyncBackgroundScheduler {
    private const val IMMEDIATE_WORK = "origread-sync-immediate"
    private const val COMPENSATION_WORK = "origread-sync-compensation"

    fun enqueueImmediate(context: Context) {
        val request =
            OneTimeWorkRequestBuilder<SyncOpportunityWorker>()
                .setConstraints(networkConstraints())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
        WorkManager.getInstance(context).enqueueUniqueWork(IMMEDIATE_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    fun scheduleCompensation(context: Context, intervalHours: Long = 6L) {
        val request =
            PeriodicWorkRequestBuilder<SyncOpportunityWorker>(intervalHours.coerceAtLeast(1L), TimeUnit.HOURS)
                .setConstraints(networkConstraints())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            COMPENSATION_WORK,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    private fun networkConstraints(): Constraints =
        Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
}

/** 冷启动直接注入执行器，进程尚未初始化时不能把缺失的执行器当作成功。 */
@HiltWorker
class SyncOpportunityWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParameters: WorkerParameters,
    private val registry: AndroidSyncEndpointRegistry,
) : CoroutineWorker(context, workerParameters) {
    /** 批次未耗尽时续跑；明确失败保留端点历史，交给下次网络机会，不吞掉取消。 */
    override suspend fun doWork(): Result {
        val summary = registry.syncAll()
        return when {
            !summary.completed -> Result.failure()
            summary.moreWork -> Result.retry()
            else -> Result.success()
        }
    }
}
