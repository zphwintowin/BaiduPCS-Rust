package com.baidupcs.rust.backup

import android.content.Context
import androidx.work.Constraints
import androidx.work.NetworkType
import com.baidupcs.rust.data.AppSettings
import com.baidupcs.rust.work.PeriodicWork

/**
 * 备份的调度装配：**只决定"排什么"**，"怎么排"统一走 [PeriodicWork]。
 *
 * 一条周期任务覆盖所有启用配置（[BackupEngine.runOnce] 本就遍历全部），故把各配置的间隔
 * **取最短的非 OFF 档**作为周期；全 OFF / 无启用配置 → 取消周期。网络约束：只要有 `wifiOnly`
 * 配置就用 [NetworkType.UNMETERED]（免计量/WiFi），否则 [NetworkType.CONNECTED]。
 *
 * 与分享订阅同款：全程用 WorkManager，不引前台常驻/自启动保活。实时（ContentObserver）与
 * 开屏补跑不经本类，直接调引擎；本类只兜"进程不在"那段。
 */
object BackupScheduler {

    private const val PERIODIC_NAME = "album_backup_periodic"
    private const val ONCE_NAME = "album_backup_now"

    fun sync(context: Context) {
        val configs = BackupConfigStore(context).enabled()
        val minutes = shortestIntervalMinutes(configs)
        if (minutes == null) {
            PeriodicWork.cancel(context, PERIODIC_NAME)
            return
        }
        PeriodicWork.periodic(
            context = context,
            name = PERIODIC_NAME,
            intervalMinutes = minutes,
            constraints = networkConstraints(configs),
            worker = BackupWorker::class.java,
        )
    }

    /** 页内「立即备份」/ 开屏补跑：一次性任务，允许连点覆盖、不堆叠。 */
    fun checkNow(context: Context) {
        val configs = BackupConfigStore(context).enabled()
        PeriodicWork.once(
            context = context,
            name = ONCE_NAME,
            constraints = networkConstraints(configs),
            worker = BackupWorker::class.java,
        )
    }

    /** 撤掉后台周期任务（无启用配置时的兜底清理，一般由 [sync] 内部完成）。 */
    fun cancelPeriodic(context: Context) = PeriodicWork.cancel(context, PERIODIC_NAME)

    /** 启用配置中最短的周期分钟数；全 OFF（或无配置）返回 null = 不排周期，仅靠实时 + 开屏触发。 */
    private fun shortestIntervalMinutes(configs: List<BackupConfig>): Long? {
        val active = configs.filter { it.interval != AppSettings.INTERVAL_OFF }
        if (active.isEmpty()) return null
        return active.minOf { AppSettings.intervalMinutes(it.interval) }
    }

    private fun networkConstraints(configs: List<BackupConfig>): Constraints {
        val type = if (configs.any { it.wifiOnly }) NetworkType.UNMETERED else NetworkType.CONNECTED
        return Constraints.Builder().setRequiredNetworkType(type).build()
    }
}
