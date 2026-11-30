package com.baidupcs.rust.files

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.LinearLayout
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import java.util.WeakHashMap
import top.yukonga.miuix.kmp.basic.TextButton
import com.baidupcs.rust.ui.PcsMiuixTheme
import com.baidupcs.rust.download.DownloadRepository
import com.baidupcs.rust.ui.BaseActivity
import java.io.File

/**
 * 浏览页的**无状态小工具**：路径推导、命名避让、剪贴板、小按钮工厂。
 *
 * 职责边界：这里只放「给入参就能算出结果」的函数——不持有页面状态、不弹框、不发网络请求、
 * 不读 [FilesActivity] 的字段。凡是需要「当前目录/多选/凭据」这类页内状态的，一律留在
 * `FilesActivity` 里（拆出去就必须把 8 个字段传一遍，反而更难读）。
 *
 * 之所以单独成文件：这些函数在浏览、分享、下载、上传四条链路里被反复调用（`parentOf` 就有 7 处），
 * 混在 2800 行的 god class 里时，每次改动都得先确认「改的是不是同一个语义」。
 */

/** `/a/b` → `/a`；`/a` 与 `/` → `/` */
internal fun parentOf(dir: String): String {
    val cut = dir.trimEnd('/').lastIndexOf('/')
    return if (cut <= 0) "/" else dir.trimEnd('/').substring(0, cut)
}

/** 稳定哈希主键：对远端路径取 MD5 十六进制（仅用于命名续传文件，非安全用途） */
internal fun md5Hex(input: String): String =
    java.security.MessageDigest.getInstance("MD5")
        .digest(input.toByteArray())
        .joinToString("") { "%02x".format(it) }

/**
 * 分享有效期的中文文案。与 `create_share` 的 `period` 取值对齐（0/1/7/30 是核心侧约定的四档），
 * 其余值按「N 天」兜底，免得核心加了新档位这里就崩。
 */
internal fun periodLabel(period: Int) = when (period) {
    0 -> "永久有效"
    1 -> "1 天"
    7 -> "7 天"
    30 -> "30 天"
    else -> "$period 天"
}

/** 生成 4 位随机提取码（小写字母+数字，与 Web 端 generate_random_pwd 同字符集）。 */
internal fun randomPwd(): String {
    val charset = "abcdefghijklmnopqrstuvwxyz0123456789"
    return (1..4).map { charset.random() }.joinToString("")
}

/** 目标文件已存在时自动加 `_n` 后缀，避免把上次下好的同名文件覆盖掉。[occupied] = 已被现存记录占用的 localPath（中转下旧私有副本已删，仅靠 File.exists 看不出来） */
internal fun uniqueFile(dir: File, name: String, occupied: Set<String> = emptySet()): File {
    val base = name.substringBeforeLast('.', name)
    val ext = name.substringAfterLast('.', "")
    var candidate = File(dir, name)
    var n = 1
    while (candidate.exists() || candidate.absolutePath in occupied) {
        val suffix = if (ext.isEmpty()) "_$n" else "_$n.$ext"
        candidate = File(dir, base + suffix)
        n++
    }
    return candidate
}

/** 已被现存活跃记录占用的 localPath 集：加后缀时避开它们，保证新目标不与其他版本同私有名。 */
internal fun occupiedLocalPaths(): Set<String> =
    DownloadRepository.items.value.mapTo(HashSet()) { it.request.localPath }

/**
 * 直链里带着 time/rand/devuid 签名参数（百度侧默认生效数小时），属于临时凭证；
 * 写剪贴板会让它进入系统剪贴板历史，这是“取链不落地”阶段把链接交出去的最轻方式。
 */
internal fun Context.copyToClipboard(label: String, content: String) {
    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, content))
}

/**
 * 页内小按钮（13sp、左右 8dp 间距，可横排塞进 `HorizontalScrollView`）。
 *
 * 复用 `BaseActivity.dp` 而不是自己算密度：本工程的尺寸单位只有 `BaseActivity.dp` 与 `Forms.dp` 两处换算，
 * 多一处手写 `density` 就会出现两套视觉基准。
 */
private val miuixButtonLabels = WeakHashMap<ComposeView, androidx.compose.runtime.MutableState<String>>()

internal fun BaseActivity.pageButton(label: String, onClick: () -> Unit): ComposeView {
    val state = mutableStateOf(label)
    return ComposeView(this).apply {
        miuixButtonLabels[this] = state
        setContent { PcsMiuixTheme { TextButton(text = state.value, onClick = onClick, modifier = Modifier.padding(end = 8.dp)) } }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    }
}

internal fun ComposeView.setPageButtonLabel(value: String) { miuixButtonLabels[this]?.value = value }
