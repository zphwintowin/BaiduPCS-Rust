package com.baidupcs.rust.share

import android.content.Context
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.workDataOf
import com.baidupcs.rust.data.AppSettings
import com.baidupcs.rust.data.SettingsStore
import com.baidupcs.rust.work.PeriodicWork
import com.baidupcs.rust.work.SessionTicker

/**
 * 分享订阅检查的调度装配：**只决定"排什么"**，"怎么排"统一走 [PeriodicWork]。
 *
 * 间隔四档（[AppSettings.shareCheckInterval]）：
 * - `15m`/`1h`/`6h` → WorkManager 周期任务；
 * - `off` → 撤掉常驻周期任务，仅「启动即查一次」+「App 存活期每 15 分钟应用内定时器」[ShareSessionTimer]。
 *
 * 全程用 WorkManager（需联网约束、指数退避），不引前台常驻/自启动保活。
 */
object ShareSubscriptionScheduler {

    private const val PERIODIC_NAME = "share_update_check"
    private const val ONBOOT_NAME = "share_update_onboot"

    private fun networkConstraints(): Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    /** 依据当前配置同步周期任务：非 OFF 重排（UPDATE 保唯一），OFF 则取消。不改「启动即查」。 */
    fun sync(context: Context) {
        val interval = SettingsStore(context).load().shareCheckInterval
        if (interval == AppSettings.INTERVAL_OFF) {
            PeriodicWork.cancel(context, PERIODIC_NAME)
            return
        }
        PeriodicWork.periodic(
            context = context,
            name = PERIODIC_NAME,
            intervalMinutes = AppSettings.intervalMinutes(interval),
            constraints = networkConstraints(),
            worker = ShareCheckWorker::class.java,
        )
    }

    /** 启动即查一次（MainActivity 拉起，REPLACE 防重复堆叠） */
    fun checkOnBoot(context: Context) {
        enqueueOnce(context, ONBOOT_NAME, subscriptionId = null)
    }

    /** 应用内存活定时器（OFF 模式）每 15 分钟触发的一次检查（复用 Worker，避免另起网络逻辑） */
    fun checkSessionTick(context: Context) {
        enqueueOnce(context, "share_update_session", subscriptionId = null)
    }

    /** 页内「立即检查」：只查一条（[subscriptionId]），REPLACE 允许连点覆盖 */
    fun checkNow(context: Context, subscriptionId: String) {
        enqueueOnce(context, "share_check_$subscriptionId", subscriptionId)
    }

    private fun enqueueOnce(context: Context, name: String, subscriptionId: String?) {
        PeriodicWork.once(
            context = context,
            name = name,
            constraints = networkConstraints(),
            worker = ShareCheckWorker::class.java,
            input = workDataOf(ShareCheckWorker.KEY_SUBSCRIPTION_ID to (subscriptionId ?: "")),
        )
    }
}

/**
 * App 存活期应用内定时器（仅 OFF 模式启用）：进程活着就每 15 分钟触发一次检查，进程被杀即停。
 *
 * 具体计时交给 [com.baidupcs.rust.work.SessionTicker]（自动备份页共用同一套），**不挂 WorkManager
 * 周期任务、不保活**，满足「关闭时只在启动时查一次 + 后台活跃时每 15 分钟查一次」的语义。
 */
object ShareSessionTimer {

    private const val KEY = "share_session"

    /** 按当前间隔配置启停：OFF → 起 15 分钟循环；其余 → 停（交 WorkManager 周期）。 */
    fun restart(context: Context) {
        val app = context.applicationContext
        if (SettingsStore(app).load().shareCheckInterval != AppSettings.INTERVAL_OFF) {
            SessionTicker.stop(KEY)
            return
        }
        SessionTicker.restart(KEY) { ShareSubscriptionScheduler.checkSessionTick(app) }
    }
}
