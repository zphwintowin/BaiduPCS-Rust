package com.baidupcs.rust.upload

import com.baidupcs.rust.data.BaiduCredentials

/**
 * 上传任务所处的阶段。
 *
 * 只描述「App 侧能看到的状态」，不涉及核心引擎内部分片细节（那由进度回调透传字节/速度）。
 * 与 [com.baidupcs.rust.download.DownloadStage] 对称，但上传把「拷贝」放在**前置**（STAGING），
 * 而下载把「拷贝」放在**收尾**（COPYING）——因为上传引擎只读真实路径，必须先把 content URI
 * 指向的内容（SAF 或 MediaStore）拷进私有目录才能开传。
 */
enum class UploadStage {
    /** 已入队，Service 尚未领取 */
    QUEUED,

    /** 正在把 content:// 内容（SAF 或 MediaStore）拷进私有临时文件（上传前置，仅本 App 拥有） */
    STAGING,

    /** 正在上传（引擎分片传输中） */
    UPLOADING,

    /**
     * 用户暂停：进程内引擎保活挂起派发（点「继续」即续），续传会话同步落盘——
     * 即便之后 App 被杀，重进后「继续」仍据 `{resumeId}.upload.json` 跨进程续传。
     */
    PAUSED,

    /**
     * **冷启动后从磁盘恢复的未完成记录**（进程曾在 QUEUED/STAGING/UPLOADING 中被杀/重启，非本次会话在传）。
     * staging 临时件与续传会话仍在：「继续/重新上传」重拷后若会话布局一致即断点续传，否则从头传。
     */
    INTERRUPTED,

    /** 成功：已传到网盘目标路径（私有临时件已删，本地无工件） */
    SUCCESS,

    /** 失败：message 携带可读原因 */
    FAILED,
    ;

    /** 是否属于「进行中」——决定前台服务是否还需存活 */
    val isActive: Boolean
        get() = this == QUEUED || this == STAGING || this == UPLOADING
}

/**
 * 用户对**在飞任务**登记的中止意图（[UploadRepository.cancel] 写入）：FFI 抛回「已中止」后由
 * [UploadService] 据此走 [UploadService.cancelCleanup] 删 staging+会话并移记录（= 完成后的删除语义）。
 * 一次性的，消费即清。暂停不在其列：上传暂停是引擎保活模态，由仓库直接翻暂停位并置 PAUSED（见 pause），
 * 不经本意图通道、也不占用异常分流——故本枚举只有 CANCEL 一个取值（区别于下载侧
 * [com.baidupcs.rust.download.TransferIntent] 仍有 PAUSE：下载暂停靠翻令牌中止引擎，语义不同）。
 */
enum class TransferIntent { CANCEL }

/**
 * 一次上传请求的完整快照。
 *
 * **关键约定（模式起始快照）**：上传目标（网盘路径）、是否覆盖同名、会员档位，都由发起方
 * （[com.baidupcs.rust.files.FilesActivity]）在入队时算好固化进这里，Service 只按快照执行——
 * 之后用户切设置不影响已在队/在传的任务。
 */
data class UploadRequest(
    /** 任务唯一键：用网盘目标路径（同一路径同时只允许一个上传），也用于 UI 侧订阅定位；历史版本可带 #n */
    val id: String,
    val cred: BaiduCredentials,
    /** 网盘目标完整路径，如 "/视频/a.mp4" */
    val remotePath: String,
    /** 展示用文件名（= remotePath 尾段） */
    val filename: String,
    /** content:// URI：上传前置阶段据此拷入私有目录；SAF 可依持久授权跨重启读取，MediaStore 需媒体权限仍有效 */
    val sourceUri: String,
    /** 私有临时文件的真实绝对路径：引擎据此读分片上传；传完即删 */
    val stagingPath: String,
    /** 文件字节数：入队时按 SAF query 值，STAGING 完成后用真实文件长度回填 */
    val totalSize: Long,
    /**
     * 发起时用户在「同名弹框」里选了覆盖：true→rtype=3 直接覆盖网盘同名；
     * false（默认）→rtype=1 自动重命名（百度侧生成 `名(1).ext`），旧文件不动。
     */
    val overwrite: Boolean = false,
    /**
     * 本次提交是否尝试断点续传（用户点「继续」时置 true）：Service 重拷 staging 后，
     * 核心据 `up_{md5(id)}.upload.json` 会话校验布局，一致则复用 uploadid 只补传缺的分片，
     * 不一致静默从头传。普通发起默认 false（但会话照常落盘，为后续暂停/被杀留断点）。
     * 续传主键与目录不存字段：由 Service 按 id 推导（`UploadCleanup.resumeIdFor`/`sessionDir`），避免两套真源。
     */
    val resume: Boolean = false,
    /**
     * 是否为**客户端侧加密上传**（仅在设置开加密总开关且已备好密钥时由发起方置 true）。
     *
     * 置 true 时 [remotePath] 已是最终落网盘的 `UUID.bin` 路径、[filename] 仍是**原始文件名**；
     * Service 在 STAGING 拷出明文后、进引擎前用主密钥把明文加密成加密文件（后缀见
     * [com.baidupcs.rust.data.EncryptionNaming.ENCRYPTED_EXT]）再上传，成功后据映射表记一条
     * 「`UUID.bin` → 原名」。默认 false：上传链路与历史逐字节等价（明文直传）。
     */
    val encrypt: Boolean = false,
    /** 加密上传时原文件的目标网盘目录（映射记录 original_path）；普通上传为空串不用 */
    val originalDir: String = "",
    /** 备份源的稳定 key（例如 MediaStore stableKey），普通手动上传为空。 */
    val backupSourceKey: String = "",
    /** 本上传任务已发生的自动网络重试次数。 */
    val retryCount: Int = 0,
)

/**
 * 仓库里对外可见的一项：请求 + 实时进度 + 终态信息。UI 直接消费它渲染状态行。
 */
data class UploadItem(
    val request: UploadRequest,
    val stage: UploadStage,
    val uploaded: Long = 0,
    val total: Long = request.totalSize,
    val speedBps: Long = 0,
    /** 终态文案（成功/失败）或阶段性提示；进行中为 null，由百分比渲染 */
    val message: String? = null,
) {
    /** 0..100 的整数百分比；total<=0 时按 0 处理 */
    val percent: Int
        get() = if (total > 0) (uploaded * 100 / total).coerceIn(0L, 100L).toInt() else 0
}

/**
 * **落盘的上传记录**（[UploadRepository] 跨进程重启的单一持久化真源，SharedPreferences + JSON）。
 *
 * 为什么要单独一个类而非直接序列化 [UploadItem]：
 * - **不存凭证**：`UploadRequest.cred` 是敏感数据且已在 [com.baidupcs.rust.data.CredentialsStore] 加密落盘，
 *   这里绝不重复存一份明文；hydrate 时按 [ownerUid] 从 CredentialsStore 回填**发起账号**的凭证（切换活跃不劫持旧任务）；
 * - **删除即同步完成**：用户删除时先即时删私有临时件，**确认工件确已消失后才硬删本记录**（顺序保证「文件先没、记录后删」）；
 *   删不掉则报错、保留记录供用户重试，不设后台 GC。
 *
 * [stage] 存最后一次落盘时的阶段；[toItem] 把 QUEUED/STAGING/UPLOADING 一律降级为 INTERRUPTED（重启后无人执行）。
 */
data class UploadRecord(
    val id: String,
    val remotePath: String,
    val filename: String,
    val sourceUri: String,
    val stagingPath: String,
    val totalSize: Long,
    val overwrite: Boolean,
    val stage: UploadStage,
    val uploaded: Long,
    val message: String?,
    /** 发起本任务的账号 uid（非敏感归属键）；0 = 旧记录未绑定 → hydrate 回退当前活跃账号 */
    val ownerUid: Long,
    /** 是否加密上传（跨重启续传必须持久化，否则恢复后会把明文传到 UUID.bin 路径） */
    val encrypt: Boolean,
    /** 加密上传的目标网盘目录（映射 original_path）；普通上传为空串 */
    val originalDir: String,
    val backupSourceKey: String = "",
    val retryCount: Int = 0,
    val updatedAt: Long,
) {
    fun toJson(): org.json.JSONObject = org.json.JSONObject().apply {
        put("id", id)
        put("remotePath", remotePath)
        put("filename", filename)
        put("sourceUri", sourceUri)
        put("stagingPath", stagingPath)
        put("totalSize", totalSize)
        put("overwrite", overwrite)
        put("stage", stage.name)
        put("uploaded", uploaded)
        put("message", message ?: "")
        put("ownerUid", ownerUid)
        put("encrypt", encrypt)
        put("originalDir", originalDir)
        put("backupSourceKey", backupSourceKey)
        put("retryCount", retryCount)
        put("updatedAt", updatedAt)
    }

    /**
     * 冷启动 hydrate 时由记录重建运行时的 [UploadItem]（[cred] 由调用方从 CredentialsStore 回填）。
     *
     * 阶段降级：磁盘里存的 QUEUED/STAGING/UPLOADING 表示“进程死于上传中”，本次并无人执行它，
     * 降级为 INTERRUPTED（「继续」重提：staging 重拷后会话布局一致则断点续传，否则从头）。
     * PAUSED/SUCCESS/FAILED/INTERRUPTED 原样保留（PAUSED 的会话文件本就被设计为跨重启可续）。
     */
    fun toItem(cred: BaiduCredentials): UploadItem {
        val stage = when (stage) {
            UploadStage.QUEUED, UploadStage.STAGING, UploadStage.UPLOADING -> UploadStage.INTERRUPTED
            else -> stage
        }
        val request = UploadRequest(
            id = id,
            cred = cred,
            remotePath = remotePath,
            filename = filename,
            sourceUri = sourceUri,
            stagingPath = stagingPath,
            totalSize = totalSize,
            overwrite = overwrite,
            encrypt = encrypt,
            originalDir = originalDir,
            backupSourceKey = backupSourceKey,
            retryCount = retryCount,
        )
        return UploadItem(
            request = request,
            stage = stage,
            uploaded = uploaded,
            total = if (totalSize > 0) totalSize else uploaded,
            speedBps = 0,
            message = message,
        )
    }

    companion object {
        fun fromJson(o: org.json.JSONObject): UploadRecord? {
            val id = o.optString("id")
            if (id.isEmpty()) return null
            val stage = runCatching { UploadStage.valueOf(o.optString("stage", UploadStage.FAILED.name)) }
                .getOrDefault(UploadStage.FAILED)
            return UploadRecord(
                id = id,
                remotePath = o.optString("remotePath"),
                filename = o.optString("filename"),
                sourceUri = o.optString("sourceUri"),
                stagingPath = o.optString("stagingPath"),
                totalSize = o.optLong("totalSize"),
                overwrite = o.optBoolean("overwrite"),
                stage = stage,
                uploaded = o.optLong("uploaded"),
                message = o.optString("message").takeIf { it.isNotEmpty() },
                ownerUid = o.optLong("ownerUid"),
                encrypt = o.optBoolean("encrypt"),
                originalDir = o.optString("originalDir"),
                backupSourceKey = o.optString("backupSourceKey"),
                retryCount = o.optInt("retryCount"),
                updatedAt = o.optLong("updatedAt"),
            )
        }

        /** 由运行时的 [UploadItem] 派生落盘记录（不碰 cred） */
        fun fromItem(item: UploadItem): UploadRecord {
            val r = item.request
            return UploadRecord(
                id = r.id,
                remotePath = r.remotePath,
                filename = r.filename,
                sourceUri = r.sourceUri,
                stagingPath = r.stagingPath,
                totalSize = r.totalSize,
                overwrite = r.overwrite,
                stage = item.stage,
                uploaded = item.uploaded,
                message = item.message,
                ownerUid = r.cred.uid,
                encrypt = r.encrypt,
                originalDir = r.originalDir,
                backupSourceKey = r.backupSourceKey,
                retryCount = r.retryCount,
                updatedAt = System.currentTimeMillis(),
            )
        }
    }
}
