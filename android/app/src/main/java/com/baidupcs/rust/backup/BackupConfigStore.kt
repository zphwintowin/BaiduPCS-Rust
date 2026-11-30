package com.baidupcs.rust.backup

import android.content.Context
import com.baidupcs.rust.log.Logger
import org.json.JSONArray
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 备份配置表：明文 JSON 文件（`filesDir/backup_configs.json`），与
 * [com.baidupcs.rust.data.ShareSubscriptionStore] 同款「内存缓存 + 整体原子重写」范式。
 *
 * 存的是**非敏感**的配置（目录/开关/间隔/源参数），不含账号凭证（凭证运行时从
 * [com.baidupcs.rust.data.CredentialsStore] 取）。多条配置 → 天然支持多任务并存（开闭：加源也不动本存储）。
 */
class BackupConfigStore(context: Context) {

    private companion object {
        const val TAG = "BackupConfigStore"
        const val FILE = "backup_configs.json"
    }

    private val file = File(context.applicationContext.filesDir, FILE)
    private val cache = ConcurrentHashMap<String, BackupConfig>()
    private val loaded = ConcurrentHashMap<String, Boolean>()

    private fun ensureLoaded() {
        if (loaded.putIfAbsent("ok", true) != null) return
        if (!file.exists()) return
        runCatching {
            val arr = JSONArray(file.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isNotEmpty()) cache[id] = BackupConfig.fromJson(o)
            }
        }.onFailure { Logger.w(TAG, "备份配置文件解析失败，按空表继续", it) }
    }

    /** 全部配置（按创建顺序：以 id 稳定排序近似，够用）。 */
    fun all(): List<BackupConfig> {
        ensureLoaded()
        return cache.values.sortedBy { it.id }
    }

    /** 仅启用项。 */
    fun enabled(): List<BackupConfig> = all().filter { it.enabled }

    fun find(id: String): BackupConfig? {
        ensureLoaded()
        return cache[id]
    }

    fun upsert(config: BackupConfig) {
        ensureLoaded()
        cache[config.id] = config
        persist()
    }

    fun remove(id: String) {
        ensureLoaded()
        if (cache.remove(id) != null) persist()
    }

    fun setEnabled(id: String, enabled: Boolean) {
        val cur = find(id) ?: return
        upsert(cur.copy(enabled = enabled))
    }

    private fun persist() {
        val arr = JSONArray()
        cache.values.forEach { arr.put(it.toJson()) }
        runCatching {
            val tmp = File(file.parentFile, "$FILE.tmp")
            tmp.writeText(arr.toString(2))
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) tmp.renameTo(file)
        }.onFailure { Logger.e(TAG, "备份配置落盘失败", it) }
    }
}
