package com.baidupcs.rust.data

import org.json.JSONObject

/**
 * App 级业务参数配置：`backend/src/config/mod.rs` 的 `AppConfig` 在 Android 侧的裁剪版。
 *
 * 裁剪原则（见 ANDROID_PORT_COMPONENT_MAP.md §2 / §2A）：
 * - `server`（host/port/cors）、`web_auth`、`EnvDetector`/`MountDetector` 相关字段纯客户端无意义，不纳入；
 * - `autobackup`/`share_sync`/`persistence`/`network.proxy`/`scan`/`conflict_strategy`/
 *   `multi_account_budget` 对应的功能模块尚未移植，暂不塞进这里（避免「存了但没人读」的僵尸配置），
 *   等模块接进 core-android 时按同样模式加字段；
 * - 下载目录用 **SAF Tree URI**（`content://…/tree/…`）替代后端的绝对路径 `PathBuf`：
 *   Android 没有「任意绝对路径可读写」的语义，必须经 `ACTION_OPEN_DOCUMENT_TREE` 授权并持久化；
 * - 线程数/分片大小这里只是「用户显式设置的全局默认值」，实际生效值仍由 Rust 核心按 VIP 等级
 *   二次裁剪（`VipType::max_chunk_size_mb` / `DownloadConfig::calculate_adaptive_chunk_size`）。
 *   Kotlin 侧刻意不做第二套 VIP 判定逻辑，避免与核心真源分叉。
 */
data class AppSettings(
    // ---------- 下载（对应 backend DownloadConfig） ----------
    /** SAF Tree URI，null 表示用户尚未选择下载目录 */
    val downloadTreeUri: String?,
    /** 每次下载时是否询问保存位置，对应 ask_each_time（默认关，首次进浏览页会引导选一次） */
    val askEachTime: Boolean,
    /**
     * 是否使用「百度网盘官方下载方式」（引擎直写目标目录，不经私有目录中转）。
     *
     * 开启需 `MANAGE_EXTERNAL_STORAGE`（所有文件访问）权限；生效与否以实际权限为准
     * （见 `SafCopy.isAllFilesAccessGranted`）。仅在 Android 11+ 可用。关闭后自动回到 SAF 中转拷贝。
     */
    val officialDownload: Boolean,
    /** 是否已在首次进浏览页时引导选过下载目录（只弹一次，不反复打扰） */
    val downloadDirPrompted: Boolean,
    val downloadMaxGlobalThreads: Int,
    /** 分片大小 MB；上限受 Rust 侧两道硬闸约束（百度 Range 5MB / VIP 等级），此处仅做输入校验 */
    val downloadChunkSizeMb: Long,
    val downloadMaxConcurrentTasks: Int,
    val downloadMaxRetries: Int,
    /**
     * 断点续传开关（默认关）。开启后下载走 Rust 核心的分片续传：
     * 用记录主键 + 私有 WAL 目录播种已完成分片，中断/重启后跳过已下完的块。
     * 关闭时核心行为与历史逐字节等价（全新下载）。
     */
    val resumeDownload: Boolean,
    /** CDN 链接定时刷新，对应 CdnRefreshConfig.enabled / refresh_interval_minutes；
     *  其余阈值（速度异常、线程停滞检测参数）沿用后端默认，不塞进设置页避免过密 */
    val cdnRefreshEnabled: Boolean,
    val cdnRefreshIntervalMinutes: Long,

    // ---------- 上传（对应 backend UploadConfig） ----------
    val uploadMaxGlobalThreads: Int,
    val uploadChunkSizeMb: Long,
    val uploadMaxConcurrentTasks: Int,
    val uploadMaxRetries: Int,
    val uploadSkipHiddenFiles: Boolean,

    // ---------- 转存（对应 backend TransferConfig.default_behavior） ----------
    /** [TRANSFER_ONLY] / [TRANSFER_AND_DOWNLOAD] */
    val transferDefaultBehavior: String,

    // ---------- 界面偏好（对应 backend UiConfig，仅本 App 消费，不进 Rust 核心） ----------
    /** 返回「网盘管理」时保留上次浏览目录 */
    val rememberNetdiskPath: Boolean,
    /** 顶部多账号横向快捷切换条 */
    val accountQuickBar: Boolean,
    /** 网盘浏览排序键：name/size/time（对应百度 list 的 order，服务端整目录排序） */
    val netdiskSortKey: String,
    /** 网盘浏览是否升序（false=降序）；与 netdiskSortKey 一起作为全局偏好，跨目录/重启保留 */
    val netdiskSortAsc: Boolean,
    /** 是否将百度缩略图持久缓存到本地；关闭时每次列表显示都重新请求 */
    val cacheThumbnails: Boolean,

    // ---------- 加密（客户端侧加密上传，对应 backend encryption 子系统） ----------
    /**
     * 是否开启「加密上传」总开关（**默认关**）。
     *
     * 这是本项目自创的客户端侧 AES-256-GCM 加密（非百度网盘自带），仅面向需要的高级用户，
     * 故默认不打扰普通使用者。开启后上传文件时才会弹出「加密上传」选项；关闭则上传链路与历史完全一致。
     */
    val encryptionEnabled: Boolean,

    // ---------- 分享订阅（§ 模块 A，本地数据 + WorkManager 周期检查） ----------
    /**
     * 订阅检查间隔选项：[INTERVAL_15M]/[INTERVAL_1H]/[INTERVAL_6H]/[INTERVAL_OFF]（默认 1 小时）。
     * 非 OFF 走 WorkManager 周期任务；OFF 仅「启动即查 + App 存活期每 15 分钟应用内定时器」。
     */
    val shareCheckInterval: String,

    // ---------- 数据备份与恢复（§ 模块 B，目标三态互斥） ----------
    /** 存档目标：[ARCHIVE_NONE]/[ARCHIVE_BAIDU]/[ARCHIVE_WEBDAV]（默认关） */
    val archiveTarget: String,
    /** 百度网盘根下的备份目录名（选 BAIDU 时在其下建固定单文件，防膨胀） */
    val archiveBackupDirName: String,
    /** 用户自建 WebDAV 的基址（仅 https；敏感口令另存 ArchiveSecretStore，不落此） */
    val webdavUrl: String?,
    val webdavUser: String?,
    /** WebDAV 远端存放存档的子路径 */
    val webdavRemotePath: String,
    /** 是否已设备份口令（口令本身不落盘，仅用于即时派生加密密钥） */
    val archiveHasKey: Boolean,
    /** 备份目录显示开关（默认关=「网盘文件」列表/全盘搜索/分类浏览均隐藏；打开后仅方便手动排查，统一规则见 [ArchiveVisibility]） */
    val showArchiveDir: Boolean,
    /** 上次成功备份时间（毫秒），供活跃时自动备份 debounce；非敏感 */
    val lastArchiveBackupAt: Long,

    // ---------- 日志与诊断（§ 排查，仅本 App 消费） ----------
    /**
     * 是否记录**报错信息**（崩溃栈、失败原因），默认开。
     *
     * 关掉后 `Logger.w/e` 与崩溃钩子都不再落盘——等于放弃事后排查，故默认开、且设置页把它
     * 放在「日志」一节的第一项。日志在写盘前统一脱敏（见 `log/Redactor`）。
     */
    val logErrors: Boolean,
    /**
     * 是否记录**详细运行日志**（逐步骤流水），默认关。
     *
     * 开启后不仅记录 d/i 级别细节，还会保留完整文件名与备份目录名（默认档会替换成
     * `<file.jpg>`、`来自：<device>`）。仅在排查具体问题时开，日志占用与信息量都更大。
     */
    val logVerbose: Boolean,

    /** 上次保存时间（毫秒时间戳），由 [SettingsStore.save] 自动盖章，不参与业务判断 */
    val savedAt: Long,
) {
    fun toJson(): String = JSONObject().apply {
        put("downloadTreeUri", downloadTreeUri ?: "")
        put("askEachTime", askEachTime)
        put("officialDownload", officialDownload)
        put("downloadDirPrompted", downloadDirPrompted)
        put("downloadMaxGlobalThreads", downloadMaxGlobalThreads)
        put("downloadChunkSizeMb", downloadChunkSizeMb)
        put("downloadMaxConcurrentTasks", downloadMaxConcurrentTasks)
        put("downloadMaxRetries", downloadMaxRetries)
        put("resumeDownload", resumeDownload)
        put("cdnRefreshEnabled", cdnRefreshEnabled)
        put("cdnRefreshIntervalMinutes", cdnRefreshIntervalMinutes)
        put("uploadMaxGlobalThreads", uploadMaxGlobalThreads)
        put("uploadChunkSizeMb", uploadChunkSizeMb)
        put("uploadMaxConcurrentTasks", uploadMaxConcurrentTasks)
        put("uploadMaxRetries", uploadMaxRetries)
        put("uploadSkipHiddenFiles", uploadSkipHiddenFiles)
        put("transferDefaultBehavior", transferDefaultBehavior)
        put("rememberNetdiskPath", rememberNetdiskPath)
        put("accountQuickBar", accountQuickBar)
        put("netdiskSortKey", netdiskSortKey)
        put("netdiskSortAsc", netdiskSortAsc)
        put("cacheThumbnails", cacheThumbnails)
        put("encryptionEnabled", encryptionEnabled)
        put("shareCheckInterval", shareCheckInterval)
        put("archiveTarget", archiveTarget)
        put("archiveBackupDirName", archiveBackupDirName)
        put("webdavUrl", webdavUrl ?: "")
        put("webdavUser", webdavUser ?: "")
        put("webdavRemotePath", webdavRemotePath)
        put("archiveHasKey", archiveHasKey)
        put("showArchiveDir", showArchiveDir)
        put("lastArchiveBackupAt", lastArchiveBackupAt)
        put("logErrors", logErrors)
        put("logVerbose", logVerbose)
        put("savedAt", savedAt)
    }.toString()

    companion object {
        /**
         * 与 backend `AppConfig::default()` 对齐：后端新用户默认取 SVIP 推荐档
         * （threads 15 / chunk 5MB / max_tasks 5，见 config/mod.rs 的
         * `DownloadConfig::recommended_for_vip(VipType::Svip)`），上传档取 `UploadConfig::default()`
         * （threads 10 / chunk 4MB / max_tasks 5）。分片 4MB 也是百度网盘上传的最小分片。
         */
        val DEFAULT = AppSettings(
            downloadTreeUri = null,
            askEachTime = false,
            officialDownload = false,
            downloadDirPrompted = false,
            downloadMaxGlobalThreads = 15,
            downloadChunkSizeMb = 5,
            downloadMaxConcurrentTasks = 5,
            downloadMaxRetries = 3,
            // 断点续传新装机默认开（暂停/继续依赖 `.downloading`+`.wal` 才能真续传）；
            // 老用户已持久化的 false 仍优先（fromJson 的 optBoolean 默认值只在缺键时生效）
            resumeDownload = true,
            cdnRefreshEnabled = true,
            cdnRefreshIntervalMinutes = 10,
            uploadMaxGlobalThreads = 10,
            uploadChunkSizeMb = 4,
            uploadMaxConcurrentTasks = 5,
            uploadMaxRetries = 3,
            uploadSkipHiddenFiles = false,
            transferDefaultBehavior = TRANSFER_ONLY,
            rememberNetdiskPath = true,
            accountQuickBar = false,
            netdiskSortKey = SORT_NAME,
            netdiskSortAsc = true,
            cacheThumbnails = true,
            // 加密是面向高级用户的客户端侧能力，新装机默认关（不打扰普通使用者）
            encryptionEnabled = false,
            // 分享订阅检查间隔默认 1 小时
            shareCheckInterval = INTERVAL_1H,
            // 存档备份默认关；百度网盘备份目录名固定默认值
            archiveTarget = ARCHIVE_NONE,
            archiveBackupDirName = "BaiduPCS-Rust-Backup",
            webdavUrl = null,
            webdavUser = null,
            webdavRemotePath = "/BaiduPCS-Rust-Backup",
            archiveHasKey = false,
            // 默认隐藏备份目录（保持「伪装成 WebDAV、App 内不可见」原意图），需要时用户在设置打开
            showArchiveDir = false,
            lastArchiveBackupAt = 0,
            // 报错信息默认记（出问题才有线索）；详细运行日志默认不记（体积与隐私）
            logErrors = true,
            logVerbose = false,
            savedAt = 0,
        )

        const val TRANSFER_ONLY = "transfer_only"
        const val TRANSFER_AND_DOWNLOAD = "transfer_and_download"

        /** 网盘浏览排序键（与百度 list 的 order 值同名，直传核心） */
        const val SORT_NAME = "name"
        const val SORT_SIZE = "size"
        const val SORT_TIME = "time"

        /** 分享订阅检查间隔档位（对应 WorkManager 周期；OFF=仅启动查+存活期定时器） */
        const val INTERVAL_15M = "15m"
        const val INTERVAL_1H = "1h"
        const val INTERVAL_6H = "6h"
        const val INTERVAL_OFF = "off"

        /** 四档的固定展示顺序（UI 的选项顺序；OFF 恒在末位，与 [intervalMinutes] 的取值互补） */
        val INTERVAL_KEYS: Array<String> =
            arrayOf(INTERVAL_15M, INTERVAL_1H, INTERVAL_6H, INTERVAL_OFF)

        /**
         * 档位 → 界面索引。**未知/历史值统一落到「1 小时」（索引 1）**，与 [intervalMinutes] 的
         * `else -> 60` 保持同一套兜底——两处不一致会出现「界面显示 15 分钟、实际按 1 小时跑」。
         */
        fun intervalIndex(interval: String): Int = INTERVAL_KEYS.indexOf(interval).let { if (it < 0) 1 else it }

        /**
         * 档位 → 界面文案。[offLabel] 供页面自定义「关闭」的说法
         * （自动备份页写「关闭（仅实时/开屏）」，因为它还有 MediaStore 实时观察兜底）。
         */
        fun intervalLabel(interval: String, offLabel: String = "关闭"): String = when (interval) {
            INTERVAL_15M -> "15 分钟"
            INTERVAL_6H -> "6 小时"
            INTERVAL_OFF -> offLabel
            else -> "1 小时"
        }

        /** 与 [INTERVAL_KEYS] 一一对应的界面文案数组（直接丢给 Spinner） */
        fun intervalLabels(offLabel: String = "关闭"): Array<String> =
            INTERVAL_KEYS.map { intervalLabel(it, offLabel) }.toTypedArray()

        /** 间隔档位 → WorkManager 周期分钟数（OFF 无意义，调用方先判 INTERVAL_OFF） */
        fun intervalMinutes(interval: String): Long = when (interval) {
            INTERVAL_15M -> 15
            INTERVAL_6H -> 360
            else -> 60 // 含 INTERVAL_1H 与历史值兜底（与 intervalIndex 的兜底一致）
        }

        /** 存档备份目标三态 */
        const val ARCHIVE_NONE = "none"
        const val ARCHIVE_BAIDU = "baidu"
        const val ARCHIVE_WEBDAV = "webdav"

        /** 解析失败返回 null，交由 [SettingsStore] 决定回退策略 */
        fun fromJson(json: String): AppSettings? = try {
            val o = JSONObject(json)
            AppSettings(
                downloadTreeUri = o.optString("downloadTreeUri").takeIf { it.isNotEmpty() },
                askEachTime = o.optBoolean("askEachTime", DEFAULT.askEachTime),
                officialDownload = o.optBoolean("officialDownload", DEFAULT.officialDownload),
                downloadDirPrompted = o.optBoolean("downloadDirPrompted", DEFAULT.downloadDirPrompted),
                downloadMaxGlobalThreads = o.optInt("downloadMaxGlobalThreads", DEFAULT.downloadMaxGlobalThreads),
                downloadChunkSizeMb = o.optLong("downloadChunkSizeMb", DEFAULT.downloadChunkSizeMb),
                downloadMaxConcurrentTasks = o.optInt("downloadMaxConcurrentTasks", DEFAULT.downloadMaxConcurrentTasks),
                downloadMaxRetries = o.optInt("downloadMaxRetries", DEFAULT.downloadMaxRetries),
                resumeDownload = o.optBoolean("resumeDownload", DEFAULT.resumeDownload),
                cdnRefreshEnabled = o.optBoolean("cdnRefreshEnabled", DEFAULT.cdnRefreshEnabled),
                cdnRefreshIntervalMinutes = o.optLong("cdnRefreshIntervalMinutes", DEFAULT.cdnRefreshIntervalMinutes),
                uploadMaxGlobalThreads = o.optInt("uploadMaxGlobalThreads", DEFAULT.uploadMaxGlobalThreads),
                uploadChunkSizeMb = o.optLong("uploadChunkSizeMb", DEFAULT.uploadChunkSizeMb),
                uploadMaxConcurrentTasks = o.optInt("uploadMaxConcurrentTasks", DEFAULT.uploadMaxConcurrentTasks),
                uploadMaxRetries = o.optInt("uploadMaxRetries", DEFAULT.uploadMaxRetries),
                uploadSkipHiddenFiles = o.optBoolean("uploadSkipHiddenFiles", DEFAULT.uploadSkipHiddenFiles),
                transferDefaultBehavior = o.optString("transferDefaultBehavior", DEFAULT.transferDefaultBehavior),
                rememberNetdiskPath = o.optBoolean("rememberNetdiskPath", DEFAULT.rememberNetdiskPath),
                accountQuickBar = o.optBoolean("accountQuickBar", DEFAULT.accountQuickBar),
                netdiskSortKey = o.optString("netdiskSortKey", DEFAULT.netdiskSortKey),
                netdiskSortAsc = o.optBoolean("netdiskSortAsc", DEFAULT.netdiskSortAsc),
                cacheThumbnails = o.optBoolean("cacheThumbnails", DEFAULT.cacheThumbnails),
                encryptionEnabled = o.optBoolean("encryptionEnabled", DEFAULT.encryptionEnabled),
                shareCheckInterval = o.optString("shareCheckInterval", DEFAULT.shareCheckInterval),
                archiveTarget = o.optString("archiveTarget", DEFAULT.archiveTarget),
                archiveBackupDirName = o.optString("archiveBackupDirName", DEFAULT.archiveBackupDirName),
                webdavUrl = o.optString("webdavUrl").takeIf { it.isNotEmpty() },
                webdavUser = o.optString("webdavUser").takeIf { it.isNotEmpty() },
                webdavRemotePath = o.optString("webdavRemotePath", DEFAULT.webdavRemotePath),
                archiveHasKey = o.optBoolean("archiveHasKey", DEFAULT.archiveHasKey),
                showArchiveDir = o.optBoolean("showArchiveDir", DEFAULT.showArchiveDir),
                lastArchiveBackupAt = o.optLong("lastArchiveBackupAt", DEFAULT.lastArchiveBackupAt),
                logErrors = o.optBoolean("logErrors", DEFAULT.logErrors),
                logVerbose = o.optBoolean("logVerbose", DEFAULT.logVerbose),
                savedAt = o.optLong("savedAt"),
            )
        } catch (_: Exception) {
            null
        }
    }
}
