package com.baidupcs.rust.data

import android.content.Context
import android.content.SharedPreferences
import com.baidupcs.rust.log.Logger
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * 存档相关的敏感参数存储：Keystore 主密钥 + EncryptedSharedPreferences（与 [EncryptionKeyStore]/[CredentialsStore] 同款保护）。
 *
 * 只存一类敏感数据：**用户自建 WebDAV 的访问口令**（[AppSettings.webdavUrl]/[AppSettings.webdavUser] 是非敏感的连接参数，
 * 口令才是敏感的，故不落明文 [SettingsStore]）。
 *
 * 注：存档本身已改为**明文 zip**（见 [com.baidupcs.rust.archive.ArchiveZip]），不再有“备份口令/派生密钥”一层，
 * 故本存储不再保存任何加密密钥。
 */
class ArchiveSecretStore(context: Context) {

    private companion object {
        const val TAG = "ArchiveSecretStore"
        const val PREFS_FILE = "baidupcs_archive_secret.xml"
        const val KEY_WEBDAV_PASS = "webdav_pass"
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

    // ───────── WebDAV 口令 ─────────

    fun webdavPass(): String? = prefs.getString(KEY_WEBDAV_PASS, null)?.takeIf { it.isNotEmpty() }

    fun saveWebdavPass(pass: String?) {
        prefs.edit().putString(KEY_WEBDAV_PASS, pass ?: "").apply()
    }

    fun clearWebdavPass() {
        prefs.edit().remove(KEY_WEBDAV_PASS).apply()
    }
}
