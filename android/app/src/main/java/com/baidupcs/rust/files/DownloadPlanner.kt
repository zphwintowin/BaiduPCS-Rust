package com.baidupcs.rust.files

import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.core.FileEntry
import com.baidupcs.rust.data.AppSettings
import com.baidupcs.rust.data.ArchiveVisibility
import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.SafCopy
import com.baidupcs.rust.data.SettingsStore
import com.baidupcs.rust.download.DownloadRepository
import com.baidupcs.rust.download.DownloadRequest
import com.baidupcs.rust.ui.BaseActivity
import java.io.File

/**
 * 下载「计划层」：把「用户选中的一个或多个条目」翻译成「一串待提交的叶子任务」。
 *
 * 职责边界：只做**枚举 + 拍平 + 落盘路径规划**，不弹框、不改 UI 状态、不订阅进度
 * （那些在 `FilesActivity` 的 `onFolderDownload` / `batchDownload` 一带）。因此这里的函数
 * 只需要 (凭据, 设置快照, 条目) 三个入参，不读 Activity 的任何字段——枚举一次要发几十次网络请求，
 * 一旦顺带读页内状态，就再也没法单测，也没法在多选批量和单目录两条链路里复用。
 *
 * 踩过的坑：`settingsStore.load()` 原来写在 BFS 的最内层循环里，每处理一个文件就读一次 SharedPreferences
 * 快照。语义等价（设置不会在枚举中途变），但把快照提成入参后，这条链路的线程边界就清楚了：
 * 枚举全程只碰 IO 与网络，回到主线程才碰 UI。
 */

/** 枚举结果：叶子文件（条目 + 相对 rootDir 的路径）、总字节、无法访问而跳过的子目录数、是否因超限中止 */
internal data class FolderEnum(
    val files: List<Pair<FileEntry, String>>,
    val totalBytes: Long,
    val skippedDirs: Int,
    val truncated: Boolean,
)

/** 批量下载拍平后的一项：叶子文件 + 相对所选下载根的落盘路径（目录项含顶层文件夹名）+ 分组键（目录=其 path，散文件=null） */
internal data class DownloadPlan(val leaf: FileEntry, val storeRel: String, val folderRoot: String?)

/** 批量下载统计结果：待下载清单、总字节、无法访问跳过的目录数、是否因超限截断 */
internal data class BatchPlan(val plans: List<DownloadPlan>, val bytes: Long, val skippedDirs: Int, val truncated: Boolean)

/**
 * 客户端递归枚举 [rootDir] 下全部文件（FFI 无文件夹导出，故 BFS 逐目录翻页 [CoreBridge.listFilesCore]）。
 *
 * 只收集**文件**：空目录不计（不入队、不创建）。队列携 `(目录 path, 相对 rootDir 的目录前缀, 深度)`，
 * 文件 relPath = 前缀 + 文件名。防护栏：文件数超 [FilesActivity.MAX_FOLDER_FILES] 即 truncated 停止一切；深度超
 * [FilesActivity.MAX_FOLDER_DEPTH] 的子目录不再下钻并置 truncated；某目录首页列举即报错计 [FolderEnum.skippedDirs]、跳过该子树。
 * 多次阻塞网络调用，须在 IO 线程调（见 `FilesActivity.startFolderDownload`）。
 */
internal suspend fun enumerateFolder(store: SettingsStore, c: BaiduCredentials, rootDir: String): FolderEnum {
    val files = ArrayList<Pair<FileEntry, String>>()
    var totalBytes = 0L
    var skipped = 0
    var truncated = false
    val queue = ArrayDeque<Triple<String, String, Int>>()
    queue.add(Triple(rootDir, "", 0))
    outer@ while (queue.isNotEmpty()) {
        val (dir, relDir, depth) = queue.removeFirst()
        var pageNo = 0
        while (true) {
            pageNo++
            val list = try {
                CoreBridge.listFilesCore(c, dir, pageNo, FilesActivity.PAGE_SIZE)
            } catch (e: Exception) {
                if (pageNo == 1) skipped++
                break
            }
            for (entry in list) {
                // App 托管的备份目录不参与递归展开（无论显隐开关）：整选根目录批量下载时不把存档 zip 卷进去
                if (ArchiveVisibility.isProtectedSubtree(entry.path, store.load())) continue
                if (entry.isDir) {
                    if (depth + 1 >= FilesActivity.MAX_FOLDER_DEPTH) {
                        truncated = true
                        continue
                    }
                    queue.add(Triple(entry.path, "$relDir${entry.filename}/", depth + 1))
                } else {
                    if (files.size >= FilesActivity.MAX_FOLDER_FILES) {
                        truncated = true
                        break@outer
                    }
                    files.add(entry to (relDir + entry.filename))
                    totalBytes += entry.size
                }
            }
            if (list.size < FilesActivity.PAGE_SIZE) break
        }
    }
    return FolderEnum(files, totalBytes, skipped, truncated)
}

/** 把选中项拍平成待下载叶子清单：文件自成一项（folderRoot=null），目录递归后每项挂 folderRoot 归组、relPath 带顶层目录名。须 IO 线程调。 */
internal suspend fun buildDownloadPlans(store: SettingsStore, c: BaiduCredentials, entries: List<FileEntry>): BatchPlan {
    val plans = ArrayList<DownloadPlan>()
    var bytes = 0L
    var skipped = 0
    var truncated = false
    for (e in entries) {
        if (e.isDir) {
            val enum = enumerateFolder(store, c, e.path)
            val folderName = e.path.trimEnd('/').substringAfterLast('/').ifBlank { e.filename }
            for ((leaf, rel) in enum.files) {
                plans.add(DownloadPlan(leaf, "$folderName/$rel", e.path))
                bytes += leaf.size
            }
            skipped += enum.skippedDirs
            truncated = truncated || enum.truncated
        } else {
            plans.add(DownloadPlan(e, e.filename, null))
            bytes += e.size
        }
    }
    return BatchPlan(plans, bytes, skipped, truncated)
}

/**
 * 下载落盘根目录 + 途径判定（模式起始快照；文件夹递归与批量下载共用）。
 * 官方直写开且已授权且能把所选 treeUri 解析成绝对路径 → 直写该目录；否则以私有 Download 作 SAF 中转暂存根。
 * 私有目录都取不到时提示并返回 null。
 */
internal fun BaseActivity.resolveDownloadBase(s: AppSettings, treeUri: String?): Pair<File, Boolean>? {
    val official = s.officialDownload && SafCopy.isAllFilesAccessGranted()
    val absDir = if (official && treeUri != null) SafCopy.treeUriToAbsolutePath(treeUri) else null
    val viaDirectWrite = official && absDir != null
    val baseDir = if (viaDirectWrite) {
        File(absDir!!).apply { mkdirs() }
    } else {
        getExternalFilesDir("Download") ?: getExternalFilesDir(null) ?: run {
            toast("无法获取应用私有目录，下载中止")
            return null
        }
    }
    return baseDir to viaDirectWrite
}

/**
 * 提交单个叶子文件下载：按 [storeRel]（相对 [baseDir] 的落盘路径，含目录层级）建父目录、避让同名（[uniqueFile] 加后缀、绝不覆盖），
 * 复用单文件链（[DownloadRepository.submit]）。[folderRoot] 非空则归入该文件夹聚合卡片，并把本机相对路径写进 relPath（供 SAF 逐级建子目录）。
 * [occupied] 累加本次新选定的 localPath，防同一批内相互撞名。
 */
internal fun BaseActivity.submitDownloadLeaf(
    c: BaiduCredentials,
    leaf: FileEntry,
    baseDir: File,
    storeRel: String,
    viaDirectWrite: Boolean,
    treeUri: String?,
    resume: Boolean,
    walDir: String,
    folderRoot: String?,
    occupied: MutableSet<String>,
) {
    val relFile = File(baseDir, storeRel)
    relFile.parentFile?.mkdirs()
    val destFile = if (relFile.exists() || relFile.absolutePath in occupied) {
        uniqueFile(relFile.parentFile!!, relFile.name, occupied)
    } else {
        relFile
    }
    occupied.add(destFile.absolutePath)
    val resumeId = if (resume) "dl_" + md5Hex(leaf.path) else ""
    DownloadRepository.submit(
        this,
        DownloadRequest(
            id = DownloadRepository.nextTaskId(leaf.path),
            cred = c,
            remotePath = leaf.path,
            filename = leaf.filename,
            localPath = destFile.absolutePath,
            totalSize = leaf.size,
            fsId = leaf.fsId,
            viaDirectWrite = viaDirectWrite,
            treeUri = treeUri,
            resumeEnabled = resume,
            resumeId = resumeId,
            walDir = walDir,
            overwrite = false,
            folderRoot = folderRoot,
            relPath = destFile.absolutePath.removePrefix(baseDir.absolutePath).trimStart('/'),
        ),
    )
}
