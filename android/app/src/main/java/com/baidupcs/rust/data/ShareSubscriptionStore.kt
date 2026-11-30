package com.baidupcs.rust.data

import android.content.Context
import com.baidupcs.rust.log.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 一条「分享订阅」（§8 分享订阅同步在安卓侧的轻量等价物）。
 *
 * 语义：手动粘贴一条分享链接订阅 → 存本机 → 定时/启动去查这条分享有没有**新增文件** → 有则本机弹通知。
 * 后端 `ShareSubscription` 的多目标/冲突策略/完整 diff 这里不搬（安卓无服务端运行时），只保留「只追新增」所需字段。
 *
 * 基线用 [seenFsIds]（已见过的全部 fsId）：每次枚举分享树得当前 fsId 集合，`当前 - seen` 即新增。
 */
data class ShareSubscription(
    /** 主键（本机生成 UUID） */
    val id: String,
    /** 展示名（用户备注或分享首项名） */
    val name: String,
    /** 分享链接 */
    val url: String,
    /** 提取码（无则 null，以链接 ?pwd= 为准） */
    val password: String?,
    /** 已见过的 fsId 集合（diff 基线；超大分享截断后降级按计数比较） */
    val seenFsIds: List<Long>,
    /** 基线是否因超过 [MAX_SEEN] 被截断（true 时按 [lastSeenCount] 增量近似判新增） */
    val seenTruncated: Boolean,
    val createdAt: Long,
    /** 上次检查时间（毫秒） */
    val lastCheckedAt: Long,
    /** 上次检查时的文件总数（截断时用它做增量近似） */
    val lastSeenCount: Int,
    /** 分享是否已失效（确定性业务错误置 true，列表标「已失效」并停检；用户可手动重试清标记） */
    val invalid: Boolean,
    /** 失效原因可读文案 */
    val invalidReason: String?,
    /** 判定失效的时间（毫秒；0=未失效） */
    val invalidSince: Long,
    /**
     * 分享同步的目标网盘目录（绝对路径）。
     *
     * 空串表示还没设过，同步界面会生成一个默认值。放在订阅里而不是全局设置：不同订阅落到不同目录
     * 是常态（一个订阅一份资料），全局单值会逼用户每次同步都手动改回来。
     */
    val syncTargetDir: String = "",
)

/**
 * 分享订阅表：明文 JSON 文件（`filesDir/share_subscriptions.json`）。
 *
 * 只存链接/基线/时间戳，**不含账号凭证**（活跃账号运行时从 [CredentialsStore] 取），敏感度低，
 * 与 [MappingStore] 同款全量常驻内存缓存 + 整体原子重写落盘。
 */
class ShareSubscriptionStore(context: Context) {

    private companion object {
        const val TAG = "ShareSubscriptionStore"
        const val FILE = "share_subscriptions.json"

        /** seen 基线上限：超过则截断并降级按 lastSeenCount 增量判新增（防超大分享把基线撑爆） */
        const val MAX_SEEN = 4000
    }

    private val file = File(context.applicationContext.filesDir, FILE)
    private val cache = ConcurrentHashMap<String, ShareSubscription>()
    private val loaded = ConcurrentHashMap<String, Boolean>()

    /** 惰性从磁盘载入一次 */
    private fun ensureLoaded() {
        if (loaded.putIfAbsent("ok", true) != null) return
        if (!file.exists()) return
        runCatching {
            val arr = JSONArray(file.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isNotEmpty()) cache[id] = fromJson(o)
            }
        }.onFailure { Logger.w(TAG, "订阅文件解析失败，按空表继续", it) }
    }

    /** 全部订阅（按创建时间倒序，新在前） */
    fun all(): List<ShareSubscription> {
        ensureLoaded()
        return cache.values.sortedByDescending { it.createdAt }
    }

    fun find(id: String): ShareSubscription? {
        ensureLoaded()
        return cache[id]
    }

    /** 新增/覆盖一条订阅并落盘 */
    fun upsert(sub: ShareSubscription) {
        ensureLoaded()
        cache[sub.id] = sub
        persist()
    }

    fun remove(id: String) {
        ensureLoaded()
        if (cache.remove(id) != null) persist()
    }

    /** 检查后回写基线：更新 seen/计数/时间，并清除失效标记（这次能正常枚举说明未失效） */
    fun markSeen(id: String, fsIds: Set<Long>, totalCount: Int) {
        val cur = find(id) ?: return
        val truncated = fsIds.size > MAX_SEEN
        val kept = if (truncated) fsIds.toList().sorted().take(MAX_SEEN) else fsIds.toList()
        upsert(
            cur.copy(
                seenFsIds = kept,
                seenTruncated = truncated,
                lastCheckedAt = System.currentTimeMillis(),
                lastSeenCount = totalCount,
                invalid = false,
                invalidReason = null,
                invalidSince = 0,
            ),
        )
    }

    /** 判定分享失效：置 invalid + 原因 + 时间（保留旧基线，便于恢复后继续比对） */
    fun markInvalid(id: String, reason: String) {
        val cur = find(id) ?: return
        upsert(
            cur.copy(
                invalid = true,
                invalidReason = reason.take(200),
                invalidSince = System.currentTimeMillis(),
                lastCheckedAt = System.currentTimeMillis(),
            ),
        )
    }

    /** 手动重试：清失效标记（下次检查重新判定） */
    fun clearInvalid(id: String) {
        val cur = find(id) ?: return
        upsert(cur.copy(invalid = false, invalidReason = null, invalidSince = 0))
    }

    /** 整体原子重写落盘（先写 .tmp 再 rename） */
    private fun persist() {
        val arr = JSONArray()
        cache.values.sortedBy { it.createdAt }.forEach { arr.put(toJson(it)) }
        runCatching {
            val tmp = File(file.parentFile, "$FILE.tmp")
            tmp.writeText(arr.toString(2))
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) tmp.renameTo(file)
        }.onFailure { Logger.e(TAG, "订阅落盘失败", it) }
    }

    private fun toJson(s: ShareSubscription): JSONObject = JSONObject().apply {
        put("id", s.id)
        put("name", s.name)
        put("url", s.url)
        put("password", s.password ?: "")
        put("seenFsIds", JSONArray(s.seenFsIds))
        put("seenTruncated", s.seenTruncated)
        put("createdAt", s.createdAt)
        put("lastCheckedAt", s.lastCheckedAt)
        put("lastSeenCount", s.lastSeenCount)
        put("invalid", s.invalid)
        put("invalidReason", s.invalidReason ?: "")
        put("invalidSince", s.invalidSince)
        put("syncTargetDir", s.syncTargetDir)
    }

    private fun fromJson(o: JSONObject): ShareSubscription {
        val seen = ArrayList<Long>()
        o.optJSONArray("seenFsIds")?.let { a -> for (i in 0 until a.length()) seen.add(a.getLong(i)) }
        return ShareSubscription(
            id = o.optString("id"),
            name = o.optString("name"),
            url = o.optString("url"),
            password = o.optString("password").takeIf { it.isNotEmpty() },
            seenFsIds = seen,
            seenTruncated = o.optBoolean("seenTruncated", false),
            createdAt = o.optLong("createdAt"),
            lastCheckedAt = o.optLong("lastCheckedAt"),
            lastSeenCount = o.optInt("lastSeenCount"),
            invalid = o.optBoolean("invalid", false),
            invalidReason = o.optString("invalidReason").takeIf { it.isNotEmpty() },
            invalidSince = o.optLong("invalidSince"),
            syncTargetDir = o.optString("syncTargetDir"),
        )
    }

    // ───────── 供存档备份/恢复（模块 B）整体导出/导入 ─────────

    /** 导出订阅数组 JSON 文本（存档包内嵌） */
    fun exportJsonString(): String {
        ensureLoaded()
        val arr = JSONArray()
        cache.values.sortedBy { it.createdAt }.forEach { arr.put(toJson(it)) }
        return arr.toString()
    }

    /**
     * 存档**合并**导入（新者胜 + 并集，§模块 B 全量同步）：按 id 与本机比对——
     * 远端独有 → 新增；同 id → 取 `lastCheckedAt`（相同再比 `createdAt`）更新的一方，本机更新则保留不动；
     * 本机独有 → 保留。**不传播删除**（本机删掉的、若云端仍在会被并回来，删除由用户在列表自行管理）。
     * 返回新增/更新条数。
     */
    fun mergeJsonString(json: String): MergeSummary {
        ensureLoaded()
        val arr = try {
            JSONArray(json)
        } catch (e: Exception) {
            Logger.w(TAG, "订阅存档解析失败", e)
            return MergeSummary(0, 0)
        }
        var added = 0
        var updated = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val remote = fromJson(o)
            if (remote.id.isEmpty()) continue
            val current = cache[remote.id]
            if (current == null) {
                cache[remote.id] = remote
                added++
            } else {
                val remoteNewer = remote.lastCheckedAt > current.lastCheckedAt ||
                    (remote.lastCheckedAt == current.lastCheckedAt && remote.createdAt > current.createdAt)
                if (remoteNewer) {
                    cache[remote.id] = remote
                    updated++
                }
            }
        }
        if (added + updated > 0) persist()
        return MergeSummary(added, updated)
    }

    /** 一次合并的结果：新增 [added] 条、以远端覆盖本机 [updated] 条 */
    data class MergeSummary(val added: Int, val updated: Int)
}
