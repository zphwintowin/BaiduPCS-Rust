package com.baidupcs.rust.ui

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 展示层格式化工具。
 *
 * 之所以单独收一处：`human()` 原先在 [com.baidupcs.rust.MainActivity] 与
 * [com.baidupcs.rust.files.FilesActivity] 各有一份（只差 0 的写法），时间格式化也各写各的。
 * 这些函数只服务 UI 文案，不参与任何计算或比较。
 */

/** 字节数人性化显示：`9.3TB` / `512MB`；非正数一律按 `0 B` */
fun humanSize(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
    // 三位以上不再保留小数，避免「1023.9GB」这种比 1TB 还长的文案
    return String.format(Locale.US, if (v >= 100) "%.0f%s" else "%.1f%s", v, units[i])
}

/** unix 秒 → `yyyy-MM-dd HH:mm`；非正数（接口未返回时间）显示「时间未知」 */
fun formatEpochSec(secs: Long): String =
    if (secs <= 0) "时间未知"
    else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(secs * 1000))

/** unix 毫秒 → `yyyy-MM-dd HH:mm:ss`；本地落库的时间戳（凭证 savedAt 等）用 */
fun formatEpochMillis(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))
