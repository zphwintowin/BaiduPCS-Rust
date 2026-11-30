package com.baidupcs.rust.files

import android.content.Context
import com.baidupcs.rust.ui.PreviewSupport
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * **「打开」用的临时查看缓存**：对齐原生百度网盘 App 的交互——点一下文件就调系统查看器，
 * 还没在本机的就先下到**缓存目录**再看，不强迫用户先走一遍「下载到本机」。
 *
 * 落点为什么是 `cacheDir/preview/<远端路径哈希>/<原文件名>`：
 * - **Google 推荐的缓存位置是 `Context.getCacheDir()`**（内部缓存，系统「清除缓存」/低存储时会回收）；
 *   这里再套一层独立子目录 `preview`，本 App 自己的「清理查看缓存」只删这一棵子树，
 *   绝不误删其它模块（`code_cache`、`downloads_resume` 之类）或别的 App 的缓存；
 * - **每条远端路径一个子目录**（哈希命名，规避同名/非法字符/路径穿越），里面直接用**原文件名**落盘：
 *   系统查看器拿到的展示名、扩展名就是用户认识的那个名字，不走 `xxx(1).tmp` 这类丑名；
 * - 加密文件由下载服务收尾时解密回原名（见 [com.baidupcs.rust.download.DownloadService]），
 *   解密产物也落在同一子目录里，故「命中缓存」只看目录里有没有成品文件，不依赖确切文件名。
 *
 * 淘汰策略（无后台 GC、无持久化索引，纯按目录 mtime 推 LRU）：
 * - 每次准备新缓存前调用 [prepare]，顺手做一遍 [evict]：**超过 7 天未用**或**总量超 [MAX_BYTES]** 的子目录
 *   按最久未用优先删（正在准备的那条始终保留）；
 * - `markUsed` 在命中/打开成功时把文件与目录 mtime 刷成当前时间，LRU 才靠得住；
 * - 用户在「系统设置 → 查看缓存」里可一键 [clear] 全清（系统「清除缓存」同样等效）。
 *
 * 这里只做文件系统层面的准备与统计，**不碰下载管线**：真正的下载仍由前台服务按
 * [com.baidupcs.rust.download.DownloadRequest.previewCache] 快照执行（复用分片/续传/进度/通知/解密）。
 */
object PreviewCache {

    /** 缓存根目录名：独立子目录，防止本 App 自己的清理误伤其它模块的缓存 */
    private const val DIR_NAME = "preview"

    /** 缓存总量上限（超出按 LRU 淘汰最久未用的） */
    const val MAX_BYTES = 300L * 1024 * 1024

    /** 最长保留期：超过这个时间没被打开过的缓存直接回收 */
    const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    /** 引擎半成品后缀（见 backend `build_download_temp_path`）：绝不算「已缓存成品」 */
    private const val PARTIAL_SUFFIX = ".downloading"

    /** [prepare] 的结果：`hit=true` 表示目录里已有可用的成品，直接打开即可 */
    data class Prepared(val file: File, val hit: Boolean)

    /** 缓存占用统计（文件数 + 字节数），供设置页展示 */
    data class Stats(val count: Int, val bytes: Long)

    /** 缓存根目录（可能尚未创建） */
    fun root(context: Context): File = File(context.cacheDir, DIR_NAME)

    /**
     * 为一次「打开」准备本地文件：命中缓存直接返回（[Prepared.hit]），否则给出引擎要写的目标路径。
     *
     * @param expectedSize 远端文件大小；> 0 时用于校验缓存是否完整（尺寸不符当作未缓存，删掉重下）
     * @return 目录建不出来（存储满/权限异常）时返回 null，调用方应报错而不是硬开
     */
    fun prepare(context: Context, remotePath: String, filename: String, expectedSize: Long): Prepared? {
        val rootDir = root(context)
        if (!rootDir.isDirectory && !rootDir.mkdirs()) return null
        val dir = File(rootDir, cacheKey(remotePath))
        if (!dir.isDirectory && !dir.mkdirs()) return null

        val cached = pickCached(dir)
        if (cached != null) {
            // 远端大小已知时校验长度：中断/旧版本残料尺寸对不上就当作未缓存（清掉重下）
            if (expectedSize <= 0 || cached.length() == expectedSize) {
                markUsed(cached)
                return Prepared(cached, true)
            }
        }
        // 未命中：清空本目录里的旧文件，让引擎从零写（避免残料与新内容混在一起）
        dir.listFiles()?.forEach { runCatching { it.delete() } }
        evict(context, keepDir = dir)
        return Prepared(File(dir, safeName(filename)), false)
    }

    /**
     * 只读查询：缓存里有没有可直接打开的成品。
     *
     * 与 [prepare] 的区别是**不建目录、不清残料、不淘汰**——调用方（文件页）只是想在下载前
     * 判断一下"这份是不是已经在本地了"，顺手决定要不要改成在线播放。写盘/清理的决策仍留在
     * [prepare] 里，两处职责不混。
     *
     * @param expectedSize > 0 时校验长度，尺寸不符视为未缓存（可能是中断残料）
     */
    fun lookup(context: Context, remotePath: String, expectedSize: Long): File? {
        val dir = File(root(context), cacheKey(remotePath))
        if (!dir.isDirectory) return null
        val cached = pickCached(dir) ?: return null
        if (expectedSize > 0 && cached.length() != expectedSize) return null
        markUsed(cached)
        return cached
    }

    /** 命中/打开成功后刷新 LRU 时间戳（缓存文件自身的 mtime 是淘汰排序的唯一依据） */
    fun markUsed(file: File) {
        runCatching { file.setLastModified(System.currentTimeMillis()) }
    }

    /** 当前缓存占用（文件数 + 字节数，含半成品残料——它们确实占着空间） */
    fun stats(context: Context): Stats {
        val dirs = root(context).listFiles()?.filter { it.isDirectory } ?: return Stats(0, 0)
        var count = 0
        var bytes = 0L
        dirs.forEach { d ->
            d.listFiles()?.forEach { f ->
                if (f.isFile) {
                    count++
                    bytes += f.length()
                }
            }
        }
        return Stats(count, bytes)
    }

    /** 清空整棵缓存子树（用户显式触发；返回 true 表示确认已清空） */
    fun clear(context: Context): Boolean {
        val rootDir = root(context)
        deleteRecursively(rootDir)
        return !rootDir.exists()
    }

    /**
     * 惰性淘汰：**只在需要的地方调用**（准备打开新文件、从查看器返回文件页），不跑后台任务、不注册监控。
     *
     * LRU 的唯一依据是**缓存文件自己的 mtime**（[markUsed] 在每次命中时刷新它）。
     * 刻意不维护内存里的「路径 → 访问时间」哈希表：缓存条目是几十个的量级，每次重新扫一遍目录元数据，
     * 比维护一张要同步、要加锁、进程重启就失效的表便宜得多，也不会出现"表里记的时间和磁盘不一致"。
     *
     * 三条清理规则，按顺序：
     * 1. **视频一律不留**——视频预览走转码流在线播放（不落盘）；只有加密视频为了解密会临时落一份，
     *    这里把它当垃圾清掉，保证"下次预览重新取"，也不让解密后的明文长期躺在缓存里；
     * 2. 超过 [MAX_AGE_MS] 没被打开过的条目、以及只剩半成品/空壳的目录；
     * 3. 仍超 [MAX_BYTES] 就按 mtime 从旧到新删，直到回落到上限以内。
     *
     * [keepDir] 是本次正在准备的目录，永不清（否则刚建好就被自己删掉）；
     * [extraBytes] 用于"我马上要写这么大"的预占，避免写完才发现超限。
     */
    fun evict(context: Context, keepDir: File? = null, extraBytes: Long = 0L) {
        val dirs = root(context).listFiles()?.filter { it.isDirectory } ?: return
        val now = System.currentTimeMillis()
        var total = 0L
        val alive = ArrayList<Entry>(dirs.size)
        for (dir in dirs) {
            val keep = keepDir != null && dir.absolutePath == keepDir.absolutePath
            val file = pickCached(dir)
            if (file == null) {
                // 半成品（被中断的下载）与空壳：留着只会占空间
                if (!keep && deleteEntry(dir)) continue
                continue
            }
            val bytes = file.length()
            val usedAt = file.lastModified()
            val isVideo = PreviewSupport.kindOf(file.name) == PreviewSupport.Kind.VIDEO
            if (!keep && (isVideo || now - usedAt > MAX_AGE_MS)) {
                if (deleteEntry(dir)) continue
            }
            total += bytes
            alive += Entry(dir, usedAt, bytes)
        }
        total += extraBytes
        if (total <= MAX_BYTES) return
        alive.sortBy { it.usedAt }
        for (entry in alive) {
            if (total <= MAX_BYTES) break
            if (keepDir != null && entry.dir.absolutePath == keepDir.absolutePath) continue
            if (deleteEntry(entry.dir)) total -= entry.bytes
        }
    }

    /** 淘汰候选项：目录 + 最近使用时间（成品文件的 mtime）+ 占用的字节数 */
    private class Entry(val dir: File, val usedAt: Long, val bytes: Long)

    /** 目录内的成品文件：非空、非引擎半成品（加密件解密后也会落在同目录，名字变化不影响命中） */
    private fun pickCached(dir: File): File? =
        dir.listFiles()?.firstOrNull {
            it.isFile && it.length() > 0 && !it.name.endsWith(PARTIAL_SUFFIX)
        }

    /** 删一个缓存条目（目录 + 里面的成品/残料）；返回 true 表示它已经不在了 */
    private fun deleteEntry(dir: File): Boolean = deleteRecursively(dir)

    private fun deleteRecursively(file: File): Boolean {
        if (file.isDirectory) {
            file.listFiles()?.forEach { deleteRecursively(it) }
        }
        return runCatching { file.delete() }.getOrDefault(false) || !file.exists()
    }

    /** 远端路径 → 稳定的目录名（MD5 十六进制，仅用于命名，非安全用途） */
    private fun cacheKey(remotePath: String): String =
        MessageDigest.getInstance("MD5")
            .digest(remotePath.toByteArray())
            .joinToString("") { String.format(Locale.US, "%02x", it) }

    /** 原名落盘前做最小净化：去掉路径分隔符/控制字符等无法建文件的字符 */
    private fun safeName(filename: String): String {
        val cleaned = filename
            .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_")
            .trim()
            .take(120)
        return cleaned.ifEmpty { "file" }
    }
}
