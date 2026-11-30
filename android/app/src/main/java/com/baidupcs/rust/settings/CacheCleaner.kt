package com.baidupcs.rust.settings

import android.content.Context
import com.baidupcs.rust.data.DownloadRecordStore
import com.baidupcs.rust.download.DownloadRepository
import com.baidupcs.rust.files.PreviewCache
import com.baidupcs.rust.files.ThumbnailCache
import com.baidupcs.rust.log.Logger
import com.baidupcs.rust.upload.UploadRepository
import java.io.File

/**
 * **设置页「清理缓存」的落地实现**：按类别统计占用、按用户勾选清理。
 *
 * 为什么放在 `settings/` 而不是 `data/` 或某个业务包：它同时要碰预览缓存（files 包）、下载记录
 * （download 包）、上传暂存（upload 包）与日志（log 包），落在任何一个业务包里都会造出跨业务包的
 * 反向依赖；`settings/` 本来就是"什么都要知道一点"的编排层，放这里依赖方向才不乱。
 *
 * 分类原则（[Target]）：**删了不影响功能**的进默认勾选；**删了会丢状态**的（断点续传）单独一项；
 * **删了会丢用户数据**的（已下载成品）默认不勾、且要二次确认。
 *
 * 关键取舍：
 * - 只删本 App 私有目录里的东西，`cacheDir` 下系统托管的 `WebView` / `Crash Reports` / `code_cache`
 *   一律不碰（[others] 的排除名单）——那些删了要么会被系统重建、要么属于系统诊断数据；
 * - 「下载的文件」不是缓存，但用户确实会想清：清完同步把对应**下载记录**移除，避免列表里留下
 *   点开就报错的幽灵条目（文件先没、记录后删，与 `DownloadRepository.purgeNow` 的约定一致）；
 * - 有进行中的传输时，「续传数据」与「下载的文件」自动跳过（[Outcome.skipped]），
 *   否则等于把正在写的文件从底下抽走。
 */
object CacheCleaner {

    private const val TAG = "CacheCleaner"

    /** 可清理的类别。文案直接给用户看，`checkedByDefault` 决定弹窗初始勾选状态。 */
    enum class Target(
        val title: String,
        val note: String,
        val checkedByDefault: Boolean,
    ) {
        PREVIEW(
            title = "预览缓存",
            note = "浏览时点「打开」临时下载的副本，下次打开会重新缓存",
            checkedByDefault = true,
        ),
        THUMBNAILS(
            title = "图片和视频缩略图",
            note = "列表中加载过的微缩图；清理后下次浏览会重新加载",
            checkedByDefault = true,
        ),
        LOGS(
            title = "日志",
            note = "运行日志、崩溃日志与导出的日志包；清掉就没了诊断线索",
            checkedByDefault = true,
        ),
        UPLOAD_STAGING(
            title = "上传暂存",
            note = "上传前落在私有目录的临时副本，正常上传完会自动删",
            checkedByDefault = true,
        ),
        RESUME(
            title = "断点续传数据",
            note = "下载/上传的分片进度记录；清掉后未完成的任务要从头开始",
            checkedByDefault = true,
        ),
        OTHERS(
            title = "其他临时文件",
            note = "JNA 解压产物、归档临时包等，用到时会自动重建",
            checkedByDefault = true,
        ),
        DOWNLOADS(
            title = "下载的文件",
            note = "已下载到 App 私有目录的成品；删除后需要重新下载（网盘原件不受影响）",
            checkedByDefault = false,
        ),
    }

    /**
     * 某一类的占用（文件数 + 字节数 + 子目录数）。
     *
     * `dirs` 单独计的用途：下载文件夹后成品被移走/删掉，会留下成片的空目录（占空间不多但看着脏），
     * 这类"只有空目录"的类别 `bytes == 0` 却仍然值得清，所以 [isEmpty] 把目录也算进来。
     */
    data class Usage(val count: Int, val bytes: Long, val dirs: Int = 0) {
        val isEmpty: Boolean get() = count == 0 && bytes == 0L && dirs == 0
    }

    /**
     * 一次清理的结果。
     *
     * @param count/bytes 按"清理前统计"累加，即用户实际释放的量
     * @param failed 删不掉的文件数（正被占用/权限）
     * @param skipped 因为有进行中的传输而被跳过的类别
     */
    data class Outcome(
        val count: Int,
        val bytes: Long,
        val failed: Int,
        val skipped: Set<Target>,
    )

    // ------------------------------------------------------------------ 统计

    fun usageAll(context: Context): Map<Target, Usage> =
        Target.values().associateWith { usage(context, it) }

    fun usage(context: Context, target: Target): Usage = when (target) {
        Target.PREVIEW -> PreviewCache.stats(context).let { Usage(it.count, it.bytes) }
        Target.THUMBNAILS -> statsOf(ThumbnailCache.directory(context))
        Target.LOGS -> statsOf(logDir(context), exportedLogDir(context))
        Target.UPLOAD_STAGING -> statsOf(uploadStagingDir(context))
        Target.RESUME -> statsOf(downloadResumeDir(context), uploadResumeDir(context))
        Target.OTHERS -> statsOf(*others(context).toTypedArray())
        Target.DOWNLOADS -> statsOf(downloadsDir(context))
    }

    // ------------------------------------------------------------------ 清理

    /**
     * 按用户勾选清理。**必须在 IO 线程调用**（会遍历目录、可能删大文件）。
     *
     * @param targets 用户勾选的类别；空集合等于什么都不做
     */
    fun clear(context: Context, targets: Set<Target>): Outcome {
        if (targets.isEmpty()) return Outcome(0, 0L, 0, emptySet())

        val app = context.applicationContext
        val transfers = runCatching { DownloadRepository.activeCount() + UploadRepository.activeCount() }
            .getOrDefault(0)
        // 有在飞任务时，续传数据与成品目录都在被写：跳过而不是硬删
        val skipped = buildSet {
            if (transfers > 0) {
                if (Target.RESUME in targets) add(Target.RESUME)
                if (Target.DOWNLOADS in targets) add(Target.DOWNLOADS)
            }
        }

        var count = 0
        var bytes = 0L
        var failed = 0
        for (target in Target.values()) {
            if (target !in targets || target in skipped) continue
            val before = usage(app, target)
            val failures = when (target) {
                Target.PREVIEW -> {
                    // 复用 PreviewCache 自己的 clear：它知道半成品后缀与目录层级
                    if (PreviewCache.clear(app)) 0 else before.count
                }
                Target.THUMBNAILS -> deleteAll(ThumbnailCache.directory(app))
                Target.LOGS -> {
                    // 删完不再手动重建目录：Logger 每次写盘前会 ensureDir（init 有 inited 闸门，建不了第二次）。
                    // 这里的 Logger.i 只在详细档开启时才落盘，因此清理后目录可能一直不存在，属正常。
                    val f = deleteAll(logDir(app), exportedLogDir(app))
                    Logger.i(TAG, "用户清理了日志：释放 ${before.bytes} 字节 / ${before.count} 个文件")
                    f
                }
                Target.UPLOAD_STAGING -> deleteAll(uploadStagingDir(app))
                Target.RESUME -> deleteAll(downloadResumeDir(app), uploadResumeDir(app))
                Target.OTHERS -> deleteAll(*others(app).toTypedArray())
                Target.DOWNLOADS -> {
                    // 顺序：先删文件，再摘记录（记录里留着指向已删文件的 localPath 只会造成幽灵条目）
                    val f = deleteAll(downloadsDir(app))
                    purgeDownloadRecords(app)
                    f
                }
            }
            failed += failures
            // failures 里可能混着"目录删不掉"，按文件数折算释放量，避免出现负值或超过实际
            val deleted = if (failures >= before.count) 0 else before.count - failures
            count += deleted
            if (before.count > 0) bytes += before.bytes * deleted / before.count
        }
        return Outcome(count, bytes, failed, skipped)
    }

    // ------------------------------------------------------------------ 路径

    private fun logDir(context: Context): File = File(context.filesDir, "logs")

    private fun exportedLogDir(context: Context): File = File(context.cacheDir, "logs")

    private fun uploadStagingDir(context: Context): File? = context.getExternalFilesDir("Upload")

    private fun downloadsDir(context: Context): File? = context.getExternalFilesDir("Download")

    private fun downloadResumeDir(context: Context): File = File(context.filesDir, "downloads_resume")

    private fun uploadResumeDir(context: Context): File = File(context.filesDir, "uploads_resume")

    /**
     * `cacheDir` 下"剩下的、本 App 自己的"临时物：`jna-*`（JNA 解压的原生库，下次用到会重新解）、
     * `data/`（运行时临时数据）以及根目录散落的归档 zip / wal 分片。
     *
     * 排除名单里的都是系统或 WebView 托管的目录：删了要么立刻被重建、要么属于系统诊断，
     * 不归我们管也不该由我们的按钮去删。
     */
    private fun others(context: Context): List<File> {
        val root = context.cacheDir ?: return emptyList()
        val managed = setOf("preview", "thumbnails", "logs", "WebView", "code_cache", "Crash Reports")
        return root.listFiles()?.filter { it.name !in managed } ?: emptyList()
    }

    // ------------------------------------------------------------------ 文件操作

    /** 递归统计文件数/字节数/子目录数；目录不存在或不可读时返回零 */
    private fun statsOf(vararg targets: File?): Usage {
        var count = 0
        var bytes = 0L
        var dirs = 0
        targets.filterNotNull().forEach { target ->
            when {
                target.isFile -> {
                    count++
                    bytes += target.length()
                }
                target.isDirectory -> {
                    target.walkTopDown().forEach { node ->
                        if (node.isDirectory) {
                            // walkTopDown 会把起点自己也算进来，那不是"子目录"
                            if (node.absolutePath != target.absolutePath) dirs++
                        } else {
                            count++
                            bytes += node.length()
                        }
                    }
                }
            }
        }
        return Usage(count, bytes, dirs)
    }

    /**
     * 递归删除，返回删不掉的文件/目录数。
     *
     * 必须自己递归而不是 `walkBottomUp { it.delete() }`：目录本身也要删（否则只剩空壳，
     * 下次统计还是"有东西"，用户会觉得没清干净），而遍历过程中删目录会让 walker 拿到过期目录项。
     */
    private fun deleteAll(vararg targets: File?): Int {
        var failed = 0
        targets.filterNotNull().forEach { target ->
            if (!target.exists()) return@forEach
            failed += deleteTree(target)
        }
        return failed
    }

    private fun deleteTree(node: File): Int {
        var failed = 0
        if (node.isDirectory) {
            node.listFiles()?.forEach { child -> failed += deleteTree(child) }
        }
        // 子项删完再删自己：删不掉（仍被写/权限不足）就记一次，别中断整轮清理
        if (node.exists() && !runCatching { node.delete() }.getOrDefault(false) && node.exists()) failed++
        return failed
    }

    /**
     * 摘掉指向"已删成品"的下载记录：`App 私有 Download 目录` 下的记录全部硬删。
     *
     * 只处理落在该目录下的记录；用户自选 SAF 目录下载的成品不在本 App 私有目录，
     * 不归这个按钮管（删外置存储的文件需要 SAF 授权，也不该悄悄做）。
     */
    private fun purgeDownloadRecords(context: Context) {
        val dir = downloadsDir(context) ?: return
        val prefix = dir.absolutePath + File.separator
        val store = DownloadRecordStore(context)
        store.loadAll()
            .filter { it.localPath.startsWith(prefix) }
            .forEach { record -> runCatching { DownloadRepository.purgeNow(record.id) } }
    }
}
