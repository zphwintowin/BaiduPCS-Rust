package com.baidupcs.rust.data

import android.content.Context
import com.baidupcs.rust.log.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 分享同步索引里的一条 = **我们以同步动作写进网盘的那个东西**（文件或目录）。
 *
 * 索引是「本地真相」，网盘是结果：同步界面「上方」的旧同步文件树、删除动作、以及下一次同步的判断，
 * 全都基于这份索引，而不是靠扫网盘目标目录反推（目标目录里可能还有用户自己放的东西，扫出来也没法区分）。
 *
 * @param relPath 源内相对路径（不含首 `/`），表内主键，如 `Pictures/2024/a.jpg`
 * @param remotePath 落到网盘后的绝对路径。百度转存可能改名，以实际落地为准，**不一定等于** `targetDir/relPath`
 * @param fsId 落地后的 fs_id（重命名/精确操作要用）；尚不知道时为 0
 * @param sourceFsId / [sourceSize] 同步时的源侧快照，用于下次判断「源里这条变了没有」
 * @param status `pending`（已记账、还没做）/ `done` / `failed`
 */
data class ShareSyncEntry(
    val relPath: String,
    val kind: String,
    val remotePath: String,
    val fsId: Long,
    val size: Long,
    val sourceFsId: Long,
    val sourceSize: Long,
    val status: String,
    val syncedAt: Long,
) {
    val isDir: Boolean get() = kind == KIND_DIR

    companion object {
        const val KIND_FILE = "file"
        const val KIND_DIR = "dir"

        /** 已记账、还没真正做完（崩溃恢复时靠它看出「这条不确定」）。 */
        const val STATUS_PENDING = "pending"
        const val STATUS_DONE = "done"
        const val STATUS_FAILED = "failed"
    }
}

/**
 * 分享同步索引（落盘 `files/share_sync_index.json`），按订阅 id 分桶。
 *
 * 两条硬规则：
 * 1. **先记后做**：真正发出转存请求之前先写一条 [ShareSyncEntry.STATUS_PENDING]，成功后再改 `done` 并回填
 *    真实 `remotePath`/`fsId`，失败改 `failed` 但**条目保留**。这样即使中途崩溃，索引也只会多不会少，
 *    不会出现「网盘里有、索引里没有」的逃逸文件。
 * 2. **只增不减**：除了用户在本轮同步里明确勾选的删除，以及订阅被移除时的整桶清空，没有任何「清空/修复」
 *    入口。少一条索引就意味着一个以后既删不掉也管不了的文件，代价远大于多留一条。
 *
 * 没有「手动修复索引」功能：同步写入路径是唯一入口，索引与动作同源；逃逸只可能来自用户在网盘侧手动
 * 搬动文件，概率低且后果有限（多一条 / 少一条都能在下一次对比里看出来），不值得为它加一套状态机。
 */
class ShareSyncIndexStore(context: Context) {

    private val file = File(context.applicationContext.filesDir, FILE)

    /** subscriptionId → (relPath → entry)。 */
    private val cache = ConcurrentHashMap<String, MutableMap<String, ShareSyncEntry>>()

    private val loaded = ConcurrentHashMap<String, Boolean>()

    fun entries(subscriptionId: String): List<ShareSyncEntry> {
        ensureLoaded(subscriptionId)
        return cache[subscriptionId]?.values?.toList().orEmpty()
    }

    /** 按 [ShareSyncEntry.relPath] 覆盖写一条（同一路径只留最新状态）。 */
    fun upsert(subscriptionId: String, entry: ShareSyncEntry) {
        ensureLoaded(subscriptionId)
        cache.getOrPut(subscriptionId) { LinkedHashMap() }[entry.relPath] = entry
        persist(subscriptionId)
    }

    fun upsertAll(subscriptionId: String, entries: Collection<ShareSyncEntry>) {
        if (entries.isEmpty()) return
        ensureLoaded(subscriptionId)
        val map = cache.getOrPut(subscriptionId) { LinkedHashMap() }
        entries.forEach { map[it.relPath] = it }
        persist(subscriptionId)
    }

    /** 用户在同步界面勾选删除成功后调用：把这几条从索引里摘掉。 */
    fun remove(subscriptionId: String, relPaths: Collection<String>) {
        if (relPaths.isEmpty()) return
        ensureLoaded(subscriptionId)
        val map = cache[subscriptionId] ?: return
        var changed = false
        relPaths.forEach { if (map.remove(it) != null) changed = true }
        if (changed) persist(subscriptionId)
    }

    /** 订阅被移除时整桶清空（唯一允许「变少」的地方）。 */
    fun clear(subscriptionId: String) {
        ensureLoaded(subscriptionId)
        cache.remove(subscriptionId)
        persist(subscriptionId)
    }

    fun count(subscriptionId: String): Int = entries(subscriptionId).size

    // ------------------------------------------------------------------ 备份

    /** 打包进存档：`subscriptionId → entries[]` 的 JSON 文本。 */
    fun exportJsonString(): String {
        val root = JSONObject()
        allSubscriptionIds().forEach { id ->
            val arr = JSONArray()
            entries(id).forEach { arr.put(toJson(it)) }
            root.put(id, arr)
        }
        return root.toString()
    }

    data class MergeSummary(val added: Int, val updated: Int, val skipped: Int)

    /**
     * 从存档合并：按 (订阅 id, relPath) 对齐，新订阅/新条目记 added，内容有变化记 updated，
     * 完全一致记 skipped。**绝不删除本地已有条目**——存档可能是旧的，删了就成逃逸文件的源头。
     */
    fun mergeJsonString(json: String): MergeSummary {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            Logger.w(TAG, "同步索引合并失败：JSON 解析异常", e)
            return MergeSummary(0, 0, 0)
        }
        var added = 0
        var updated = 0
        var skipped = 0
        root.keys().forEach { id ->
            val arr = root.optJSONArray(id) ?: return@forEach
            ensureLoaded(id)
            val map = cache.getOrPut(id) { LinkedHashMap() }
            for (i in 0 until arr.length()) {
                val entry = fromJson(arr.optJSONObject(i) ?: continue) ?: continue
                val old = map[entry.relPath]
                when {
                    old == null -> {
                        map[entry.relPath] = entry; added++
                    }
                    old != entry -> {
                        map[entry.relPath] = entry; updated++
                    }
                    else -> skipped++
                }
            }
            persist(id)
        }
        return MergeSummary(added, updated, skipped)
    }

    // ------------------------------------------------------------- 内部实现

    private fun allSubscriptionIds(): List<String> {
        ensureAllLoaded()
        return cache.keys.toList()
    }

    private fun ensureAllLoaded() {
        if (!loaded.containsKey(ALL)) load()
    }

    private fun ensureLoaded(subscriptionId: String) {
        if (loaded[subscriptionId] == true) return
        if (!loaded.containsKey(ALL)) load()
        loaded[subscriptionId] = true
    }

    private fun load() {
        synchronized(this) {
            if (loaded.containsKey(ALL)) return
            runCatching {
                if (file.exists()) {
                    val root = JSONObject(file.readText())
                    root.keys().forEach { id ->
                        val arr = root.optJSONArray(id) ?: return@forEach
                        val map = LinkedHashMap<String, ShareSyncEntry>()
                        for (i in 0 until arr.length()) {
                            val entry = fromJson(arr.optJSONObject(i) ?: continue) ?: continue
                            map[entry.relPath] = entry
                        }
                        cache[id] = map
                        loaded[id] = true
                    }
                }
            }.onFailure { Logger.w(TAG, "同步索引读取失败，按空表处理", it) }
            loaded[ALL] = true
        }
    }

    private fun persist(subscriptionId: String) {
        synchronized(this) {
            runCatching {
                val root = JSONObject()
                cache.keys.sorted().forEach { id ->
                    val arr = JSONArray()
                    cache[id]?.values?.sortedBy { it.relPath }?.forEach { arr.put(toJson(it)) }
                    root.put(id, arr)
                }
                val tmp = File(file.parentFile, "$FILE.tmp")
                tmp.writeText(root.toString())
                if (!tmp.renameTo(file)) {
                    file.delete()
                    tmp.renameTo(file)
                }
            }.onFailure { Logger.e(TAG, "同步索引写入失败（$subscriptionId）", it) }
        }
    }

    private fun toJson(e: ShareSyncEntry): JSONObject = JSONObject().apply {
        put("relPath", e.relPath)
        put("kind", e.kind)
        put("remotePath", e.remotePath)
        put("fsId", e.fsId)
        put("size", e.size)
        put("sourceFsId", e.sourceFsId)
        put("sourceSize", e.sourceSize)
        put("status", e.status)
        put("syncedAt", e.syncedAt)
    }

    private fun fromJson(o: JSONObject?): ShareSyncEntry? {
        if (o == null) return null
        val relPath = o.optString("relPath")
        if (relPath.isEmpty()) return null
        return ShareSyncEntry(
            relPath = relPath,
            kind = o.optString("kind", ShareSyncEntry.KIND_FILE),
            remotePath = o.optString("remotePath"),
            fsId = o.optLong("fsId", 0L),
            size = o.optLong("size", 0L),
            sourceFsId = o.optLong("sourceFsId", 0L),
            sourceSize = o.optLong("sourceSize", 0L),
            status = o.optString("status", ShareSyncEntry.STATUS_DONE),
            syncedAt = o.optLong("syncedAt", 0L),
        )
    }

    companion object {
        const val TAG = "ShareSyncIndexStore"

        /** 存档里的分件名（`archive/ArchiveZip` 打包用）。 */
        const val ARCHIVE_ENTRY = "share_sync_index.json"

        const val FILE = "share_sync_index.json"

        /** `ensureAllLoaded` 的哨兵 key，不会与真实订阅 id 冲突。 */
        private const val ALL = "\u0000all"
    }
}
