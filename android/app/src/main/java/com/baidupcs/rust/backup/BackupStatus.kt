package com.baidupcs.rust.backup

import com.baidupcs.rust.ui.formatEpochMillis
import com.baidupcs.rust.upload.UploadItem

/**
 * 生成备份状态行内容，供 Miuix Compose 显示。
 *
 * 内容 = 台账总数 + 上次备份时间（跨重启，来自 [BackupRunStore]）+ 进行中 + 两类失败：
 * - **引擎层**（[BackupRunState.failed]）：扫描/远端探测/入队阶段就失败的项，原因来自运行快照；
 * - **上传层**（[UploadRepository.transferTally]）：真正传输失败的可复传项，命中时整行可点进上传列表重试；
 *   相册源已确认消失属于不可复传状态，上传任务直接移除，不计入失败展示。
 *
 * 两层缺一不可：本机 `logcat` 不可用（恒为空），状态行是用户唯一能看到失败的界面。颜色约定：
 * 有 warning 一律红字，让"备份出过问题"在扫一眼时就能看出来。
 */
internal data class BackupStatusContent(
    val text: String,
    val hasWarnings: Boolean,
    val hasFailures: Boolean,
)

internal fun buildBackupStatus(
    backed: Int,
    run: BackupRunState?,
    lastRunAtMillis: Long,
    mediaReady: Boolean,
    tally: Pair<Int, Int>,
    uploadFailureDetails: String = "",
    progress: BackupEngine.BackupProgress = BackupEngine.BackupProgress(),
    uploadItems: List<UploadItem> = emptyList(),
): BackupStatusContent {
    val last = run?.atMillis ?: lastRunAtMillis
    val (activeUploads, failedUploads) = tally
    val batch = progress.uploadPaths.associateWith { path ->
        uploadItems.lastOrNull { it.request.remotePath == path }
    }
    val batchSucceeded = progress.succeededPaths.size
    val batchFailed = progress.failedPaths.size
    val batchActive = batch.values.count { it?.stage?.isActive == true }

    val warnings = ArrayList<String>(3)
    val runIsActive = progress.phase in setOf(
        BackupEngine.BackupPhase.SCANNING,
        BackupEngine.BackupPhase.CHECKING,
        BackupEngine.BackupPhase.QUEUEING,
        BackupEngine.BackupPhase.UPLOADING,
    )
    if (!runIsActive && run != null && run.failed > 0) {
        val detail = run.errors.take(2).joinToString("；")
        warnings += if (run.errors.any { it.startsWith("未能获取云端目录") }) {
            "${run.errors.first { it.startsWith("未能获取云端目录") }}；本轮上传已取消"
        } else if (detail.isEmpty()) {
            "备份未完成，${run.failed} 项失败"
        } else {
            "备份未完成，${run.failed} 项失败：$detail"
        }
    }
    val completedNoNewRun = run != null && run.enqueued == 0 && run.failed == 0
    if (failedUploads > 0 && !completedNoNewRun && progress.phase !in setOf(BackupEngine.BackupPhase.UPLOADING, BackupEngine.BackupPhase.NO_CHANGES)) {
        warnings += "备份未完成（已备份 $backed 个文件，失败 $failedUploads 个文件）：${uploadFailureDetails.ifEmpty { "点此查看并继续" }}"
    }
    if (!mediaReady) warnings += "需要照片和视频完整访问权限；授权后才能开启或继续备份"

    val statusText = buildString {
        append("已备份 $backed 个文件")
        if (last > 0) append(" · 上次备份 ${formatEpochMillis(last)}")
        when (progress.phase) {
            BackupEngine.BackupPhase.SCANNING -> append("\n正在扫描本机照片和视频…")
            BackupEngine.BackupPhase.CHECKING -> append("\n正在核对云端目录…")
            BackupEngine.BackupPhase.QUEUEING -> append("\n准备备份 ${progress.total} 个文件…")
            BackupEngine.BackupPhase.UPLOADING -> {
                val completed = batchSucceeded + batchFailed
                if (completed < progress.total || batchActive > 0) {
                    append("\n备份进度：已备份 $batchSucceeded / ${progress.total} 个文件 · 失败 $batchFailed 个文件")
                    batch.values.firstOrNull { it?.stage?.isActive == true }?.let { append("\n${it.request.filename}") }
                } else {
                    append("\n备份完成，本次新增 $batchSucceeded 个文件，删除 ${run?.deleted ?: progress.deleted} 个文件，失败 $batchFailed 个文件")
                }
            }
            BackupEngine.BackupPhase.NO_CHANGES -> append("\n扫描完成，无新增文件")
            else -> if (run != null) {
                if (run.enqueued == 0 && run.failed == 0) {
                    append("\n扫描完成，无新增文件")
                } else {
                    append("\n新增 ${run.enqueued} 个文件 · 删除 ${run.deleted} 个文件 · 失败 ${run.failed} 项")
                }
            }
        }
        if (activeUploads > 0) append("\n上传队列：进行中 $activeUploads")
        warnings.forEach { append("\n⚠ $it") }
    }
    return BackupStatusContent(
        text = statusText,
        hasWarnings = warnings.isNotEmpty(),
        hasFailures = failedUploads > 0 || batchFailed > 0,
    )
}
