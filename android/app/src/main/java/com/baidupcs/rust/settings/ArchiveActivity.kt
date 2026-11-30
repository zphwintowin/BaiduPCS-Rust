package com.baidupcs.rust.settings

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import com.baidupcs.rust.archive.ArchiveManager
import com.baidupcs.rust.archive.ArchiveZip
import com.baidupcs.rust.archive.BaiduArchiveBackend
import com.baidupcs.rust.archive.WebDavArchiveBackend
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.data.AppSettings
import com.baidupcs.rust.data.ArchiveSecretStore
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.data.SettingsStore
import com.baidupcs.rust.data.WebDavClient
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.formatEpochMillis
import com.baidupcs.rust.ui.PcsMiuixTheme
import com.baidupcs.rust.ui.PcsConfirmDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.baidupcs.rust.log.Logger
import java.io.File
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.window.WindowDialog

private const val TAG = "ArchiveActivity"

/**
 * 数据存档备份/恢复页（§模块 B5）：目标三态互斥（关闭 / 百度网盘 / WebDAV）+ 手动同步 / 恢复 / 删除 + 存档文件原样读写。
 *
 * 存档 = **明文 zip 包**（订阅 + 映射 + 主密钥，见 [ArchiveZip]），无口令/加密一层。同步为「下载→新者胜合并→回传」而非盲覆盖。
 *
 * 迁移语义（用户明确要求）：切到 WebDAV 时**必须先测连通成功**才动作——成功才「同步存档到 WebDAV + 若原目标=百度网盘
 * 删其 app 托管备份目录 + 切配置」；失败则原样返回错误、不删任何东西。反方向（WebDAV→别处）只更新本地配置、不替用户动
 * 其 WebDAV 服务器数据。
 *
 * Miuix Compose 页面，IO 密集操作走 [pageScope] + [Dispatchers.IO]；[busy] 防重入。
 */
class ArchiveActivity : BaseActivity() {

    private data class ConfirmActionState(
        val title: String,
        val message: String,
        val confirmLabel: String,
        val onConfirm: () -> Unit,
    )

    private data class Field(val label: String, val initial: String, val password: Boolean)
    private data class MultiFieldDialogState(
        val title: String,
        val message: String,
        val fields: List<Field>,
        val confirmLabel: String,
        val onConfirm: (List<String>) -> Unit,
    )

    private lateinit var store: SettingsStore
    private lateinit var secret: ArchiveSecretStore

    private var statusText by mutableStateOf("")
    private var selectedTarget by mutableStateOf(VIEW_NONE_ID)

    /** 有后台任务在跑时置位，禁用操作按钮防重入 */
    private var busy by mutableStateOf(false)

    /** 最近一次手动操作的结果文案（成功/失败），保留展示不被 syncUi 冲掉 */
    private var lastOp: String? = null
    private var confirmAction by mutableStateOf<ConfirmActionState?>(null)
    private var fieldDialog by mutableStateOf<MultiFieldDialogState?>(null)
    private var fieldDraft by mutableStateOf<List<String>>(emptyList())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SettingsStore(this)
        secret = ArchiveSecretStore(this)

        setContentView(ComposeView(this).apply { setContent { PcsMiuixTheme { Page() } } })
        syncUi()
    }

    @Composable
    private fun Page() {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Card(Modifier.fillMaxWidth()) { Text(statusText, Modifier.padding(14.dp)) }
            SmallTitle("备份目标（三选一）")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(8.dp)) {
                    TextButton("${if (selectedTarget == VIEW_NONE_ID) "●" else "○"} 关闭（不备份）", { selectedTarget = VIEW_NONE_ID }, enabled = !busy)
                    TextButton("${if (selectedTarget == VIEW_BAIDU_ID) "●" else "○"} 百度网盘（根目录下建备份目录）", { selectedTarget = VIEW_BAIDU_ID }, enabled = !busy)
                    TextButton("${if (selectedTarget == VIEW_WEBDAV_ID) "●" else "○"} WebDAV（自建服务器，仅 https）", { selectedTarget = VIEW_WEBDAV_ID }, enabled = !busy)
                    TextButton("应用所选目标", { applyTarget() }, enabled = !busy)
                }
            }
            SmallTitle("手动操作")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(8.dp)) {
                    TextButton("立即同步", { doSync() }, enabled = !busy)
                    TextButton("从备份恢复", { doRestore() }, enabled = !busy)
                    TextButton("删除备份", { confirmDeleteRemote() }, enabled = !busy)
                }
            }
            SmallTitle("存档文件（原样读写，可自查/手动搬移）")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(8.dp)) {
                    TextButton("下载备份文件", { startDownloadBackup() }, enabled = !busy)
                    TextButton("上传备份文件", { startUploadBackup() }, enabled = !busy)
                }
            }
            Text("备份内容：分享订阅 + 加密映射 + 主密钥（仅本机有密钥时），打包为明文 zip（不含本备份配置本身）。同步与云端按内容合并（新者胜、只增不删，本机删掉的不会被同步删云端）；恢复对已有主密钥/映射做非破坏合并。无需口令：新设备登录同账号选同一目标即自动拉回合并；也可用上方「下载/上传备份文件」手动搬运。")
        }
        val confirm = confirmAction
        PcsConfirmDialog(
            show = confirm != null,
            title = confirm?.title.orEmpty(),
            message = confirm?.message.orEmpty(),
            confirmLabel = confirm?.confirmLabel ?: "确定",
            onConfirm = { confirmAction = null; confirm?.onConfirm?.invoke() },
            onDismiss = { confirmAction = null },
        )
        val fields = fieldDialog
        WindowDialog(
            show = fields != null,
            title = fields?.title.orEmpty(),
            summary = fields?.message.orEmpty(),
            onDismissRequest = { fieldDialog = null },
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                fields?.fields?.forEachIndexed { index, field ->
                    TextField(
                        value = fieldDraft.getOrElse(index) { field.initial },
                        onValueChange = { value -> fieldDraft = fieldDraft.toMutableList().also { it[index] = value } },
                        label = field.label,
                        useLabelAsPlaceholder = true,
                        singleLine = true,
                        visualTransformation = if (field.password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton("取消", { fieldDialog = null })
                    TextButton(fields?.confirmLabel ?: "确认", {
                        val values = fieldDraft.toList()
                        fieldDialog = null
                        fields?.onConfirm?.invoke(values)
                    })
                }
            }
        }
    }

    // ---------------------------------------------------------------- 状态渲染

    @SuppressLint("SetTextI18n")
    private fun syncUi() {
        val s = store.load()
        statusText = buildString {
            appendLine("当前目标：${ArchiveManager.targetLabel(s.archiveTarget)}")
            if (s.archiveTarget == AppSettings.ARCHIVE_BAIDU) appendLine("备份目录：/${s.archiveBackupDirName}")
            if (s.archiveTarget == AppSettings.ARCHIVE_WEBDAV) appendLine("WebDAV：${s.webdavUrl ?: "未配置"}")
            append("上次同步：${if (s.lastArchiveBackupAt > 0) formatEpochMillis(s.lastArchiveBackupAt) else "从未"}")
            lastOp?.let { appendLine(); append(it) }
        }
        selectedTarget = when (s.archiveTarget) {
                AppSettings.ARCHIVE_BAIDU -> VIEW_BAIDU_ID
                AppSettings.ARCHIVE_WEBDAV -> VIEW_WEBDAV_ID
                else -> VIEW_NONE_ID
            }
    }

    private fun setOperationBusy(b: Boolean) {
        busy = b
    }

    // ---------------------------------------------------------------- 选择 / 迁移目标

    private fun applyTarget() {
        if (busy) return
        when (selectedTarget) {
            VIEW_BAIDU_ID -> configureBaidu()
            VIEW_WEBDAV_ID -> configureWebdav()
            else -> confirmTurnOff()
        }
    }

    private fun confirmTurnOff() {
        confirmAction = ConfirmActionState(
            title = "关闭备份",
            message = "将停止自动/手动同步。远端已有的存档文件不会被动删除（如需清理请先到「删除备份」）。",
            confirmLabel = "关闭",
        ) {
                store.update { it.copy(archiveTarget = AppSettings.ARCHIVE_NONE) }
                syncUi()
                toast("已关闭备份")
        }
    }

    private fun configureBaidu() {
        val cred = CredentialsStore(this).load()
        if (cred == null) {
            toastLong("未登录：请先回首页完成登录，再选百度网盘备份")
            return
        }
        val current = store.load()
        multiFieldDialog(
            title = "百度网盘备份",
            message = "将在网盘根目录建一个备份目录，其内明文 zip 存档与云端按内容合并同步（新者胜、只增不删）；" +
                "本机为空、云端已有存档时，选此目标即等于把云端拉回本机。无需口令。",
            fields = listOf(Field("备份目录名", current.archiveBackupDirName, false)),
        ) { vals ->
            val dirName = vals[0].trim().ifBlank { current.archiveBackupDirName }
            runConfig {
                val filled = CoreBridge.ensureUid(cred, CredentialsStore(this@ArchiveActivity))
                val probe = ArchiveManager.probe(BaiduArchiveBackend(this@ArchiveActivity, filled, dirName))
                if (!probe.ok) error("百度网盘连接失败：${probe.message}")
                // 先落配置，syncNow 才能据此解析出后端
                val rollbackTarget = current.archiveTarget
                val rollbackDirName = current.archiveBackupDirName
                store.update {
                    it.copy(archiveTarget = AppSettings.ARCHIVE_BAIDU, archiveBackupDirName = dirName)
                }
                // 同 configureWebdav：syncNow 失败不得把配置卡在「已是新目标但从没同步成功过」的半新状态
                val sync = try {
                    ArchiveManager.syncNow(this@ArchiveActivity)
                } catch (e: Exception) {
                    store.update { it.copy(archiveTarget = rollbackTarget, archiveBackupDirName = rollbackDirName) }
                    throw e
                }
                if (!sync.ok) {
                    store.update { it.copy(archiveTarget = rollbackTarget, archiveBackupDirName = rollbackDirName) }
                    error(sync.message)
                }
                "已设为百度网盘备份：${sync.message}"
            }
        }
    }

    private fun configureWebdav() {
        val current = store.load()
        val fields = listOf(
            Field("服务地址（https://…）", current.webdavUrl ?: "", false),
            Field("用户名", current.webdavUser ?: "", false),
            Field("访问口令", secret.webdavPass() ?: "", true),
            Field("存档子路径", current.webdavRemotePath, false),
        )
        multiFieldDialog(
            title = "WebDAV 备份（先测连接）",
            message = "仅支持 https。点「确认」后先测连接：成功才会与 WebDAV 按内容合并同步（若原为百度网盘则迁移后删除其备份目录）；" +
                "失败则原样返回错误、不改动任何数据。存档为明文 zip，无需备份口令；跨设备恢复只要登录同账号、选同一目标即可。\n" +
                "「存档子路径」必须是一个已命名文件夹（如 /BaiduPCS-Rust-Backup），不能填 /——实测坚果云等常见 WebDAV 服务商不允许在根目录直接建文件，填 / 会在上传那步失败。",
            fields = fields,
        ) { vals ->
            val url = vals[0].trim()
            val user = vals[1].trim()
            val webPass = vals[2]
            val remotePath = vals[3].trim()
            if (!url.startsWith("https://")) {
                toastLong("WebDAV 仅支持 https 地址")
                return@multiFieldDialog
            }
            if (remotePath.isBlank() || remotePath == "/") {
                toastLong("存档子路径必须是一个已命名文件夹（如 /BaiduPCS-Rust-Backup），不能留空或填 /")
                return@multiFieldDialog
            }
            runConfig {
                // 先建「待测」后端并 test；失败即返回、绝不动百度、不改配置
                val client = WebDavClient(url, user, webPass)
                val probe = ArchiveManager.probe(WebDavArchiveBackend(this@ArchiveActivity, client, remotePath))
                if (!probe.ok) error("WebDAV 连接失败：${probe.message}")
                // 成功：存 WebDAV 访问口令 + 落配置，然后走 syncNow 与云端合并同步
                secret.saveWebdavPass(webPass)
                val oldTarget = current.archiveTarget
                store.update {
                    it.copy(
                        archiveTarget = AppSettings.ARCHIVE_WEBDAV,
                        webdavUrl = url,
                        webdavUser = user,
                        webdavRemotePath = remotePath,
                    )
                }
                // syncNow 失败要把目标配置回滚成切之前的样子：上面已把 archiveTarget 落盘，
                // 不回滚的话「连不上/写根目录被拒」这类失败会把配置卡在半新不旧的状态（目标已是 WebDAV，但从没同步成功过）
                val rollbackTarget = current.archiveTarget
                val rollbackDirName = current.archiveBackupDirName
                val rollbackWebdavUrl = current.webdavUrl
                val rollbackWebdavUser = current.webdavUser
                val rollbackWebdavPath = current.webdavRemotePath
                fun rollbackConfig() {
                    store.update {
                        it.copy(
                            archiveTarget = rollbackTarget,
                            archiveBackupDirName = rollbackDirName,
                            webdavUrl = rollbackWebdavUrl,
                            webdavUser = rollbackWebdavUser,
                            webdavRemotePath = rollbackWebdavPath,
                        )
                    }
                }
                val sync = try {
                    ArchiveManager.syncNow(this@ArchiveActivity)
                } catch (e: Exception) {
                    rollbackConfig()
                    throw e
                }
                if (!sync.ok) {
                    rollbackConfig()
                    error(sync.message)
                }
                // 迁移清理：仅当同步成功且原为百度网盘 → 删 app 托管的备份目录
                if (oldTarget == AppSettings.ARCHIVE_BAIDU) {
                    runCatching {
                        val cred = CredentialsStore(this@ArchiveActivity).load()
                        if (cred != null) {
                            val filled = CoreBridge.ensureUid(cred, CredentialsStore(this@ArchiveActivity))
                            BaiduArchiveBackend(this@ArchiveActivity, filled, current.archiveBackupDirName).deleteRemote()
                        }
                    }
                }
                "已设为 WebDAV 备份：${sync.message}" +
                    if (oldTarget == AppSettings.ARCHIVE_BAIDU) "（已删除百度网盘备份目录）" else ""
            }
        }
    }

    // ---------------------------------------------------------------- 手动备份 / 恢复 / 删除

    private fun doSync() {
        if (busy) return
        val s = store.load()
        if (s.archiveTarget == AppSettings.ARCHIVE_NONE) {
            toast("请先选择备份目标")
            return
        }
        if (s.archiveTarget == AppSettings.ARCHIVE_BAIDU && CredentialsStore(this).load() == null) {
            toastLong("未登录：请先回首页完成登录")
            return
        }
        runConfig {
            val r = ArchiveManager.syncNow(this@ArchiveActivity)
            if (!r.ok) error(r.message)
            r.message
        }
    }

    private fun doRestore() {
        if (busy) return
        val s = store.load()
        if (s.archiveTarget == AppSettings.ARCHIVE_NONE) {
            toast("请先选择备份目标")
            return
        }
        if (s.archiveTarget == AppSettings.ARCHIVE_BAIDU && CredentialsStore(this).load() == null) {
            toastLong("未登录：请先回首页完成登录")
            return
        }
        confirmAction = ConfirmActionState(
            title = "从备份恢复",
            message =
                "将从${ArchiveManager.targetLabel(s.archiveTarget)}拉取存档并按内容合并到本机：\n" +
                    "· 订阅：新者胜 + 并集（本机独有的会保留）；\n" +
                    "· 映射：按加密文件名并集；\n" +
                    "· 主密钥：仅当本机没有密钥时才采纳云端那把，绝不被覆盖。\n\n" +
                    "存档为明文 zip，无需口令。确定？",
            confirmLabel = "恢复",
        ) {
                runConfig {
                    val r = ArchiveManager.restoreNow(this@ArchiveActivity)
                    if (!r.ok) error(r.message)
                    r.message
                }
        }
    }

    private fun confirmDeleteRemote() {
        if (busy) return
        val s = store.load()
        if (s.archiveTarget == AppSettings.ARCHIVE_NONE) {
            toast("当前未选择备份目标")
            return
        }
        confirmAction = ConfirmActionState(
            title = "删除远端备份",
            message =
                "将删除${ArchiveManager.targetLabel(s.archiveTarget)}上的存档" +
                    if (s.archiveTarget == AppSettings.ARCHIVE_BAIDU) "（连同其 app 托管备份目录，递归删除）" else "（仅本 App 写入的存档文件）" +
                    "。\n\n此操作不可撤销，本机数据不受影响。确定？",
            confirmLabel = "删除",
        ) {
                runConfig {
                    val r = ArchiveManager.deleteRemote(this@ArchiveActivity)
                    if (!r.ok) error(r.message)
                    r.message
                }
        }
    }

    // ---------------------------------------------------------------- 存档文件原样读写（SAF 逃生通道）

    /** 下载备份：拉起系统「另存为」→ 用户选保存位置 → [onActivityResult] 里把远端 zip 原样写入 */
    private fun startDownloadBackup() {
        if (busy) return
        val s = store.load()
        if (s.archiveTarget == AppSettings.ARCHIVE_NONE) {
            toast("请先选择备份目标")
            return
        }
        if (s.archiveTarget == AppSettings.ARCHIVE_BAIDU && CredentialsStore(this).load() == null) {
            toastLong("未登录：请先回首页完成登录")
            return
        }
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, ArchiveZip.ARCHIVE_FILE_NAME)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_DOWNLOAD_BACKUP)
        } catch (e: Exception) {
            Logger.w(TAG, "无法打开保存对话框", e)
            toastLong("无法打开保存对话框：${e.javaClass.simpleName}")
        }
    }

    /** 上传备份：拉起系统文件选择 → 用户选一个 .zip → [onActivityResult] 里原样覆盖远端（不合并、不校验内容） */
    private fun startUploadBackup() {
        if (busy) return
        val s = store.load()
        if (s.archiveTarget == AppSettings.ARCHIVE_NONE) {
            toast("请先选择备份目标")
            return
        }
        if (s.archiveTarget == AppSettings.ARCHIVE_BAIDU && CredentialsStore(this).load() == null) {
            toastLong("未登录：请先回首页完成登录")
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_UPLOAD_BACKUP)
        } catch (e: Exception) {
            Logger.w(TAG, "无法打开文件选择器", e)
            toastLong("无法打开文件选择器：${e.javaClass.simpleName}")
        }
    }

    @Deprecated("工程未引入 androidx.activity，暂用经典 onActivityResult 回调")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_DOWNLOAD_BACKUP -> runConfig {
                val out = contentResolver.openOutputStream(uri) ?: error("无法打开写入流")
                try {
                    val r = ArchiveManager.copyRemoteArchiveTo(this@ArchiveActivity, out)
                    if (!r.ok) error(r.message)
                    r.message
                } finally {
                    runCatching { out.close() }
                }
            }
            REQ_UPLOAD_BACKUP -> runConfig {
                val tmp = File(cacheDir, "upload_" + ArchiveZip.ARCHIVE_FILE_NAME)
                try {
                    val input = contentResolver.openInputStream(uri) ?: error("无法打开读取流")
                    input.use { src -> tmp.outputStream().use { out -> src.copyTo(out) } }
                    val r = ArchiveManager.uploadArchiveFrom(this@ArchiveActivity, tmp)
                    if (!r.ok) error(r.message)
                    r.message
                } finally {
                    runCatching { tmp.delete() }
                }
            }
        }
    }

    // ---------------------------------------------------------------- 协程包装

    /** 把一段阻塞操作放到 IO 跑，统一忙碌态 + 成功/失败提示，成功后刷新界面 */
    private fun runConfig(block: suspend () -> String) {
        setOperationBusy(true)
        setStatus("处理中…")
        pageScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { block() }
            }
            if (isFinishing || isDestroyed) return@launch
            setOperationBusy(false)
            result.onSuccess {
                lastOp = "→ $it"
                setStatus(it)
                toast(it)
            }.onFailure {
                val msg = it.message ?: it.javaClass.simpleName
                lastOp = "→ 失败：$msg"
                setStatus("失败：$msg")
                toastLong("失败：$msg")
            }
            syncUi()
        }
    }

    @SuppressLint("SetTextI18n")
    private fun setStatus(text: String) {
        statusText = text
    }

    // ---------------------------------------------------------------- 小工具


    /**
     * 多字段输入弹窗（本页配置用）。[onConfirm] 收到各框当前文本（顺序同 [fields]）；[neutralAllowEmpty] 时
     * 允许「无字段」也直接确认（本机已有密钥的恢复）。
     */
    private fun multiFieldDialog(
        title: String,
        message: String,
        fields: List<Field>,
        neutralAllowEmpty: Boolean = false,
        onConfirm: (List<String>) -> Unit,
    ) {
        fieldDraft = fields.map { it.initial }
        fieldDialog = MultiFieldDialogState(
            title = title,
            message = message,
            fields = fields,
            confirmLabel = if (fields.isEmpty() && neutralAllowEmpty) "恢复" else "确认",
            onConfirm = onConfirm,
        )
    }

    private companion object {
        const val REQ_DOWNLOAD_BACKUP = 3101
        const val REQ_UPLOAD_BACKUP = 3102
        val VIEW_NONE_ID = View.generateViewId()
        val VIEW_BAIDU_ID = View.generateViewId()
        val VIEW_WEBDAV_ID = View.generateViewId()
    }
}
