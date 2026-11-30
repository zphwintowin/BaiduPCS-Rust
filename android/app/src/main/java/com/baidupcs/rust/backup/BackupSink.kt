package com.baidupcs.rust.backup

import android.content.Context
import com.baidupcs.rust.data.BaiduCredentials

/**
 * 备份去向抽象（方向维度的开闭缝）：把"一个 [BackupItem] 具体怎么落到目标"封装成可插拔实现。
 *
 * v1 唯一实现：[UploadSink]（`direction = "upload"`，复用现成 `UploadRepository.submit` →
 * dataSync 前台服务短窗口，不自造前台服务）。将来"下载方向"= 新写一个 [BackupSink] + 在
 * [BackupSinks] 注册，引擎数据流一行不改。
 */
interface BackupSink {
    /** 方向标识，与 [BackupConfig.direction] 对应（"upload" / 将来 "download"）。 */
    val direction: String

    /**
     * 把一项提交到目标。[remotePath] 已由引擎算好（含可选日期子目录 + 文件名），[cred] 为归属账号凭证。
     * 实现应尽量非阻塞（入队即返回，真正传输交各自的前台服务/引擎），失败通过抛出交调用方记日志、
     * 但不阻断其余项。返回是否成功入队（重复/无空间等可返回 false）。
     */
    fun submit(
        context: Context,
        item: BackupItem,
        remotePath: String,
        cred: BaiduCredentials,
        overwrite: Boolean,
    ): Boolean
}
