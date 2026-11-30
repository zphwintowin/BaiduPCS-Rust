package com.baidupcs.rust.data

import com.baidupcs.rust.core.FileEntry

/**
 * 百度网盘备份目录（`/<[AppSettings.archiveBackupDirName]>`）在各界面的显隐规则（§模块 B）。
 *
 * 该目录是 App 托管的存档位置，此前只在「网盘文件」根列表过滤，其余枚举入口（全盘搜索、分类浏览、
 * 目录选择器、文件夹递归）都会泄漏出去或误写进去。统一规则收敛到这里，两处语义要分开看：
 * - **展示**（列表/搜索/分类浏览）：受 [AppSettings.showArchiveDir] 开关控制，关着才隐藏，方便排查时可看见；
 * - **写入/展开**（上传·移动·复制的目标选择、转存的目标选择、离线下载落点、在其下新建目录、文件夹递归下载枚举）：**无论开关一律避开**——
 *   开关打开时用户进备份目录是为了排查存档，但往那儿上传/套娃，之后「删除备份」或迁移会
 *   [com.baidupcs.rust.archive.BaiduArchiveBackend.deleteRemote] 整目录递归删掉用户数据，这个坑不能埋。
 */
object ArchiveVisibility {

    /** 目标=百度网盘且目录名非空时的备份根路径（如 `/BaiduPCS-Rust-Backup`）；其它情形 null */
    fun archiveDir(s: AppSettings): String? =
        if (s.archiveTarget == AppSettings.ARCHIVE_BAIDU && s.archiveBackupDirName.isNotBlank()) {
            "/${s.archiveBackupDirName}"
        } else {
            null
        }

    /** [path] 是否位于 [dir] 之内（等于它或以其为前缀） */
    private fun isUnder(path: String, dir: String): Boolean =
        path == dir || path.startsWith("$dir/")

    /** 展示用：开关关闭时剔除备份目录及其内部条目；开关打开或无百度网盘备份时原样返回 */
    fun filterForDisplay(entries: List<FileEntry>, s: AppSettings): List<FileEntry> {
        val dir = archiveDir(s) ?: return entries
        if (s.showArchiveDir) return entries
        return entries.filterNot { isUnder(it.path, dir) }
    }

    /** 目标目录选择器用：无论开关，都不列出备份目录、也不允许选定它（防往 App 托管目录里写数据） */
    fun filterPickerDirs(entries: List<FileEntry>, s: AppSettings): List<FileEntry> {
        val dir = archiveDir(s) ?: return entries
        return entries.filterNot { it.isDir && isUnder(it.path, dir) }
    }

    /** 递归枚举用：[path] 是否应跳过的备份子树（无论开关；整份递归下载不该把 App 托管存档卷进去） */
    fun isProtectedSubtree(path: String, s: AppSettings): Boolean {
        val dir = archiveDir(s) ?: return false
        return isUnder(path, dir)
    }
}
