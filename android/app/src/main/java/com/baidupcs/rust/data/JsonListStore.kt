package com.baidupcs.rust.data

import android.content.Context
import com.baidupcs.rust.log.Logger
import org.json.JSONArray
import org.json.JSONObject

/**
 * 「一份 JSON 数组落一个 SharedPreferences 键」的通用底座。
 *
 * 下载记录、上传记录原本是两份逐行同构的文件（只有类型名不同），连 `commit()` 的选择理由和
 * 「PREFS 文件名不能带 `.xml`」的注记都各写了一遍。同构代码的害处不是行数，而是**改一处忘一处**：
 * 比如以后要加"写失败要告警"，得记得改两遍。
 *
 * 三个被固定下来的决定（子类不再重复论证）：
 * 1. **`commit()` 而不是 `apply()`**：这些记录的核心用途是「进程被强杀后重启续传」，`apply()` 的
 *    异步写在 `am force-stop` 硬杀时 QueuedWork 还没刷盘就丢了，记录会凭空消失。写频率低
 *    （入队/阶段变化/删除 + 进度节流），同步写的开销可接受。
 * 2. **单条解析失败只跳过那一条**，不整表丢；整表解析失败返回空表但**不覆盖**原值
 *    （与 [SettingsStore.load] 的容错策略一致）。
 * 3. **`upsert`/`hardDelete` 是读-改-写**：内存里的 Repository 是单一真源，这两个方法只服务
 *    "单条变化"场景，避免调用方各自拼列表。
 *
 * 存的一律是**非敏感**元数据；凭证走 [CredentialsStore]（加密）。
 */
abstract class JsonListStore<T : Any>(
    context: Context,
    prefsFile: String,
) {

    /** 日志标签，子类给个可读名（`DownloadRecordStore` 之类）。 */
    protected abstract val logTag: String

    /** 单条 → JSON。 */
    protected abstract fun encodeItem(item: T): JSONObject

    /** JSON → 单条；返回 null 表示这条不合法（会跳过）。 */
    protected abstract fun decodeItem(json: JSONObject): T?

    /** 记录 id，供 [upsert] / [hardDelete] 定位。 */
    protected abstract fun idOf(item: T): String

    // 注意：getSharedPreferences 会自动补 `.xml` 后缀，prefsFile 常量**不能**自带 `.xml`，
    // 否则磁盘上会落成 `xxx.xml.xml`（本工程真出现过，见 prefs 目录）。
    private val prefs = context.applicationContext
        .getSharedPreferences(prefsFile, Context.MODE_PRIVATE)

    /** 读全部记录；无记录或损坏返回空表。 */
    fun loadAll(): List<T> {
        val json = prefs.getString(KEY_RECORDS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { runCatching { decodeItem(it) }.getOrNull() }
            }
        } catch (e: Exception) {
            Logger.w(logTag, "记录解析失败，本次返回空表（原始数据未清除）", e)
            emptyList()
        }
    }

    /**
     * 内存快照：**只解析一次**，之后 upsert/hardDelete/retain 都在这份上改并整表回写。
     *
     * 为什么不每次从 prefs 重读：单次备份两千多张就会有两千多条记录（1MB+ JSON），
     * 而每条记录的每次进度落盘都走 `upsert` —— 每次都「解析 2000 条 + 拼 2000 条 + 写 1MB」，
     * 备份期间会把主线程外的 IO 与 GC 拖满，打开记录页也要重新解一遍。
     *
     * 单一真源约定：本类的进程内写入方只有 Repository（见类注释第 3 点），
     * 因此缓存不会与磁盘分叉；外部若要绕过 Repository 写盘，必须改用 [saveAll]。
     */
    private var cache: List<T>? = null

    private fun current(): List<T> = cache ?: loadAll().also { cache = it }

    /** 整表覆盖写。调用方（Repository）是单一真源，传进来的列表即磁盘快照。 */
    fun saveAll(items: List<T>) {
        cache = items
        val arr = JSONArray()
        items.forEach { arr.put(encodeItem(it)) }
        prefs.edit().putString(KEY_RECORDS, arr.toString()).commit()
    }

    /** 插入或按 id 替换一条。 */
    fun upsert(item: T) {
        val id = idOf(item)
        saveAll(current().filterNot { idOf(it) == id } + item)
    }

    /** 删除一条（调用方应确认关联文件/临时件确已消失后再调）。 */
    fun hardDelete(id: String) {
        saveAll(current().filterNot { idOf(it) == id })
    }

    /**
     * 批量裁剪：只保留 [keep] 返回 true 的记录，**一次写盘**（返回被丢弃的条数）。
     *
     * 存在的意义是「两千条历史 → 留最近几十条」这种一次性收缩：逐条 `hardDelete` 是
     * O(n²) 次整表回写，第一次启动会卡到 ANR。
     */
    fun retain(keep: (T) -> Boolean): Int {
        val before = current()
        val after = before.filter(keep)
        if (after.size == before.size) return 0
        saveAll(after)
        Logger.i(logTag, "记录裁剪：${before.size} → ${after.size} 条（丢弃 ${before.size - after.size} 条）")
        return before.size - after.size
    }

    private companion object {
        const val KEY_RECORDS = "records"
    }
}
