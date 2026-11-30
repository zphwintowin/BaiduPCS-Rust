package com.baidupcs.rust.backup

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.baidupcs.rust.ui.AppNotifications
import com.baidupcs.rust.ui.BackgroundPower

/**
 * 备份额外结果通知：**只在后台触发**（冷启动 / 存活期 / 周期 / 相册变更）且真有产出
 * （新入队或有失败）时弹一条汇总，点击进备份页。
 *
 * 页面内的「立即备份」不发——这条路径已有 toast 和上传进度通知，
 * 再弹一条只是重复打扰。`POST_NOTIFICATIONS` 未授予或用户在系统里关掉了本 App 通知时静默跳过
 * （与 [com.baidupcs.rust.share.ShareUpdateNotifier] 同款；工程刻意用 framework Notification）。
 */
object BackupNotifier {

    private const val NOTIF_ID = 2400

    /** 渠道属性集中在 [AppNotifications]。 */
    fun ensureChannel(context: Context) = AppNotifications.ensureBackupChannel(context)


    /** 一轮结束后调用；不满足条件（页内触发 / 无产出 / 无通知权限）时什么都不做。 */
    fun notifyResult(context: Context, summary: BackupEngine.RunSummary, trigger: String) {
        if (trigger == BackupEngine.TRIGGER_PAGE || trigger == BackupEngine.TRIGGER_MANUAL) return
        if (summary.enqueued <= 0 && summary.failed <= 0) return
        if (!BackgroundPower.canPost(context)) return
        ensureChannel(context)

        val tap = PendingIntent.getActivity(
            context, NOTIF_ID,
            Intent(context, BackupActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = when {
            summary.failed > 0 && summary.enqueued > 0 ->
                "自动备份：${summary.enqueued} 项已上传，${summary.failed} 项失败"
            summary.failed > 0 -> "自动备份有 ${summary.failed} 项失败"
            else -> "自动备份：已上传 ${summary.enqueued} 项"
        }
        val body = summary.errors.firstOrNull() ?: "点击查看详情"

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.app.Notification.Builder(context, AppNotifications.CHANNEL_BACKUP)
        } else {
            @Suppress("DEPRECATION") android.app.Notification.Builder(context)
        }
        builder.setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(tap)

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIF_ID, builder.build())
    }
}
