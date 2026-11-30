package com.baidupcs.rust.download

import com.baidupcs.rust.data.BaiduCredentials

/**
 * 下载任务所处的阶段。
 *
 * 只描述「App 侧能看到的状态」，不涉及核心引擎内部分片细节（那由 §5E 的进度回调透传字节/速度）。
 */
enum class DownloadStage {
    /** 已入队，Service 尚未领取 */
    QUEUED,

    /** 正在下载（引擎分片传输中） */
    RUNNING,

    /** 用户暂停：引擎已中止，半成品 `.downloading`+`.wal` 保留，「继续」重提即播种续传 */
    PAUSED,

    /** 下载完成、正在按 SAF 中转拷贝进自选目录（仅非直写模式） */
    COPYING,

    /**
     * **冷启动后从磁盘恢复的未完成记录**（进程曾在 RUNNING/COPYING 中被杀/重启，非本次会话在下）。
     * 半成品 `.downloading` + `.wal`/`.meta` 仍在，用户可「继续」（重提即播种续传）或「删除」（即时删文件）。
     */
    INTERRUPTED,

    /** 成功：经 SAF 中转拷进自选目录（或无目录时留在私有目录） */
    SUCCESS,

    /** 成功：官方直写模式，成品已在目标目录，无中转 */
    SUCCESS_DIRECT,

    /** 失败：message 携带可读原因 */
    FAILED,
    ;

    /** 是否属于「进行中」——决定前台服务是否还需存活 */
    val isActive: Boolean
        get() = this == QUEUED || this == RUNNING || this == COPYING
}

/**
 * 用户对**在飞任务**登记的中止意图（[DownloadRepository.pause]/[DownloadRepository.cancel] 写入）：
 * FFI 抛回「已中止」后由 [DownloadService] 据此分流——PAUSE → 置 PAUSED 留工件可续；
 * CANCEL → 删工件 + 移记录（= 完成后的删除语义）。一次性的，消费即清。
 */
enum class TransferIntent { PAUSE, CANCEL }

/**
 * 一次下载请求的完整快照。
 *
 * **关键约定（模式起始快照，见 §5D）**：下载途径（官方直写 vs SAF 中转）与目标落盘路径，
 * 都由发起方（[com.baidupcs.rust.files.FilesActivity]）在 `startDownload` 时算好后固化进这里，
 * Service 只按快照执行——之后用户切设置开关，不影响已在队/在下的任务。
 */
data class DownloadRequest(
    /** 任务唯一键：用远端路径（同一路径同时只允许一个下载），也用于 UI 侧订阅定位 */
    val id: String,
    val cred: BaiduCredentials,
    val remotePath: String,
    val filename: String,
    /** 引擎落盘的真实绝对路径：私有目录（中转）或 SAF 映射出的真实路径（直写） */
    val localPath: String,
    val totalSize: Long,
    val fsId: Long,
    /** 官方直写：引擎已写到 [localPath]，完成即终态，无需 SAF 拷贝 */
    val viaDirectWrite: Boolean,
    /** SAF 中转目标 Tree URI；null/无有效授权时成品留在私有目录 */
    val treeUri: String?,
    /** 发起时快照的断点续传开关（模式起始快照，与 officialDownload 一致）；执行期不重读设置 */
    val resumeEnabled: Boolean = false,
    /** 续传主键（= 记录 id）：核心据此命名 `.meta`/`.wal`；关时传空串 */
    val resumeId: String = "",
    /** 核心放 `.meta`/`.wal` 的私有目录绝对路径；关时传空串 */
    val walDir: String = "",
    /**
     * 发起时用户在「同名弹框」里选了覆盖：目标复用同名（同 localPath），收尾时退役旧版本记录；
     * false（默认）= 加后缀另存，旧成品与旧记录都不动。**不靠 localPath 反推覆盖意图**（中转下私有名会重复）。
     */
    val overwrite: Boolean = false,
    /**
     * **临时查看缓存任务**（「打开」功能专用，见 [com.baidupcs.rust.files.PreviewCache]）：
     * - 目标就是 `cacheDir/preview/<远端路径哈希>/<原文件名>`，无 SAF 中转、无官方直写、无断点续传；
     * - **不落盘**（[DownloadRepository] 对它跳过持久化），因此不会出现在「下载列表」、也不跨进程恢复；
     * - 收尾只把成品路径回填到 [DownloadItem.finalPath]，由发起页拿它去拉起系统查看器，
     *   用完即 `purgeNow` 移出内存。
     *
     * 之所以仍走前台服务而不是页面协程：离开页面/切后台不该打断（复用既有 dataSync 前台服务、
     * 进度通知、分片引擎与下载后自动解密），只是把「成品存哪、要不要留档」换成缓存语义。
     */
    val previewCache: Boolean = false,
    /**
     * **文件夹递归下载**（见 [com.baidupcs.rust.files.FilesActivity]）的分组键：本次所属的远端根目录 path；
     * 单文件下载为 null。下载列表据此把同组子任务聚合成一张「文件夹卡片」。
     */
    val folderRoot: String? = null,
    /**
     * 相对 [folderRoot] 的完整相对路径（含子目录与文件名，如 `sub/a.txt`）；单文件为空。
     * 既作本机嵌套落盘的相对子路径，也作 SAF 中转拷贝时要落到的相对子目录来源（见 [DownloadItem.treeRelDir]）。
     */
    val relPath: String = "",
)

/**
 * 仓库里对外可见的一项：请求 + 实时进度 + 终态信息。UI 直接消费它渲染状态行。
 */
data class DownloadItem(
    val request: DownloadRequest,
    val stage: DownloadStage,
    val downloaded: Long = 0,
    val total: Long = request.totalSize,
    val speedBps: Long = 0,
    /** 终态文案（成功/失败）或阶段性提示；进行中为 null，由百分比渲染 */
    val message: String? = null,
    /** 成品最终所在路径（直写目标 / 自选目录说明 / 私有目录） */
    val finalPath: String? = null,
    /**
     * SAF 中转模式下成品被拷进自选目录后新建文档的 `content://…` URI（直写/无目录时 null）。
     * 「同时删除文件」需据此调 [android.provider.DocumentsContract.deleteDocument] 删自选目录里的真实文件
     * （中转完成后私有副本已删，`localPath` 不再指向成品，光靠 File 删不掉）。
     */
    val fileUri: String? = null,
) {
    /** 0..100 的整数百分比；total<=0 时按 0 处理 */
    val percent: Int
        get() = if (total > 0) (downloaded * 100 / total).coerceIn(0L, 100L).toInt() else 0

    /**
     * 文件夹递归下载时，SAF 中转拷贝要落到的**相对子目录**（[DownloadRequest.relPath] 去掉末段文件名）；
     * 非文件夹任务或文件直属文件夹根时为 null（退化为平铺拷贝）。
     */
    val treeRelDir: String?
        get() = if (request.folderRoot == null) null
        else request.relPath.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }
}

/**
 * **落盘的下载记录**（[DownloadRepository] 跨进程重启的单一持久化真源，SharedPreferences + JSON）。
 *
 * 为什么要单独一个类而非直接序列化 [DownloadItem]：
 * - **不存凭证**：`DownloadRequest.cred` 是敏感数据且已在 [com.baidupcs.rust.data.CredentialsStore] 加密落盘，
 *   这里绝不重复存一份明文；hydrate 时按 [ownerUid] 从 CredentialsStore 回填**发起账号**的凭证
 *   （多账号：切换活跃不会劫持旧任务；owner 已移除则该任务回填为空、「继续」报真实错误）；
 * - **删除即同步完成**：用户删除时先即时删文件，**确认工件确已消失后才硬删本记录**（顺序保证「文件先没、记录后删」，绝不会出现有文件无记录的游离）；删不掉则报错、保留记录供重试，不设后台 GC。
 *
 * 与 [DownloadItem] 的 [DownloadStage] 共用同一套枚举：
 * [stage] 存的是最后一次落盘时的阶段；[toItem] 把 RUNNING/COPYING 降级为 INTERRUPTED（开续传）或 FAILED（未开）。
 */
data class DownloadRecord(
    val id: String,
    val remotePath: String,
    val filename: String,
    val localPath: String,
    val totalSize: Long,
    val fsId: Long,
    val viaDirectWrite: Boolean,
    val treeUri: String?,
    val resumeEnabled: Boolean,
    val resumeId: String,
    val walDir: String,
    val stage: DownloadStage,
    val downloaded: Long,
    val message: String?,
    val finalPath: String?,
    /** SAF 中转成品的 `content://…` 文档 URI（直写/无目录时为空）；「同时删除文件」据此删自选目录里的真实文件 */
    val fileUri: String,
    /** 本次下载发起时是否选了「覆盖同名」（驱动中转收尾时退役旧版本；与 [DownloadRequest.overwrite] 对应） */
    val overwrite: Boolean,
    /** 发起本任务的账号 uid（非敏感归属键）；0 = 旧记录未绑定 → hydrate 回退当前活跃账号 */
    val ownerUid: Long,
    val updatedAt: Long,
    /** 文件夹递归下载的分组键（远端根目录 path）；单文件为空串 */
    val folderRoot: String = "",
    /** 相对 [folderRoot] 的嵌套相对路径（含子目录与文件名）；单文件为空串 */
    val relPath: String = "",
) {
    fun toJson(): org.json.JSONObject = org.json.JSONObject().apply {
        put("id", id)
        put("remotePath", remotePath)
        put("filename", filename)
        put("localPath", localPath)
        put("totalSize", totalSize)
        put("fsId", fsId)
        put("viaDirectWrite", viaDirectWrite)
        put("treeUri", treeUri ?: "")
        put("resumeEnabled", resumeEnabled)
        put("resumeId", resumeId)
        put("walDir", walDir)
        put("stage", stage.name)
        put("downloaded", downloaded)
        put("message", message ?: "")
        put("finalPath", finalPath ?: "")
        put("fileUri", fileUri)
        put("overwrite", overwrite)
        put("ownerUid", ownerUid)
        put("updatedAt", updatedAt)
        put("folderRoot", folderRoot)
        put("relPath", relPath)
    }

    /**
     * 冷启动 hydrate 时由记录重建运行时的 [DownloadItem]（[cred] 由调用方从 CredentialsStore 回填）。
     *
     * 阶段降级：磁盘里存的 RUNNING/COPYING 代表示“进程死于下载中”，本次并无人执行它，
     * 故开续传的降级为 INTERRUPTED（可「继续」按 `.wal` 播种续传）；未开续传的归为 FAILED（「重新下载」先清半成品再重来）。
     * PAUSED/SUCCESS/SUCCESS_DIRECT/FAILED/INTERRUPTED 原样保留（PAUSED 的工件本就被设计为跨重启可续）。
     */
    fun toItem(cred: BaiduCredentials): DownloadItem {
        val stage = when (stage) {
            DownloadStage.QUEUED, DownloadStage.RUNNING, DownloadStage.COPYING ->
                if (resumeEnabled) DownloadStage.INTERRUPTED else DownloadStage.FAILED
            else -> stage
        }
        val request = DownloadRequest(
            id = id,
            cred = cred,
            remotePath = remotePath,
            filename = filename,
            localPath = localPath,
            totalSize = totalSize,
            fsId = fsId,
            viaDirectWrite = viaDirectWrite,
            treeUri = treeUri,
            resumeEnabled = resumeEnabled,
            resumeId = resumeId,
            walDir = walDir,
            overwrite = overwrite,
            folderRoot = folderRoot.takeIf { it.isNotEmpty() },
            relPath = relPath,
        )
        return DownloadItem(
            request = request,
            stage = stage,
            downloaded = downloaded,
            total = if (totalSize > 0) totalSize else downloaded,
            speedBps = 0,
            message = message,
            finalPath = finalPath,
            fileUri = fileUri.takeIf { it.isNotEmpty() },
        )
    }

    companion object {
        fun fromJson(o: org.json.JSONObject): DownloadRecord? {
            val id = o.optString("id")
            if (id.isEmpty()) return null
            val stage = runCatching { DownloadStage.valueOf(o.optString("stage", DownloadStage.FAILED.name)) }
                .getOrDefault(DownloadStage.FAILED)
            return DownloadRecord(
                id = id,
                remotePath = o.optString("remotePath"),
                filename = o.optString("filename"),
                localPath = o.optString("localPath"),
                totalSize = o.optLong("totalSize"),
                fsId = o.optLong("fsId"),
                viaDirectWrite = o.optBoolean("viaDirectWrite"),
                treeUri = o.optString("treeUri").takeIf { it.isNotEmpty() },
                resumeEnabled = o.optBoolean("resumeEnabled"),
                resumeId = o.optString("resumeId"),
                walDir = o.optString("walDir"),
                stage = stage,
                downloaded = o.optLong("downloaded"),
                message = o.optString("message").takeIf { it.isNotEmpty() },
                finalPath = o.optString("finalPath").takeIf { it.isNotEmpty() },
                fileUri = o.optString("fileUri"),
                overwrite = o.optBoolean("overwrite"),
                ownerUid = o.optLong("ownerUid"),
                updatedAt = o.optLong("updatedAt"),
                folderRoot = o.optString("folderRoot"),
                relPath = o.optString("relPath"),
            )
        }

        /** 由运行时的 [DownloadItem] 派生落盘记录（不碰 cred） */
        fun fromItem(item: DownloadItem): DownloadRecord {
            val r = item.request
            return DownloadRecord(
                id = r.id,
                remotePath = r.remotePath,
                filename = r.filename,
                localPath = r.localPath,
                totalSize = r.totalSize,
                fsId = r.fsId,
                viaDirectWrite = r.viaDirectWrite,
                treeUri = r.treeUri,
                resumeEnabled = r.resumeEnabled,
                resumeId = r.resumeId,
                walDir = r.walDir,
                stage = item.stage,
                downloaded = item.downloaded,
                message = item.message,
                finalPath = item.finalPath,
                fileUri = item.fileUri ?: "",
                overwrite = r.overwrite,
                ownerUid = r.cred.uid,
                updatedAt = System.currentTimeMillis(),
                folderRoot = r.folderRoot ?: "",
                relPath = r.relPath,
            )
        }
    }
}
