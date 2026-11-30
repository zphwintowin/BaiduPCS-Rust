package com.baidupcs.rust.data

import org.json.JSONObject

/**
 * 百度账号凭证 + 登录环境数据。
 *
 * 由 WebView 登录成功后从 CookieManager 抓取生成（见 login.BaiduCookieCollector），
 * 后续 Rust 核心（UniFFI）与网络层直接消费 bduss/stoken 等字段，
 * 字段语义对齐 backend/src/auth/types.rs 的 UserAuth。
 */
data class BaiduCredentials(
    /** 账号数字 uid（核心 `verify_login` 返回的 uid）；0 = 尚未拿到。多账号下作为任务归属键（非敏感）。 */
    val uid: Long = 0,
    /**
     * 账号显示名（`verify_login` 返回的 username / 扫码成功回调带回）。仅用于账号列表展示，
     * 登录时一次性补齐；旧凭证缺省 null → 列表临时显示脱敏 BDUSS，一经校验即回填。
     */
    val username: String? = null,
    /** 长期主凭证，必有 */
    val bduss: String,
    /** 预热必需，缺失时 Rust 核心预热链路会告警 */
    val ptoken: String?,
    /** 部分账号 REST 需 BDUSS+STOKEN 双凭证（errno=-6），可能缺失由预热补齐 */
    val stoken: String?,
    val baiduid: String?,
    /** 账号 uk，登录后若抓取到则存下 */
    val passid: String?,
    /** 网页端 CSRF 相关，预热产物，可空 */
    val panpsc: String?,
    val csrfToken: String?,
    /** 完整 Cookie 串（"k=v; k=v" 格式，与 backend parse_cookie_string 兼容） */
    val rawCookie: String,
    /** 登录时 WebView 的 UA，作为环境数据一并保存 */
    val userAgent: String,
    /**
     * 会员等级：0=普通 1=会员 2=超级会员。上传引擎据此定分片尺寸（`VipType::from_u32`）。
     *
     * 核心 `verify_login` 返回的 [com.baidupcs.rust.core.AccountInfo] 带此值；旧版本存的凭证没有 → 缺省 0（Normal，安全兜底），
     * 一经 [com.baidupcs.rust.core.CoreBridge.ensureUid] 触发一次校验即补齐。
     */
    val vipType: Int = 0,
    /** 保存时间（毫秒时间戳） */
    val savedAt: Long,
) {
    fun toJson(): String = JSONObject().apply {
        put("uid", uid)
        put("username", username ?: "")
        put("bduss", bduss)
        put("ptoken", ptoken ?: "")
        put("stoken", stoken ?: "")
        put("baiduid", baiduid ?: "")
        put("passid", passid ?: "")
        put("panpsc", panpsc ?: "")
        put("csrfToken", csrfToken ?: "")
        put("rawCookie", rawCookie)
        put("userAgent", userAgent)
        put("vipType", vipType)
        put("savedAt", savedAt)
    }.toString()

    companion object {
        fun fromJson(json: String): BaiduCredentials? {
            return try {
                val o = JSONObject(json)
                val bduss = o.optString("bduss")
                if (bduss.isEmpty()) {
                    null
                } else {
                    BaiduCredentials(
                        // 旧版本存的凭证里没有 uid，optLong 缺省回 0（首次取链时自动补齐）
                        uid = o.optLong("uid"),
                        username = o.optString("username").takeIf { it.isNotEmpty() },
                        bduss = bduss,
                        ptoken = o.optString("ptoken").takeIf { it.isNotEmpty() },
                        stoken = o.optString("stoken").takeIf { it.isNotEmpty() },
                        baiduid = o.optString("baiduid").takeIf { it.isNotEmpty() },
                        passid = o.optString("passid").takeIf { it.isNotEmpty() },
                        panpsc = o.optString("panpsc").takeIf { it.isNotEmpty() },
                        csrfToken = o.optString("csrfToken").takeIf { it.isNotEmpty() },
                        rawCookie = o.optString("rawCookie"),
                        userAgent = o.optString("userAgent"),
                        // 旧版本存的凭证没有 vipType，optInt 缺省回 0（Normal，一经 ensureUid 补齐）
                        vipType = o.optInt("vipType"),
                        savedAt = o.optLong("savedAt"),
                    )
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}
