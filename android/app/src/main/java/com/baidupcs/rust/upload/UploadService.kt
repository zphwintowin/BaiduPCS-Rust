package com.baidupcs.rust.upload

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.baidupcs.rust.core.CoreCallException
import com.baidupcs.rust.core.CoreException
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.core.TransferControl
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.data.EncMapping
import com.baidupcs.rust.data.EncryptionKeyStore
import com.baidupcs.rust.data.EncryptionNaming
import com.baidupcs.rust.data.MappingStore
import com.baidupcs.rust.data.SafCopy
import com.baidupcs.rust.log.Logger
import com.baidupcs.rust.ui.AppNotifications
import com.baidupcs.rust.ui.humanSize
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * 上传前台服务：让上传在「离开页面 / 灭屏 / 切后台」时照常推进。
 *
 * 架构与 [com.baidupcs.rust.download.DownloadService] 完全对称（执行搬离 Activity、经 [UploadRepository] 通信、
 * 常驻通知作后台唯一进度出口），差别只在**执行顺序**：
 * - 先 **STAGING**：用 ContentResolver 把 SAF `content://` 拷进私有真实路径（上传引擎只读真实路径）；
 * - 再 **UPLOADING**：拿该真实路径调核心 `upload_file` 传到网盘目标；
 * - 成功后当场删私有临时件（不占用翻倍，对称下载中转完成后删私有副本）。
 *
 * FGS 类型取 `dataSync`（用户主动发起的文件上传，谷歌官方推荐档）；通知受 Android 13+ `POST_NOTIFICATIONS`
 * 约束，由发起页申请；未授予时通知不显示，但服务仍以前台优先级继续上传（合规、不越权）。
 */
class UploadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 通知刷新节流：进度回调约每 500ms 一次，通知没必要跟着刷，限流到 ≥1s */
    private var lastNotifMs = 0L
    private val exhaustedNetworkRetries = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** 相册备份逐文件推进，保证达到 5 个文件耗尽重试时能拦住尚未开始的本批任务。 */
    private val backupBatchSemaphore = Semaphore(1)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService 后必须在数秒内进入前台，否则系统判定超时并杀掉进程
        goForeground()
        val claimed = UploadRepository.claimQueued()
        if (claimed.isNotEmpty()) {
            Logger.d(TAG, "服务启动：领取 ${claimed.size} 个待上传任务")
        }
        for (req in claimed) {
            if (req.backupSourceKey.isNotEmpty()) {
                scope.launch {
                    backupBatchSemaphore.withPermit {
                        if (exhaustedNetworkRetries.size >= MAX_NETWORK_FAILED_FILES) {
                            UploadRepository.patch(req.id) {
                                it.copy(stage = UploadStage.FAILED, message = "本批已有 $MAX_NETWORK_FAILED_FILES 个文件网络重试耗尽，备份已中断；点继续可重新核对")
                            }
                            forceNotify()
                            if (UploadRepository.activeCount() == 0) stopSelfSafely()
                        } else {
                            process(req)
                        }
                    }
                }
            } else {
                scope.launch { process(req) }
            }
        }
        // 万一被空启动（无在队任务），直接收摊，不留一个空转的前台服务
        if (UploadRepository.activeCount() == 0) stopSelf()
        return START_NOT_STICKY
    }

    // ---------------------------------------------------------------- 执行

    /**
     * 跑一个上传请求：ensureUid → STAGING（SAF 拷进私有）→ UPLOADING（核心上传，进度回写仓库 + 刷通知）
     * → 成功后删私有临时件、置 SUCCESS。上传途径完全按 [UploadRequest] 快照走，本服务不重读设置。
     *
     * 暂停/取消：进 FFI 前注册 [TransferControl]。暂停=引擎保活（本调用继续阻塞、会话文件照落盘），
     * 由仓库直接翻暂停位并置 PAUSED，**不经本函数异常通道**；取消=翻 cancel → 引擎中止 → FFI 抛
     * 「已中止」，本函数按登记意图走 [cancelCleanup]（删 staging+会话、移记录 = 完成后的删除语义）。
     * 引擎未起（QUEUED/STAGING）时暂停/取消由阶段自查与意图消费兜住。
     */
    private suspend fun process(req: UploadRequest) {
        val control = TransferControl()
        UploadRepository.registerControl(req.id, control)
        Logger.d(
            TAG,
            "开始上传 id=${req.id} ${req.filename} → ${req.remotePath}" +
                "（加密=${req.encrypt}，续传=${req.resume}，覆盖=${req.overwrite}）",
        )
        // 防「领取后、进 FFI 前」窗口已点取消：注册时意图已在，立即翻令牌
        if (UploadRepository.cancelRequested(req.id)) control.cancel()
        // 暂停后在飞分片逐个收尾、每片完成都回调一次进度：收尾只准刷一次通知（否则每秒连环「上传已暂停」弹动）
        var quietRefreshed = false
        // 加密上传产物（私有明文同级的加密临时文件）：无论成功/失败/取消都在 finally 删除，不留工件
        var datFile: File? = null
        try {
            val filled = CoreBridge.ensureUid(req.cred, CredentialsStore(applicationContext))

            // 1) STAGING：把 SAF 内容拷进私有临时文件（引擎只读真实路径）。已存在则覆盖取最新。
            // 开工自查：排队期间用户已点暂停（PAUSED 非活跃、不强行开工，「继续」会重新入队走到这）
            if (UploadRepository.find(req.id)?.stage == UploadStage.PAUSED) return
            UploadRepository.patch(req.id) {
                it.copy(stage = UploadStage.STAGING, message = "准备上传：${req.filename}…")
            }
            forceNotify()
            val staging = File(req.stagingPath)
            withContext(Dispatchers.IO) {
                SafCopy.copyUriIntoFile(applicationContext, req.sourceUri, staging)
            }
            val size = staging.length()
            if (size <= 0L) throw IllegalStateException("待上传文件为空或不存在：${req.filename}")

            // 暂存完成才迟到的取消：staging 已拷出，按删除语义清掉再收工
            if (UploadRepository.consumeIntent(req.id) == TransferIntent.CANCEL) {
                cancelCleanup(req.id)
                return
            }
            // 拷件期间点了暂停：停在 STAGING 语义等价（staging 已就位），等「继续」重新入队再进引擎
            if (UploadRepository.find(req.id)?.stage == UploadStage.PAUSED) return

            // 1.5) 加密上传（可选）：把私有明文 staging 就地加密成同级加密文件（后端兼容格式，后缀见
            // [EncryptionNaming.ENCRYPTED_EXT]），改传它。
            // 复用后端 EncryptionService（FFI），字节格式/分块/nonce 与原版逐字节一致；加密是 CPU 密集的同步调用。
            var uploadPath = req.stagingPath
            var uploadSize = size
            var masterNonce = ""
            if (req.encrypt) {
                UploadRepository.patch(req.id) { it.copy(message = "加密中：${req.filename}…") }
                forceNotify()
                val key = EncryptionKeyStore(applicationContext).masterKey()
                    ?: throw IllegalStateException("未找到主密钥，无法加密上传（请到 设置→加密管理 生成或导入密钥）")
                val dat = File("${req.stagingPath}${EncryptionNaming.ENCRYPTED_EXT}")
                val encSize = CoreBridge.encryptFileCore(key, req.stagingPath, dat.absolutePath)
                if (encSize <= 0L || !dat.exists()) throw IllegalStateException("加密产物异常，加密可能失败")
                masterNonce = EncryptionNaming.masterNonceBase64(dat)
                datFile = dat
                uploadPath = dat.absolutePath
                uploadSize = encSize
                // 明文 staging 已加密成品，立即删除私有明文（尽量缩短明文驻盘时间）
                runCatching { staging.delete() }
                // 加密后取消（加密期间点取消）：按删除语义清掉加密临时件再收工
                if (UploadRepository.consumeIntent(req.id) == TransferIntent.CANCEL) {
                    cancelCleanup(req.id)
                    return
                }
            }

            // 2) UPLOADING：拿真实路径调核心上传；进度用任务态回写仓库（COPYING/STAGING→UPLOADING 由首次回调转正）
            // 会话主键按任务 id 推导（跨进程稳定），断点快照落盘在私有 sessionDir
            UploadRepository.patch(req.id) {
                it.copy(stage = UploadStage.UPLOADING, total = uploadSize, message = null)
            }
            CoreBridge.uploadFileCore(
                filled, uploadPath, req.remotePath, uploadSize, req.overwrite,
                req.resume, UploadCleanup.resumeIdFor(req.id),
                UploadCleanup.sessionDir(applicationContext).absolutePath, control,
            ) { uploaded, total, speedBps ->
                UploadRepository.patch(req.id) {
                    it.copy(
                        stage = if (it.stage == UploadStage.STAGING) UploadStage.UPLOADING else it.stage,
                        uploaded = uploaded,
                        total = if (total > 0) total else it.total,
                        speedBps = speedBps,
                        message = null,
                    )
                }
                // 任务已非活跃（暂停收尾）时不跟刷：首次把正确的「已暂停」文案推出去后保持静默
                if (UploadRepository.find(req.id)?.stage?.isActive == true) {
                    throttledNotify()
                } else if (!quietRefreshed) {
                    quietRefreshed = true
                    forceNotify()
                }
            }

            // FFI 正常跑完才迟到的取消：远端已落成交付不归本切片管，本地工件（staging+会话）按删除语义清掉
            if (UploadRepository.consumeIntent(req.id) == TransferIntent.CANCEL) {
                cancelCleanup(req.id)
                return
            }

            // 3) 成功：删私有临时件（对称下载中转完成后删私有副本；会话文件核心已在成功时自删），置终态
            // 加密上传：加密临时件由 finally 统一删除；此处据映射表记一条「UUID.bin → 原名」（成功后才记，避免为未落成交付留脏映射）
            if (req.encrypt) {
                val ks = EncryptionKeyStore(applicationContext)
                MappingStore(applicationContext).upsert(
                    EncMapping(
                        encryptedName = req.remotePath.substringAfterLast('/'),
                        originalName = req.filename,
                        originalPath = req.originalDir,
                        remotePath = req.remotePath,
                        keyVersion = ks.keyVersion(),
                        fileSize = size, // 原始明文大小（加密前的 staging.length）
                        nonce = masterNonce,
                    ),
                )
            }
            runCatching { staging.delete() }
            Logger.i(TAG, "上传完成 id=${req.id} ${req.filename}（${humanSize(size)}）→ ${req.remotePath}")
            com.baidupcs.rust.files.FilesPageMemoryCache.invalidate()
            UploadRepository.patch(req.id) {
                it.copy(
                    stage = UploadStage.SUCCESS,
                    uploaded = uploadSize,
                    total = uploadSize,
                    message = "已上传：${req.filename}（${humanSize(size)}）" +
                        if (req.encrypt) "🔒\n网盘路径 ${req.remotePath}" else "\n网盘路径 ${req.remotePath}",
                )
            }
            if (req.backupSourceKey.isNotEmpty()) {
                val mappings = com.baidupcs.rust.backup.BackupMappingStore(applicationContext)
                mappings.put(com.baidupcs.rust.backup.BackupMappingStore.Entry(
                    req.backupSourceKey, req.remotePath, uploadSize, req.sourceUri,
                ))
                com.baidupcs.rust.backup.BackupRecordStore(applicationContext).add(req.backupSourceKey)
            }
        } catch (e: Exception) {
            // 按登记的用户意图分流：上传的暂停是引擎保活模态（仓库直接翻暂停位，不经异常通道、不登记意图），
            // 因此这里只可能是 CANCEL（取消后引擎中止抛回）或与用户操作无关的真失败
            when (UploadRepository.consumeIntent(req.id)) {
                TransferIntent.CANCEL -> {
                    Logger.i(TAG, "上传已取消 id=${req.id} ${req.filename}")
                    cancelCleanup(req.id)
                }

                null -> {
                    // MediaStore 本地源已不存在（如相册清理移除了图片）：重试不可能成功，移除上传任务并清理云端源。
                    // URI 权限异常也可能表现成 FileNotFoundException，不能误判为源删除，应留给用户按业务错误处理。
                    if (req.backupSourceKey.startsWith(com.baidupcs.rust.backup.MediaStoreSource.KEY_PREFIX) &&
                        e is java.io.FileNotFoundException && !isUriPermissionFailure(e) && !isStorageFull(e) &&
                        UploadRepository.find(req.id)?.stage == UploadStage.STAGING
                    ) {
                        Logger.i(TAG, "源文件已不存在，移除失败任务并清理云端文件 id=${req.id} ${req.filename}")
                        val mappings = com.baidupcs.rust.backup.BackupMappingStore(applicationContext)
                        mappings.savePendingDeletes(mappings.pendingDeletes() + req.remotePath)
                        runCatching { CoreBridge.deleteFilesCore(req.cred, listOf(req.remotePath)) }
                            .onSuccess {
                                mappings.removePendingDelete(req.remotePath)
                                mappings.findByRemotePath(req.remotePath)?.let { mappings.remove(it.stableKey) }
                                com.baidupcs.rust.backup.BackupRecordStore(applicationContext).remove(req.backupSourceKey)
                            }
                            .onFailure { deleteError ->
                                Logger.w(TAG, "源文件已丢失，删除云端文件失败：${req.remotePath}", deleteError)
                            }
                        // Missing local source is non-retryable: retain only the pending cloud-delete entry, not an upload failure.
                        mappings.findByRemotePath(req.remotePath)?.let { mappings.remove(it.stableKey) }
                        com.baidupcs.rust.backup.BackupRecordStore(applicationContext).remove(req.backupSourceKey)
                        UploadRepository.forgetMissingBackupSource(applicationContext, req.id)
                    } else {
                        retryOrFail(req, e)
                    }
                }
            }
        } finally {
            UploadRepository.unregisterControl(req.id)
            datFile?.let { runCatching { it.delete() } } // 加密上传的临时件无论成败都清（明文 staging 另由 cancelCleanup/成功路径删）
            forceNotify()
            if (UploadRepository.activeCount() == 0) stopSelfSafely()
        }
    }

    /** 网络等临时故障自动有限重试，耗尽后保留可解释的失败项，交备份首页/结果页继续。 */
    private suspend fun retryOrFail(req: UploadRequest, error: Exception) {
        val attempt = req.retryCount
        val detail = error.message.orEmpty()
        val coreCause = (error as? CoreCallException)?.cause
        val retryable = when {
            coreCause is CoreException -> coreCause is CoreException.Network
            isStorageFull(error) || isUriPermissionFailure(error) -> false
            error is java.net.SocketException || error is java.net.UnknownHostException ||
                error is java.net.SocketTimeoutException -> true
            // Only retry typed transport failures. Matching arbitrary error text such as "network"
            // could accidentally retry API/business errors whose message happens to contain it.
            else -> false
        }
        val stopBatch = exhaustedNetworkRetries.size >= MAX_NETWORK_FAILED_FILES
        Logger.w(TAG, "上传失败 id=${req.id} ${req.filename}，自动重试 $attempt/3（network=$retryable）", error)
        if (retryable && !stopBatch && attempt < MAX_AUTO_RETRIES) {
            val nextMessage = "网络波动，自动重试 ${attempt + 1}/$MAX_AUTO_RETRIES：${error.message?.take(140) ?: "网络错误"}"
            UploadRepository.patch(req.id) {
                it.copy(stage = UploadStage.FAILED, message = nextMessage)
            }
            kotlinx.coroutines.delay(1500L * (attempt + 1))
            UploadRepository.submit(this, req.copy(resume = attempt > 0, retryCount = attempt + 1))
            UploadRepository.patch(req.id) {
                if (it.stage == UploadStage.QUEUED) it.copy(message = nextMessage) else it
            }
        } else {
            if (retryable) exhaustedNetworkRetries.add(req.id)
            val failureMessage = when {
                isStorageFull(error) -> "手机空间不足，无法备份：${detail.take(140)}"
                isUriPermissionFailure(error) -> "业务错误（本地媒体 URI 访问权限异常，请自行上报错误）：${detail.take(140)}"
                coreCause is CoreException.LoginInvalid ->
                    "登录凭证无效或已过期，请重新登录：${detail.take(140)}"
                coreCause is CoreException.ApiException ->
                    "网盘业务错误，请自行上报错误：${detail.take(160)}"
                retryable -> "网络上传中断（已重试 $attempt 次${if (stopBatch) "；本批网络失败文件已达 $MAX_NETWORK_FAILED_FILES 项，停止自动重试" else ""}）：${detail.take(140).ifEmpty { "网络错误" }}"
                else -> "备份未完成：${detail.take(160).ifEmpty { "未知原因" }}"
            }
            UploadRepository.patch(req.id) {
                it.copy(stage = UploadStage.FAILED, message = failureMessage)
            }
        }
    }

    private fun isUriPermissionFailure(error: Throwable): Boolean {
        val chain = generateSequence(error) { it.cause }
        if (chain.any { it is SecurityException }) return true
        val text = chain.joinToString(" ") { it.message.orEmpty() }.lowercase()
        return listOf("permission denied", "access denied", "permission revoked", "权限", "无权访问", "授权已失效")
            .any { it in text }
    }

    private fun isStorageFull(error: Throwable): Boolean {
        val text = generateSequence(error) { it.cause }
            .joinToString(" ") { it.message.orEmpty() }.lowercase()
        return listOf("enospc", "no space left", "disk full", "insufficient storage", "空间不足", "存储空间已满")
            .any { it in text }
    }

    /**
     * 取消 = 完成后的删除语义：即时删私有 staging + 续传会话（[UploadCleanup.deleteStaging] 幂等，
     * 核心在引擎中止时已自删会话，这里兜底确认）。
     * 确认全没了才硬删记录；删不掉则置 FAILED 保留记录供「删除」重试（无游离不变式）。
     * 注：取消迟到且远端已落成的极端窗口，本切片不删网盘成品（无删网盘 FFI），仅清本地工件与记录。
     */
    private fun cancelCleanup(id: String) {
        val item = UploadRepository.find(id) ?: return
        val record = UploadRecord.fromItem(item)
        if (UploadCleanup.deleteStaging(applicationContext, record)) {
            UploadRepository.purgeNow(id)
        } else {
            UploadRepository.patch(id) {
                it.copy(stage = UploadStage.FAILED, message = "有临时文件删不掉（占用/权限），已保留记录，可稍后再删")
            }
        }
    }

    // ---------------------------------------------------------------- 通知

    /** 渠道属性集中在 [AppNotifications]（id/名称/重要性只在那里定义）。 */
    private fun createChannel() = AppNotifications.ensureUploadChannel(this)


    private fun goForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun throttledNotify() {
        val now = System.currentTimeMillis()
        if (now - lastNotifMs < 1000L) return
        lastNotifMs = now
        notificationManager().notify(NOTIF_ID, buildNotification())
    }

    private fun forceNotify() {
        lastNotifMs = System.currentTimeMillis()
        notificationManager().notify(NOTIF_ID, buildNotification())
    }

    /**
     * 由仓库当前状态构造通知：单个进行中显示「文件名 + 百分比/速度 + 进度条」，
     * 多个进行中汇总为「正在上传 N 个」；无进行中（全终态）时取最后一条结果作静态通知。
     */
    private fun buildNotification(): Notification {
        val items = UploadRepository.items.value
        val active = items.filter { it.stage.isActive }
        val last = items.lastOrNull()
        // 无进行中且最后一条是暂停中：点击目标带上它——进列表页即自动续传（只有 PAUSED，INTERRUPTED/FAILED 仍手动决断）
        val pausedId =
            if (active.isEmpty() && last?.stage == UploadStage.PAUSED) last.request.id else null
        val tap = PendingIntent.getActivity(
            this, 0,
            Intent(this, UploadListActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                pausedId?.let { putExtra(EXTRA_AUTO_RESUME, it) }
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, AppNotifications.CHANNEL_UPLOAD)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentIntent(tap)
            .setOngoing(active.isNotEmpty())
            .setOnlyAlertOnce(true)

        when {
            active.size > 1 -> {
                val done = items.count { !it.stage.isActive }
                builder.setContentTitle("正在上传 ${active.size} 个文件")
                    .setContentText("已完成 $done · 下拉查看详情")
                    .setStyle(Notification.InboxStyle().apply {
                        active.take(4).forEach { addLine("${it.request.filename} ${it.percent}%") }
                        setBigContentTitle("正在上传 ${active.size} 个文件")
                    })
            }
            active.size == 1 -> {
                val it = active.first()
                if (it.stage == UploadStage.STAGING) {
                    builder.setContentTitle(it.request.filename).setContentText("准备上传…")
                } else {
                    builder.setContentTitle(it.request.filename)
                        .setContentText("${it.percent}% · ${humanSize(it.uploaded)}/${humanSize(it.total)} · ${humanSize(it.speedBps)}/s")
                        .setProgress(100, it.percent, false)
                }
            }
            else -> {
                // 无进行中（含被暂停/中止/失败）：标题按最后一条真实阶段给——曾经写死「上传完成」，
                // 暂停后 PAUSED 不算 active，在飞分片收尾的每个进度回调都弹一条「上传完成」假通知
                val (title, fallback) = when (last?.stage) {
                    UploadStage.SUCCESS -> "上传完成" to "—"
                    UploadStage.PAUSED -> "上传已暂停" to "${last?.percent ?: 0}% · 点通知自动续传"
                    UploadStage.INTERRUPTED -> "上传已中断" to "点「继续」或「重新上传」续传"
                    UploadStage.FAILED -> "上传失败" to "查看上传列表了解详情"
                    else -> "上传完成" to "—"
                }
                builder.setContentTitle(title)
                    .setContentText(last?.message?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() } ?: fallback)
                    .setOngoing(false)
            }
        }
        return builder.build()
    }

    private fun notificationManager(): NotificationManager =
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun stopSelfSafely() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION") stopForeground(true)
        }
        stopSelf()
    }

    companion object {
        private const val TAG = "UploadService"
        private const val MAX_AUTO_RETRIES = 3
        private const val MAX_NETWORK_FAILED_FILES = 5

        private const val NOTIF_ID = 1002

        /** 暂停通知点击附带：进 UploadListActivity 后对该 id 自动续传（见 handleAutoResume） */
        const val EXTRA_AUTO_RESUME = "auto_resume_upload"

        /** 拉起前台服务去领取仓库里新入队的上传（minSdk 26 直用 startForegroundService） */
        fun start(context: Context) {
            context.startForegroundService(Intent(context, UploadService::class.java))
        }
    }
}
