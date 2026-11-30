package com.baidupcs.rust.log

import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 「导出日志」：把 `filesDir/logs/` 汇总成一个 zip 放到 `cacheDir/logs/`，
 * 再由设置页用 [androidx.core.content.FileProvider] 交给用户挑的应用（邮件/IM/网盘）。
 *
 * 为什么先打 zip 而不是直接选文件：日志是多份文件（轮转 + 崩溃），
 * 逐个分享对用户是折磨；而 zip 也是唯一能带上 `info.txt`（设备与版本）的形态。
 *
 * 导出包里**不含**任何凭证：日志在写入时已被 [Redactor] 脱敏，这个类不再做二次处理，
 * 避免"两套脱敏规则各漏一半"。
 */
object LogExport {

    const val CACHE_SUBDIR = "logs"

    data class Result(val zip: File, val bytes: Long, val files: Int)

    /** @throws Exception 磁盘满/无权限等由调用方 toast */
    fun build(context: Context): Result {
        val sources = Logger.logFiles(context)
        val outDir = File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
        // 只留最近两个导出包，避免 cache 无限增长（cache 也可能没被系统回收）。
        outDir.listFiles()?.filter { it.name.startsWith("baidupcs-logs-") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(1)
            ?.forEach { it.delete() }

        val name = "baidupcs-logs-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.zip"
        val zip = File(outDir, name)
        ZipOutputStream(zip.outputStream().buffered()).use { zos ->
            sources.forEach { file ->
                zos.putNextEntry(ZipEntry(file.name))
                file.inputStream().buffered().use { it.copyTo(zos) }
                zos.closeEntry()
            }
            val entry = ZipEntry("info.txt")
            zos.putNextEntry(entry)
            zos.write(info(context, sources).toByteArray())
            zos.closeEntry()
        }
        return Result(zip, zip.length(), sources.size)
    }

    private fun info(context: Context, sources: List<File>): String = buildString {
        append("BaiduPCS-Rust Android 日志导出\n")
        append("导出时间: ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())).append('\n')
        append("设备/版本: ").append(CrashHandler.describe(context)).append('\n')
        append("语言/时区: ").append(Locale.getDefault()).append(" / ")
        append(java.util.TimeZone.getDefault().id).append('\n')
        append("记录报错信息: ").append(Logger.isErrorsEnabled()).append('\n')
        append("详细运行日志: ").append(Logger.isVerboseEnabled()).append('\n')
        append("日志文件: ").append(sources.size).append(" 个\n")
        sources.forEach { append("  - ").append(it.name).append(" (").append(it.length()).append(" B)\n") }
        append("\n本包内所有日志在写入磁盘前已完成脱敏：\n")
        append("  · 账号凭证/令牌/密码/签名/Cookie 的值替换为 ***\n")
        append("  · 长串密钥替换为 <secret>/<key>，手机号 <phone>，邮箱 ***@域名\n")
        append("  · 设备路径 /data/... 与 /storage/emulated/0 替换为 <app>/<sdcard>\n")
        append("  · 文件名替换为 <file-指纹.扩展名>（同一文件始终是同一指纹），备份目录名替换为 来自：<device>\n")
        append("  · 两个开关只控制「记录多少」，不改变脱敏强度\n")
        append("\nSDK=").append(Build.VERSION.SDK_INT).append('\n')
    }
}
