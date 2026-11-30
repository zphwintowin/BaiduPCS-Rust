package com.baidupcs.rust.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build

/**
 * 全 App 的**通知渠道目录**：渠道 id / 名称 / 重要性 / 描述只在这里定义。
 *
 * 原先四处各建各的（上传服务、下载服务、分享订阅 Worker、备份结果），问题不是重复代码，
 * 而是**渠道属性会漂**：`id` 改一个字，老用户的通知就会变成「新渠道 + 旧渠道残留」；
 * `IMPORTANCE` 改一档，用户在系统里看到的开关分组也跟着变。这些都不该由调用点决定。
 *
 * 关键约束：**渠道 id 一旦发布就不能改**（Android 按 id 记忆用户设置），
 * 下面的常量与既有安装保持一致：`baidupcs_upload` / `baidupcs_download` /
 * `baidupcs_share_update` / `baidupcs_backup`。
 *
 * 为什么用 framework 的 [NotificationChannel] 而非 androidx.core：工程零 androidx 依赖
 * （仅 work-runtime、core-ktx、security-crypto），见 `docs/conventions.md`。
 */
object AppNotifications {

    const val CHANNEL_UPLOAD = "baidupcs_upload"
    const val CHANNEL_DOWNLOAD = "baidupcs_download"
    const val CHANNEL_SHARE_UPDATE = "baidupcs_share_update"
    const val CHANNEL_BACKUP = "baidupcs_backup"

    /** 上传进度（前台服务常驻通知用，低频勿扰、不显示角标） */
    fun ensureUploadChannel(context: Context) = ensureChannel(
        context,
        CHANNEL_UPLOAD,
        name = "上传",
        importance = NotificationManager.IMPORTANCE_LOW,
        description = "网盘文件上传进度",
        showBadge = false,
    )

    /** 下载进度（前台服务常驻通知用） */
    fun ensureDownloadChannel(context: Context) = ensureChannel(
        context,
        CHANNEL_DOWNLOAD,
        name = "下载",
        importance = NotificationManager.IMPORTANCE_LOW,
        description = "网盘文件下载进度",
        showBadge = false,
    )

    /** 分享订阅发现新文件（需要用户注意，故 DEFAULT） */
    fun ensureShareUpdateChannel(context: Context) = ensureChannel(
        context,
        CHANNEL_SHARE_UPDATE,
        name = "分享更新",
        importance = NotificationManager.IMPORTANCE_DEFAULT,
        description = "订阅的分享内容有更新时提醒",
    )

    /** 自动备份一轮结束（只在后台触发且有产出时发） */
    fun ensureBackupChannel(context: Context) = ensureChannel(
        context,
        CHANNEL_BACKUP,
        name = "自动备份结果",
        importance = NotificationManager.IMPORTANCE_LOW,
        description = "相册自动备份在后台完成或有失败时提醒",
        showBadge = false,
    )

    fun manager(context: Context): NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    /** 幂等建渠道：已存在就什么都不做（**不能**用 create 覆盖，否则会重置用户改过的设置）。 */
    fun ensureChannel(
        context: Context,
        id: String,
        name: String,
        importance: Int,
        description: String,
        showBadge: Boolean = true,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = manager(context)
        if (manager.getNotificationChannel(id) != null) return
        manager.createNotificationChannel(
            NotificationChannel(id, name, importance).apply {
                this.description = description
                setShowBadge(showBadge)
            },
        )
    }
}
