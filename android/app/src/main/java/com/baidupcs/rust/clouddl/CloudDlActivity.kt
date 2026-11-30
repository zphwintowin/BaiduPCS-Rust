package com.baidupcs.rust.clouddl

import android.os.Bundle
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import com.baidupcs.rust.core.CloudDlTask
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.log.Logger
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.PcsConfirmDialog
import com.baidupcs.rust.ui.PcsMiuixTheme
import com.baidupcs.rust.ui.formatEpochSec
import com.baidupcs.rust.ui.humanSize
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField

private const val TAG = "CloudDlActivity"

/** Miuix cloud-add form and task list. The actual task service remains Baidu's cloud API. */
class CloudDlActivity : BaseActivity() {
    companion object { const val EXTRA_SAVE_PATH = "save_path" }
    private lateinit var controller: CloudDlController
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = CloudDlController(this, intent.getStringExtra(EXTRA_SAVE_PATH) ?: "/", false) { finish() }
        setContentView(ComposeView(this).apply { setContent { PcsMiuixTheme { controller.CloudAddPage() } } })
        controller.loadTasks()
    }
    override fun onResume() { super.onResume(); controller.startPolling() }
    override fun onPause() { controller.stopPolling(); super.onPause() }
}

class CloudDlController(private val activity: BaseActivity, private val initialPath: String, private val floating: Boolean, initialUrl: String = "", private val onClose: () -> Unit) {
    private val pageScope get() = activity.pageScope
    private val isFinishing get() = activity.isFinishing
    private val isDestroyed get() = activity.isDestroyed
    private fun toast(message: String) = activity.toast(message)
    private val pollIntervalMs = 4_000L
    private var cred: BaiduCredentials? = null
    private var savePath = "/"
    private var urlValue by mutableStateOf(initialUrl)
    private var status by mutableStateOf(if (floating) "" else "加载中…")
    private var tasks by mutableStateOf<List<CloudDlTask>>(emptyList())
    private var busy by mutableStateOf(false)
    private var pollJob: Job? = null

    init {
        cred = CredentialsStore(activity).load()
        savePath = initialPath.takeIf { it.startsWith("/") } ?: "/"
    }
    fun stopPolling() { pollJob?.cancel(); pollJob = null }

    @Composable
    fun CloudAddPage() {
        var clearDialog by remember { mutableStateOf(false) }
        Column(
            (if (floating) Modifier.fillMaxWidth().heightIn(max = 460.dp) else Modifier.fillMaxSize())
                .verticalScroll(rememberScrollState())
                .padding(horizontal = if (floating) 0.dp else 16.dp, vertical = if (floating) 0.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(if (floating) 4.dp else 8.dp),
        ) {
            Text("离线下载到：$savePath")
            TextField(
                value = urlValue,
                onValueChange = { urlValue = it },
                label = "下载链接",
                useLabelAsPlaceholder = true,
                singleLine = false,
                modifier = Modifier.fillMaxWidth(),
            )
            Text("支持 HTTP / HTTPS / 磁力链接 / ed2k")
            if (status.isNotBlank()) Text(status)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = if (floating) Arrangement.Center else Arrangement.spacedBy(6.dp)) {
                TextButton(if (busy) "正在提交…" else "开始离线下载", { submitTask() }, enabled = !busy)
                if (!floating) {
                    TextButton("刷新", { loadTasks() })
                    TextButton("清空记录", { clearDialog = true })
                }
            }
            if (!floating && tasks.isEmpty()) {
                Card(Modifier.fillMaxWidth()) {
                    Text("粘贴链接点「开始离线下载」即可，任务由百度云端拉取并直接存进网盘。", Modifier.padding(14.dp))
                }
            } else if (!floating) {
                tasks.sortedWith(compareByDescending<CloudDlTask> { it.status == 1 }.thenByDescending { it.createTime })
                    .forEach { CloudTaskCard(it) }
            }
        }
        PcsConfirmDialog(
            show = clearDialog,
            title = "清空离线下载记录",
            message = "确定清空全部离线下载任务记录？已下载并存入网盘的文件不受影响，仅清除任务列表。",
            confirmLabel = "清空",
            onConfirm = { clearDialog = false; runTaskOp("已清空记录") { CoreBridge.cloudDlClearCore(it) } },
            onDismiss = { clearDialog = false },
        )
    }

    @Composable
    private fun CloudTaskCard(task: CloudDlTask) {
        val running = task.status == 1
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(task.taskName.ifBlank { "（未命名任务）" })
                val progress = if (task.fileSize > 0) {
                    " · ${humanSize(task.finishedSize)}/${humanSize(task.fileSize)}${if (running) " · ${percent(task)}%" else ""}"
                } else ""
                Text("${task.statusText}$progress")
                Text("保存：${task.savePath} · ${formatEpochSec(task.createTime)}")
                if (task.sourceUrl.isNotBlank()) Text("来源：${task.sourceUrl.take(120)}")
                TextButton(if (running) "取消" else "删除", {
                    runTaskOp(if (running) "已取消" else "已删除") {
                        if (running) CoreBridge.cloudDlCancelCore(it, task.taskId)
                        else CoreBridge.cloudDlDeleteCore(it, task.taskId)
                    }
                })
            }
        }
    }

    fun startPolling() {
        pollJob?.cancel()
        pollJob = pageScope.launch {
            while (true) {
                delay(pollIntervalMs)
                if (tasks.any { it.status == 1 }) loadTasks()
            }
        }
    }

    private fun submitTask() {
        val account = cred ?: run { toast("未登录：请先登录后再试"); return }
        val url = urlValue.trim()
        if (url.isEmpty()) { toast("请先粘贴下载链接"); return }
        if (busy) { toast("上一次提交还没结束，请稍候"); return }
        busy = true
        status = "提交中…"
        pageScope.launch {
            val result = runCatching { CoreBridge.cloudDlAddCore(account, url, savePath) }
            busy = false
            if (isFinishing || isDestroyed) return@launch
            result.fold(
                onSuccess = {
                    toast("已添加离线下载任务 #$it")
                    urlValue = ""
                    if (floating) onClose() else loadTasks()
                },
                onFailure = {
                    Logger.e(TAG, "离线下载：添加任务失败", it)
                    status = "添加失败：${it.message?.take(200) ?: "未知错误"}"
                },
            )
        }
    }

    fun loadTasks() {
        val account = cred ?: return
        pageScope.launch {
            runCatching { CoreBridge.cloudDlListCore(account) }
                .onSuccess { result ->
                    tasks = result
                    status = if (result.isEmpty()) "暂无离线下载任务" else "共 ${result.size} 条（进行中 ${result.count { it.status == 1 }}）"
                }
                .onFailure {
                    Logger.e(TAG, "离线下载：加载任务列表失败", it)
                    status = "加载失败：${it.message?.take(200) ?: "未知错误"}"
                }
        }
    }

    private fun runTaskOp(okLabel: String, op: suspend (BaiduCredentials) -> Unit) {
        val account = cred ?: return
        pageScope.launch {
            runCatching { op(account) }
                .onSuccess { toast(okLabel); loadTasks() }
                .onFailure { toast("操作失败：${it.message?.take(160) ?: "未知错误"}") }
        }
    }

    private fun percent(task: CloudDlTask): Int =
        if (task.fileSize > 0) (task.finishedSize * 100 / task.fileSize).coerceIn(0L, 100L).toInt() else 0
}
