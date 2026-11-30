package com.baidupcs.rust.share

import android.content.Context
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.core.FileEntry
import com.baidupcs.rust.core.ShareContext
import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.data.ShareSubscription
import com.baidupcs.rust.data.ShareSyncEntry
import com.baidupcs.rust.data.ShareSyncIndexStore
import com.baidupcs.rust.log.Logger

/**
 * 分享同步的执行层：把用户在两棵树上勾出来的「要同步的」和「要删除的」真正落到网盘。
 *
 * 为什么每个文件都要「先转存到暂存目录、再移动到最终位置」两步：
 * `/share/transfer` 只接受 `fsidlist + path`，**没有 ondup 参数**，落到哪里叫什么名字完全由百度决定
 * （同名会自动改名成 `xxx(1).jpg` 之类）。想要「不覆盖就加 `_1` 版本号」「覆盖就替换」这种确定行为，
 * 只能自己控制最终名字——所以先转存到 `目标目录/.pcs-sync-tmp`，再用 `fileMoveCore(new_name)` 定名。
 *
 * 覆盖语义：勾了覆盖 → 先 `deleteFilesCore` 删掉旧文件（**进百度回收站，可恢复**）再移动，
 * 这样既不依赖 ondup 的覆盖语义，也不会有两份同名文件并存。
 */
class ShareSyncRunner(private val context: Context) {

    /** 一次同步/删除的结果汇总。 */
    data class Summary(
        val synced: Int = 0,
        val deleted: Int = 0,
        val failed: Int = 0,
        val errors: List<String> = emptyList(),
        /** 用户中途按了「取消」：剩余条目一个都没动（已经在动的那个文件会做完）。 */
        val cancelled: Boolean = false,
    ) {
        val isEmpty: Boolean get() = synced == 0 && deleted == 0 && failed == 0
    }

    /**
     * 同步选中的文件（只处理**文件**；目录结构按需自动创建，空目录不会同步）。
     *
     * @param overwrite 勾选「覆盖同名文件」：先删旧文件（进回收站）再放新文件
     * @param shouldStop 返回 true 就停下（不再开始下一个文件）；正在做的那个会做完，索引不会因此丢条目
     * @param onProgress (已完成, 总数, 当前文件名)，在 IO 线程
     */
    suspend fun sync(
        cred: BaiduCredentials,
        shareCtx: ShareContext,
        sub: ShareSubscription,
        targetDir: String,
        files: List<ShareSyncNode>,
        overwrite: Boolean,
        index: ShareSyncIndexStore,
        shouldStop: () -> Boolean = { false },
        onProgress: (done: Int, total: Int, label: String) -> Unit = { _, _, _ -> },
    ): Summary {
        if (files.isEmpty()) return Summary()

        val filled = CoreBridge.ensureUid(cred, CredentialsStore(context))
        val base = normalize(targetDir)
        val stagingDir = "$base/$STAGING_DIR"
        val ensuredDirs = HashSet<String>()
        val listingCache = HashMap<String, List<FileEntry>>()
        val namesByDir = HashMap<String, MutableSet<String>>()

        var synced = 0
        var failed = 0
        var cancelled = false
        val errors = ArrayList<String>()
        var stagingReady = false

        files.forEachIndexed { i, node ->
            // 取消的粒度是「一个文件」：已经开始的那一个会走完，避免留下半截状态；
            // 后面的全部跳过，索引里它们还停在 pending，下次同步会被重新处理。
            if (shouldStop()) {
                cancelled = true
                return@forEachIndexed
            }
            onProgress(i, files.size, node.name)
            val destDir = dirOf(base, node.relPath)

            // 先记后做：这一条从此永远在索引里，最坏也只是 failed，不会变成没人管的逃逸文件。
            index.upsert(
                sub.id,
                ShareSyncEntry(
                    relPath = node.relPath,
                    kind = ShareSyncEntry.KIND_FILE,
                    remotePath = "$destDir/${node.name}",
                    fsId = 0L,
                    size = node.size,
                    sourceFsId = node.fsId,
                    sourceSize = node.size,
                    status = ShareSyncEntry.STATUS_PENDING,
                    syncedAt = System.currentTimeMillis(),
                ),
            )

            val failure = runCatching {
                ensureDir(filled, destDir, ensuredDirs, listingCache)

                val names = namesByDir.getOrPut(destDir) {
                    val listing = listingOf(filled, destDir, listingCache)
                    listing.mapTo(LinkedHashSet()) { it.filename }
                }
                val existing = existingEntry(filled, destDir, node.name, listingCache)

                val finalName = when {
                    existing == null -> node.name
                    overwrite -> {
                        CoreBridge.deleteFilesCore(filled, listOf(existing.path))
                        names.remove(existing.filename)
                        node.name
                    }
                    else -> freeName(node.name, names)
                }

                if (!stagingReady) {
                    ensureDir(filled, stagingDir, ensuredDirs, listingCache)
                    stagingReady = true
                }

                val outcome = CoreBridge.shareTransferCore(filled, shareCtx, listOf(node.fsId), stagingDir)
                if (!outcome.success) {
                    throw IllegalStateException(outcome.error ?: "转存失败")
                }
                val staged = outcome.transferredPaths.firstOrNull()
                    ?: "$stagingDir/${node.name}"
                CoreBridge.fileMoveCore(filled, staged, destDir, finalName, ONDUP_RENAME)

                val finalPath = "$destDir/$finalName"
                // 后台分享同步也会改动网盘目录，不能让文件页继续复用旧快照。
                com.baidupcs.rust.files.FilesPageMemoryCache.invalidate()
                names.add(finalName)
                index.upsert(
                    sub.id,
                    ShareSyncEntry(
                        relPath = node.relPath,
                        kind = ShareSyncEntry.KIND_FILE,
                        remotePath = finalPath,
                        fsId = outcome.transferredFsIds.firstOrNull() ?: 0L,
                        size = node.size,
                        sourceFsId = node.fsId,
                        sourceSize = node.size,
                        status = ShareSyncEntry.STATUS_DONE,
                        syncedAt = System.currentTimeMillis(),
                    ),
                )
                synced++
            }.exceptionOrNull()

            if (failure != null) {
                failed++
                val message = "${node.relPath}：${failure.message?.take(120) ?: "同步失败"}"
                errors.add(message)
                Logger.w(TAG, "同步失败 $message", failure)
                index.upsert(
                    sub.id,
                    ShareSyncEntry(
                        relPath = node.relPath,
                        kind = ShareSyncEntry.KIND_FILE,
                        remotePath = "$destDir/${node.name}",
                        fsId = 0L,
                        size = node.size,
                        sourceFsId = node.fsId,
                        sourceSize = node.size,
                        status = ShareSyncEntry.STATUS_FAILED,
                        syncedAt = System.currentTimeMillis(),
                    ),
                )
            }
        }

        // 暂存目录清空：里面的东西都已经被移动走了，删掉不占空间（失败残留也一并清掉）。
        if (stagingReady) {
            runCatching { CoreBridge.deleteFilesCore(filled, listOf(stagingDir)) }
                .onFailure { Logger.w(TAG, "暂存目录清理失败（无害，下轮会复用）", it) }
        }

        Logger.i(TAG, "同步${if (cancelled) "已取消" else "完成"}：${sub.name.take(40)} 新增 $synced、失败 $failed（目标 $base）")
        return Summary(synced = synced, failed = failed, errors = errors, cancelled = cancelled)
    }

    /**
     * 删除用户在上方旧索引树上勾选的条目（目录递归删除，**不可撤销**，但百度侧会进回收站）。
     * 成功后从索引里摘掉这些条目（含被删目录下的所有子条目）。
     */
    suspend fun delete(
        cred: BaiduCredentials,
        sub: ShareSubscription,
        entries: List<ShareSyncEntry>,
        index: ShareSyncIndexStore,
        shouldStop: () -> Boolean = { false },
        onProgress: (done: Int, total: Int, label: String) -> Unit = { _, _, _ -> },
    ): Summary {
        if (entries.isEmpty()) return Summary()

        val filled = CoreBridge.ensureUid(cred, CredentialsStore(context))
        var deleted = 0
        var failed = 0
        var cancelled = false
        val errors = ArrayList<String>()

        // 目录删除会连带删掉子条目，所以按路径前缀归并：只把「最上层的」发给接口，
        // 避免「先删目录、再删已被删掉的文件」这种必然失败的请求。
        val paths = mutableListOf<String>()
        entries.sortedBy { it.remotePath.length }.forEach { entry ->
            val covered = paths.any { entry.remotePath.startsWith("$it/") }
            if (!covered && entry.remotePath.isNotEmpty()) paths.add(entry.remotePath)
        }

        onProgress(0, paths.size, "准备删除")
        paths.forEachIndexed { i, path ->
            if (shouldStop()) {
                cancelled = true
                return@forEachIndexed
            }
            onProgress(i, paths.size, path.substringAfterLast('/'))
            runCatching { CoreBridge.deleteFilesCore(filled, listOf(path)) }
                .onSuccess { deleted++ }
                .onFailure { e ->
                    failed++
                    val message = "$path：${e.message?.take(120) ?: "删除失败"}"
                    errors.add(message)
                    Logger.w(TAG, "删除失败 $message", e)
                }
        }

        if (deleted > 0) {
            // 只增不减的例外：这里是「用户明确勾选删除」，属于允许变少的唯一场景。
            // 目录被删时其下所有条目也一并摘掉，否则索引里会留下一批指向已不存在文件的幽灵条目。
            val roots = entries.map { it.relPath }
            val toDrop = index.entries(sub.id)
                .map { it.relPath }
                .filter { rel -> roots.any { root -> rel == root || rel.startsWith("$root/") } }
            index.remove(sub.id, toDrop)
        }

        Logger.i(TAG, "删除${if (cancelled) "已取消" else "完成"}：${sub.name.take(40)} 成功 $deleted、失败 $failed")
        return Summary(deleted = deleted, failed = failed, errors = errors, cancelled = cancelled)
    }

    // ------------------------------------------------------------------ 内部

    private suspend fun ensureDir(
        cred: BaiduCredentials,
        dir: String,
        ensured: MutableSet<String>,
        cache: HashMap<String, List<FileEntry>>,
    ) {
        if (dir.isEmpty() || dir == "/") return
        if (!ensured.add(dir)) return
        // 自顶向下逐级创建：百度 createFolder 对已存在的目录会报错，所以逐级判断存在性。
        // 存在性判断复用 listing 缓存，否则一个深层目录会为每一级都要打一次接口。
        val segments = dir.trim('/').split('/').filter { it.isNotEmpty() }
        var current = ""
        segments.forEach { seg ->
            val parent = current.ifEmpty { "/" }
            val exists = runCatching {
                listingOf(cred, parent, cache).any { it.isDir && it.filename == seg }
            }.getOrDefault(false)
            current = "$current/$seg"
            if (!exists) {
                runCatching { CoreBridge.createFolderCore(cred, current) }
                    .onFailure { Logger.w(TAG, "创建目录失败（可能已存在）$current", it) }
            }
        }
    }

    private suspend fun listingOf(
        cred: BaiduCredentials,
        dir: String,
        cache: HashMap<String, List<FileEntry>>,
    ): List<FileEntry> {
        cache[dir]?.let { return it }
        val all = ArrayList<FileEntry>()
        var page = 1
        while (true) {
            val batch = CoreBridge.listFilesCore(cred, dir, page, PAGE_SIZE)
            if (batch.isEmpty()) break
            all.addAll(batch)
            if (batch.size < PAGE_SIZE) break
            page++
            if (page > MAX_PAGES) break
        }
        cache[dir] = all
        return all
    }

    private suspend fun existingEntry(
        cred: BaiduCredentials,
        dir: String,
        name: String,
        cache: HashMap<String, List<FileEntry>>,
    ): FileEntry? = listingOf(cred, dir, cache).firstOrNull { it.filename == name }

    /** `a.jpg` → `a_1.jpg`、`a_2.jpg`… 取第一个没被占用的。 */
    private fun freeName(name: String, used: Set<String>): String {
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 1
        while (n < MAX_VERSION) {
            val candidate = "${base}_$n$ext"
            if (candidate !in used) return candidate
            n++
        }
        return "${base}_$n$ext"
    }

    private fun normalize(dir: String): String {
        val trimmed = dir.trim().trimEnd('/')
        return if (trimmed.startsWith("/")) trimmed else "/$trimmed"
    }

    private fun dirOf(base: String, relPath: String): String {
        val parent = relPath.substringBeforeLast('/', "")
        return if (parent.isEmpty()) base else "$base/$parent"
    }

    companion object {
        private const val TAG = "ShareSyncRunner"

        /** 转存暂存目录（位于目标目录下，正常同步结束后会被删除）。 */
        const val STAGING_DIR = ".pcs-sync-tmp"

        /** 百度 ondup：1 = 重命名保留两份，3 = 覆盖。这里先删旧再移动，固定用 1。 */
        private const val ONDUP_RENAME = 1

        private const val PAGE_SIZE = 200
        private const val MAX_PAGES = 50
        private const val MAX_VERSION = 999
    }
}
