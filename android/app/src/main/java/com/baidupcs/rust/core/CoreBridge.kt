package com.baidupcs.rust.core

import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.log.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Rust 核心调用失败：detail 已整理成可直接展示给用户的中文文案 */
class CoreCallException(message: String, cause: Throwable?) : Exception(message, cause)

/**
 * Rust 核心（UniFFI 生成绑定 baidupcs_core.kt）的 Kotlin 封装。
 *
 * 约定：
 * - 生成的绑定函数是**阻塞**调用（Rust 侧内部 block_on 驱动 tokio），
 *   因此一律切到 Dispatchers.IO，禁止主线程直调；
 * - `verifyLogin` / `listFiles` 为生成代码的包级顶层函数（文件名反引号调用），
 *   与本文件同包；成员方法特意加 Core 后缀避免同名解析歧义；
 * - so 由 JNA（Native.register 直映射）按库名 baidupcs_core 加载，
 *   放置于 src/main/jniLibs/<abi>/libbaidupcs_core.so；
 * - 只包已接进界面的核心调用；Rust 侧新加接口但 Kotlin 侧暂无调用方时，
 *   不在这里加“预留转发方法”（写了没人调的封装会漂移出与界面不一致的假 API）。
 */
object CoreBridge {

    private const val TAG = "CoreBridge"

    /** 用保存的凭证向百度校验 BDUSS 有效性并拉取用户信息 */
    suspend fun verifyLoginCore(cred: BaiduCredentials): AccountInfo = call {
        `verifyLogin`(cred.rawCookie)
    }

    /**
     * 列网盘目录（`page` 从 1 开始）。
     *
     * `order`（name/size/time）/`desc` 为**服务端整目录排序**（非当前分页内排序）；
     * 默认 name 升序。递归下载等不关心排序的调用方可省略（走默认），浏览页按用户偏好传入。
     */
    suspend fun listFilesCore(
        cred: BaiduCredentials,
        dir: String,
        page: Int,
        pageSize: Int,
        order: String = "name",
        desc: Boolean = false,
    ): List<FileEntry> = call {
        `listFiles`(cred.toFfi(), dir, page, pageSize, order, desc)
    }

    /**
     * 分类列表拉取（同百度官方 app 分类 tab 语义：以 [dir] 为作域根递归拉该类型文件）。
     *
     * 复用核心 `list_by_category`（`xpan/multimedia?method=categorylist`，仅 BDUSS 鉴权）。
     * `category` 为类型串：1视频/2音频/3图片/4文档/5应用/6其他/7种子（可逗号合并，空串=全类）。
     * `dir` 为作域根目录（如 `"/"` 或 `"/视频"`），核心侧固定 `recursion=true` 拉 [dir] 及其子孙目录中该类文件。
     * `page` 从 1 起（核心内部换算成百度的 start/limit 偏移分页）。
     * `order` = name/size/time，`desc` = 是否降序（服务端作域内递归排序，与 [listFilesCore] 语义对齐）。
     * 返回条目与 [listFilesCore] 完全同源（[FileEntry]，含 category/path）。阻塞网络调用，内部已切 IO。
     */
    suspend fun listByCategoryCore(
        cred: BaiduCredentials,
        category: String,
        dir: String,
        page: Int,
        pageSize: Int,
        order: String = "time",
        desc: Boolean = true,
    ): List<FileEntry> = call {
        `listByCategory`(cred.toFfi(), category, dir, page, pageSize, order, desc)
    }

    /**
     * 按关键词全盘搜索网盘文件（[key] 递归匹配，非限定当前目录）。
     *
     * 复用核心 `search_files`（`pan.baidu.com/api/search`，仅 BDUSS 鉴权、无需 bdstoken/预热，
     * 与 [listFilesCore] 同一条鉴权路径）。返回条目结构与 [listFilesCore] 完全同源（[FileEntry]），
     * 可直接喂现有列表渲染。`recursion` 传 1=递归全盘（Web 端默认）；`page` 从 1 开始。阻塞网络调用，内部已切 IO。
     */
    suspend fun searchFilesCore(
        cred: BaiduCredentials,
        key: String,
        page: Int,
        num: Int,
        recursion: Int,
    ): List<FileEntry> = call {
        `searchFiles`(cred.toFfi(), key, page, num, recursion)
    }

    /**
     * 取下载直链（locate 模式，只给链接不落盘）。
     *
     * 核心侧对偶发风控做了 3s→8s→20s 退避重试，最坏可能卡近半分钟，
     * 调用方必须给出“进行中”状态并防重入。
     */
    suspend fun getDownloadUrlCore(cred: BaiduCredentials, path: String): String = call {
        `getDownloadUrl`(cred.toFfi(), path)
    }

    /**
     * 取**转码流**播放列表（m3u8 文本，`#EXTM3U` 开头）。
     *
     * 走的是网页端那套接口：`/pfile/video` 抠 `jsToken` → `/api/gettemplatevariable` 取 `bdstoken`
     * → `/api/streaming` 换 m3u8。分片 URL 里自带 `sign`/`slice_md5`，**不需要本地签名**；
     * 但带 `time=` 时效，所以每次播放都要重新取，不能落盘缓存。
     *
     * 抛异常表示这台视频没有可用的转码流（非会员 / 转码未就绪 / 格式不支持），播放页会提示去下载。
     */
    suspend fun getStreamingPlaylistCore(cred: BaiduCredentials, path: String): String = call {
        `getStreamingPlaylist`(cred.toFfi(), path, cred.vipType, cred.rawCookie)
    }

    /**
     * 拉一个分片 URL 的原始字节（转码分片不需要 Cookie/Range，签名都在 URL 里）。
     *
     * 与 [getStreamingPlaylistCore] 共用同一个 reqwest 连接池；分片只有 250KB–1.2MB，走整片拉取。
     */
    suspend fun fetchUrlBytesCore(url: String): ByteArray = call {
        `fetchUrlBytes`(url)
    }

    // ==================== 离线下载（云添加：http/https/磁力/ed2k → 存到网盘） ====================
    /**
     * 添加离线下载任务：[sourceUrl] 支持 http/https/磁力/ed2k，[savePath] 为网盘目录（如 `/离线下载`）。
     *
     * 复用核心 `cloud_dl_add_task`（`services/cloud_dl?method=add_task`）。返回新建任务 id。
     * 阻塞网络调用，内部已切 IO。
     */
    suspend fun cloudDlAddCore(cred: BaiduCredentials, sourceUrl: String, savePath: String): Long = call {
        `cloudDlAddTask`(cred.toFfi(), sourceUrl, savePath)
    }

    /** 列出全部离线下载任务（任务页刷新/轮询数据源）。阻塞网络调用，内部已切 IO。 */
    suspend fun cloudDlListCore(cred: BaiduCredentials): List<CloudDlTask> = call {
        `cloudDlListTask`(cred.toFfi())
    }

    /** 取消一个进行中的离线下载任务。 */
    suspend fun cloudDlCancelCore(cred: BaiduCredentials, taskId: Long): Unit = call {
        `cloudDlCancelTask`(cred.toFfi(), taskId)
    }

    /** 删除一个离线下载任务记录。 */
    suspend fun cloudDlDeleteCore(cred: BaiduCredentials, taskId: Long): Unit = call {
        `cloudDlDeleteTask`(cred.toFfi(), taskId)
    }

    /** 清空所有离线下载任务记录，返回清理条数。 */
    suspend fun cloudDlClearCore(cred: BaiduCredentials): Int = call {
        `cloudDlClearTask`(cred.toFfi())
    }

    /**
     * 下载单个文件到本地**真实路径**（会落盘）。
     *
     * 复用核心 `DownloadEngine` 的独立下载模式：内部完成探测链接→淘汰慢链→并发分片→
     * 校验大小→把 `.downloading` 临时文件 rename 成 `localPath`。
     *
     * - `localPath` 必须是真实文件系统路径（引擎用 tokio::fs 写，写不了 `content://` SAF URI），
     *   调用方传 App 私有外部目录（`getExternalFilesDir`）下的完整文件路径；
     * - 阻塞调用，整文件下完才返回，内部已切 IO；核心侧对风控做退避，调用方须给“进行中”状态并防重入；
     * - uid 缺失时先 [ensureUid]（Locate 签名要用），与取链一致；
     * - `onProgress`（可选）：下载期间约每 500ms 回调一次实时进度，收尾再补报一次终态。
     *   **回调发生在 Rust 工作线程、非主线程**，调用方若要刷 UI 须自行切主线程（见 FilesActivity）。
     * - `control`：暂停/取消句柄（下载引擎无暂停位，pause()/cancel() 都会中断引擎并抛
     *   [CoreException.Cancelled]；已下分片保留在 `.downloading`+WAL，续传靠重新发起带 resume 的本调用）。
     */
    suspend fun downloadFileCore(
        cred: BaiduCredentials,
        remotePath: String,
        localPath: String,
        totalSize: Long,
        fsId: Long,
        resume: Boolean,
        resumeId: String,
        walDir: String,
        control: TransferControl,
        onProgress: ((downloaded: Long, total: Long, speedBps: Long) -> Unit)? = null,
    ): Unit = call {
        `downloadFile`(
            cred.toFfi(), remotePath, localPath, totalSize, fsId,
            resume, resumeId, walDir, control,
            object : DownloadProgress {
                override fun onProgress(downloaded: Long, total: Long, speedBps: Long) {
                    onProgress?.invoke(downloaded, total, speedBps)
                }
            },
        )
    }

    /**
     * 上传单个本地**真实路径**文件到网盘（会写到远端）。
     *
     * 复用核心 `UploadEngine` 的独立上传模式：block_list 计算→precreate（可能秒传）→并发分片上传→create_file 合并。
     *
     * - `localPath` 必须是真实文件系统路径（引擎用 std::fs 读分片，读不了 `content://` SAF URI），
     *   调用方先用 ContentResolver 把 SAF 选中文件拷进 App 私有目录后传该完整路径；
     * - `vipType` 取自凭证（[BaiduCredentials.vipType]，缺省 0=Normal）；`overwrite` true=覆盖(rtype3)/false=自动重命名(rtype1)；
     * - 阻塞调用，整文件传完才返回，内部已切 IO；
     * - `onProgress`（可选）：约每 500ms 回调实时进度，收尾补报一次终态。**回调在 Rust 工作线程**，刷 UI 须切主线程。
     * - `control`：暂停/取消句柄。暂停=引擎保活（本调用继续阻塞，`control.resume()` 即续）；
     *   取消=抛 [CoreException.Cancelled]（引擎中止，会话文件核心已自删，调用方负责删 staging）；
     * - `resume`/`resumeId`/`resumeDir`：跨进程续传。只要 id/dir 非空，核心就持续把续传会话
     *   落盘 `{resumeDir}/{resumeId}.upload.json`；`resume=true` 且会话布局一致才续传，否则从头传。
     */
    suspend fun uploadFileCore(
        cred: BaiduCredentials,
        localPath: String,
        remotePath: String,
        totalSize: Long,
        overwrite: Boolean,
        resume: Boolean,
        resumeId: String,
        resumeDir: String,
        control: TransferControl,
        onProgress: ((uploaded: Long, total: Long, speedBps: Long) -> Unit)? = null,
    ): Unit = call {
        `uploadFile`(
            cred.toFfi(), localPath, remotePath, totalSize, cred.vipType, overwrite,
            resume, resumeId, resumeDir, control,
            object : UploadProgress {
                override fun onProgress(uploaded: Long, total: Long, speedBps: Long) {
                    onProgress?.invoke(uploaded, total, speedBps)
                }
            },
        )
    }

    /**
     * 在网盘创建目录（新建文件夹）。
     *
     * `remotePath` 为目录绝对路径（如 `/验证图片`），父目录须已存在。
     * 核心内部建目录走 web `/api/create`，需 bdstoken，会先做一次网页预热补齐（借 ptoken）；
     * 故这是一次阻塞的网络调用（多几个请求），uid 缺失时先 [ensureUid]。仅用户点「新建目录」时触发。
     */
    suspend fun createFolderCore(cred: BaiduCredentials, remotePath: String): Unit = call {
        `createFolder`(cred.toFfi(), remotePath)
    }

    /**
     * 删除网盘文件或目录（一个接口同时管两者）。
     *
     * `paths` 为待删绝对路径列表（文件的 `path` 或目录的 `path`）。核心内部同建目录一样先预热取 bdstoken、
     * 再走 web `filemanager?opera=delete`；目录递归删内部全部内容。**不可撤销**，调用方必须先做二次确认；
     * uid 缺失时先 [ensureUid]。阻塞网络调用，内部已切 IO。
     */
    suspend fun deleteFilesCore(cred: BaiduCredentials, paths: List<String>): Unit = call {
        `deleteFiles`(cred.toFfi(), paths)
    }

    /**
     * 重命名网盘单个文件/目录（opera=rename）。[newName] 为新名（不含路径分隔），后端 [validate_filename] 同规则校验。
     * 与删除/建目录同需 bdstoken，核心内部先预热。uid 缺失先 [ensureUid]。阻塞网络调用，内部已切 IO。
     */
    suspend fun fileRenameCore(cred: BaiduCredentials, path: String, fsId: Long, newName: String): Unit = call {
        `fileRename`(cred.toFfi(), path, fsId, newName)
    }

    /**
     * 移动网盘项到 [destDir]（[newName] 同名=原样搬、异名=搬过去并改名）。[ondup]：0=百度默认 fail / 1=newcopy / 2=overwrite。
     * 阻塞网络调用，内部已切 IO；uid 缺失先 [ensureUid]。
     */
    suspend fun fileMoveCore(cred: BaiduCredentials, path: String, destDir: String, newName: String, ondup: Int): Unit = call {
        `fileMove`(cred.toFfi(), path, destDir, newName, ondup)
    }

    /** 复制网盘项到 [destDir]（参数同 [fileMoveCore]，opera=copy、源保留）。 */
    suspend fun fileCopyCore(cred: BaiduCredentials, path: String, destDir: String, newName: String, ondup: Int): Unit = call {
        `fileCopy`(cred.toFfi(), path, destDir, newName, ondup)
    }

    /**
     * 批量移动/复制多个 [paths] 到同一 [destDir]（保留各自原名，一次请求完成、只预热一次）。
     *
     * 复用核心 `file_move_batch`/`file_copy_batch`（后端 `move_files/copy_files(&[_], ondup)` 本就接批量）。与单条
     * [fileMoveCore]/[fileCopyCore] 的差别：不能逐项改名（目标名 = 各路径末段），一次把整批搬到同一目录。
     * [ondup] 目标已有同名时策略（0=百度默认 fail / 1=newcopy 自动改名另存、仅对文件生效 / 2=overwrite）。
     * 需 bdstoken（核心内部先预热），uid 缺失先 [ensureUid]。阻塞网络调用，内部已切 IO。
     */
    suspend fun fileMoveBatchCore(cred: BaiduCredentials, paths: List<String>, destDir: String, ondup: Int): Unit = call {
        `fileMoveBatch`(cred.toFfi(), paths, destDir, ondup)
    }

    /** 批量复制多个 [paths] 到 [destDir]（参数同 [fileMoveBatchCore]，opera=copy、源保留）。 */
    suspend fun fileCopyBatchCore(cred: BaiduCredentials, paths: List<String>, destDir: String, ondup: Int): Unit = call {
        `fileCopyBatch`(cred.toFfi(), paths, destDir, ondup)
    }

    /**
     * 为网盘文件/目录生成分享链接（可一次分享多个 [paths]），返回链接 + 提取码（[ShareInfo]）。
     *
     * 复用核心 `create_share`→`share_set`（`pan.baidu.com/share/pset`），**仅 BDUSS 鉴权、无需 bdstoken/预热**
     * （与 [listFilesCore]/[searchFilesCore] 同一条鉴权路径，故不 ensureUid）。[period] 0=永久/1/7/30 天；
     * [pwd] 为 4 位字母数字提取码（由调用方生成或用户输入，核心不随机）。失败时百度受限文案（如未绑手机/敏感词）
     * 以 [CoreCallException] 抛出。阻塞网络调用，内部已切 IO。
     */
    suspend fun createShareCore(cred: BaiduCredentials, paths: List<String>, period: Int, pwd: String): ShareInfo = call {
        `createShare`(cred.toFfi(), paths, period, pwd)
    }

    // ==================== 分享管理（我创建的分享：列表 / 取消 / 取提取码） ====================

    /**
     * 列出我创建的分享（分页，[page] 从 1 起），返回当页分享 + 总数（[SharePage]）。
     *
     * 复用核心 `share_list`（`GET /share/record`），**仅 BDUSS 鉴权、无需 bdstoken/预热**（与 [createShareCore]
     * 同一条鉴权路径，故不 ensureUid）。[ShareSummary.expireAt] 为过期时间点 Unix 秒（0=永久/已过期），
     * [ShareSummary.expiredType] -1=已过期/0=有期限未过期/1=永久。阻塞网络调用，内部已切 IO。
     */
    suspend fun shareListCore(cred: BaiduCredentials, page: Int): SharePage = call {
        `shareListShares`(cred.toFfi(), page)
    }

    /**
     * 取消一个或多个分享（[shareIds] 取自 [ShareSummary.shareId]）。复用核心 `share_cancel`（`POST /share/cancel`，仅 BDUSS）。
     * **不可撤销**，调用方须先做二次确认。阻塞网络调用，内部已切 IO。
     */
    suspend fun shareCancelCore(cred: BaiduCredentials, shareIds: List<Long>): Unit = call {
        `shareCancelShares`(cred.toFfi(), shareIds)
    }

    /**
     * 取单条分享的提取码（[shareId]）。复用核心 `share_detail`→`share_surl_info`（`GET /share/surlinfoinrecord`，
     * 核心内部用 share_surl_info_sign 签名、仅 BDUSS）；pwd 为空串表示该分享无提取码。阻塞网络调用，内部已切 IO。
     */
    suspend fun shareDetailCore(cred: BaiduCredentials, shareId: Long): ShareDetail = call {
        `shareDetail`(cred.toFfi(), shareId)
    }

    // ==================== 转存（分享预览 / 浏览 / 转存到自己网盘） ====================

    /**
     * 预览分享链接：解析→访问分享页→（有提取码则校验）→列根目录，一次性返回上下文 + 文件列表。
     *
     * 全程复用核心的分享策略层（个人版/企业版差异内化），零复制业务逻辑。返回的 [ShareContext]
     * 由调用方持有，后续 [shareListDirCore]/[shareTransferCore] 原样回传以复用分享态（不重访分享页）。
     * `password` 传 null 时以链接里 `?pwd=` 带的为准；需提取码而未给时会以百度真实 errno 报错。
     * 多次网络往返的阻塞调用，内部已切 IO。
     */
    suspend fun sharePreviewCore(
        cred: BaiduCredentials,
        url: String,
        password: String?,
    ): SharePreview = call {
        `sharePreview`(cred.toFfi(), url, password)
    }

    /** 浏览分享内子目录（[dir] 为分享内绝对路径）；`page` 从 1 开始。阻塞网络调用，内部已切 IO。 */
    suspend fun shareListDirCore(
        cred: BaiduCredentials,
        ctx: ShareContext,
        dir: String,
        page: Int,
        num: Int,
    ): List<ShareEntry> = call {
        `shareListDir`(cred.toFfi(), ctx, dir, page, num)
    }

    /**
     * 分页拉取分享**根目录**列表（`page` 从 1 开始）。
     *
     * 根目录的下一页不能用 [shareListDirCore]（个人版根不是可列的 `dir` 路径、`share_root_path` 常为展示名），
     * 核心侧走 root 接口（`list_share_files_for`）。阻塞网络调用，内部已切 IO。
     */
    suspend fun shareListRootCore(
        cred: BaiduCredentials,
        ctx: ShareContext,
        page: Int,
        num: Int,
    ): List<ShareEntry> = call {
        `shareListRoot`(cred.toFfi(), ctx, page, num)
    }

    /**
     * 把分享中选中项（[fsIds]）转存到自己网盘的 [targetPath] 目录。一个接口管文件与目录。
     *
     * uid 缺失核心直接拒，调用方须先 [ensureUid]。返回转存后的新路径与 fs_id（百度可能改名避免重名）；
     * 「转存后下载到本地」不在此做，由调用方拿 [TransferOutcome.transferredPaths]/`transferredFsIds` 喂下载链。
     * 阻塞网络调用，内部已切 IO。
     *
     * - `onProgress`（可选）：仅当转存走百度异步任务（大目录，核心轮询 `taskquery`）时触发，每轮询到一次
     *   `running` 回调一个百分比（0-100）；同步转存（小文件）瞬间完成不触发。**回调在 Rust 工作线程**，刷 UI 须切主线程。
     */
    suspend fun shareTransferCore(
        cred: BaiduCredentials,
        ctx: ShareContext,
        fsIds: List<Long>,
        targetPath: String,
        onProgress: ((percent: UInt) -> Unit)? = null,
    ): TransferOutcome = call {
        `shareTransfer`(
            cred.toFfi(), ctx, fsIds, targetPath,
            onProgress?.let {
                object : TransferProgress {
                    override fun onProgress(percent: UInt) = it(percent)
                }
            },
        )
    }

    // ==================== 本地文件加解密（复用后端 EncryptionService，格式与原版逐字节一致） ====================

    /**
     * 生成新主密钥（Base64 的 32 字节）。纯本地 CPU（OsRng），不发网络；仍走 [call] 统一异常/IO 线程约束。
     * 与后端 `generate_master_key_base64` 同源，生成的密钥后端/decrypt-cli 可直接采纳（见 EncryptionKeyStore）。
     */
    suspend fun generateKeyCore(): String = call { `encryptionGenerateKey`() }

    /**
     * 把明文文件加密成后端兼容的加密格式（AES-256-GCM 分块，不关心具体文件后缀，只看文件头 magic），返回加密后字节数。
     *
     * 复用核心 `encryption_encrypt_file`（内部即后端 [EncryptionService::encrypt_file_chunked]）：字节格式/分块/nonce
     * 派生与后端完全一致，故手机加密的文件后端与 decrypt-cli 都能解，反之亦然。**同步 std::fs**，[inputPath]/[outputPath]
     * 须为真实文件绝对路径，内部已切 IO。大文件 CPU 密集，调用方须给「进行中」状态。密钥非法长度抛 [CoreCallException]。
     */
    suspend fun encryptFileCore(keyBase64: String, inputPath: String, outputPath: String): Long = call {
        `encryptionEncryptFile`(keyBase64, inputPath, outputPath)
    }

    /**
     * 把后端兼容的加密格式解密回明文文件，返回原始字节数。与 [encryptFileCore] 对称（同密钥、AES-256-GCM 分块）。
     * 文件头魔数不符 / 密钥错误 / nonce 对不上（GCM 校验失败）均以 [CoreCallException] 抛出可读文案。
     */
    suspend fun decryptFileCore(keyBase64: String, inputPath: String, outputPath: String): Long = call {
        `encryptionDecryptFile`(keyBase64, inputPath, outputPath)
    }

    /**
     * 确保凭证带 uid：Locate 签名的 rand 把 uid 参与 SHA1，缺了核心直接拒。
     *
     * 登录时只抓了 Cookie、没落 uid（旧版本存的凭证也没有），首次用到时走一次
     * `verify_login` 补齐并写回存储，之后取链就是单程请求。补不到时原样返回，
     * 让取链自己报真实错误（这里不吞也不弹，避开一次调用两套提示）。
     *
     * 顺带补齐 `vipType`（上传引擎定分片尺寸用）：`verify_login` 一次即带回 uid + vip_type；
     * 已有 uid 但缺 vipType（遗留凭证）时同样补一次，两者都齐则不发多余请求。
     */
    suspend fun ensureUid(cred: BaiduCredentials, store: CredentialsStore): BaiduCredentials {
        if (cred.uid != 0L && cred.vipType != 0) return cred
        val account = runCatching { verifyLoginCore(cred) }.getOrNull() ?: return cred
        if (account.uid <= 0L) return cred
        return cred.copy(uid = account.uid, vipType = account.vipType).also { store.save(it) }
    }

    // ==================== 扫码登录（QrLogin 会话） ====================

    /**
     * 建一个扫码会话。`generate` 与 `poll` 必须复用同一个实例（passport 会话与 sign 绑定），
     * 所以由调用方（LoginActivity）持有到本次扫码结束，用完 `close`。
     *
     * 构造只建 HTTP client、不发网络请求，可在主线程调；仍可能抛 `CoreException`，这里统一转文案。
     */
    fun newQrLogin(): QrLogin = try {
        QrLogin()
    } catch (e: CoreException) {
        throw CoreCallException(e.readableMessage(), e)
    }

    /** 生成二维码（取 sign + PNG data URL）。核心内部 block_on，必须 IO 线程。 */
    suspend fun qrGenerate(login: QrLogin): QrImage = call { login.generate() }

    /** 轮询一次扫码状态；成功时核心内部已换好 BDUSS 并带回凭证。 */
    suspend fun qrPoll(login: QrLogin, sign: String): ScanOutcome = call { login.poll(sign) }

    /**
     * 扫码成功凭证 → 落盘用的 [BaiduCredentials]。
     *
     * PANPSC/csrfToken 是预热产物、扫码登录态不含，留空交给核心预热补齐（与 WebView 路径一致）。
     * 扫码走桌面 passport 流程，通常已带 PTOKEN，且 uid 直接可得（省去 `ensureUid` 那一次校验）。
     */
    fun qrAccountToCredentials(account: QrAccount): BaiduCredentials = BaiduCredentials(
        uid = account.uid,
        bduss = account.bduss,
        ptoken = account.ptoken.takeIf { it.isNotEmpty() },
        stoken = account.stoken.takeIf { it.isNotEmpty() },
        baiduid = account.baiduid.takeIf { it.isNotEmpty() },
        passid = account.passid.takeIf { it.isNotEmpty() },
        panpsc = null,
        csrfToken = null,
        rawCookie = account.rawCookie,
        userAgent = account.userAgent,
        savedAt = System.currentTimeMillis(),
    )

    /**
     * IO 线程执行 FFI 调用，并把生成的 CoreException 换成可读文案。
     *
     * 调用方名字（`listFilesCore`/`uploadFileCore`…）靠栈帧取，避免给 40 个 API 逐个加参；
     * **必须在切线程之前取**：一旦进了 `withContext(Dispatchers.IO)`，栈上就只剩协程调度帧，
     * 真实调用方已经不可见了（起初就在这里踩过坑，日志全是 `core`）。
     */
    private suspend fun <T> call(block: () -> T): T {
        val who = callerName()
        return withContext(Dispatchers.IO) {
            try {
                val result = block()
                Logger.d(TAG, "$who 完成")
                result
            } catch (e: CoreException) {
                val readable = e.readableMessage()
                // 这里是最有价值的失败点：Rust 核心的所有网络/协议错误都从这一个口子出来。
                Logger.e(TAG, "$who 失败：$readable", e)
                throw CoreCallException(readable, e)
            }
        }
    }

    private fun callerName(): String =
        runCatching {
            Throwable().stackTrace.firstOrNull {
                it.className == CoreBridge::class.java.name &&
                    // 编译器为内联/lambda 生成的桥接帧（access$…）与包装帧都不算调用方
                    !it.methodName.startsWith("access$") &&
                    it.methodName != "call" && it.methodName != "callerName"
            }?.methodName ?: "core"
        }.getOrDefault("core")

    /**
     * 是否为「传输被中止」错误（[com.baidupcs.rust.download.DownloadService]/[com.baidupcs.rust.upload.UploadService]
     * 据此区分用户暂停/取消与真失败；经 [call] 包装后原始 CoreException 在 cause 上）。
     */
    fun isCancelledError(e: Throwable): Boolean =
        e is CoreException.Cancelled || (e as? CoreCallException)?.cause is CoreException.Cancelled

    /**
     * 生成代码里各变体的 message 形如 "detail=..."（调试格式），
     * 这里按变体取出 detail 组织成用户能看懂的提示。
     */
    private fun CoreException.readableMessage(): String = when (this) {
        is CoreException.LoginInvalid -> "登录凭证无效或已过期，请重新登录。详情：$detail"
        is CoreException.Network -> "网络请求失败，请检查网络后重试。详情：$detail"
        is CoreException.ApiException -> "百度接口返回错误。详情：$detail"
        is CoreException.Cancelled -> "传输已中止。详情：$detail"
        is CoreException.Internal -> "核心内部错误。详情：$detail"
    }

    /** 映射为 FFI 凭证记录：缺失字段以空串传递（核心侧按空串判 None） */
    private fun BaiduCredentials.toFfi(): Credentials = Credentials(
        uid = uid,
        bduss = bduss,
        ptoken = ptoken ?: "",
        stoken = stoken ?: "",
        baiduid = baiduid ?: "",
        passid = passid ?: "",
        panpsc = panpsc ?: "",
        csrfToken = csrfToken ?: "",
    )
}
