package com.baidupcs.rust.settings

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.baidupcs.rust.data.AppSettings
import com.baidupcs.rust.data.ArchivePasswordStore
import com.baidupcs.rust.data.SafCopy
import com.baidupcs.rust.data.SettingsStore
import com.baidupcs.rust.log.LogExport
import com.baidupcs.rust.log.Logger
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.PcsConfirmDialog
import com.baidupcs.rust.ui.humanSize
import com.baidupcs.rust.ui.PcsMiuixTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * 系统设置页：编辑并持久化 [AppSettings]（backend `AppConfig` 的 Android 裁剪版）。
 *
 * Miuix Compose 设置页；SAF 目录选择与系统权限仍通过 Android 系统界面处理。
 *
 * 下载目录走 SAF `ACTION_OPEN_DOCUMENT_TREE` + `takePersistableUriPermission`：
 * 这是 Android 上唯一能拿到「用户自选目录且进程重启后仍可读写」的方式，
 * 对应后端 `DownloadConfig.download_dir: PathBuf`（见 ANDROID_PORT_COMPONENT_MAP.md §2）。
 *
 * 注意：下载/上传类参数目前只是**写入配置**，消费方（下载/上传链）尚未移植，
 * 与 §1 登录切片同性质；但「界面偏好」里的 `rememberNetdiskPath` 已由
 * [com.baidupcs.rust.files.FilesActivity] 读取并生效（见 §3A）。
 */
class SettingsActivity : BaseActivity() {

    private companion object {
        const val TAG = "SettingsActivity"
        const val REQ_PICK_DOWNLOAD_DIR = 1001
        const val REQ_MANAGE_ALL_FILES = 1002

        /** 分片上限 5MB：百度单个 Range 请求硬上限 + SVIP 分片上限，见 backend config/mod.rs */
        const val DOWNLOAD_CHUNK_MB_MAX = 5L

        /** 上传分片：百度网盘最小 4MB，后端允许到 32MB */
        const val UPLOAD_CHUNK_MB_MAX = 32L

        /** 线程数上限取 backend DownloadConfig::validate_for_vip 对 SVIP 的告警线 */
        const val THREADS_MAX = 20
    }

    private lateinit var store: SettingsStore

    private var draft by mutableStateOf(AppSettings.DEFAULT)
    private var downloadDirLabel by mutableStateOf("未选择")
    private var cacheSummary by mutableStateOf("统计中…")
    private var logSizeSummary by mutableStateOf("")
    private var archivePasswordSummary by mutableStateOf("")
    private var downloadThreads by mutableStateOf("4")
    private var downloadChunkSize by mutableStateOf("4")
    private var downloadConcurrentTasks by mutableStateOf("3")
    private var downloadRetries by mutableStateOf("3")
    private var cdnRefreshInterval by mutableStateOf("30")
    private var uploadThreads by mutableStateOf("4")
    private var uploadChunkSize by mutableStateOf("4")
    private var uploadConcurrentTasks by mutableStateOf("3")
    private var uploadRetries by mutableStateOf("3")
    private var cacheCleanupVisible by mutableStateOf(false)
    private var cacheUsage by mutableStateOf<Map<CacheCleaner.Target, CacheCleaner.Usage>>(emptyMap())
    private var cachePicked by mutableStateOf<Set<CacheCleaner.Target>>(emptySet())
    private var confirmDownloadsVisible by mutableStateOf(false)
    private var confirmDownloadsMessage by mutableStateOf("")
    private var pendingCacheCleanup by mutableStateOf<Set<CacheCleaner.Target>>(emptySet())
    private var officialDialogMode by mutableStateOf(0) // 1 = enable explanation, 2 = revoke permission
    private var passwordDialogVisible by mutableStateOf(false)
    private var clearPasswordDialogVisible by mutableStateOf(false)
    private var passwordDraft by mutableStateOf("")

    /** 编辑期间的下载目录 SAF URI；点「保存」才落盘 */
    private var pendingDownloadTreeUri: String? = null

    /** 当前 pendingDownloadTreeUri 是否仍持有有效的持久化授权 */
    private var pendingUriAuthorized = false

    /** 编辑期间的「官方下载方式」意图值；点「保存」才落盘 */
    private var pendingOfficial = false

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SettingsStore(this)
        setContentView(ComposeView(this).apply { setContent { PcsMiuixTheme { Page() } } })
        fillForm(store.load())
        refreshCacheInfo()
        refreshLogInfo()
        refreshArchivePasswordInfo()
    }

    override fun onResume() {
        super.onResume()
        // 从别处（浏览页打开文件/系统清缓存）回来时占用可能已变：每次可见都重算一次，成本只是列几层目录
        refreshCacheInfo()
        // 日志体积同理：用户可能在这次会话里刚触发过故障，回到设置页要能看到最新占用
        refreshLogInfo()
        // 口令可能在恢复流程里被别处改过（例如恢复时提示去填）
        refreshArchivePasswordInfo()
    }

    // ---------------------------------------------------------------- 缓存与临时文件（多选清理）

    /** 异步统计各类占用并回填总览文案（遍历目录不占主线程） */
    @SuppressLint("SetTextI18n")
    private fun refreshCacheInfo() {
        cacheSummary = "统计中…"
        pageScope.launch {
            val usage = withContext(Dispatchers.IO) { CacheCleaner.usageAll(this@SettingsActivity) }
            if (isFinishing || isDestroyed) return@launch
            val count = usage.values.sumOf { it.count }
            val bytes = usage.values.sumOf { it.bytes }
            cacheSummary = if (count == 0) "暂无缓存" else "${humanSize(bytes)} · $count 个文件"
        }
    }

    /**
     * 清理弹窗：逐项列出「类别 + 占用 + 说明」，默认勾选"删了不影响功能"的那几类。
     *
     * 每一项展示占用大小与用途说明，清理选择由 Miuix 开关承载。
     */
    private fun showCacheCleanupDialog() {
        pageScope.launch {
            val usage = withContext(Dispatchers.IO) { CacheCleaner.usageAll(this@SettingsActivity) }
            if (isFinishing || isDestroyed) return@launch
            cacheUsage = usage
            cachePicked = CacheCleaner.Target.values().filter { target ->
                target.checkedByDefault && usage[target]?.isEmpty == false
            }.toSet()
            cacheCleanupVisible = true
        }
    }

    /** 勾了「下载的文件」就多问一次：那是成品，不是缓存 */
    private fun confirmIfDeletingDownloads(picked: Set<CacheCleaner.Target>) {
        if (CacheCleaner.Target.DOWNLOADS !in picked) {
            runCacheCleanup(picked)
            return
        }
        pageScope.launch {
            val u = withContext(Dispatchers.IO) {
                CacheCleaner.usage(this@SettingsActivity, CacheCleaner.Target.DOWNLOADS)
            }
            if (isFinishing || isDestroyed) return@launch
            val detail = if (u.count > 0) {
                "已下载的 ${u.count} 个文件（${humanSize(u.bytes)}）"
            } else {
                "${u.dirs} 个空目录"
            }
            pendingCacheCleanup = picked
            confirmDownloadsMessage = "会删除 App 私有目录里的$detail，并移除对应的下载记录。\n\n删除后需要重新下载；网盘上的原件不受影响。"
            confirmDownloadsVisible = true
        }
    }

    @SuppressLint("SetTextI18n")
    private fun runCacheCleanup(picked: Set<CacheCleaner.Target>) {
        pageScope.launch {
            val outcome = withContext(Dispatchers.IO) { CacheCleaner.clear(this@SettingsActivity, picked) }
            if (isFinishing || isDestroyed) return@launch
            val lines = mutableListOf("已清理 ${outcome.count} 个文件 · 释放 ${humanSize(outcome.bytes)}")
            if (outcome.failed > 0) {
                lines.add("${outcome.failed} 个文件删不掉（可能正被占用），稍后再试")
            }
            if (outcome.skipped.isNotEmpty()) {
                lines.add("有进行中的传输，已跳过：" + outcome.skipped.joinToString("、") { it.title })
            }
            toastLong(lines.joinToString("\n"))
            refreshCacheInfo()
            refreshLogInfo()
        }
    }

    // ---------------------------------------------------------------- 布局

    @SuppressLint("SetTextI18n")
    @Composable
    private fun Page() {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SmallTitle("下载")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("下载目录：$downloadDirLabel")
                    TextButton("选择下载目录", { pickDownloadDir() })
                    SettingSwitchRow("每次下载时询问保存位置", draft.askEachTime) { draft = draft.copy(askEachTime = it) }
                    SettingSwitchRow("使用百度网盘官方下载方式（直写目录，不占翻倍）", pendingOfficial) { onOfficialToggled(it) }
                    NumberInput("最大线程数（1-$THREADS_MAX）", downloadThreads, { downloadThreads = it })
                    NumberInput("分片大小 MB（1-$DOWNLOAD_CHUNK_MB_MAX，普通/VIP 建议 ≤4）", downloadChunkSize, { downloadChunkSize = it })
                    NumberInput("最大同时下载文件数", downloadConcurrentTasks, { downloadConcurrentTasks = it })
                    NumberInput("最大重试次数", downloadRetries, { downloadRetries = it })
                    SettingSwitchRow("断点续传（中断/重启后跳过已下完的分片）", draft.resumeDownload) { draft = draft.copy(resumeDownload = it) }
                    SettingSwitchRow("CDN 链接定时刷新", draft.cdnRefreshEnabled) { draft = draft.copy(cdnRefreshEnabled = it) }
                    NumberInput("刷新间隔（分钟）", cdnRefreshInterval, { cdnRefreshInterval = it })
                }
            }
            SmallTitle("上传")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    NumberInput("最大线程数（1-$THREADS_MAX）", uploadThreads, { uploadThreads = it })
                    NumberInput("分片大小 MB（4-$UPLOAD_CHUNK_MB_MAX）", uploadChunkSize, { uploadChunkSize = it })
                    NumberInput("最大同时上传文件数", uploadConcurrentTasks, { uploadConcurrentTasks = it })
                    NumberInput("最大重试次数", uploadRetries, { uploadRetries = it })
                    SettingSwitchRow("上传文件夹时跳过隐藏文件（. 开头）", draft.uploadSkipHiddenFiles) { draft = draft.copy(uploadSkipHiddenFiles = it) }
                }
            }
            SmallTitle("转存")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("转存后默认行为：${if (draft.transferDefaultBehavior == AppSettings.TRANSFER_AND_DOWNLOAD) "转存并下载" else "仅转存"}")
                    TextButton("切换默认行为", {
                        draft = draft.copy(transferDefaultBehavior = if (draft.transferDefaultBehavior == AppSettings.TRANSFER_AND_DOWNLOAD) AppSettings.TRANSFER_ONLY else AppSettings.TRANSFER_AND_DOWNLOAD)
                    })
                }
            }
            SmallTitle("界面偏好")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SettingSwitchRow("返回网盘管理时保留上次目录", draft.rememberNetdiskPath) { draft = draft.copy(rememberNetdiskPath = it) }
                    SettingSwitchRow("顶部显示多账号快捷切换条", draft.accountQuickBar) { draft = draft.copy(accountQuickBar = it) }
                    SettingSwitchRow("缓存图片和视频缩略图", draft.cacheThumbnails) { draft = draft.copy(cacheThumbnails = it) }
                }
            }
            SmallTitle("缓存与临时文件")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(cacheSummary)
                    Text("可逐项清理预览、缩略图、日志、上传暂存和断点数据；下载成品默认不勾选。")
                    TextButton("清理缓存…", { showCacheCleanupDialog() })
                }
            }
            SmallTitle("加密")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SettingSwitchRow("开启加密上传（本 App 客户端加密，默认关闭）", draft.encryptionEnabled) { draft = draft.copy(encryptionEnabled = it) }
                    TextButton("加密密钥与映射管理", { startActivity(Intent(this@SettingsActivity, EncryptionActivity::class.java)) })
                }
            }
            SmallTitle("数据备份与恢复")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton("备份目标与手动备份 / 恢复", { startActivity(Intent(this@SettingsActivity, ArchiveActivity::class.java)) })
                    SettingSwitchRow("显示备份目录（默认隐藏）", draft.showArchiveDir) { draft = draft.copy(showArchiveDir = it) }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton("设置备份口令", { promptArchivePassword() })
                        TextButton("清除口令", { clearArchivePassword() })
                    }
                    Text(archivePasswordSummary)
                    Text("口令只存在本机，不会上传；卸载或丢失手机后无法找回。")
                }
            }
            SmallTitle("自动备份")
            Card(Modifier.fillMaxWidth()) { TextButton("自动备份设置", { startActivity(Intent(this@SettingsActivity, com.baidupcs.rust.backup.BackupActivity::class.java)) }) }
            SmallTitle("日志与诊断")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SettingSwitchRow("记录报错信息（默认开启）", draft.logErrors) { draft = draft.copy(logErrors = it) }
                    Text("写入前会脱敏账号凭证、令牌、密码、签名、Cookie、手机号、邮箱和真实文件名；日志不会自动上传。")
                    SettingSwitchRow("详细运行日志（默认关闭）", draft.logVerbose) { draft = draft.copy(logVerbose = it) }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton("导出日志", { exportLogs() })
                        Text(logSizeSummary)
                    }
                    Text("导出会生成脱敏日志包，由你选择发送方式。")
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton("保存", { save() })
                TextButton("重置为推荐默认", {
                    store.reset()
                    fillForm(AppSettings.DEFAULT)
                    toast("已恢复默认，点「保存」落盘")
                })
            }
        }
        PcsConfirmDialog(
            show = cacheCleanupVisible,
            title = "清理缓存与临时文件",
            message = "选择要清理的类别。下载成品默认不勾选。",
            confirmLabel = "清理",
            onConfirm = {
                val picked = cachePicked
                cacheCleanupVisible = false
                if (picked.isEmpty()) toast("请至少选择一项") else confirmIfDeletingDownloads(picked)
            },
            onDismiss = { cacheCleanupVisible = false },
            content = {
                Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    CacheCleaner.Target.values().forEach { target ->
                        val usage = cacheUsage[target] ?: CacheCleaner.Usage(0, 0L)
                        val checked = target in cachePicked
                        Column(Modifier.fillMaxWidth()) {
                            SettingSwitchRow(
                                "${target.title} · ${humanSize(usage.bytes)} · ${usage.count} 个文件${if (usage.dirs > 0) " · ${usage.dirs} 个目录" else ""}",
                                checked,
                            ) { enabled ->
                                cachePicked = if (enabled) cachePicked + target else cachePicked - target
                            }
                            Text(target.note, Modifier.padding(start = 8.dp))
                        }
                    }
                }
            },
        )
        PcsConfirmDialog(
            show = confirmDownloadsVisible,
            title = "同时删除已下载文件？",
            message = confirmDownloadsMessage,
            confirmLabel = "删除文件并清理",
            onConfirm = {
                confirmDownloadsVisible = false
                runCacheCleanup(pendingCacheCleanup)
            },
            onDismiss = { confirmDownloadsVisible = false },
        )
        PcsConfirmDialog(
            show = officialDialogMode == 1,
            title = "使用百度网盘官方下载方式",
            message = "当前（推荐）方式：先下到 App 私有目录再拷进你选的目录，符合安卓分区存储，但下载期间会短时间占用约翻倍。\n\n官方下载方式：让下载引擎直接写入你选的目录，不占用翻倍，但需授予「所有文件访问」权限（仅用于直写你指定的下载目录）。\n\n点「去授权」打开系统设置页手动开启；返回后自动识别结果。",
            confirmLabel = "去授权",
            onConfirm = { officialDialogMode = 0; openAllFilesSettings() },
            onDismiss = { officialDialogMode = 0; pendingOfficial = false; draft = draft.copy(officialDownload = false) },
        )
        PcsConfirmDialog(
            show = officialDialogMode == 2,
            title = "已关闭官方下载方式",
            message = "新的下载将回到 SAF 中转拷贝（分区存储），不再需要「所有文件访问」权限。\n\n「所有文件访问」能读写、删除整机所有文件，权限范围较大，用完建议撤销。App 无法替你撤销授权。",
            confirmLabel = "去系统撤销",
            cancelLabel = "稍后",
            onConfirm = { officialDialogMode = 0; openAllFilesSettings() },
            onDismiss = { officialDialogMode = 0 },
        )
        WindowDialog(
            show = passwordDialogVisible,
            title = "设置数据备份口令",
            summary = "设置后，存档里的订阅、名称映射、同步索引用口令加密（AES-256-GCM）。口令限 ${ArchivePasswordStore.MIN_LENGTH}–${ArchivePasswordStore.MAX_LENGTH} 位，只能用英文字母和数字。口令只存在本机，不会上传；App 被卸载或手机丢失后无法找回。",
            onDismissRequest = { passwordDialogVisible = false },
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("主密钥不参与口令加密，避免忘记口令后无法打开自己加密过的文件。口令只保护上传存档中的元数据。")
                TextField(
                    passwordDraft,
                    { raw -> passwordDraft = raw.filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }.take(ArchivePasswordStore.MAX_LENGTH) },
                    label = "口令（字母和数字）",
                    useLabelAsPlaceholder = true,
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton("取消", { passwordDialogVisible = false })
                    TextButton("保存", { saveArchivePassword() })
                }
            }
        }
        PcsConfirmDialog(
            show = clearPasswordDialogVisible,
            title = "清除备份口令？",
            message = "清除后，下次同步会上传明文存档（订阅、映射、索引都不再加密）。已经上传的加密存档仍需要原口令才能恢复。",
            confirmLabel = "清除",
            onConfirm = {
                clearPasswordDialogVisible = false
                ArchivePasswordStore(this).clear()
                Logger.i(TAG, "已清除数据备份口令")
                refreshArchivePasswordInfo()
                toast("已清除：下次备份将上传明文存档")
            },
            onDismiss = { clearPasswordDialogVisible = false },
        )
    }

    @Composable
    private fun SettingSwitchRow(title: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, Modifier.weight(1f))
            Switch(checked = checked, onCheckedChange = onChecked)
        }
    }

    @Composable
    private fun NumberInput(title: String, value: String, onValueChange: (String) -> Unit) {
        TextField(value, onValueChange, label = title, useLabelAsPlaceholder = true, singleLine = true, modifier = Modifier.fillMaxWidth())
    }
    // ---------------------------------------------------------------- 目录授权

    /**
     * 「选择下载目录」：先弹统一引导再拉起系统目录选择器（引导文案见 [BaseActivity.showPickDownloadDirHint]，
     * 与浏览页两处入口共用）。
     */
    private fun pickDownloadDir() {
        showPickDownloadDirHint(onConfirm = { openDownloadTreePicker() })
    }

    /**
     * 拉起系统目录选择器。
     *
     * 两点实测约束：
     * 1. **不加 `CATEGORY_OPENABLE`**：`ACTION_OPEN_DOCUMENT_TREE` 本身已限定目录语义，加了反而
     *    在部分 ROM（实测 Redmi / HyperOS，DocumentsUI 为 `com.google.android.documentsui`）上
     *    匹配不到处理者，直接 `ActivityNotFoundException` 崩掉；
     * 2. **必须兜底**：极度裁剪的 ROM 可能整个没有 SAF 提供器，这里只提示不崩，
     *    避免一个设置项把 App 带下去。
     */
    private fun openDownloadTreePicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_DOWNLOAD_DIR)
        } catch (e: Exception) {
            Logger.w(TAG, "拉起目录选择器失败", e)
            toastLong("本设备没有可用的目录选择器：${e.javaClass.simpleName}")
        }
    }

    @Deprecated("工程未引入 androidx.activity，暂用经典 onActivityResult 回调")
    @SuppressLint("SetTextI18n")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_PICK_DOWNLOAD_DIR -> {
                if (resultCode != RESULT_OK) return
                val uri = data?.data ?: return
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                } catch (e: Exception) {
                    toastLong("目录授权失败：${e.message}")
                    return
                }
                pendingDownloadTreeUri = uri.toString()
                pendingUriAuthorized = true
                downloadDirLabel = displayTreeName(uri)
            }

            REQ_MANAGE_ALL_FILES -> {
                // 从系统授权页返回：以实际权限为准回写开关（用户可能没真开）
                val granted = SafCopy.isAllFilesAccessGranted()
                pendingOfficial = granted
                draft = draft.copy(officialDownload = granted)
                toast(if (granted) "已启用官方下载方式" else "未授予「所有文件访问」，保持关闭")
            }
        }
    }

    /**
     * 官方下载方式开关：点击后 isChecked 已是新值，按开/关分流。
     *
     * 开：已持权限直接生效；否则弹说明，确认去系统页授权，取消则回退为关。
     * 关：立即停用直写（回到 SAF 中转）；App 无法自撤销系统权限，提示用户可手动去关。
     */
    private fun onOfficialToggled(enabled: Boolean) {
        if (enabled) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                pendingOfficial = false
                draft = draft.copy(officialDownload = false)
                toast("官方下载方式需 Android 11 及以上")
                return
            }
            if (SafCopy.isAllFilesAccessGranted()) {
                pendingOfficial = true
                draft = draft.copy(officialDownload = true)
                toast("已启用：下载将直写所选目录，不再中转拷贝")
                return
            }
            officialDialogMode = 1
        } else {
            pendingOfficial = false
            draft = draft.copy(officialDownload = false)
            officialDialogMode = 2
        }
    }

    /** 打开本 App 的「所有文件访问」系统授权页；部分 ROM 可能无此页，失败不崩 */
    private fun openAllFilesSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_MANAGE_ALL_FILES)
        } catch (e: Exception) {
            Logger.w(TAG, "打开所有文件访问设置页失败", e)
            toastLong("无法打开授权页：${e.javaClass.simpleName}")
            val granted = SafCopy.isAllFilesAccessGranted()
            pendingOfficial = granted
            draft = draft.copy(officialDownload = granted)
        }
    }

    /** Tree URI 的可读名：解析逻辑与下载中转共用 [SafCopy.displayName]，不在此重复实现 */
    private fun displayTreeName(uri: Uri): String = SafCopy.displayName(uri.toString())

    // ---------------------------------------------------------------- 读写

    private fun fillForm(s: AppSettings) {
        pendingDownloadTreeUri = s.downloadTreeUri
        pendingUriAuthorized = store.hasDownloadDirAccess(s.downloadTreeUri)
        downloadDirLabel = when {
            s.downloadTreeUri.isNullOrEmpty() -> "未选择"
            !pendingUriAuthorized -> "授权已失效，请重新选择：${s.downloadTreeUri}"
            else -> displayTreeName(Uri.parse(s.downloadTreeUri))
        }
        val effectiveOfficial = s.officialDownload && SafCopy.isAllFilesAccessGranted()
        pendingOfficial = effectiveOfficial
        draft = s.copy(officialDownload = effectiveOfficial)
        downloadThreads = s.downloadMaxGlobalThreads.toString()
        downloadChunkSize = s.downloadChunkSizeMb.toString()
        downloadConcurrentTasks = s.downloadMaxConcurrentTasks.toString()
        downloadRetries = s.downloadMaxRetries.toString()
        cdnRefreshInterval = s.cdnRefreshIntervalMinutes.toString()
        uploadThreads = s.uploadMaxGlobalThreads.toString()
        uploadChunkSize = s.uploadChunkSizeMb.toString()
        uploadConcurrentTasks = s.uploadMaxConcurrentTasks.toString()
        uploadRetries = s.uploadMaxRetries.toString()
    }

    private fun save() {
        val threads = parseInt(downloadThreads, 1, THREADS_MAX, "下载最大线程数") ?: return
        val chunk = parseLong(downloadChunkSize, 1, DOWNLOAD_CHUNK_MB_MAX, "下载分片大小") ?: return
        val concurrent = parseInt(downloadConcurrentTasks, 1, 50, "下载最大并发任务数") ?: return
        val retries = parseInt(downloadRetries, 0, 10, "下载最大重试次数") ?: return
        val cdnInterval = parseLong(cdnRefreshInterval, 1, 1440, "CDN 刷新间隔") ?: return
        val upThreads = parseInt(uploadThreads, 1, THREADS_MAX, "上传最大线程数") ?: return
        val upChunk = parseLong(uploadChunkSize, 4, UPLOAD_CHUNK_MB_MAX, "上传分片大小") ?: return
        val upConcurrent = parseInt(uploadConcurrentTasks, 1, 50, "上传最大并发任务数") ?: return
        val upRetries = parseInt(uploadRetries, 0, 10, "上传最大重试次数") ?: return

        val staleUri = pendingDownloadTreeUri.takeIf { it != null && !pendingUriAuthorized }
        if (staleUri != null) {
            store.releaseDownloadDirPermission(staleUri)
            toastLong("下载目录授权已失效，已清空，请重新选择")
        }
        val saved = draft.copy(
            downloadTreeUri = if (staleUri != null) null else pendingDownloadTreeUri,
            officialDownload = pendingOfficial,
            downloadMaxGlobalThreads = threads,
            downloadChunkSizeMb = chunk,
            downloadMaxConcurrentTasks = concurrent,
            downloadMaxRetries = retries,
            cdnRefreshIntervalMinutes = cdnInterval,
            uploadMaxGlobalThreads = upThreads,
            uploadChunkSizeMb = upChunk,
            uploadMaxConcurrentTasks = upConcurrent,
            uploadMaxRetries = upRetries,
        )
        store.save(saved)
        draft = saved
        Logger.configure(errors = saved.logErrors, verbose = saved.logVerbose)
        Logger.i(TAG, "设置已保存")
        toast("已保存")
        finish()
    }

    private fun parseInt(raw: String, min: Int, max: Int, name: String): Int? {
        val value = raw.toIntOrNull()
        if (value == null || value !in min..max) {
            toastRangeError(name, min.toLong(), max.toLong())
            return null
        }
        return value
    }

    private fun parseLong(raw: String, min: Long, max: Long, name: String): Long? {
        val value = raw.toLongOrNull()
        if (value == null || value !in min..max) {
            toastRangeError(name, min, max)
            return null
        }
        return value
    }
    // ---------------------------------------------------------------- 数据备份口令

    /** 口令状态文案：说清"设了会怎样、没设会怎样"，比只写"已设置"更有用 */
    @SuppressLint("SetTextI18n")
    private fun refreshArchivePasswordInfo() {
        archivePasswordSummary = if (ArchivePasswordStore(this).hasPassword()) {
            "当前：已设置口令。订阅、名称映射、同步索引用 AES-256-GCM 加密；主密钥仍是明文分件（忘记口令也还能打开自己加密过的文件）。"
        } else {
            "当前：未设置口令。存档是明文 zip，里面有加密主密钥、分享订阅与同步索引——共用设备时建议设一个。"
        }
    }

    /**
     * 设置/修改口令。
     *
     * 不做"输旧口令才能改"：口令只保护**上传的那份存档**，改口令后下次同步会用新口令重打一份；
     * 旧存档仍是旧口令（这也是为什么要用户自己记——我们不存任何可回退的副本）。
     *
     * 输入阶段限制为字母数字和最大长度，提交时再走 [ArchivePasswordStore.validate] 兜底；
     * 校验失败时弹窗保持打开，用户可以直接修正输入。
     */
    @SuppressLint("SetTextI18n")
    private fun promptArchivePassword() {
        passwordDraft = ""
        passwordDialogVisible = true
    }

    private fun saveArchivePassword() {
        val error = ArchivePasswordStore.validate(passwordDraft)
        if (error != null) {
            toastLong(error)
            return
        }
        ArchivePasswordStore(this).save(passwordDraft)
        Logger.i(TAG, "已设置数据备份口令（长度 ${passwordDraft.length}）")
        refreshArchivePasswordInfo()
        passwordDialogVisible = false
        toast("已设置：下次备份起生效（需要重新同步一次才会替换云端存档）")
    }

    private fun clearArchivePassword() {
        if (!ArchivePasswordStore(this).hasPassword()) {
            toast("当前没有设置口令")
            return
        }
        clearPasswordDialogVisible = true
    }

    // ---------------------------------------------------------------- 日志与诊断

    /** 日志占用文案：只列文件数与总大小，不展示内容（内容在导出包里） */
    @SuppressLint("SetTextI18n")
    private fun refreshLogInfo() {
        val files = Logger.logFiles(this)
        logSizeSummary = if (files.isEmpty()) {
            "暂无日志"
        } else {
            "${files.size} 个文件 · ${humanSize(files.sumOf { it.length() })}"
        }
    }

    /**
     * 导出日志：打包 → 交给系统分享面板。
     *
     * 用 ACTION_SEND + FileProvider 而不是 SAF 保存对话框，是因为日志通常要"发给开发者"，
     * 分享面板能直达邮件/IM；用户想要文件时在面板里选「保存到文件」同样可行。
     */
    @SuppressLint("SetTextI18n")
    private fun exportLogs() {
        if (Logger.logFiles(this).isEmpty()) {
            toastLong("还没有日志可导出：先复现问题，或先勾选「详细运行日志」再操作一次")
            return
        }
        pageScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { LogExport.build(this@SettingsActivity) }
            }.getOrElse { e ->
                Logger.e(TAG, "导出日志失败", e)
                toastLong("导出失败：${e.message ?: e.javaClass.simpleName}")
                return@launch
            }
            val uri = runCatching {
                FileProvider.getUriForFile(this@SettingsActivity, "$packageName.fileprovider", result.zip)
            }.getOrElse { e ->
                Logger.e(TAG, "日志包生成 URI 失败", e)
                toastLong("导出失败：${e.javaClass.simpleName}")
                return@launch
            }
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "BaiduPCS-Rust 日志")
                clipData = ClipData.newRawUri("logs", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(send, "导出日志到…").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching { startActivity(chooser) }.onFailure { e ->
                Logger.e(TAG, "拉起分享面板失败", e)
                toastLong("没有可接收文件的应用；日志包已生成：${result.zip.name}")
            }
            toast("已打包 ${result.files} 个日志文件 · ${humanSize(result.bytes)}")
        }
    }

    private fun toastRangeError(name: String, min: Long, max: Long) {
        toast("$name 需为 $min~$max 范围内的数字")
    }
}
