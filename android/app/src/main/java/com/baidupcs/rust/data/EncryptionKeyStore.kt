package com.baidupcs.rust.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.baidupcs.rust.log.Logger
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONObject

/**
 * 加密主密钥存储：Android Keystore 主密钥 + EncryptedSharedPreferences（与 [CredentialsStore] 同款保护）。
 *
 * 主密钥（32 字节 Base64）是解密一切加密件的根，属最高敏感级，绝不落明文。这里只存**一把当前密钥**
 * （安卓端不做密钥轮换，故省掉后端的 key_history）；[keyVersion] 仅为与后端 `encryption.json` / 映射记录
 * 的 `key_version` 字段对齐（导出兼容包 + 跨端解密时按版本选钥），默认 1。
 *
 * 「与原版兼容」：[exportEncryptionJson] 产出后端 [EncryptionConfigStore] 能直接读入的 `encryption.json`
 * （`current_key`/`key_history` 布局、algorithm 用 serde 的 SCREAMING-KEBAB 值 `AES256-GCM`）；
 * [importEncryptionJson] 反向采纳后端导出的密钥，让手机能解后端加密过的文件。
 */
class EncryptionKeyStore(context: Context) {

    companion object {
        const val TAG = "EncryptionKeyStore"

        /** 加密偏好文件名（`PcsApp` 冷启动预热要用，故公开） */
        const val PREFS_FILE = "baidupcs_encryption_key.xml"
        private const val KEY_MASTER = "master_key_base64"
        const val KEY_VERSION = "key_version"
        const val KEY_CREATED_AT = "created_at"

        /** 密钥合法长度（字节）：AES-256-GCM 主密钥 32 字节 */
        const val KEY_BYTES = 32

        /** 后端 serde `SCREAMING-KEBAB-CASE` 下 Aes256Gcm 的序列化值（务必逐字匹配，否则后端解不开） */
        const val ALGORITHM_JSON = "AES256-GCM"
    }

    private val prefs: SharedPreferences by lazy { createEncryptedPrefs(context.applicationContext) }

    private fun createEncryptedPrefs(appContext: Context) = try {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            appContext,
            PREFS_FILE,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    } catch (e: Exception) {
        Logger.e(TAG, "加密偏好创建失败，降级为私有存储", e)
        appContext.getSharedPreferences("${PREFS_FILE}_fallback", Context.MODE_PRIVATE)
    }

    /** 是否已存主密钥 */
    fun hasKey(): Boolean = !prefs.getString(KEY_MASTER, null).isNullOrEmpty()

    /** 当前主密钥（Base64）；未初始化返回 null */
    fun masterKey(): String? = prefs.getString(KEY_MASTER, null)?.takeIf { it.isNotEmpty() }

    /** 当前密钥版本（缺省 1） */
    fun keyVersion(): Int = prefs.getInt(KEY_VERSION, 1)

    /** 密钥创建时间（毫秒时间戳） */
    fun createdAt(): Long = prefs.getLong(KEY_CREATED_AT, 0L)

    /**
     * 落盘主密钥：校验 Base64 解码后须为 32 字节，非法直接拒（避免存了一把解不开文件的坏钥匙）。
     * [createdAt] <=0 时盖当前时间。
     */
    fun saveKey(masterKeyBase64: String, version: Int = 1, createdAt: Long = 0L): Boolean {
        val bytes = runCatching { Base64.decode(masterKeyBase64, Base64.NO_WRAP) }.getOrNull()
        if (bytes == null || bytes.size != KEY_BYTES) {
            Logger.w(TAG, "拒绝保存：主密钥非 32 字节 Base64")
            return false
        }
        prefs.edit()
            .putString(KEY_MASTER, masterKeyBase64)
            .putInt(KEY_VERSION, version)
            .putLong(KEY_CREATED_AT, if (createdAt > 0) createdAt else System.currentTimeMillis())
            .apply()
        Logger.i(TAG, "主密钥已保存 version=$version")
        return true
    }

    /** 删除主密钥（关闭加密时可保留，仅在用户明确「清除密钥」时调） */
    fun clear() {
        prefs.edit().clear().apply()
        Logger.i(TAG, "主密钥已清除")
    }

    /** 导出后端兼容的 `encryption.json` 文本（无密钥返回 null） */
    fun exportEncryptionJson(): String? {
        val key = masterKey() ?: return null
        val current = JSONObject().apply {
            put("master_key", key)
            put("algorithm", ALGORITHM_JSON)
            put("key_version", keyVersion())
            put("created_at", createdAt())
            put("last_used_at", JSONObject.NULL)
        }
        return JSONObject().apply {
            put("current_key", current)
            put("key_history", org.json.JSONArray())
        }.toString(2)
    }

    /**
     * 采纳后端/其它设备导出的 `encryption.json`：取 `current_key` 的 master_key/key_version/created_at 落盘。
     * 兼容 `{current_key:{...}}`（后端 EncryptionKeyConfig）布局。成功返回 true；缺 current_key/master_key 返回 false。
     */
    fun importEncryptionJson(json: String): Boolean = try {
        val current = JSONObject(json).optJSONObject("current_key") ?: return false
        val key = current.optString("master_key").takeIf { it.isNotEmpty() } ?: return false
        val version = current.optInt("key_version", 1)
        val createdAt = current.optLong("created_at", 0L)
        saveKey(key, version, createdAt)
    } catch (e: Exception) {
        Logger.w(TAG, "encryption.json 解析失败", e)
        false
    }
}
