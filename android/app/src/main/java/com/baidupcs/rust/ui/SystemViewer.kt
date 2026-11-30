package com.baidupcs.rust.ui

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale

/**
 * 用**系统查看器**打开一个 App 私有文件（图片 / PDF / 文本 / 音视频……）。
 *
 * 为什么必须走 [FileProvider]（而不是 `file://` 或直接给路径）：
 * - targetSdk 24+ 起向外传 `file://` URI 会抛 `FileUriExposedException`；
 * - 私有目录（含 `cacheDir`）对别的 App 本不可读，只能由本 App 的 ContentProvider 代发一个
 *   **临时可读**的 `content://` URI（`FLAG_GRANT_READ_URI_PERMISSION` + ClipData 一并授权，
 *   部分 ROM 的查看器只认 ClipData 里的授权），查看器用完即失效，无需自行回收。
 *
 * 授权范围由 `res/xml/preview_paths.xml` 限定为 `cacheDir/preview/`（见 AndroidManifest 的 provider 声明）：
 * FileProvider 只肯为该目录下的文件发 URI，别的私有文件一律不发，避免误开成任意文件读取通道。
 */
object SystemViewer {

    /** 与 AndroidManifest 里 `${applicationId}.fileprovider` 保持一致 */
    private const val AUTHORITY_SUFFIX = ".fileprovider"

    /**
     * 尝试用系统查看器打开 [file]。
     *
     * @param displayName 展示名（决定 MIME 类型；缓存里落地的是原名，故两者通常相同）
     * @return true 表示已拉起某个查看器；false 表示没有可处理的应用 / URI 不被授权范围覆盖（调用方只报错，不自行解码）
     */
    fun open(context: Context, file: File, displayName: String): Boolean {
        if (!file.exists() || file.length() <= 0) return false
        val uri: Uri = runCatching {
            FileProvider.getUriForFile(context, context.packageName + AUTHORITY_SUFFIX, file)
        }.getOrNull() ?: return false

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeOf(displayName))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            // ClipData 携带同一份 URI：部分查看器/ROM 在解析时只从 ClipData 取临时授权
            clipData = ClipData.newRawUri(displayName, uri)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            // ActivityNotFoundException（无查看器）/SecurityException（授权未被接受）都按「打不开」回报
            false
        }
    }

    /** 扩展名 → MIME：常见类型走内置表，其余问系统 [MimeTypeMap]，都查不到才退通配 MIME（任意类型） */
    fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isEmpty()) return "*/*"
        KNOWN_MIME[ext]?.let { return it }
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    }

    /**
     * 内置兜底表：只补 [MimeTypeMap] 在部分 ROM 上缺失/写错的类型
     * （实测安卓对 `md`/`json`/`log`/`ass` 这类文本扩展名常返回 null，退化成通配 MIME 后系统挑不到文本查看器）。
     */
    private val KNOWN_MIME = mapOf(
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "png" to "image/png",
        "gif" to "image/gif",
        "bmp" to "image/bmp",
        "webp" to "image/webp",
        "heic" to "image/heic",
        "pdf" to "application/pdf",
        "txt" to "text/plain",
        "log" to "text/plain",
        "md" to "text/plain",
        "json" to "application/json",
        "csv" to "text/csv",
        "xml" to "text/xml",
        "html" to "text/html",
        "htm" to "text/html",
        "ini" to "text/plain",
        "conf" to "text/plain",
        "yaml" to "text/plain",
        "yml" to "text/plain",
        "srt" to "text/plain",
        "ass" to "text/plain",
        "lrc" to "text/plain",
        "mp4" to "video/mp4",
        "mkv" to "video/x-matroska",
        "mp3" to "audio/mpeg",
        "flac" to "audio/flac",
        "wav" to "audio/wav",
        "apk" to "application/vnd.android.package-archive",
    )
}
