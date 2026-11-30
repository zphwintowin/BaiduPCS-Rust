package com.baidupcs.rust.data

import android.content.Context
import com.baidupcs.rust.log.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 一条「加密名 → 原名」映射（后端 `encryption_snapshots` 表 / `mapping.json` 记录在安卓侧的等价物）。
 *
 * 后端那份映射存在 SQLite（本地态），安卓没有那台服务端的库，故自持一份记录。字段对齐后端
 * `MappingRecord`，以便 [MappingStore.exportMappingJson] 产出 decrypt-cli/后端能读的数据包、
 * [MappingStore.importMappingJson] 采纳后端导出的映射。
 */
data class EncMapping(
    /** 网盘上的加密文件名（`UUID.bin`）：主键 */
    val encryptedName: String,
    /** 原始文件名（还原显示 + 解密落盘命名用） */
    val originalName: String,
    /** 原始所在目录（后端 original_path 语义；安卓上传即目标网盘目录） */
    val originalPath: String,
    /** 加密成品在网盘的完整路径（`/dir/UUID.bin`，映射回本设备上传的确切位置） */
    val remotePath: String,
    /** 加密所用密钥版本（对齐后端 key_version；本 App 恒当前密钥，主要供导出兼容） */
    val keyVersion: Int,
    /** 原始明文大小（字节）：浏览显示「原名 + 原大小」用 */
    val fileSize: Long,
    /** master_nonce 的 Base64（从加密文件头读出，纯信息字段，供 mapping.json 完整；解密实际读文件头） */
    val nonce: String,
)

/**
 * 加密映射表：**加密落盘**（`EncryptedSharedPreferences`，键由 Keystore 主密钥保护）。
 *
 * 早期版本存的是明文 `files/encryption_mapping.json`，后来改掉：这张表记的是**原始文件名与路径**，
 * 明文放着等于把「我加密了哪些文件、它们本来叫什么」写在通知栏旁边——加密键本身还在别处，
 * 表泄露就足以让人知道内容是什么。首次启动时会把旧明文文件迁移进来并删除。
 *
 * 全量常驻内存缓存（[cache]），读写按加密名 O(1)；每次落盘整体重写（映射量级小，读-改-写足够）。
 */
class MappingStore(context: Context) {

    private companion object {
        const val TAG = "MappingStore"

        /** 加密存储的 prefs 名与键 */
        const val PREFS_FILE = "baidupcs_encryption_mapping"
        const val KEY_RECORDS = "records"

        /** 旧版明文文件（仅迁移用，迁移成功后删除） */
        const val LEGACY_FILE = "encryption_mapping.json"

        /** 后端 MappingRecord 里映射数据整体版本号 */
        const val MAPPING_VERSION = "1.0"

        /** 后端 MappingRecord.config_id：安卓侧无备份配置概念，固定标识来源 */
        const val CONFIG_ID = "android"

        /** 后端运行时把 algorithm 存成 Display 值（snapshot.rs `algorithm.to_string()`） */
        const val ALGORITHM = "aes-256-gcm"
    }

    private val app = context.applicationContext
    private val prefs = SecurePrefs.get(app, PREFS_FILE)
    private val legacyFile = File(app.filesDir, LEGACY_FILE)
    private val cache = ConcurrentHashMap<String, EncMapping>()
    private val loaded = ConcurrentHashMap<String, Boolean>()

    /** 惰性载入一次（多实例共享同一进程内的存储，冷启后首次访问即读） */
    private fun ensureLoaded() {
        if (loaded.putIfAbsent("ok", true) != null) return
        val stored = prefs?.getString(KEY_RECORDS, null)
        if (stored != null) {
            parse(stored)
            return
        }
        if (legacyFile.exists()) migrateLegacy()
    }

    /** 全部映射（浏览批量回填用） */
    fun all(): List<EncMapping> {
        ensureLoaded()
        return cache.values.toList()
    }

    /** 按加密名（`UUID.bin`）查映射；命中返回原始信息，未命中 null（浏览/下载据此还原原名） */
    fun find(encryptedName: String): EncMapping? {
        ensureLoaded()
        return cache[encryptedName]
    }

    /** 新增/覆盖一条映射并落盘 */
    fun upsert(mapping: EncMapping) {
        ensureLoaded()
        cache[mapping.encryptedName] = mapping
        persist()
    }

    /** 删除一条映射并落盘（网盘文件删除后可顺带清理，非必须） */
    fun remove(encryptedName: String) {
        ensureLoaded()
        if (cache.remove(encryptedName) != null) persist()
    }

    // ------------------------------------------------------------ 内部落盘

    private fun parse(text: String) {
        runCatching {
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("encrypted_name")
                if (name.isNotEmpty()) cache[name] = fromJson(o)
            }
        }.onFailure { Logger.w(TAG, "映射数据解析失败，按空表继续", it) }
    }

    /** 旧版明文文件 → 加密存储；只有写成功才删旧文件（否则保留待下次重试） */
    private fun migrateLegacy() {
        runCatching {
            parse(legacyFile.readText())
            if (cache.isEmpty()) {
                legacyFile.delete()
                return
            }
            if (persist()) {
                Logger.i(TAG, "已把 ${cache.size} 条映射从明文文件迁移进加密存储，旧文件已删除")
            } else {
                Logger.w(TAG, "映射迁移未完成（加密存储不可用），旧明文文件保留")
            }
        }.onFailure { Logger.w(TAG, "迁移旧映射表失败，旧文件保留以便重试", it) }
    }

    /**
     * 整体重写。写进 Keystore 保护的 prefs；万一不可用则退化写旧明文文件并留警告
     * （宁可暂时明文，也不要静默丢映射——丢了就再也还原不出原名）。
     */
    private fun persist(): Boolean {
        val arr = JSONArray()
        cache.values.sortedBy { it.encryptedName }.forEach { arr.put(toJson(it)) }
        val text = arr.toString(2)
        val written = prefs?.edit()?.putString(KEY_RECORDS, text)?.commit() ?: false
        if (written) {
            if (legacyFile.exists()) legacyFile.delete()
            return true
        }
        runCatching { legacyFile.writeText(text) }.onFailure { Logger.e(TAG, "映射落盘失败", it) }
        Logger.w(TAG, "加密存储不可用，映射已退化写入明文文件 $LEGACY_FILE")
        return false
    }

    private fun toJson(m: EncMapping): JSONObject = JSONObject().apply {
        put("encrypted_name", m.encryptedName)
        put("original_name", m.originalName)
        put("original_path", m.originalPath)
        put("remote_path", m.remotePath)
        put("key_version", m.keyVersion)
        put("file_size", m.fileSize)
        put("nonce", m.nonce)
    }

    private fun fromJson(o: JSONObject): EncMapping = EncMapping(
        encryptedName = o.optString("encrypted_name"),
        originalName = o.optString("original_name"),
        originalPath = o.optString("original_path"),
        remotePath = o.optString("remote_path"),
        keyVersion = o.optInt("key_version", 1),
        fileSize = o.optLong("file_size"),
        nonce = o.optString("nonce"),
    )

    // ───────── 与后端/decrypt-cli 兼容的 mapping.json 导出/导入 ─────────

    /**
     * 导出后端 `MappingExport` 兼容的 `mapping.json`：`{version, exported_at, records[]}`，
     * 每条 record 字段逐一对齐后端 `MappingRecord`（含 is_directory/version/status 等固定值）。
     *
     * 注意：这是**导出文本**（交给 decrypt-cli / 桌面版用），落进存档后受备份口令保护
     * （设了口令则加密，见 [com.baidupcs.rust.archive.ArchiveZip]）。
     */
    fun exportMappingJson(): String {
        ensureLoaded()
        val records = JSONArray()
        cache.values.sortedWith(compareBy({ it.originalPath }, { it.originalName })).forEach { m ->
            records.put(JSONObject().apply {
                put("config_id", CONFIG_ID)
                put("encrypted_name", m.encryptedName)
                put("original_path", m.originalPath)
                put("original_name", m.originalName)
                put("is_directory", false)
                put("version", 1)
                put("key_version", m.keyVersion)
                put("file_size", m.fileSize)
                put("nonce", m.nonce)
                put("algorithm", ALGORITHM)
                put("remote_path", m.remotePath)
                put("status", "completed")
            })
        }
        return JSONObject().apply {
            put("version", MAPPING_VERSION)
            put("exported_at", System.currentTimeMillis())
            put("records", records)
        }.toString(2)
    }

    /**
     * 采纳后端导出的 `mapping.json`：读入 records 回填本表（据 `encrypted_name` 去重覆盖）。
     * 用于让手机显示/下载解密后端加密过的文件（仍需 [EncryptionKeyStore] 里有对应密钥才能真正解密）。
     * 返回新增/更新的条数。
     */
    fun importMappingJson(json: String): Int = try {
        val records = JSONObject(json).optJSONArray("records") ?: JSONArray()
        var n = 0
        ensureLoaded()
        for (i in 0 until records.length()) {
            val o = records.optJSONObject(i) ?: continue
            val name = o.optString("encrypted_name")
            if (name.isEmpty()) continue
            cache[name] = EncMapping(
                encryptedName = name,
                originalName = o.optString("original_name"),
                originalPath = o.optString("original_path"),
                remotePath = o.optString("remote_path", ""),
                keyVersion = o.optInt("key_version", 1),
                fileSize = o.optLong("file_size"),
                nonce = o.optString("nonce", ""),
            )
            n++
        }
        if (n > 0) persist()
        n
    } catch (e: Exception) {
        Logger.w(TAG, "mapping.json 解析失败", e)
        0
    }
}
