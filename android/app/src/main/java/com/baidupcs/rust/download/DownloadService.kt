package com.baidupcs.rust.download

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.core.TransferControl
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.data.EncryptionKeyStore
import com.baidupcs.rust.data.EncryptionNaming
import com.baidupcs.rust.data.MappingStore
import com.baidupcs.rust.data.SafCopy
import com.baidupcs.rust.data.SettingsStore
import com.baidupcs.rust.log.Logger
import com.baidupcs.rust.ui.AppNotifications
import com.baidupcs.rust.ui.humanSize
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 下载前台服务：让下载在「离开页面 / 灭屏 / 切后台」时照常推进。
 *
 * 架构定位（前台服务的关键）：
 * - **执行搬到这里**，不再挂在 Activity 协程作用域上——页面销毁、退到后台都不中断在下的文件；
 * - 与 UI 之间通过 [DownloadRepository] 这份进程级 [kotlinx.coroutines.flow.StateFlow] 通信：
 *   Service 写、Activity 读；前台服务本身保证进程优先级不被系统回收，故这份内存态在服务存续期内可靠；
 * - 进度同时落到一条常驻通知（[NotificationManager]），后台时它就是唯一可见的进度出口。
 *
 * FGS 类型取 `dataSync`（用户主动发起的文件下载，谷歌官方推荐档）；targetSdk 36（Android 14+）
 * 强制前台服务声明类型并配 `FOREGROUND_SERVICE_DATA_SYNC` 权限（见 AndroidManifest）。
 * 通知受 Android 13+ 的 `POST_NOTIFICATIONS` 运行时权限约束，由发起页（FilesActivity）负责申请；
 * 未授予时通知不显示，但服务仍以前台优先级继续下载（合规、不越权）。
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 通知刷新节流：进度回调约每 500ms 一次，通知没必要跟着刷，限流到 ≥1s */
    private var lastNotifMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService 后必须在数秒内进入前台，否则系统判定超时并杀掉进程
        goForeground()
        val claimed = DownloadRepository.claimQueued()
        if (claimed.isNotEmpty()) {
            Logger.d(TAG, "服务启动：领取 ${claimed.size} 个待下载任务")
        }
        for (req in claimed) {
            scope.launch { process(req) }
        }
        // 万一被空启动（无在队任务），直接收摊，不留一个空转的前台服务
        if (DownloadRepository.activeCount() == 0) stopSelf()
        return START_NOT_STICKY
    }

    // ---------------------------------------------------------------- 执行

    /**
     * 跑一个下载请求：ensureUid → 核心下载（带控制句柄 + 进度回写仓库 + 刷通知）→ 按快照模式收尾（直写/SAF 中转）。
     *
     * 下载途径完全按 [DownloadRequest] 里的快照走，本服务不重读开关——这就是「模式起始快照」在执行端的落地。
     *
     * 暂停/取消：进入前注册 [TransferControl]，用户经仓库翻句柄 → 引擎中止、FFI 抛回「已中止」，
     * 按登记的意图分流：PAUSE → 置 PAUSED（工件保留，「继续」重提即播种续传）；
     * CANCEL → [cancelCleanup] 删工件并移记录（= 完成后的删除语义）。
     */
    private suspend fun process(req: DownloadRequest) {
        val credentialsStore = CredentialsStore(applicationContext)
        val settingsStore = SettingsStore(applicationContext)
        val control = TransferControl()
        DownloadRepository.registerControl(req.id, control)
        Logger.d(TAG, "开始下载 id=${req.id} ${req.remotePath} → ${req.localPath}")
        // 防「领取后才点取消」的竞态：注册时取消意图已在，立即翻令牌
        if (DownloadRepository.cancelRequested(req.id)) control.cancel()
        // 中止（暂停/取消）到 FFI 抛回之间可能还有尾随进度回调：收尾只准刷一次通知，与 UploadService 同理
        var quietRefreshed = false
        try {
            val filled = CoreBridge.ensureUid(req.cred, credentialsStore)
            CoreBridge.downloadFileCore(
                filled, req.remotePath, req.localPath, req.totalSize, req.fsId,
                req.resumeEnabled, req.resumeId, req.walDir, control,
            ) { downloaded, total, speedBps ->
                DownloadRepository.patch(req.id) {
                    it.copy(
                        stage = if (it.stage == DownloadStage.COPYING) it.stage else DownloadStage.RUNNING,
                        downloaded = downloaded,
                        total = total,
                        speedBps = speedBps,
                        message = null,
                    )
                }
                // 任务已非活跃（暂停/取消收尾）时不跟刷：首次把正确的终态文案推出去后保持静默
                if (DownloadRepository.find(req.id)?.stage?.isActive == true) {
                    throttledNotify()
                } else if (!quietRefreshed) {
                    quietRefreshed = true
                    forceNotify()
                }
            }

            // FFI 正常跑完才迟到的取消：不收尾，按删除语义清掉（成品此刻已 rename 到 localPath，一并删）
            if (DownloadRepository.consumeIntent(req.id) == TransferIntent.CANCEL) {
                cancelCleanup(req.id)
                return
            }

            Logger.i(TAG, "下载完成 id=${req.id} ${req.remotePath}（${humanSize(req.totalSize)}）")
            // 下载完成，按快照模式收尾
            // 加密还原：若远端是加密文件且本机具备映射+密钥，解密回原始文件名再收尾（与上传/浏览对称，不受上传总开关影响）
            var finalPath = req.localPath
            var finalName = req.filename
            var encNote = ""
            if (EncryptionNaming.isEncryptedFileName(req.filename)) {
                val dat = File(req.localPath)
                // 先读本地文件头（magic+algo）直观判定“是不是本项目加密的”——把“非本项目格式”与“密钥不符”分开报
                when (EncryptionNaming.checkDatHeader(dat)) {
                    EncryptionNaming.DatHeaderStatus.NotOurFormat ->
                        encNote = "\n（名为加密文件但文件头 magic 不匹配：非本项目加密格式或已损坏，已原样保存）"
                    EncryptionNaming.DatHeaderStatus.TooShort ->
                        encNote = "\n（文件过小 / 头不完整，无法判定加密格式，已原样保存）"
                    EncryptionNaming.DatHeaderStatus.AesOk,
                    EncryptionNaming.DatHeaderStatus.ChaCha -> {
                        // AES / ChaCha 均走解密：后端按文件头 algo 字节分派算法，本 App 不再限 AES
                        val mapping = MappingStore(applicationContext).find(req.filename)
                        val key = EncryptionKeyStore(applicationContext).masterKey()
                        when {
                            mapping == null || key == null ->
                                encNote = "\n（已确认为本项目加密：本机${if (key == null) "无密钥" else "无映射"}，无法还原原名，已按加密名原样保存）"
                            else -> {
                                val out = File(dat.parentFile, mapping.originalName)
                                val plain = runCatching { CoreBridge.decryptFileCore(key, req.localPath, out.absolutePath) }
                                if (plain.isSuccess) {
                                    dat.delete()
                                    finalPath = out.absolutePath
                                    finalName = mapping.originalName
                                    encNote = "\n🔒 已解密还原为「${mapping.originalName}」"
                                    // 更新跟踪，使删除/展示都指向解密成品而非原加密名
                                    DownloadRepository.patch(req.id) {
                                        it.copy(request = it.request.copy(localPath = finalPath, filename = finalName))
                                    }
                                } else {
                                    encNote = "\n（已确认为本项目加密格式，但密钥不符或文件损坏：AEAD 校验未过，已按加密名原样保存）"
                                }
                            }
                        }
                    }
                }
            }
            // 「打开」的临时缓存任务：成品就落在 cacheDir/preview/ 里，无 SAF 中转、无直写，
            // 收尾只需把最终路径交回调用方（发起页拿它拉系统查看器），缓存清理由 PreviewCache 负责
            if (req.previewCache) {
                finish(
                    req.id, DownloadStage.SUCCESS, req.totalSize,
                    "已缓存到查看缓存：$finalName（${humanSize(req.totalSize)}）$encNote\n正在用系统查看器打开；缓存可在「系统设置」里清理",
                    finalPath,
                )
                return
            }
            if (req.viaDirectWrite) {
                finish(
                    req.id, DownloadStage.SUCCESS_DIRECT, req.totalSize,
                    "已下载（官方方式·直写）：$finalName$encNote\n保存到 $finalPath", finalPath,
                )
                return
            }
            val tree = req.treeUri
            if (tree.isNullOrEmpty() || !settingsStore.hasDownloadDirAccess(tree)) {
                finish(
                    req.id, DownloadStage.SUCCESS, req.totalSize,
                    "已下载：$finalName（${humanSize(req.totalSize)}）$encNote\n已存到 App 私有目录\n（想存到自选目录？去「系统设置」选择下载目录）",
                    finalPath,
                )
                return
            }
            // SAF 中转：下载已在私有目录，拷进自选目录后删私有副本（不占用翻倍）
            DownloadRepository.patch(req.id) { it.copy(stage = DownloadStage.COPYING, message = "拷贝到自选目录：$finalName…") }
            forceNotify()
            val copied = runCatching {
                withContext(Dispatchers.IO) {
                    // 文件夹子项（req.folderRoot 非空）：按 relPath 里的相对子目录逐级建/复用后拷进对应子目录
                    val relDir = if (req.folderRoot != null) {
                        req.relPath.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }
                    } else {
                        null
                    }
                    if (relDir != null) {
                        val parent = SafCopy.ensureTreeSubfolder(applicationContext, tree, relDir)
                        SafCopy.copyFileIntoDocument(applicationContext, parent, finalName, File(finalPath))
                    } else {
                        SafCopy.copyFileIntoTree(applicationContext, tree, finalName, File(finalPath))
                    }
                }
            }
            if (copied.isSuccess) {
                // 覆盖(中转)：新内容已确认拷进自选目录，此刻才退役同目标旧版本（删旧 SAF 文档 + 新文档改回正名 + 硬删旧记录）
                val newUri = retireOverwrittenTarget(req, finalName, copied.getOrNull())
                File(finalPath).delete()
                // 记住拷进自选目录后的文档 URI：删除时据此 DocumentsContract.deleteDocument 删真实成品（私有副本已删，File 删不到）
                finish(
                    req.id, DownloadStage.SUCCESS, req.totalSize,
                    "已下载：$finalName（${humanSize(req.totalSize)}）$encNote\n已保存到自选下载目录「${SafCopy.displayName(tree)}」",
                    SafCopy.displayName(tree), newUri?.toString(),
                )
            } else {
                // 拷贝失败保留私有副本，至少文件还在（此时成品就是 finalPath，无需 SAF URI）
                finish(
                    req.id, DownloadStage.SUCCESS, req.totalSize,
                    "下载成功，但拷进自选目录失败：${copied.exceptionOrNull()?.message?.take(120)}\n已保留在私有目录：$finalPath",
                    finalPath,
                )
            }
        } catch (e: Exception) {
            // 按登记的用户意图分流：中止类错误绝不置 FAILED 了事（丢工件语义），更不可当成功去收尾
            when (DownloadRepository.consumeIntent(req.id)) {
                TransferIntent.PAUSE -> DownloadRepository.patch(req.id) {
                    it.copy(
                        stage = DownloadStage.PAUSED,
                        speedBps = 0,
                        message = if (req.resumeEnabled) {
                            "已暂停（${it.percent}%）\n点「继续」断点续传"
                        } else {
                            "已暂停（${it.percent}%）\n未开断点续传，继续将重新下载"
                        },
                    )
                }
                TransferIntent.CANCEL -> {
                    Logger.i(TAG, "下载已取消 id=${req.id} ${req.remotePath}")
                    cancelCleanup(req.id)
                }

                null -> {
                    // 真失败：排查「下不下来」的第一现场
                    Logger.e(
                        TAG,
                        "下载失败 id=${req.id} ${req.remotePath} → ${req.localPath}：${e.message}",
                        e,
                    )
                    DownloadRepository.patch(req.id) {
                        it.copy(
                            stage = DownloadStage.FAILED,
                            message = if (CoreBridge.isCancelledError(e)) "下载已中止：${e.message?.take(200) ?: "未知原因"}" else "下载失败：${e.message?.take(200) ?: "未知错误"}",
                        )
                    }
                }
            }
        } finally {
            DownloadRepository.unregisterControl(req.id)
            forceNotify()
            if (DownloadRepository.activeCount() == 0) stopSelfSafely()
        }
    }

    /**
     * 取消 = 完成后的删除语义：即时删内部工件（`.downloading`+`.wal`/`.meta`）；若取消迟到
     * （FFI 已跑完、成品已 rename）则连成品一并删（File + SAF 文档两路，[DownloadCleanup.deleteFinal] 幂等）。
     * 确认全没了才硬删记录；删不掉则置 FAILED 保留记录供「删除」重试（无游离不变式）。
     */
    private fun cancelCleanup(id: String) {
        val item = DownloadRepository.find(id) ?: return
        val r = DownloadRecord.fromItem(item)
        val gone = DownloadCleanup.deleteAll(DownloadCleanup.ownedInternals(r)) &&
            DownloadCleanup.deleteFinal(applicationContext, r)
        if (gone) {
            DownloadRepository.purgeNow(id)
        } else {
            DownloadRepository.patch(id) {
                it.copy(stage = DownloadStage.FAILED, message = "有文件删不掉（占用/权限），已保留记录，可稍后再删")
            }
        }
    }

    /**
     * 中转覆盖收尾：把「同一目标文件（localPath）」上被本次覆盖的旧完成版本退役——先删旧 SAF 文档（旧内容已被新文档替掉），
     * 再把刚写入的新文档改回同名（旧文档删后 display name 才空闲），最后硬删旧记录。
     *
     * 调用时机已确保新内容完整拷进自选目录，故删旧不丢数据、不留游离；provider 不支持改名则保留新文档现有名（仍被新记录索引）。
     * 非覆盖/首次下载时无同目标旧版本→直接返回 [newDoc]。返回新文档最终 URI（可能已改名）。
     */
    private fun retireOverwrittenTarget(req: DownloadRequest, displayName: String, newDoc: Uri?): Uri? {
        // 只有发起时选了「覆盖」才退役旧版本；加后缀(overwrite=false)绝不能误删旧成品（中转下新旧可能同私有名）
        if (!req.overwrite) return newDoc
        val priors = DownloadRepository.items.value.filter {
            it.request.id != req.id &&
                it.request.localPath == req.localPath &&
                (it.stage == DownloadStage.SUCCESS || it.stage == DownloadStage.SUCCESS_DIRECT)
        }
        if (priors.isEmpty()) return newDoc
        // 先删旧 SAF 文档/实体（新内容已落地，删不丢数据），再把新文档抢回正名，最后硬删旧记录
        priors.forEach { DownloadCleanup.deleteFinal(applicationContext, DownloadRecord.fromItem(it)) }
        val renamed = if (newDoc != null) SafCopy.renameDocument(applicationContext, newDoc, displayName) else null
        priors.forEach { DownloadRepository.purgeNow(it.request.id) }
        return renamed ?: newDoc
    }

    private fun finish(
        id: String,
        stage: DownloadStage,
        downloaded: Long,
        message: String,
        finalPath: String,
        fileUri: String? = null,
    ) {
        DownloadRepository.patch(id) {
            it.copy(stage = stage, downloaded = downloaded, total = if (it.total > 0) it.total else downloaded, message = message, finalPath = finalPath, fileUri = fileUri)
        }
    }

    // ---------------------------------------------------------------- 通知

    /** 渠道属性集中在 [AppNotifications]（id/名称/重要性只在那里定义）。 */
    private fun createChannel() = AppNotifications.ensureDownloadChannel(this)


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
     * 多个进行中汇总为「正在下载 N 个」；无进行中（全终态）时取最后一条结果作静态通知。
     */
    private fun buildNotification(): Notification {
        val items = DownloadRepository.items.value
        val active = items.filter { it.stage.isActive }
        val last = items.lastOrNull()
        // 无进行中且最后一条是暂停中：点击目标带上它——进列表页即自动续传（只有 PAUSED，INTERRUPTED/FAILED 仍手动决断）
        val pausedId =
            if (active.isEmpty() && last?.stage == DownloadStage.PAUSED) last.request.id else null
        val tap = PendingIntent.getActivity(
            this, 0,
            Intent(this, DownloadListActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                pausedId?.let { putExtra(EXTRA_AUTO_RESUME, it) }
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, AppNotifications.CHANNEL_DOWNLOAD)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(tap)
            .setOngoing(active.isNotEmpty())
            .setOnlyAlertOnce(true)

        when {
            active.size > 1 -> {
                val done = items.count { !it.stage.isActive }
                builder.setContentTitle("正在下载 ${active.size} 个文件")
                    .setContentText("已完成 $done · 下拉查看详情")
                    .setStyle(Notification.InboxStyle().apply {
                        active.take(4).forEach { addLine("${it.request.filename} ${it.percent}%") }
                        setBigContentTitle("正在下载 ${active.size} 个文件")
                    })
            }
            active.size == 1 -> {
                val it = active.first()
                builder.setContentTitle(it.request.filename)
                    .setContentText("${it.percent}% · ${humanSize(it.downloaded)}/${humanSize(it.total)} · ${humanSize(it.speedBps)}/s")
                    .setProgress(100, it.percent, false)
                if (it.stage == DownloadStage.COPYING) builder.setContentText("拷贝到自选目录…")
            }
            else -> {
                // 无进行中（含被暂停/中止/失败）：标题按最后一条真实阶段给——曾经写死「下载完成」，
                // 暂停后 PAUSED 不算 active，收尾回调会弹「下载完成」假通知
                val (title, fallback) = when (last?.stage) {
                    DownloadStage.SUCCESS, DownloadStage.SUCCESS_DIRECT -> "下载完成" to "—"
                    DownloadStage.PAUSED -> "下载已暂停" to "${last?.percent ?: 0}% · 点通知自动续传"
                    DownloadStage.INTERRUPTED -> "下载已中断" to "点「继续」或「重新下载」续传"
                    DownloadStage.FAILED -> "下载失败" to "查看下载列表了解详情"
                    else -> "下载完成" to "—"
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
        private const val TAG = "DownloadService"

        private const val NOTIF_ID = 1001

        /** 暂停通知点击附带：进 DownloadListActivity 后对该 id 自动续传（见 handleAutoResume） */
        const val EXTRA_AUTO_RESUME = "auto_resume_download"

        /** 拉起前台服务去领取仓库里新入队的下载（minSdk 26 直用 startForegroundService） */
        fun start(context: Context) {
            context.startForegroundService(Intent(context, DownloadService::class.java))
        }
    }
}
