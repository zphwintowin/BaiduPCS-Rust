package com.baidupcs.rust.data

import android.content.Context
import android.content.SharedPreferences
import com.baidupcs.rust.log.Logger
import org.json.JSONArray
import org.json.JSONObject

/**
 * 凭证加密存储：Android Keystore 主密钥 + EncryptedSharedPreferences。
 *
 * BDUSS 属于长期敏感凭证，绝不落明文；`allowBackup=false` 也已阻止系统备份导出。
 *
 * 多账号：所有账号存进一个信封（`{active, accounts[]}`）落同一份加密偏好，账号身份用
 * **BDUSS**（每账号唯一且登录即有，比 uid 稳——uid 可能尚未拿到）作主键；`active` 记当前活跃
 * 账号的 bduss。[load] 恒返回「当前活跃账号」，故浏览/下载/上传/分享等所有消费方零改动即随
 * 活跃账号切换。首次读取若只有旧版单账号键（[KEY_LEGACY_ACTIVE]），自动迁入信封并设为活跃。
 */
class CredentialsStore(context: Context) {

    companion object {
        const val TAG = "CredentialsStore"

        /** 加密偏好文件名（`PcsApp` 冷启动预热要用，故公开） */
        const val PREFS_FILE = "baidupcs_credentials.xml"
        const val KEY_DATA = "accounts_data"

        /** 旧版单账号键：仅用于首次读取迁移，迁完即弃 */
        const val KEY_LEGACY_ACTIVE = "active_credentials"
    }

    /**
     * 加密偏好实例：走 [SecurePrefs] 的**进程内共享缓存**，不是每次 `new` 都重解一遍。
     *
     * 真机实测：`EncryptedSharedPreferences.create()` 在冷启动后第一次要 ~85ms（Keystore 取主密钥 +
     * 逐条解密），而凭证在首页、浏览页、每个 Service 里都被 new 一次 store —— 实例不缓存的话，
     * 每换一个页面就再付一次这份开销（浏览页首帧卡顿就来自这里）。
     */
    private val prefs: SharedPreferences by lazy {
        SecurePrefs.get(context.applicationContext, PREFS_FILE)
            ?: context.applicationContext.getSharedPreferences("${PREFS_FILE}_fallback", Context.MODE_PRIVATE)
    }

    /** 内存信封：活跃账号 bduss + 账号列表（按加入顺序）。 */
    private data class Envelope(val activeBduss: String?, val accounts: List<BaiduCredentials>)

    // ───────── 读取 / 持久化 ─────────

    /** 读信封；`KEY_DATA` 缺失或损坏时尝试把旧单账号键迁入。 */
    private fun read(): Envelope {
        val raw = prefs.getString(KEY_DATA, null)
        if (raw != null) parseEnvelope(raw)?.let { return it }
        return migrateLegacy()
    }

    private fun parseEnvelope(raw: String): Envelope? = try {
        val o = JSONObject(raw)
        val active = o.optString("active").takeIf { it.isNotEmpty() }
        val arr = o.optJSONArray("accounts") ?: JSONArray()
        val list = ArrayList<BaiduCredentials>(arr.length())
        for (i in 0 until arr.length()) {
            BaiduCredentials.fromJson(arr.getString(i))?.let { list.add(it) }
        }
        Envelope(active, list)
    } catch (e: Exception) {
        Logger.e(TAG, "账号信封解析失败", e)
        null
    }

    /** 旧版单账号 → 信封（该账号即活跃）。无旧数据返回空信封。 */
    private fun migrateLegacy(): Envelope {
        val legacy = prefs.getString(KEY_LEGACY_ACTIVE, null)
            ?.let { BaiduCredentials.fromJson(it) }
            ?: return Envelope(null, emptyList())
        val env = Envelope(legacy.bduss, listOf(legacy))
        persist(env)
        prefs.edit().remove(KEY_LEGACY_ACTIVE).apply()
        Logger.i(TAG, "已将旧单账号迁移为多账号信封")
        return env
    }

    private fun persist(env: Envelope) {
        val arr = JSONArray()
        env.accounts.forEach { arr.put(it.toJson()) }
        val o = JSONObject().apply {
            put("active", env.activeBduss ?: "")
            put("accounts", arr)
        }
        prefs.edit().putString(KEY_DATA, o.toString()).apply()
    }

    // ───────── 对外 API ─────────

    /** 当前活跃账号凭证（无则 null）。所有页面据此取「当前账号」，切换活跃后自动跟随。 */
    fun load(): BaiduCredentials? {
        val env = read()
        return env.accounts.firstOrNull { it.bduss == env.activeBduss } ?: env.accounts.firstOrNull()
    }

    /** 全部已登录账号（按加入顺序）。 */
    fun listAccounts(): List<BaiduCredentials> = read().accounts

    /** 当前活跃账号的 bduss（身份主键；无则 null）。 */
    fun activeBduss(): String? = read().activeBduss

    /**
     * 按 uid 取账号凭证：uid≠0 精确命中（未命中＝账号已被移除，返回 null）；
     * uid=0（旧记录未绑定归属）回退当前活跃账号。任务 hydrate / 「继续」据此回填发起账号凭证。
     */
    fun credForOwner(uid: Long): BaiduCredentials? =
        if (uid != 0L) read().accounts.firstOrNull { it.uid == uid } else load()

    /** 登录成功：按 bduss 新增/更新账号并设为活跃。 */
    fun addAccount(credentials: BaiduCredentials) {
        val env = read()
        val accounts = env.accounts.toMutableList()
        val idx = accounts.indexOfFirst { it.bduss == credentials.bduss }
        if (idx >= 0) accounts[idx] = credentials else accounts.add(credentials)
        persist(Envelope(credentials.bduss, accounts))
        Logger.i(TAG, "账号已加入并设为活跃 account=${mask(credentials.bduss)} count=${accounts.size}")
    }

    /**
     * 就地更新某账号凭证（按 bduss 匹配），**不改变活跃账号**——供 ensureUid / 预热补齐
     * uid、vipType、username 后回写。列表尚无该 bduss 时追加；无活跃时顺带设为活跃（单账号自洽）。
     */
    fun save(credentials: BaiduCredentials) {
        val env = read()
        val accounts = env.accounts.toMutableList()
        val idx = accounts.indexOfFirst { it.bduss == credentials.bduss }
        if (idx >= 0) accounts[idx] = credentials else accounts.add(credentials)
        persist(Envelope(env.activeBduss ?: credentials.bduss, accounts))
    }

    /** 切换活跃账号（bduss 须已存在）。成功返回 true。 */
    fun setActive(bduss: String): Boolean {
        val env = read()
        if (env.accounts.none { it.bduss == bduss }) return false
        persist(Envelope(bduss, env.accounts))
        Logger.i(TAG, "活跃账号切换为 account=${mask(bduss)}")
        return true
    }

    /** 移除账号；被移除的是活跃则自动切到剩余首个（无则 null）。 */
    fun removeAccount(bduss: String) {
        val env = read()
        val accounts = env.accounts.filter { it.bduss != bduss }
        val active = if (env.activeBduss == bduss) accounts.firstOrNull()?.bduss else env.activeBduss
        persist(Envelope(active, accounts))
        Logger.i(TAG, "账号已移除 account=${mask(bduss)} 剩余=${accounts.size}")
    }

    /** 清空全部账号凭证（退出所有登录）。 */
    fun clearAll() {
        prefs.edit().clear().apply()
    }

    /**
     * 日志用的账号指纹：BDUSS 原文**绝不落盘**。
     *
     * 取 SHA-256 前 4 字节的十六进制（如 `#a1b2c3d4`）：同一账号稳定不变，便于把一轮操作串起来，
     * 又无法反推凭证。历史实现是"露前 6 位"，那仍然把凭证片段写进了磁盘，已废弃。
     */
    private fun mask(value: String): String {
        if (value.isEmpty()) return "-"
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return "#" + digest.take(4).joinToString("") { "%02x".format(it) }
    }
}
