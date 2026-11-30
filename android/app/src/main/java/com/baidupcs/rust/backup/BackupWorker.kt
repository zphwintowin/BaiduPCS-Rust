package com.baidupcs.rust.backup

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.baidupcs.rust.data.CredentialsStore

/**
 * 备份的 WorkManager 周期 Worker：覆盖"App 被杀/息屏空窗"的漏项。
 *
 * 由 [BackupScheduler] 的周期任务唤醒，直接调 [BackupEngine.runOnce]（内部已遍历全部启用配置）。
 * 页内「立即备份」当前直接调用引擎，不经过本 Worker。本类不含备份业务细节；OS 负责跨重启调度。
 *
 * 全项皆因**无凭证**等前置条件未完成（本轮一项没扫）→ [Result.retry] 让 WorkManager 退避再试；
 * 正常扫过（即便个别失败）记日志后 [Result.success]，不无限重试。
 */
class BackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext
        // 无任何已登录账号 → 本轮无从上传，退避重试（登录后即恢复）
        if (CredentialsStore(app).load() == null) return Result.retry()
        val summary = try {
            BackupEngine.runOnce(app, BackupEngine.TRIGGER_PERIODIC)
        } catch (e: Exception) {
            return Result.retry()
        }
        // 增量扫描没有候选项且没有错误是正常的无变化轮次；只有明确失败才交 WorkManager 退避重试。
        return if (summary.scanned == 0 && summary.failed > 0) Result.retry() else Result.success()
    }
}
