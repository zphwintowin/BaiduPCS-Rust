package com.baidupcs.rust.backup

import android.content.Context
import com.baidupcs.rust.data.AppSettings
import com.baidupcs.rust.work.SessionTicker

/**
 * 备份的「App 存活期」补传：只对选了「关闭」周期档的配置生效——每 15 分钟直接跑一次
 * [BackupEngine.runOnce]（进程内，不走 WorkManager），进程被杀即停。
 *
 * 为什么备份也需要它：`MediaStore` 的 `ContentObserver` 只在进程活着时有效，进程被清之后
 * 既没有系统推送通道（无 GMS），也可能长时间等不到周期任务。此时「开屏查一次」是下限，
 * 加一层存活期 tick 让「关掉周期档」不至于等于「完全不管」。
 *
 * 全部配置都选了周期档时不启动：那部分交给 [BackupScheduler] 的 WorkManager 周期，
 * 避免两套节奏重复扫描（台账虽然会去重，但白扫一遍相册表没必要）。
 */
object BackupSessionTimer {

    private const val KEY = "backup_session"

    /** 幂等：配置没变时重复调用只是重启同一个 tick */
    fun restart(context: Context) {
        val app = context.applicationContext
        val hasOffInterval = BackupConfigStore(app).enabled().any { it.interval == AppSettings.INTERVAL_OFF }
        if (!hasOffInterval) {
            SessionTicker.stop(KEY)
            return
        }
        SessionTicker.restart(KEY) { BackupEngine.runOnce(app, BackupEngine.TRIGGER_SESSION) }
    }
}
