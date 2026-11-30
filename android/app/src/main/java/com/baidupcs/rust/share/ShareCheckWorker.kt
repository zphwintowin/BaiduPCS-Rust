package com.baidupcs.rust.share

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.data.ShareSubscriptionStore
import com.baidupcs.rust.log.Logger
import com.baidupcs.rust.ui.AppNotifications
import com.baidupcs.rust.ui.BackgroundPower

/**
 * 分享订阅后台检查 Worker（§模块 A）。由 WorkManager 周期唤醒，或页内「立即检查」/「启动即查」以一次性任务拉起。
 *
 * 逐条订阅复用 [ShareUpdateChecker.checkAndPersist]（内部走已验收分享枚举 FFI），
 * 有新增就本机弹一条通知；**不自动转存/下载**（与后端 §8 的落地编排不同，这里只做「查收 + 提醒」）。
 * 全程不依赖服务器、不做常驻保活。
 */
class ShareCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val store = ShareSubscriptionStore(applicationContext)
        val cred = CredentialsStore(applicationContext).load() ?: return Result.retry()

        // Input 指定单条（页内「立即检查」）；未指定则遍历未失效订阅，但**只按序号（列表顺序，最新在前）检查前 20 个**
        // 初次同步/合并可突破 20（全量拉回），但周期自动检查仅覆盖最新 20 条，限制本轮网络/耗时面。
        val targetId = inputData.getString(KEY_SUBSCRIPTION_ID)
        val subs = if (targetId != null) {
            listOfNotNull(store.find(targetId))
        } else {
            store.all().filterNot { it.invalid }.take(MAX_CHECKED_SUBSCRIPTIONS)
        }
        if (subs.isEmpty()) return Result.success()

        ShareUpdateNotifier.ensureChannel(applicationContext)

        var checked = 0
        var transientFail = 0
        val startedAt = System.currentTimeMillis()
        for (sub in subs) {
            val r = try {
                ShareUpdateChecker.checkAndPersist(cred, sub, store)
            } catch (e: Exception) {
                transientFail++
                // 逐条留痕：只记订阅序号与异常，不记分享链接（链接本身含 shareid，属可关联信息）
                Logger.w(TAG, "订阅检查抛异常（${sub.id.take(8)}…）：${e.message?.take(120)}")
                continue
            }
            checked++
            if (r is ShareUpdateChecker.CheckResult.New) {
                Logger.i(TAG, "订阅有更新：${sub.name.take(40)}，新增 ${r.count} 个文件")
                ShareUpdateNotifier.notifyNew(applicationContext, sub.name, r.count, r.sampleNames)
            }
        }
        if (checked > 0 || transientFail > 0) {
            Logger.i(
                TAG,
                "本轮检查完成：共 ${subs.size} 条，成功 $checked，瞬时失败 $transientFail，耗时 ${System.currentTimeMillis() - startedAt}ms",
            )
        }
        // 全部因瞬时错误未检查成功 → 让 WorkManager 退避重试；只要有一条查过就算本轮完成
        return if (checked == 0 && transientFail > 0) Result.retry() else Result.success()
    }

    companion object {
        /** 日志 TAG：与 WorkManager 的 worker 名区分开，方便 grep */
        private const val TAG = "ShareCheckWorker"

        /** Input：只检查这一条订阅（页内「立即检查」用） */
        const val KEY_SUBSCRIPTION_ID = "subscription_id"

        /** 周期批量检查上限：仅检查最新 [MAX_CHECKED_SUBSCRIPTIONS] 条未失效订阅 */
        const val MAX_CHECKED_SUBSCRIPTIONS = 20
    }
}

/**
 * 分享更新通知：渠道见 [AppNotifications]（与下载/上传渠道并列），有新增时逐条弹通知。
 *
 * 用 framework [android.app.Notification] + [NotificationManager]（工程刻意不引 androidx.core 的通知封装，
 * 见 memory「通知须用 framework Notification.Builder」）。`POST_NOTIFICATIONS` 未授予时静默跳过（仍已更新基线）。
 */
object ShareUpdateNotifier {

    private const val NOTIF_BASE_ID = 2000

    /** 渠道属性集中在 [AppNotifications]，调用方不必知道渠道 id。 */
    fun ensureChannel(context: Context) = AppNotifications.ensureShareUpdateChannel(context)


    /** 有新增时弹通知：标题「{name}」有 N 个新文件，点击进订阅页 */
    fun notifyNew(context: Context, name: String, count: Int, sampleNames: List<String>) {
        if (!BackgroundPower.canPost(context)) return

        val tap = PendingIntent.getActivity(
            context, NOTIF_BASE_ID,
            Intent(context, ShareSubscriptionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = "「${name.ifBlank { "订阅分享" }}」有 $count 个新文件"
        val body = if (sampleNames.isNotEmpty()) sampleNames.take(3).joinToString("、") else "点击查看订阅"

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.app.Notification.Builder(context, AppNotifications.CHANNEL_SHARE_UPDATE)
        } else {
            @Suppress("DEPRECATION") android.app.Notification.Builder(context)
        }
        builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(tap)

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIF_BASE_ID, builder.build())
    }
}
