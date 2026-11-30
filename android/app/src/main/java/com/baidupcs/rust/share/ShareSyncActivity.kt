package com.baidupcs.rust.share

import android.annotation.SuppressLint
import android.os.Bundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.data.ShareSubscription
import com.baidupcs.rust.data.ShareSubscriptionStore
import com.baidupcs.rust.data.ShareSyncEntry
import com.baidupcs.rust.data.ShareSyncIndexStore
import com.baidupcs.rust.log.Logger
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.PcsMiuixTheme
import com.baidupcs.rust.ui.humanSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * 分享同步：把订阅里的内容**手动**镜像到网盘，并由本地索引记住「我们同步过什么」。
 *
 * 界面是**上下两棵树**：
 * - 上面 = 已同步的文件（来源是 [ShareSyncIndexStore]，勾选表示「从网盘删掉」）
 * - 下面 = 订阅当前的内容（勾选表示「同步到网盘」）
 *
 * 两个方向互不干扰：可以只同步、只删除，也可以一次都做。中间的横条可以上下拖，改变两棵树的高度，
 * 但各自至少留一行，避免拖没了一个就再也拉不回来。
 *
 * 「索引保证多不保证少」：同步前先写一条 pending 再动手，成功改 done、失败改 failed 但**条目保留**；
 * 唯一会让索引变少的操作就是用户在这里明确勾选的删除。少一条索引意味着一个以后既删不掉也管不了的文件。
 */
class ShareSyncActivity : BaseActivity() {

    private lateinit var sub: ShareSubscription
    private lateinit var subStore: ShareSubscriptionStore
    private lateinit var indexStore: ShareSyncIndexStore
    private lateinit var credentialsStore: CredentialsStore

    private var targetDirectory by mutableStateOf("")
    private var overwrite by mutableStateOf(false)
    private var upperTitle by mutableStateOf("已同步的文件")
    private var lowerTitle by mutableStateOf("订阅内容")
    private var statusText by mutableStateOf("准备中…")
    private var upperRows by mutableStateOf<List<SyncRow>>(emptyList())
    private var lowerRows by mutableStateOf<List<SyncRow>>(emptyList())
    private var upperPaneWeight by mutableStateOf(0.5f)

    private var upperTree: SyncTree? = null
    private var lowerTree: SyncTree? = null
    private var sourceNodes: Map<String, ShareSyncNode> = emptyMap()

    /** 索引原始条目（删除时要用 remotePath，而树里的行只有 relPath）。 */
    private var indexEntries: List<ShareSyncEntry> = emptyList()

    private var busy by mutableStateOf(false)
    private var confirmTitle by mutableStateOf("")
    private var confirmMessage by mutableStateOf("")
    private var confirmButton by mutableStateOf("")
    private var confirmVisible by mutableStateOf(false)
    private var confirmAction: (() -> Unit)? = null
    private var busyTitle by mutableStateOf("")
    private var busyMessage by mutableStateOf("")
    private var busyDialogVisible by mutableStateOf(false)
    private var canceling by mutableStateOf(false)

    /** 执行中的进度弹窗；点「取消」只置标志位，让执行层在**下一个文件开始前**停下。 */
    @Volatile
    private var cancelRequested = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_SUBSCRIPTION_ID)
        subStore = ShareSubscriptionStore(this)
        indexStore = ShareSyncIndexStore(this)
        credentialsStore = CredentialsStore(this)
        val found = id?.let { subStore.find(it) }
        if (found == null) {
            toastLong("订阅不存在，可能已被删除")
            finish()
            return
        }
        sub = found

        targetDirectory = defaultTargetDir()
        setContentView(ComposeView(this).apply { setContent { PcsMiuixTheme { Page() } } })
        refreshUpper()
        loadSource()
    }

    // ------------------------------------------------------------------ 布局

    @Composable
    private fun Page() {
        val splitHeightPx = with(LocalDensity.current) { LocalConfiguration.current.screenHeightDp.dp.toPx() }.coerceAtLeast(1f)
        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("同步到网盘目录")
            TextField(targetDirectory, { targetDirectory = it }, label = "目标目录", useLabelAsPlaceholder = true, singleLine = true, modifier = Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("覆盖同名文件（旧文件会进百度回收站，可恢复）", Modifier.weight(1f))
                Switch(checked = overwrite, onCheckedChange = { overwrite = it })
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton("展开全部", { setExpanded(true) })
                TextButton("折叠全部", { setExpanded(false) })
            }
            Text(upperTitle)
            LazyColumn(Modifier.fillMaxWidth().weight(upperPaneWeight)) {
                items(upperRows, key = { "upper:${it.relPath}" }) { SyncTreeRow(it, true) }
            }
            Text(
                "──── 上下拖动调整两棵树的高度 ────",
                Modifier.fillMaxWidth().pointerInput(Unit) {
                    detectVerticalDragGestures { change, dragAmount ->
                        change.consume()
                        upperPaneWeight = (upperPaneWeight + dragAmount / splitHeightPx).coerceIn(0.15f, 0.85f)
                    }
                },
            )
            Text(lowerTitle)
            LazyColumn(Modifier.fillMaxWidth().weight(1f - upperPaneWeight)) {
                items(lowerRows, key = { "lower:${it.relPath}" }) { SyncTreeRow(it, false) }
            }
            Text(statusText)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                TextButton("同步选中", { confirmSync() }, enabled = !busy)
                TextButton("删除选中", { confirmDelete() }, enabled = !busy)
            }
        }
        if (confirmVisible) {
            com.baidupcs.rust.ui.PcsConfirmDialog(
                show = true,
                title = confirmTitle,
                message = confirmMessage,
                confirmLabel = confirmButton,
                onConfirm = { confirmVisible = false; confirmAction?.invoke(); confirmAction = null },
                onDismiss = { confirmVisible = false; confirmAction = null },
            )
        }
        WindowDialog(show = busyDialogVisible, title = busyTitle, summary = busyMessage, onDismissRequest = {}) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!canceling) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton("取消", {
                        cancelRequested = true
                        canceling = true
                        busyMessage = "正在取消：当前这个文件处理完就停（已完成的会写进索引）…"
                    })
                }
            }
        }
    }

    @Composable
    private fun SyncTreeRow(row: SyncRow, upper: Boolean) {
        val state = when (row.state) {
            CheckState.ALL -> ToggleableState.On
            CheckState.SOME -> ToggleableState.Indeterminate
            CheckState.NONE -> ToggleableState.Off
        }
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(start = (8 + row.depth * 14).dp, end = 8.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                TextButton(if (row.isDir && row.hasChildren) if (row.expanded) "▾" else "▸" else " ", {
                    if (upper) toggleExpandUpper(row) else toggleExpandLower(row)
                })
                Checkbox(state, onClick = { if (upper) toggleUpper(row) else toggleLower(row) })
                Column(Modifier.weight(1f).padding(vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(row.name + if (row.isDir) "/" else "")
                    if (!row.isDir && row.size > 0) Text(humanSize(row.size))
                }
            }
        }
    }

    // -------------------------------------------------------------- 数据装载

    private fun defaultTargetDir(): String =
        sub.syncTargetDir.ifEmpty { "/分享同步/${sub.name}" }

    private fun refreshUpper() {
        indexEntries = indexStore.entries(sub.id)
        val tree = buildIndexTree(indexEntries)
        upperTree = tree
        upperRows = tree.rows()
        updateTitles()
    }

    private fun loadSource() {
        pageScope.launch {
            status("正在读取订阅内容…")
            val raw = credentialsStore.load()
            if (raw == null) {
                status("未登录，无法读取订阅")
                return@launch
            }
            val filled = runCatching { CoreBridge.ensureUid(raw, credentialsStore) }.getOrDefault(raw)
            val fetched = runCatching {
                withContext(Dispatchers.IO) {
                    ShareSyncSource.fetch(filled, sub) { files ->
                        runOnUiThread { status("正在读取订阅内容… 已发现 $files 个文件") }
                    }
                }
            }
            fetched.onSuccess { tree ->
                sourceNodes = tree.nodes.associateBy { it.relPath }
                val model = buildSourceTree(tree.nodes)
                lowerTree = model
                lowerRows = model.rows()
                status(
                    "订阅共 ${tree.nodes.size} 项（文件 ${tree.files}）" +
                        if (tree.truncated) "，内容过多已截断" else "",
                )
                updateTitles()
            }.onFailure { e ->
                Logger.w(TAG, "读取订阅内容失败", e)
                status("读取订阅内容失败：${e.message?.take(80) ?: "未知原因"}")
            }
        }
    }

    // ------------------------------------------------------------------ 交互

    private fun toggleUpper(row: SyncRow) {
        val tree = upperTree ?: return
        if (row.isDir && !row.hasChildren) return
        tree.toggle(row)
        upperRows = tree.rows()
        updateTitles()
    }

    private fun toggleLower(row: SyncRow) {
        val tree = lowerTree ?: return
        if (row.isDir && !row.hasChildren) return
        tree.toggle(row)
        lowerRows = tree.rows()
        updateTitles()
    }

    private fun toggleExpandUpper(row: SyncRow) {
        val tree = upperTree ?: return
        if (!row.isDir || !row.hasChildren) return
        tree.toggleExpanded(row.relPath)
        upperRows = tree.rows()
    }

    private fun toggleExpandLower(row: SyncRow) {
        val tree = lowerTree ?: return
        if (!row.isDir || !row.hasChildren) return
        tree.toggleExpanded(row.relPath)
        lowerRows = tree.rows()
    }

    private fun setExpanded(expand: Boolean) {
        upperTree?.let { if (expand) it.expandAll() else it.collapseAll(); upperRows = it.rows() }
        lowerTree?.let { if (expand) it.expandAll() else it.collapseAll(); lowerRows = it.rows() }
    }

    @SuppressLint("SetTextI18n")
    private fun updateTitles() {
        val up = upperTree?.checkedCount() ?: 0
        val low = lowerTree?.checkedCount() ?: 0
        val done = indexEntries.count { it.status == ShareSyncEntry.STATUS_DONE }
        upperTitle = "已同步到网盘 ${indexEntries.size} 项（完成 $done）· 勾选＝从网盘删除 · 已选 $up"
        lowerTitle = "订阅内容（勾选＝同步到网盘）· 已选 $low"
    }

    private fun status(text: String) {
        statusText = text
    }

    // ------------------------------------------------------------------ 动作

    private fun confirmSync() {
        if (busy) return
        val tree = lowerTree ?: return
        val picked = tree.checkedFiles()
        if (picked.isEmpty()) {
            toast("先勾选要同步的文件")
            return
        }
        val dir = targetDirectory.trim()
        if (!dir.startsWith("/")) {
            toastLong("目标目录要以 / 开头的网盘绝对路径")
            return
        }
        val files = picked.mapNotNull { sourceNodes[it.relPath] }
        if (files.isEmpty()) {
            toast("勾选项里没有可同步的文件")
            return
        }
        val overwrite = overwrite
        val detail = "将同步 ${files.size} 个文件到 $dir" +
            if (overwrite) "，同名文件会被覆盖（旧文件进回收站）" else "，同名文件会自动加 _1 版本号"
        confirm("开始同步？", detail, "同步") { runSync(files, dir, overwrite) }
    }

    private fun runSync(files: List<ShareSyncNode>, dir: String, overwrite: Boolean) {
        busy = true
        cancelRequested = false
        showBusy("正在同步")
        pageScope.launch {
            try {
                val raw = credentialsStore.load()
                if (raw == null) {
                    toastLong("未登录")
                    return@launch
                }
                val filled = runCatching { CoreBridge.ensureUid(raw, credentialsStore) }.getOrDefault(raw)
                status("正在打开分享…")
                updateBusy("正在打开分享…")
                val preview = runCatching { CoreBridge.sharePreviewCore(filled, sub.url, sub.password) }
                    .getOrElse { e ->
                        Logger.w(TAG, "同步前打开分享失败", e)
                        toastLong("打开分享失败：${e.message?.take(80) ?: "未知原因"}")
                        return@launch
                    }
                val summary = withContext(Dispatchers.IO) {
                    ShareSyncRunner(this@ShareSyncActivity).sync(
                        cred = filled,
                        shareCtx = preview.context,
                        sub = sub,
                        targetDir = dir,
                        files = files,
                        overwrite = overwrite,
                        index = indexStore,
                        shouldStop = { cancelRequested },
                    ) { done, total, label ->
                        runOnUiThread { status("同步中 $done/$total：$label") }
                        updateBusy("同步中 ${done + 1}/$total：$label")
                    }
                }
                subStore.upsert(sub.copy(syncTargetDir = dir))
                sub = sub.copy(syncTargetDir = dir)
                refreshUpper()
                status(
                    if (summary.cancelled) {
                        "已取消：完成 ${summary.synced} 个，剩余未处理（索引里仍是待同步状态，可再点一次同步）"
                    } else {
                        "同步完成：成功 ${summary.synced}、失败 ${summary.failed}" +
                            if (summary.errors.isEmpty()) "" else "（${summary.errors.first()}）"
                    },
                )
                when {
                    summary.cancelled -> toast("已取消：完成 ${summary.synced} 个")
                    summary.failed > 0 -> toastLong("有 ${summary.failed} 个文件没同步成功，详见日志")
                    else -> toast("同步完成：${summary.synced} 个文件")
                }
            } finally {
                busy = false
                dismissBusy()
            }
        }
    }

    private fun confirmDelete() {
        if (busy) return
        val tree = upperTree ?: return
        val picked = tree.checkedFiles().map { it.relPath }.toSet()
        if (picked.isEmpty()) {
            toast("先勾选要删除的条目")
            return
        }
        val targets = indexEntries.filter { it.relPath in picked }
        if (targets.isEmpty()) {
            toast("勾选项不在索引里")
            return
        }
        val dirs = targets.count { it.isDir }
        val detail = "将从网盘删除 ${targets.size} 项（其中 $dirs 个目录会连同内部全部内容一起删除）。\n" +
            "删除的文件在百度回收站可恢复，但 App 里的索引会一并移除。"
        confirm("删除选中条目？", detail, "删除") { runDelete(targets) }
    }

    private fun runDelete(entries: List<ShareSyncEntry>) {
        busy = true
        cancelRequested = false
        showBusy("正在删除")
        pageScope.launch {
            try {
                val raw = credentialsStore.load()
                if (raw == null) {
                    toastLong("未登录")
                    return@launch
                }
                val filled = runCatching { CoreBridge.ensureUid(raw, credentialsStore) }.getOrDefault(raw)
                val summary = withContext(Dispatchers.IO) {
                    ShareSyncRunner(this@ShareSyncActivity).delete(
                        cred = filled,
                        sub = sub,
                        entries = entries,
                        index = indexStore,
                        shouldStop = { cancelRequested },
                    ) { done, total, label ->
                        runOnUiThread { status("删除中 $done/$total：$label") }
                        updateBusy("删除中 ${done + 1}/$total：$label")
                    }
                }
                refreshUpper()
                status(
                    if (summary.cancelled) {
                        "已取消：删除 ${summary.deleted} 项，其余未处理"
                    } else {
                        "删除完成：成功 ${summary.deleted}、失败 ${summary.failed}"
                    },
                )
                when {
                    summary.cancelled -> toast("已取消：删除 ${summary.deleted} 项")
                    summary.failed > 0 -> toastLong("有 ${summary.failed} 项没删掉，详见日志")
                    else -> toast("已删除 ${summary.deleted} 项")
                }
            } finally {
                busy = false
                dismissBusy()
            }
        }
    }

    // ------------------------------------------------------------------ 进度弹窗

    private fun showBusy(title: String) {
        busyTitle = title
        busyMessage = "准备中…"
        busyDialogVisible = true
        canceling = false
    }

    private fun updateBusy(text: String) {
        runOnUiThread { busyMessage = text }
    }

    private fun dismissBusy() {
        runOnUiThread {
            busyDialogVisible = false
        }
    }

    private fun confirm(title: String, message: String, positive: String, action: () -> Unit) {
        confirmTitle = title
        confirmMessage = message
        confirmButton = positive
        confirmAction = action
        confirmVisible = true
    }

    companion object {
        const val EXTRA_SUBSCRIPTION_ID = "subscription_id"

        private const val TAG = "ShareSyncActivity"

    }
}
