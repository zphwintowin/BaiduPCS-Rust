package com.baidupcs.rust.files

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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.rememberNestedScrollInteropConnection
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.core.RecycleBinCoreBridge
import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.recycle.RecycleEntry
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.PcsConfirmDialog
import com.baidupcs.rust.ui.PcsMiuixTheme
import com.baidupcs.rust.ui.PullRefreshComposeView
import com.baidupcs.rust.ui.humanSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton

/** Miuix recycle bin page with paged loading, single/bulk restore and permanent deletion. */
class RecycleBinActivity : BaseActivity() {

    private lateinit var refreshHost: PullRefreshComposeView
    private val entries = mutableStateListOf<RecycleEntry>()
    private var selected by mutableStateOf<Set<Long>>(emptySet())
    private var status by mutableStateOf("")
    private var refreshing by mutableStateOf(false)
    private var nextStart = 0
    private var hasMore = true
    private var loading = false
    private var restoreTarget by mutableStateOf<RecycleEntry?>(null)
    private var batchConfirmation by mutableStateOf<BatchConfirmation?>(null)

    private data class BatchConfirmation(val message: String, val positive: String, val action: () -> Unit)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        refreshHost = PullRefreshComposeView(this).apply {
            onRefresh = { refresh() }
            setComposeContent { PcsMiuixTheme { RecycleBinPage() } }
        }
        setContentView(refreshHost)
        refresh()
    }

    @Composable
    private fun RecycleBinPage() {
        SideEffect { refreshHost.isRefreshing = refreshing }
        Column(
            Modifier.fillMaxSize().nestedScroll(rememberNestedScrollInteropConnection()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("回收站")
            Text(status)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton("全选", {
                    selected = if (selected.size == entries.size) emptySet() else entries.mapTo(LinkedHashSet()) { it.fsId }
                })
                TextButton("恢复所选", { confirmBulkRestore() })
                TextButton("删除所选", { confirmBulkDelete() })
                TextButton("全部清除", { confirmClear() })
            }
            if (entries.isEmpty()) {
                Text(if (loading) "正在加载回收站…" else "回收站为空", Modifier.padding(16.dp))
            } else {
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(entries, key = { it.fsId }) { entry -> RecycleCard(entry) }
                    if (hasMore) item { TextButton("加载更多", { loadPage() }, modifier = Modifier.fillMaxWidth()) }
                }
            }
        }
        val restore = restoreTarget
        PcsConfirmDialog(
            show = restore != null,
            title = "恢复到原位置？",
            message = restore?.let { "${it.filename}\n${it.path}\n\n如果原路径存在同名文件，百度网盘会返回冲突错误，不会自动覆盖。" }.orEmpty(),
            confirmLabel = "恢复",
            onConfirm = { restore?.let(::restore); restoreTarget = null },
            onDismiss = { restoreTarget = null },
        )
        val batch = batchConfirmation
        PcsConfirmDialog(
            show = batch != null,
            title = "确认操作",
            message = batch?.message.orEmpty(),
            confirmLabel = batch?.positive ?: "确认",
            onConfirm = { batch?.action?.invoke(); batchConfirmation = null },
            onDismiss = { batchConfirmation = null },
        )
    }

    @Composable
    private fun RecycleCard(entry: RecycleEntry) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text((if (entry.isDir) "📁 " else "📄 ") + entry.filename)
                        Text(entry.path)
                        Text(if (entry.isDir) "文件夹" else humanSize(entry.size))
                    }
                    Checkbox(
                        state = if (entry.fsId in selected) ToggleableState.On else ToggleableState.Off,
                        onClick = {
                            val checked = entry.fsId !in selected
                            selected = if (checked) selected + entry.fsId else selected - entry.fsId
                        },
                    )
                }
                TextButton("恢复", { confirmRestore(entry) })
            }
        }
    }

    private fun refresh() {
        if (loading) return
        entries.clear()
        selected = emptySet()
        nextStart = 0
        hasMore = true
        refreshing = true
        loadPage()
    }

    private fun loadPage() {
        if (loading || !hasMore) return
        val store = CredentialsStore(this)
        val raw = store.load()
        if (raw == null) {
            status = "未登录，请先在首页登录百度账号"
            refreshing = false
            return
        }
        loading = true
        status = if (entries.isEmpty()) "正在加载回收站…" else "正在加载更多…"
        pageScope.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                    val cred = CoreBridge.ensureUid(raw, store)
                    RecycleBinCoreBridge.list(cred, nextStart, PAGE_SIZE)
                }
                val known = entries.mapTo(HashSet()) { it.fsId }
                val newEntries = page.filter { known.add(it.fsId) }
                entries.addAll(newEntries)
                nextStart += page.size
                hasMore = page.size == PAGE_SIZE && newEntries.isNotEmpty()
                status = if (entries.isEmpty()) "回收站为空" else "已加载 ${entries.size} 项${if (hasMore) "，可继续加载" else ""}"
            } catch (e: Exception) {
                status = "无法获取回收站：${e.message ?: "未知错误"}"
            } finally {
                loading = false
                refreshing = false
            }
        }
    }

    private fun confirmRestore(entry: RecycleEntry) { restoreTarget = entry }

    private fun confirmBulkRestore() = confirmBatch("恢复所选 ${selected.size} 项？", "批量恢复") { bulkAction(true) }
    private fun confirmBulkDelete() = confirmBatch("永久删除所选 ${selected.size} 项？此操作不可恢复。", "永久删除") { bulkAction(false) }
    private fun confirmClear() = confirmBatch("永久清除回收站全部内容？此操作不可恢复。", "全部清除") { clearAll() }

    private fun confirmBatch(message: String, positive: String, action: () -> Unit) {
        if (selected.isEmpty() && positive != "全部清除") { toast("请先选择项目"); return }
        batchConfirmation = BatchConfirmation(message, positive, action)
    }

    private fun bulkAction(restore: Boolean) {
        val ids = selected.toList()
        runAction(if (restore) "正在批量恢复…" else "正在永久删除…") { cred ->
            if (restore) RecycleBinCoreBridge.restoreMany(cred, ids) else RecycleBinCoreBridge.delete(cred, ids)
        }
    }

    private fun clearAll() = runAction("正在清空回收站…") { RecycleBinCoreBridge.clear(it) }

    private fun runAction(label: String, action: suspend (BaiduCredentials) -> Unit) {
        if (loading) return
        val store = CredentialsStore(this)
        val raw = store.load() ?: run { toast("未登录"); return }
        loading = true
        status = label
        pageScope.launch {
            try {
                withContext(Dispatchers.IO) { action(CoreBridge.ensureUid(raw, store)) }
                selected = emptySet()
                delay(800)
                loading = false
                refresh()
            } catch (e: Exception) {
                status = "操作失败：${e.message}"
                loading = false
            }
        }
    }

    private fun restore(entry: RecycleEntry) {
        if (loading) return
        val store = CredentialsStore(this)
        val raw = store.load() ?: run { toast("未登录，请先登录百度账号"); return }
        loading = true
        status = "正在恢复：${entry.filename}"
        pageScope.launch {
            var reloadStarted = false
            try {
                withContext(Dispatchers.IO) {
                    val cred = CoreBridge.ensureUid(raw, store)
                    RecycleBinCoreBridge.restore(cred, entry.fsId)
                }
                toast("已提交恢复，正在刷新回收站…")
                delay(1100)
                loading = false
                refresh()
                reloadStarted = loading
            } catch (e: Exception) {
                status = "恢复失败：${e.message ?: "未知错误"}"
                toastLong(status)
            } finally {
                if (!reloadStarted) {
                    loading = false
                    refreshing = false
                }
            }
        }
    }

    private companion object {
        const val PAGE_SIZE = 100
    }
}
