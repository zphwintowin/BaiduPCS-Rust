package com.baidupcs.rust.backup

import android.content.Context
import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.upload.UploadRepository
import com.baidupcs.rust.upload.UploadRequest
import java.io.File
import java.security.MessageDigest

/**
 * v1 唯一备份去向：把 [BackupItem] 单向上传到网盘（本地相册 → 云端），**方向 = "upload"**。
 *
 * 硬复用现成上传链，不自造前台服务：组一个 [UploadRequest] 交 [UploadRepository.submit] →
 * [com.baidupcs.rust.upload.UploadService]（已 `FOREGROUND_SERVICE_TYPE_DATA_SYNC`、`activeCount()==0` 自
 * `stopSelf`）——"有活才前台、传完自停"的短窗口天然满足。[BackupItem.contentUri]（MediaStore `content://`）
 * 直接当 `sourceUri` 喂：STAGING 段用通用 `contentResolver.openInputStream` 拷贝，无需 SAF persistable。
 *
 * 引擎 [BackupEngine] 只经 [BackupSink] 抽象用它；将来加"下载方向"= 新写一个 [BackupSink] + 在
 * [BackupSinks] 注册一行，这里与引擎都不动。
 */
object UploadSink : BackupSink {

    override val direction: String = "upload"

    /**
     * 入队上传（返回是否真正入队）。文件名/大小取 [BackupItem]（**不**用 SafCopy.queryNameSize，
     * 那两个字段已由 MediaStore 行给出）；staging 临时件名用 `contentUri` 的 md5（防中文/特殊字符）。
     * 同目标已在队（[UploadRepository.hasActiveFor]）视为重复，返回 false 交引擎跳过、不重复入队。
     */
    override fun submit(
        context: Context,
        item: BackupItem,
        remotePath: String,
        cred: BaiduCredentials,
        overwrite: Boolean,
    ): Boolean {
        val sourceUri = item.contentUri ?: return false
        if (UploadRepository.hasActiveFor(remotePath)) return false
        val stagingDir = context.getExternalFilesDir("Upload") ?: return false
        val stagingPath = File(stagingDir, md5Hex(sourceUri)).absolutePath
        UploadRepository.submit(
            context,
            UploadRequest(
                id = remotePath,
                cred = cred,
                remotePath = remotePath,
                filename = item.displayName,
                sourceUri = sourceUri,
                stagingPath = stagingPath,
                totalSize = item.size,
                overwrite = overwrite,
                backupSourceKey = item.stableKey,
            ),
        )
        return true
    }

    private fun md5Hex(value: String): String =
        MessageDigest.getInstance("MD5").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }
}
