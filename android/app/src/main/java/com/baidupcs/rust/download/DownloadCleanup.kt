package com.baidupcs.rust.download

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File

/**
 * 下载记录**拥有的磁盘工件**的路径解析与即时删除：列表页删除、中转覆盖收尾都复用这一份，避免两处各算各的。
 *
 * 核心引擎（backend `DownloadEngine` 独立下载模式）约定：
 * - 半成品临时文件 = `localPath` + `.downloading`（见 engine.rs `build_download_temp_path`）；
 * - 续传记账文件 = `walDir/{resumeId}.wal` 与 `walDir/{resumeId}.meta`（见 persistence `{wal,metadata}.rs`）；
 *   未开续传时 resumeId/walDir 为空，无这两个文件。
 *
 * **删除=同步、先删文件后删记录**：删除动作当场就把这些文件删了，调用方根据返回的「是否确认消失」才决定是否硬删记录；
 * 删不掉（权限/占用）则保留记录让用户重试（无后台 GC）。
 */
object DownloadCleanup {

    private const val DOWNLOADING_SUFFIX = ".downloading"

    /** 半成品临时文件（下载中/被中断的残料，始终是本 App 拥有、可安全删） */
    fun tempFile(record: DownloadRecord): File = File(record.localPath + DOWNLOADING_SUFFIX)

    /** 成品文件（DONE 直写/私有目录留存时等于 localPath） */
    fun finalFile(record: DownloadRecord): File = File(record.localPath)

    /** 续传记账文件（.wal/.meta）；未开续传则空 */
    fun walFiles(record: DownloadRecord): List<File> {
        if (!record.resumeEnabled || record.resumeId.isEmpty() || record.walDir.isEmpty()) return emptyList()
        val dir = File(record.walDir)
        return listOf(File(dir, "${record.resumeId}.wal"), File(dir, "${record.resumeId}.meta"))
    }

    /** 「本记录拥有、删除时应清理」的内部工件：半成品 + 续传记账（**.wal/.meta 永不涉及用户成品**）。
     * 删除任意阶段记录都先删这些——它们是引擎/我们的中间产物，删掉无副作用。
     */
    fun ownedInternals(record: DownloadRecord): List<File> = listOf(tempFile(record)) + walFiles(record)

    /** 尽力删一组文件（幂等，不存在视作已达成）；返回是否全部确认不存在，供调用方决定是否删记录 */
    fun deleteAll(files: List<File>): Boolean {
        files.forEach { f ->
            if (f.exists()) {
                runCatching { f.delete() }
            }
        }
        return files.none { it.exists() }
    }

    /** SAF 中转成品的文档 URI（未中转/无则 null） */
    fun safUri(record: DownloadRecord): Uri? =
        record.fileUri.takeIf { it.isNotEmpty() }?.let { runCatching { Uri.parse(it) }.getOrNull() }

    /** 查 SAF 文档是否存在（query 能打开且有行即存在） */
    fun documentExists(context: Context, uri: Uri): Boolean =
        runCatching {
            context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
                ?.use { it.moveToFirst() } == true
        }.getOrDefault(false)

    /**
     * 本记录是否有一个「可删的用户成品文件」：私有/直写成品看 File 存在；SAF 中转成品只看有文档 URI。
     * 列表页据此决定是否给「同时删除本地文件」勾选。
     * 注：**不拿 documentExists 做门槛**——某些 DocumentsProvider 对刚 createDocument 的子文档 query 行为不一，
     * 查询失败会漏给勾选（实际文件还在）。只要 DONE 且记到了 fileUri 就给选项；真正删除由 [deleteFinal] 当场执行。 */
    fun hasDeletableFinal(record: DownloadRecord): Boolean =
        finalFile(record).exists() || safUri(record) != null

    /**
     * 即时删成品（File 路径 + SAF 文档两路都试，幂等）；返回成品是否确认已消失。
     * 同步删除：当场删，调用方据返回值决定是否移除记录（删不掉则保留记录供重试）。 */
    fun deleteFinal(context: Context, record: DownloadRecord): Boolean {
        val f = finalFile(record)
        if (f.exists()) runCatching { f.delete() }
        val u = safUri(record)
        if (u != null) runCatching { DocumentsContract.deleteDocument(context.contentResolver, u) }
        val fileGone = !finalFile(record).exists()
        val safGone = u == null || !documentExists(context, u)
        return fileGone && safGone
    }
}
