package com.baidupcs.rust.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * WorkManager 的**唯一装配入口**。
 *
 * 两个调度器（自动备份、分享订阅）原本各写了一遍同一套样板：唯一周期任务用
 * `ExistingPeriodicWorkPolicy.UPDATE`、一次性任务用 `ExistingWorkPolicy.REPLACE`、指数退避、
 * 联网约束。语义完全相同，代码各抄一遍——真正的风险是**退避参数悄悄分叉**
 * （备份 30s/15s、订阅 30s/15s），以及以后想改"任务失败要不要重试"时要改两处。
 *
 * 这里只做"怎么排"，不做"排什么"：间隔、约束、Worker 由调用方决定。
 *
 * 注意：周期任务的**最小间隔是 15 分钟**（WorkManager 硬限制），传更小会被系统抬到 15；
 * 想更快只能靠应用内计时器（见 [SessionTicker]）或前台服务。
 */
object PeriodicWork {

    /** 排（或更新）唯一周期任务。`UPDATE` 语义：已有同名任务时改参数而不重建，避免打断在跑的那一轮。 */
    fun periodic(
        context: Context,
        name: String,
        intervalMinutes: Long,
        constraints: Constraints,
        worker: Class<out ListenableWorker>,
        backoffSeconds: Long = 30,
    ) {
        val request = PeriodicWorkRequest.Builder(worker, intervalMinutes, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, backoffSeconds, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    /** 排一次性任务。`REPLACE` 语义：允许用户连点「立即备份/立即检查」而不堆叠。 */
    fun once(
        context: Context,
        name: String,
        constraints: Constraints,
        worker: Class<out ListenableWorker>,
        backoffSeconds: Long = 15,
        input: Data? = null,
    ) {
        val builder = OneTimeWorkRequest.Builder(worker)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, backoffSeconds, TimeUnit.SECONDS)
        if (input != null) builder.setInputData(input)
        WorkManager.getInstance(context).enqueueUniqueWork(
            name,
            ExistingWorkPolicy.REPLACE,
            builder.build(),
        )
    }

    /** 撤销同名任务（周期或一次性都适用）。 */
    fun cancel(context: Context, name: String) {
        WorkManager.getInstance(context).cancelUniqueWork(name)
    }
}
