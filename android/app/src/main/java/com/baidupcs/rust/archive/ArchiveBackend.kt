package com.baidupcs.rust.archive

import android.content.Context
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.core.TransferControl
import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.WebDavClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 存档传输后端的统一接口（§模块 B4）。两实现：百度网盘（复用 FFI）、用户自建 WebDAV（[WebDavClient]）。
 *
 * 约定：
 * - **固定单文件**：远端存档恒为 `…/[ArchiveZip.ARCHIVE_FILE_NAME]`，覆盖式写、绝不产时间戳副本（防膨胀）；
 * - 全部方法**阻塞**、可能抛异常（网络/鉴权/远端错误），调用方须在 IO 线程调并处理异常文案；
 * - [test] 只探连通/鉴权、不写任何东西；迁移/切换目标时**必须先 [test] 成功**才继续（见 [com.baidupcs.rust.settings.ArchiveActivity]）。
 */
interface ArchiveBackend {
    /** 探连通 + 鉴权；失败抛异常（含可读文案） */
    suspend fun test()

    /** 确保远端存放位置就绪（BAIDU：建备份目录；WEBDAV：MKCOL 目标子路径） */
    suspend fun ensureRemote()

    /** 远端是否已存在存档文件（同步前据此决定「先拉取合并」还是「首次直传」；存放目录应已由 [ensureRemote] 就绪） */
    suspend fun exists(): Boolean

    /** 上传本地存档 zip（覆盖式） */
    suspend fun upload(localDat: File)

    /** 下载远端存档到本地临时 zip 文件，返回该文件 */
    suspend fun downloadToLocal(): File

    /** 删除远端存档（BAIDU：删整个 app 托管备份目录；WEBDAV：仅删本 App 存档文件，不替用户管其服务器数据） */
    suspend fun deleteRemote()
}

/**
 * 百度网盘存档后端（§模块 B4-BAIDU）：全程复用已验收 FFI，零改核心。
 *
 * 备份目录建在网盘根下（[dirName]），其内固定单文件 [ArchiveZip.ARCHIVE_FILE_NAME]。上传/下载走私有 [Context.getCacheDir]
 * 中转的真实路径（FFI 引擎只认文件系统路径）。凭证 [cred] 须由调用方先行 [CoreBridge.ensureUid] 补齐 uid/vipType。
 */
class BaiduArchiveBackend(
    private val context: Context,
    private val cred: BaiduCredentials,
    private val dirName: String,
) : ArchiveBackend {

    private val remoteDir = "/$dirName"
    private val remoteDat = "$remoteDir/${ArchiveZip.ARCHIVE_FILE_NAME}"

    /** 探活：列一次根目录，能列出即 BDUSS 有效 */
    override suspend fun test() {
        CoreBridge.listFilesCore(cred, "/", page = 1, pageSize = 1)
    }

    /** 根下若无 [dirName] 则建目录（已存在则跳过，避免重复建/报错） */
    override suspend fun ensureRemote() {
        val exists = CoreBridge.listFilesCore(cred, "/", page = 1, pageSize = 1000)
            .any { it.isDir && it.filename == dirName }
        if (!exists) CoreBridge.createFolderCore(cred, remoteDir)
    }

    /** 备份目录内是否已有存档文件 */
    override suspend fun exists(): Boolean =
        CoreBridge.listFilesCore(cred, remoteDir, page = 1, pageSize = 1000)
            .any { !it.isDir && it.filename == ArchiveZip.ARCHIVE_FILE_NAME }

    override suspend fun upload(localDat: File) {
        val size = localDat.length()
        if (size <= 0L) throw IllegalStateException("待上传存档为空")
        withTransferControl { control ->
            CoreBridge.uploadFileCore(
                cred, localDat.absolutePath, remoteDat, size,
                overwrite = true, resume = false, resumeId = "",
                resumeDir = context.applicationContext.cacheDir.absolutePath, control = control,
            )
        }
    }

    override suspend fun downloadToLocal(): File {
        val entry = CoreBridge.listFilesCore(cred, remoteDir, page = 1, pageSize = 1000)
            .firstOrNull { !it.isDir && it.filename == ArchiveZip.ARCHIVE_FILE_NAME }
            ?: throw IllegalStateException("网盘备份目录里没有存档文件")
        val target = File(context.applicationContext.cacheDir, ArchiveZip.ARCHIVE_FILE_NAME)
        withTransferControl { control ->
            CoreBridge.downloadFileCore(
                cred, remoteDat, target.absolutePath, entry.size, entry.fsId,
                resume = false, resumeId = "",
                walDir = context.applicationContext.cacheDir.absolutePath, control = control,
            )
        }
        return target
    }

    /** 删整个 app 托管备份目录（递归含内部），用于「删除备份」与 BAIDU→WEBDAV 迁移后清理 */
    override suspend fun deleteRemote() {
        CoreBridge.deleteFilesCore(cred, listOf(remoteDir))
    }

    /** 一次性传输：建 [TransferControl]、跑完即关（本后端不做暂停/取消） */
    private suspend inline fun withTransferControl(block: (TransferControl) -> Unit) {
        val control = TransferControl()
        try {
            block(control)
        } finally {
            runCatching { control.close() }
        }
    }
}

/**
 * 用户自建 WebDAV 存档后端（§模块 B4-WEBDAV）：薄封装 [WebDavClient]，把阻塞调用切到 IO 线程。
 *
 * [remotePath] 为 WebDAV 上存放存档的子路径（如 `/BaiduPCS-Rust-Backup`），其内固定单文件
 * [ArchiveZip.ARCHIVE_FILE_NAME]。**只动本 App 写入的那个存档文件**，[deleteRemote] 也只删该文件、
 * 绝不清理用户服务器上的其它数据（用户自建 WebDAV 的数据生命周期归用户自己，见方案关键假设）。
 *
 * [remotePath] 必须是已命名的子文件夹、不能是根 `/`：实测坚果云（`https://dav.jianguoyun.com/dav/`）
 * 等常见服务商**不允许在 WebDAV 根目录直接建文件**（只能建在文件夹下），填根会在 PUT 那步报 obscure
 * HTTP 错；UI 层已先拦一道（[com.baidupcs.rust.settings.ArchiveActivity.configureWebdav]），这里再兑一道
 * 避免绕过 UI 直接构造时静默写到根。
 */
class WebDavArchiveBackend(
    private val context: Context,
    private val client: WebDavClient,
    private val remotePath: String,
) : ArchiveBackend {

    private val dir = remotePath.trimEnd('/')
    private val archivePath = "$dir/${ArchiveZip.ARCHIVE_FILE_NAME}"

    init {
        require(dir.isNotEmpty()) {
            "WebDAV 存档子路径必须是已命名文件夹（如 /BaiduPCS-Rust-Backup），不能是根目录——坚果云等服务商不允许在根目录直接建文件"
        }
    }

    override suspend fun test() = io { client.test() }

    override suspend fun ensureRemote() = io {
        if (dir.isNotEmpty() && !client.exists(dir)) client.mkcol(dir)
    }

    override suspend fun exists(): Boolean = withContext(Dispatchers.IO) { client.exists(archivePath) }

    override suspend fun upload(localDat: File) = io {
        if (localDat.length() <= 0L) throw IllegalStateException("待上传存档为空")
        client.put(archivePath, localDat)
    }

    override suspend fun downloadToLocal(): File {
        val target = File(context.applicationContext.cacheDir, ArchiveZip.ARCHIVE_FILE_NAME)
        io { client.get(archivePath, target) }
        return target
    }

    override suspend fun deleteRemote() = io { client.delete(archivePath) }

    private suspend fun io(block: () -> Unit): Unit = withContext(Dispatchers.IO) { block() }
}
