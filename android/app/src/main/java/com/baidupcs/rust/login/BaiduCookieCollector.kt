package com.baidupcs.rust.login

import android.webkit.CookieManager
import com.baidupcs.rust.data.BaiduCredentials

/**
 * 从 WebView 的 CookieManager 抓取百度登录凭证。
 *
 * 设计对齐 backend/src/auth/cookie_login.rs：
 * - 导出格式为 "k=v; k=v"，与 parse_cookie_string 的 "; " 分支兼容；
 * - BDUSS 为主凭证，缺失即视为未登录；
 * - STOKEN 可能因 passport/pan 多域重复出现两份，以 pan 域为准强制唯一
 *   （对应 v2.1.6 修复的 errno=-6 场景）。
 *
 * 注意：CookieManager.getCookie() 能读到 HttpOnly Cookie（如 BDUSS），
 * 这是原生方案相对 JS 注入 document.cookie 的关键优势。
 */
object BaiduCookieCollector {

    /** 探测用 URL：pan 域请求会携带 .baidu.com 全域 Cookie */
    private const val PAN_URL = "https://pan.baidu.com/"
    private const val PASSPORT_URL = "https://passport.baidu.com/"

    /** 输出排序：已知重要 Cookie 在前，便于阅读与日志脱敏 */
    private val KNOWN_ORDER = listOf(
        "BDUSS", "PTOKEN", "STOKEN", "BAIDUID", "PASSID", "PANPSC", "csrfToken", "SBOXTKN",
    )

    /** 登录成功后等待附属 Cookie 时轮询用：返回当前抓到的全部 Cookie 名（不含值） */
    fun cookieNames(cookieManager: CookieManager): Set<String> = merged(cookieManager).keys

    /**
     * 汇总抓取：先取 passport 域，再取 pan 域覆盖同名项，
     * 保证多域双 STOKEN 时以 pan 侧（实际可用）为准。
     * BDUSS 缺失返回 null（未登录）。
     */
    fun collect(cookieManager: CookieManager, userAgent: String): BaiduCredentials? {
        val merged = merged(cookieManager)

        val bduss = merged["BDUSS"]?.takeIf { it.isNotEmpty() } ?: return null
        val raw = buildRawCookie(merged)

        return BaiduCredentials(
            bduss = bduss,
            ptoken = merged["PTOKEN"],
            stoken = merged["STOKEN"],
            baiduid = merged["BAIDUID"],
            passid = merged["PASSID"],
            panpsc = merged["PANPSC"],
            csrfToken = merged["csrfToken"] ?: merged["csrftoken"],
            rawCookie = raw,
            userAgent = userAgent,
            savedAt = System.currentTimeMillis(),
        )
    }

    /** 两个探测域的 Cookie 合并（passport 先、pan 覆盖） */
    private fun merged(cookieManager: CookieManager): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        parse(cookieManager.getCookie(PASSPORT_URL))?.let { merged.putAll(it) }
        parse(cookieManager.getCookie(PAN_URL))?.let { merged.putAll(it) }
        return merged
    }

    /** 解析 "k1=v1; k2=v2" 形式 Cookie 串；值可含 '='，按第一个 '=' 切分 */
    private fun parse(raw: String?): Map<String, String>? {
        if (raw.isNullOrBlank()) return null
        val map = LinkedHashMap<String, String>()
        raw.split(";").forEach { piece ->
            val item = piece.trim()
            if (item.isEmpty()) return@forEach
            val idx = item.indexOf('=')
            if (idx <= 0) return@forEach
            val name = item.substring(0, idx).trim()
            val value = item.substring(idx + 1).trim()
            if (value.isNotEmpty()) map[name] = value
        }
        return map.ifEmpty { null }
    }

    /** 已知 Cookie 排前，其余追加，拼回 "k=v; k=v" */
    private fun buildRawCookie(map: Map<String, String>): String {
        val ordered = LinkedHashMap<String, String>()
        KNOWN_ORDER.forEach { key -> map[key]?.let { ordered[key] = it } }
        // 大小写变体（csrftoken/CSRFTOKEN 等）保留原始名
        map.forEach { (k, v) -> if (!ordered.containsKey(k)) ordered[k] = v }
        return ordered.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }
}
