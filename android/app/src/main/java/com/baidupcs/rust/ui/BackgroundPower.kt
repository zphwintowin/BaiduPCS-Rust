package com.baidupcs.rust.ui

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * 「后台能不能按时跑」涉及的两个系统开关，全 App 只此一份：
 *
 * 1. **电池优化豁免**（Doze / 深度省电白名单）：WorkManager 周期任务、前台服务都受它影响，
 *    未豁免时任务可能被推迟到数小时后——对「自动备份」「分享订阅」这类靠后台兜底的功能是致命延迟。
 * 2. **通知运行时权限**（Android 13+ `POST_NOTIFICATIONS`）：进度/结果通知的唯一出口。
 *    拒绝不阻断业务（服务照样跑），只是用户看不到任何反馈，所以只在**用户动作时**申请。
 *
 * 为什么申请时机是「用户动作时」而不是开屏：见 AndroidManifest 里 `POST_NOTIFICATIONS` 的注释，
 * 与本工程既有策略一致；各 Compose 页面提供 Miuix 入口，系统授权页由本类拉起。
 *
 * API 说明：minSdk 26，故 [PowerManager.isIgnoringBatteryOptimizations] 与
 * [NotificationManager.areNotificationsEnabled]（均 API 23/24 起）无需版本判断。
 */
object BackgroundPower {

    /**
     * 通知权限的 request code：`9xxx` 是**共享组件专用码段**（`1xxx`/`2xxx` 留给各页私有：
     * FilesActivity 2001–2005、SettingsActivity 1001/1002、
     * BackupActivity 2301），避免以后某页同时处理别家权限时回调串号。
     */
    const val REQ_NOTIFICATIONS = 9101

    /** 是否已加入电池优化白名单（Doze 豁免）。 */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /** 通知总开关（用户关掉应用通知时为 false，不只是运行时权限的问题）。 */
    fun areNotificationsEnabled(context: Context): Boolean {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return false
        return nm.areNotificationsEnabled()
    }

    /**
     * 现在能不能真的把通知显示出来：**运行时权限**（API 33+）与**系统通知总开关**都要过。
     *
     * 通知类代码在发之前统一问这一个问题。历史实现有两种写法（只查权限 / 只查总开关），
     * 于是同一台机器上会出现「备份结果能弹、分享更新不弹」这种说不清的现象。
     */
    fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return areNotificationsEnabled(context)
    }

    /**
     * 拉起电池优化授权：**先要本 App 专属的授权弹窗**，失败再退到整机列表页，最后退到省电设置页。
     *
     * 顺序不能反：整机列表页只是一个「所有 App 的名单」，用户得自己在几十个条目里翻，
     * 实测大多数人在那一步就走了；`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 才是
     * 直接问「是否允许本应用在后台运行」的原生弹窗（需 Manifest 已声明该权限，已声明）。
     *
     * 注意：该弹窗**没有 result 回调**，授权完返回页面只能靠 `onResume` 回读
     * [isIgnoringBatteryOptimizations] 刷新状态；调用页面在 `onResume` 回读并更新自己的 Compose 状态。
     *
     * @return true 已拉起系统页面；false 表示该设备三种入口全都没有（调用方自行提示）
     */
    fun requestIgnoreBatteryOptimizations(activity: Activity): Boolean {
        val pkg = activity.packageName
        val candidates = listOf(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$pkg")),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS),
        )
        for (intent in candidates) {
            // resolveActivity 先行判断：部分 ROM 删了设置页，startActivity 会抛 ActivityNotFoundException
            if (activity.packageManager.resolveActivity(intent, 0) == null) continue
            if (runCatching { activity.startActivity(intent) }.isSuccess) return true
        }
        return false
    }

    /**
     * Android 13+ 的通知运行时权限；低版本直接返回（无需申请）。
     *
     * 不要连着手动调两次（例如同时申请媒体权限和通知权限）：Activity 一次只处理一个
     * 权限请求，第二次可能覆盖/丢弃第一次的弹窗。需要串行时，把后一个放到
     * `onRequestPermissionsResult` 的回调里（BackupActivity 就是这么做的）。
     */
    fun ensureNotificationPermission(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            activity.requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQ_NOTIFICATIONS,
            )
        }
    }
}
