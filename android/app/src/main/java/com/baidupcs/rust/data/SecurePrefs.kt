package com.baidupcs.rust.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.baidupcs.rust.log.Logger
import java.util.concurrent.ConcurrentHashMap

/**
 * 进程内共享的 `EncryptedSharedPreferences` 工厂（键由 Android Keystore 的主密钥加密）。
 *
 * 为什么要有这一层：`EncryptedSharedPreferences.create()` 每次都会去 Keystore 解一次主密钥，
 * 而凭证/映射/口令这些 store 在页面与 Service 里被频繁 new 出来（`MappingStore` 每次下载都会建一个）。
 * 缓存实例后，同一个进程内只解一次。
 *
 * 失败返回 null（极少数设备 Keystore 不可用）：调用方决定退化策略，不要在这里崩。
 */
object SecurePrefs {

    private const val TAG = "SecurePrefs"

    private val cache = ConcurrentHashMap<String, SharedPreferences>()

    fun get(context: Context, name: String): SharedPreferences? {
        cache[name]?.let { return it }
        return synchronized(cache) {
            cache[name] ?: runCatching {
                val t0 = System.nanoTime()
                val app = context.applicationContext
                val masterKey = MasterKey.Builder(app)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    app,
                    name,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                ).also {
                    // 这条只在进程内首次创建时出现，是做启动/页面耗时排查的关键锚点
                    Logger.d(TAG, "创建加密存储（$name）用时 ${(System.nanoTime() - t0) / 1_000_000}ms")
                }
            }.onFailure {
                Logger.e(TAG, "创建加密存储失败（$name），调用方需退化处理", it)
            }.getOrNull()?.also { cache[name] = it }
        }
    }
}
