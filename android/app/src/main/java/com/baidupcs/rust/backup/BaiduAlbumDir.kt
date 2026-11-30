package com.baidupcs.rust.backup

import android.os.Build
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.data.BaiduCredentials

/**
 * 与百度网盘 App 的「相册备份」目录对齐。
 *
 * 百度网盘 App 的相册备份写在根目录下一个**以设备型号命名的目录**里，名字形如 `来自：2206123SC`
 * （`Build.MODEL`；小米机型即机型代号），目录内部**原样还原手机上的相对目录**：
 *
 * ```
 * /来自：2206123SC/DCIM/Camera/IMG_20261030_101500.jpg
 * /来自：2206123SC/DCIM/Screenshots/Screenshot_2026-10-30-17-42-16-586_com.tencent.mobileqq.jpg
 * ```
 *
 * 以上是 2026-10-30 在真机（model 2206123SC）上用本 App 的文件列表逐层核对过的：**没有日期子目录、
 * 也不把相册摊平成一层**——百度 App 直接把 `RELATIVE_PATH`（`DCIM/Camera/`、`Pictures/WeiXin/`…）搬过去，
 * 文件名保持 MediaStore 的 `DISPLAY_NAME`。对应 [BackupConfig.GROUP_MIRROR]。
 *
 * 即便如此，这里**不硬编码**目录名：换机、改机名、百度 App 版本迭代都可能变，全部靠读网盘现状反推——
 * - 目录名从 [Build.MODEL] 推，再实地列根目录认领（[matchDeviceDir]，兼容带/不带 `来自：` 前缀）；
 * - 子目录结构看该目录里已有的子目录名（[detectGroupBy]）：认得出 `DCIM`/`Pictures` 这类本地顶层目录就是
 *   [BackupConfig.GROUP_MIRROR]，认得出日期/月份就是按日期分，都不像就当相册名（早期版本形态）。
 *
 * 之所以用"探测"而不是"写死百度 App 的规则"：百度没公开相册备份的接口与目录约定，App 版本间还会变
 * （早期按日期、后来按相册、现在是还原本机目录）。读现状是唯一能对齐且不随版本失配的做法；探测不到时
 * 由 UI 让用户手选。
 */
object BaiduAlbumDir {

    /** 百度网盘 App 给"本机的相册备份目录"加的前缀（全角冒号，网盘路径允许）。 */
    const val DEVICE_DIR_PREFIX = "来自："

    private const val PAGE_SIZE = 1000

    /** 目录最多翻几页（每页 1000）——目录下几百个条目已属极端，上限只为防死循环。 */
    private const val MAX_PAGES = 3

    /** 一天的日期目录：`2024-10-30` / `2024_10_30` / `2024年10月30日`。 */
    private val DAY_PATTERN = Regex("^\\d{4}[-_.年]\\d{1,2}[-_.月]\\d{1,2}日?$")

    /** 月目录：`2024-10` / `2024年10月`。 */
    private val MONTH_PATTERN = Regex("^\\d{4}[-_.年]\\d{1,2}月?$")

    /**
     * 手机共享存储的顶层目录名。百度 App 的备份目录里出现这些名字，说明它是**还原本机目录**结构
     * （[BackupConfig.GROUP_MIRROR]），而不是按相册名摊平。
     */
    private val DEVICE_TOP_DIRS = setOf(
        "DCIM", "Pictures", "Download", "Downloads", "Movies", "Music",
        "Documents", "Android", "相册", "Camera", "Screenshots",
    )

    /**
     * 本机型号名（已清理成合法的网盘路径片段）。
     *
     * 优先 [Build.MODEL]（多数国产 ROM 直接放机型代号，如 `2206123SC`）；
     * 个别定制 ROM 的 MODEL 为空，退 [Build.DEVICE]。仍为空则返回空串，由 UI 提示用户手填。
     */
    fun localModelName(): String {
        val raw = Build.MODEL?.trim().orEmpty().ifEmpty { Build.DEVICE?.trim().orEmpty() }
        return sanitize(raw)
    }

    /** 网盘根目录下的全部**目录**名（不含 `/` 前缀）。拉取失败时返回空表；调用方按"没探测到"处理。 */
    suspend fun listRootDirs(cred: BaiduCredentials): List<String> = listDirs(cred, "/")

    /** 严格根目录枚举：备份配置用它区分“目录为空”和“网络查询失败”。 */
    suspend fun listRootDirsStrict(cred: BaiduCredentials): List<String> {
        val out = ArrayList<String>()
        for (page in 1..MAX_PAGES) {
            val entries = CoreBridge.listFilesCore(cred, "/", page, PAGE_SIZE)
            out += entries.filter { it.isDir }.map { it.filename }
            if (entries.size < PAGE_SIZE) return out
        }
        throw IllegalStateException("网盘根目录超过分页上限")
    }

    /**
     * 本机相册备份目录的**约定路径**（`/来自：<型号>`）。
     *
     * 根目录里没有同名目录时也用它当默认值：网盘首次上传会自动把目录建出来，不必先手动建。
     * 型号未知（[Build.MODEL]/[Build.DEVICE] 都为空）时返回空串，由 UI 让用户自己填。
     */
    fun defaultTargetDir(): String {
        val model = localModelName()
        return if (model.isEmpty()) "" else "/$DEVICE_DIR_PREFIX$model"
    }

    /**
     * 在 [dirs]（根目录名列表）里认领本机的相册备份目录，认不到返回 null。
     *
     * 兼容三种写法：`来自：<型号>`（现行）、`<型号>`（早期/手工建的）、大小写差异；**按前缀匹配**是因为
     * 部分 ROM 的 `Build.MODEL` 与百度 App 记录的字符串可能有细微差别（如多一段后缀）。
     */
    fun matchDeviceDir(dirs: List<String>, model: String): String? {
        if (model.isEmpty()) return null
        val wanted = listOf("$DEVICE_DIR_PREFIX$model", model)
        return dirs.firstOrNull { d ->
            val name = d.trim()
            wanted.any { it.equals(name, ignoreCase = true) }
        } ?: dirs.firstOrNull { d ->
            val name = d.trim()
            name.startsWith(DEVICE_DIR_PREFIX, ignoreCase = true) &&
                name.removePrefix(DEVICE_DIR_PREFIX).trim().contains(model, ignoreCase = true)
        }
    }

    /**
     * 某个目录下的**子目录**名。拉取失败（目录不存在/无网/接口报错）返回空表。
     */
    suspend fun listDirs(cred: BaiduCredentials, dir: String): List<String> {
        val out = ArrayList<String>()
        for (page in 1..MAX_PAGES) {
            val entries = runCatching { CoreBridge.listFilesCore(cred, dir, page, PAGE_SIZE) }
                .getOrNull() ?: return emptyList()
            if (entries.isEmpty()) break
            for (e in entries) if (e.isDir) out.add(e.filename)
            if (entries.size < PAGE_SIZE) break
        }
        return out
    }

    /**
     * 从**已有内容**反推该目录用的子目录结构，返回 [BackupConfig.GROUP_*]。
     *
     * 判定用"过半"而非"全部"，因为目录里往往混着手建的文件夹（如「我的收藏」）：
     * 1. 一个子目录都没有 → [BackupConfig.GROUP_MIRROR]：百度 App 新建的备份目录就是空的，
     *    等第一次上传才按本机目录建出 `DCIM/…`，此时约定值比"平铺"更接近真相；
     * 2. 子目录过半是 `2024-10-30` / `2024-10` → 按日期 / 按月（早期版本形态）；
     * 3. 子目录里出现 `DCIM`/`Pictures`/`Download` 这类本机顶层目录 → [BackupConfig.GROUP_MIRROR]（现行形态）；
     * 4. 其余 → [BackupConfig.GROUP_ALBUM]（相机/截图/微信 这类摊平的相册名）。
     */
    suspend fun detectGroupBy(cred: BaiduCredentials, dir: String): String {
        val dirs = listDirs(cred, dir)
        if (dirs.isEmpty()) return BackupConfig.GROUP_MIRROR
        val day = dirs.count { DAY_PATTERN.matches(it) }
        val month = dirs.count { MONTH_PATTERN.matches(it) }
        return when {
            day * 2 > dirs.size -> BackupConfig.GROUP_DAY
            month * 2 > dirs.size -> BackupConfig.GROUP_MONTH
            dirs.any { isDeviceTopDir(it) } -> BackupConfig.GROUP_MIRROR
            else -> BackupConfig.GROUP_ALBUM
        }
    }

    private fun isDeviceTopDir(name: String): Boolean =
        DEVICE_TOP_DIRS.any { it.equals(name.trim(), ignoreCase = true) }

    /**
     * 型号/相册名 → 合法的网盘路径片段：去掉 `/ \ : * ? " < > |` 与控制字符，压缩首尾空白。
     * 相册名（`BUCKET_DISPLAY_NAME`）也可能带斜杠，统一走这里，避免拼出坏路径。
     */
    fun sanitizePathSegment(name: String): String = sanitize(name)

    private fun sanitize(name: String): String {
        val cleaned = name.trim().map { c ->
            if (c in ILLEGAL || c.isISOControl()) '_' else c
        }.joinToString("")
        return cleaned.trim().trim('_')
    }

    private val ILLEGAL = charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
}
