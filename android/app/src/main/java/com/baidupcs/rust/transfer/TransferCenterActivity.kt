package com.baidupcs.rust.transfer

import android.content.Intent
import android.os.Bundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.baidupcs.rust.clouddl.CloudDlActivity
import com.baidupcs.rust.core.CloudDlTask
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.download.DownloadItem
import com.baidupcs.rust.download.DownloadListActivity
import com.baidupcs.rust.download.DownloadRepository
import com.baidupcs.rust.download.DownloadStage
import com.baidupcs.rust.log.Logger
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.PullRefreshComposeView
import com.baidupcs.rust.ui.UnifiedTabScaffold
import com.baidupcs.rust.ui.humanSize
import com.baidupcs.rust.upload.UploadItem
import com.baidupcs.rust.upload.UploadListActivity
import com.baidupcs.rust.upload.UploadRepository
import com.baidupcs.rust.upload.UploadStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import com.baidupcs.rust.ui.PcsMiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "TransferCenterActivity"
private const val SAVE_PAGE_SIZE = 30

private enum class TransferTab(val title: String) {
    DOWNLOAD("下载"), UPLOAD("上传"), SAVE("转存"), CLOUD_ADD("云添加"),
}

private data class SaveRow(val json: String, val key: String)

/** 独立的官方风格四页签入口；当前实现与原下载/上传管理页并存。 */
class TransferCenterActivity : BaseActivity() {

    private lateinit var refreshHost: PullRefreshComposeView
    private var onPullRefresh: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DownloadRepository.hydrate(this)
        UploadRepository.hydrate(this)
        refreshHost = PullRefreshComposeView(this).apply {
            onRefresh = { onPullRefresh?.invoke() ?: run { isRefreshing = false } }
            setComposeContent {
                PcsMiuixTheme { TransferCenterContent() }
            }
        }
        setContentView(refreshHost)
    }

    @Composable
    private fun TransferCenterContent() {
        var tabIndex by rememberSaveable { mutableIntStateOf(0) }
        val downloads by DownloadRepository.items.collectAsState()
        val uploads by UploadRepository.items.collectAsState()
        val credentials = remember { CredentialsStore(this).load() }
        val scope = rememberCoroutineScope()

        var cloudTasks by remember { mutableStateOf<List<CloudDlTask>>(emptyList()) }
        var cloudLoading by remember { mutableStateOf(false) }
        var cloudLoaded by remember { mutableStateOf(false) }
        var cloudError by remember { mutableStateOf<String?>(null) }

        var saveRows by remember { mutableStateOf<List<SaveRow>>(emptyList()) }
        var saveCursor by remember { mutableStateOf("") }
        var saveOffset by remember { mutableStateOf("") }
        var saveHasMore by remember { mutableStateOf(false) }
        var saveLoading by remember { mutableStateOf(false) }
        var saveLoaded by remember { mutableStateOf(false) }
        var saveError by remember { mutableStateOf<String?>(null) }
        var pullRefreshing by remember { mutableStateOf(false) }

        fun loadCloud() {
            val account = credentials
            if (account == null) {
                cloudError = "请先登录百度网盘账号"
                cloudLoaded = true
                pullRefreshing = false
                return
            }
            if (cloudLoading) return
            cloudLoading = true
            cloudError = null
            scope.launch {
                try {
                    cloudTasks = CoreBridge.cloudDlListCore(account)
                    cloudLoaded = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    cloudError = e.message ?: "云添加列表加载失败"
                    Logger.e(TAG, "加载云添加任务失败", e)
                } finally {
                    cloudLoading = false
                    if (pullRefreshing) pullRefreshing = false
                }
            }
        }

        fun loadSavePage(reset: Boolean) {
            val account = credentials
            if (account == null) {
                saveError = "请先登录百度网盘账号"
                saveLoaded = true
                pullRefreshing = false
                return
            }
            if (saveLoading) return
            val requestCursor = if (reset) "" else saveCursor
            val requestOffset = if (reset) "" else saveOffset
            saveLoading = true
            saveError = null
            scope.launch {
                try {
                    val page = TransferSaveApi.fetch(account, requestCursor, SAVE_PAGE_SIZE, requestOffset)
                    val incoming = page.records.map { SaveRow(it, saveRecordKey(it)) }
                    saveRows = if (reset) incoming else (saveRows + incoming).distinctBy { it.key }
                    saveCursor = page.cursorId
                    saveOffset = page.offset
                    saveHasMore = page.hasMore && page.records.isNotEmpty()
                    saveLoaded = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    saveError = e.message ?: "转存记录加载失败"
                    Logger.e(TAG, "加载转存记录失败", e)
                } finally {
                    saveLoading = false
                    if (pullRefreshing) pullRefreshing = false
                }
            }
        }

        DisposableEffect(Unit) {
            onPullRefresh = {
                when (TransferTab.entries[tabIndex]) {
                    TransferTab.DOWNLOAD -> {
                        DownloadRepository.hydrate(this@TransferCenterActivity)
                        pullRefreshing = false
                    }
                    TransferTab.UPLOAD -> {
                        UploadRepository.hydrate(this@TransferCenterActivity)
                        pullRefreshing = false
                    }
                    TransferTab.SAVE -> if (saveLoading) {
                        pullRefreshing = false
                    } else {
                        pullRefreshing = true
                        loadSavePage(reset = true)
                    }
                    TransferTab.CLOUD_ADD -> if (cloudLoading) {
                        pullRefreshing = false
                    } else {
                        pullRefreshing = true
                        loadCloud()
                    }
                }
            }
            onDispose { onPullRefresh = null }
        }
        androidx.compose.runtime.SideEffect { refreshHost.isRefreshing = pullRefreshing }

        LaunchedEffect(tabIndex) {
            when (TransferTab.entries[tabIndex]) {
                TransferTab.SAVE -> if (!saveLoaded) loadSavePage(reset = true)
                TransferTab.CLOUD_ADD -> if (!cloudLoaded) loadCloud()
                else -> Unit
            }
        }

        Column(
            Modifier.fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("传输列表", Modifier.padding(start = 8.dp, top = 4.dp, bottom = 2.dp))
            UnifiedTabScaffold(
                tabs = TransferTab.entries,
                selectedTab = TransferTab.entries[tabIndex],
                onTabSelected = { tabIndex = TransferTab.entries.indexOf(it) },
                tabTitle = { it.title },
                modifier = Modifier.weight(1f),
            ) { activeTab ->
            when (activeTab) {
                TransferTab.DOWNLOAD -> {
                    val visible = downloads.filterNot { it.request.previewCache }
                        .sortedWith(compareByDescending<DownloadItem> { it.stage.isActive }.thenByDescending { it.request.id })
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        SmallTitle("本应用下载 · ${visible.size} 项")
                        TextButton("管理", { startActivity(Intent(this@TransferCenterActivity, DownloadListActivity::class.java)) })
                    }
                    if (visible.isEmpty()) EmptyMessage("暂无下载记录")
                    else LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(visible, key = { it.request.id }) { DownloadCard(it) }
                    }
                }

                TransferTab.UPLOAD -> {
                    val visible = uploads.sortedWith(
                        compareByDescending<UploadItem> { it.stage.isActive }.thenByDescending { it.request.id },
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        SmallTitle("本应用上传 · ${visible.size} 项")
                        TextButton("管理", { startActivity(Intent(this@TransferCenterActivity, UploadListActivity::class.java)) })
                    }
                    if (visible.isEmpty()) EmptyMessage("暂无上传记录")
                    else LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(visible, key = { it.request.id }) { UploadCard(it) }
                    }
                }

                TransferTab.SAVE -> {
                    SmallTitle("百度网盘转存记录")
                    when {
                        saveLoading && saveRows.isEmpty() -> EmptyMessage("正在加载转存记录…")
                        saveError != null && saveRows.isEmpty() -> {
                            EmptyMessage("加载失败：$saveError")
                            TextButton("重试", { loadSavePage(reset = true) })
                        }
                        saveLoaded && saveRows.isEmpty() -> EmptyMessage("暂无转存记录")
                        else -> LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(saveRows, key = { it.key }) { SaveCard(it.json) }
                            if (saveError != null) item { Text("加载下一页失败：$saveError") }
                            if (saveHasMore) item {
                                TextButton(
                                    if (saveLoading) "正在加载…" else "加载更多",
                                    { loadSavePage(reset = false) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }

                TransferTab.CLOUD_ADD -> {
                    SmallTitle("百度云添加任务")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton("管理 / 添加", {
                            startActivity(Intent(this@TransferCenterActivity, CloudDlActivity::class.java))
                        })
                    }
                    when {
                        cloudLoading && cloudTasks.isEmpty() -> EmptyMessage("正在加载云添加任务…")
                        cloudError != null && cloudTasks.isEmpty() -> {
                            EmptyMessage("加载失败：$cloudError")
                            TextButton("重试", { loadCloud() })
                        }
                        cloudLoaded && cloudTasks.isEmpty() -> EmptyMessage("暂无云添加任务")
                        else -> LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(cloudTasks, key = { it.taskId }) { CloudTaskCard(it) }
                        }
                    }
                }
            }
            }
        }
    }

    @Composable
    private fun DownloadCard(item: DownloadItem) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(item.request.filename)
                Text(downloadStatus(item))
                Text(item.request.remotePath)
            }
        }
    }

    @Composable
    private fun UploadCard(item: UploadItem) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(item.request.filename)
                Text(uploadStatus(item))
                Text(item.request.remotePath)
            }
        }
    }

    @Composable
    private fun SaveCard(raw: String) {
        val display = remember(raw) { parseSaveRecord(raw) }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(display.title)
                if (display.destination.isNotBlank()) Text("转存到 ${display.destination}")
                if (display.time.isNotBlank()) Text(display.time)
            }
        }
    }

    @Composable
    private fun CloudTaskCard(task: CloudDlTask) {
        val progress = if (task.fileSize > 0) {
            "${(task.finishedSize * 100 / task.fileSize).coerceIn(0, 100)}% · ${humanSize(task.finishedSize)}/${humanSize(task.fileSize)}"
        } else null
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(task.taskName.ifBlank { "云添加任务 #${task.taskId}" })
                Text(listOfNotNull(task.statusText, progress).joinToString(" · "))
                if (task.savePath.isNotBlank()) Text("保存到 ${task.savePath}")
                if (task.createTime > 0) Text(formatEpoch(task.createTime))
            }
        }
    }

    @Composable
    private fun EmptyMessage(message: String) {
        Text(message, Modifier.padding(horizontal = 8.dp, vertical = 12.dp))
    }

    private data class SaveDisplay(val title: String, val destination: String, val time: String)

    private fun parseSaveRecord(raw: String): SaveDisplay = runCatching {
        val value = JSONObject(raw)
        val toPath = value.firstString("toPath", "to_path", "path")
        val title = value.firstString("server_filename", "filename", "name", "title")
            .ifBlank { toPath.substringAfterLast('/').ifBlank { "转存记录" } }
        val destination = value.firstString("parentPath", "parent_path")
            .ifBlank { toPath.substringBeforeLast('/', "") }
        val time = value.optLong("transferTime", value.optLong("transfer_time"))
        SaveDisplay(title, destination, if (time > 0) formatEpoch(time) else "")
    }.getOrElse { SaveDisplay("转存记录", "", "") }

    private fun JSONObject.firstString(vararg names: String): String =
        names.firstNotNullOfOrNull { name ->
            optString(name).takeIf { it.isNotBlank() && it != "null" }
        }.orEmpty()

    private fun saveRecordKey(raw: String): String = runCatching {
        val value = JSONObject(raw)
        value.firstString("recordId", "record_id").ifBlank {
            val path = value.firstString("toPath", "to_path", "path")
            val time = value.optLong("transferTime", value.optLong("transfer_time"))
            "$path:$time".ifBlank { raw.hashCode().toString() }
        }
    }.getOrDefault(raw.hashCode().toString())

    private fun downloadStatus(item: DownloadItem): String = when (item.stage) {
        DownloadStage.QUEUED -> "排队中"
        DownloadStage.RUNNING -> "下载中 ${item.percent}% · ${humanSize(item.downloaded)}/${humanSize(item.total)}"
        DownloadStage.COPYING -> "正在保存到本机…"
        DownloadStage.PAUSED -> item.message ?: "已暂停 ${item.percent}%"
        DownloadStage.INTERRUPTED -> item.message ?: "已中断，可继续"
        DownloadStage.SUCCESS, DownloadStage.SUCCESS_DIRECT -> "已完成"
        DownloadStage.FAILED -> item.message ?: "下载失败"
    }

    private fun uploadStatus(item: UploadItem): String = when (item.stage) {
        UploadStage.QUEUED -> "排队中"
        UploadStage.STAGING -> "准备文件…"
        UploadStage.UPLOADING -> "上传中 ${item.percent}% · ${humanSize(item.uploaded)}/${humanSize(item.total)}"
        UploadStage.PAUSED -> item.message ?: "已暂停 ${item.percent}%"
        UploadStage.INTERRUPTED -> item.message ?: "已中断，可继续"
        UploadStage.SUCCESS -> "已完成"
        UploadStage.FAILED -> item.message ?: "上传失败"
    }

    private fun formatEpoch(value: Long): String {
        val millis = if (value < 1_000_000_000_000L) value * 1000 else value
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
    }
}
