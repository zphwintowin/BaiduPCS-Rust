package com.baidupcs.rust.files

import android.os.Bundle
import android.content.Intent
import android.util.Log
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import kotlin.math.abs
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
import com.baidupcs.rust.recycle.RecycleBinPageCache
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.PcsConfirmDialog
import com.baidupcs.rust.ui.PcsMiuixTheme
import com.baidupcs.rust.ui.PullRefreshComposeView
import com.baidupcs.rust.ui.BottomNavigation
import com.baidupcs.rust.ui.humanSize
import com.baidupcs.rust.ui.formatEpochSec
import com.baidupcs.rust.ui.PreviewSupport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Delete
import top.yukonga.miuix.kmp.icon.extended.Undo
import top.yukonga.miuix.kmp.icon.extended.SelectAll

/** Miuix recycle bin page with paged loading, single/bulk restore and permanent deletion. */
class RecycleBinActivity : BaseActivity() {

    private lateinit var refreshHost: PullRefreshComposeView
    private val entries = mutableStateListOf<RecycleEntry>()
    private var selected by mutableStateOf<Set<Long>>(emptySet())
    private var selectMode by mutableStateOf(false)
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
        val cached = CredentialsStore(this).load()?.let(RecycleBinPageCache::peek)
        if (cached != null) {
            entries.addAll(cached)
            nextStart = cached.size
            hasMore = cached.size == PAGE_SIZE
        } else {
            refresh()
        }
        if (intent.getBooleanExtra(BottomNavigation.EXTRA_WARM_PAGE, false)) {
            window.decorView.post {
                if (!isFinishing && !isDestroyed) {
                    startActivity(Intent(this, com.baidupcs.rust.share.ShareManageActivity::class.java)
                        .putExtra(BottomNavigation.EXTRA_WARM_PAGE, true))
                }
            }
        }
    }

    @Composable
    private fun RecycleBinPage() {
        val listState = rememberLazyListState()
        SideEffect {
            refreshHost.isRefreshing = refreshing
            refreshHost.isEnabled = !selectMode
            refreshHost.setOnChildScrollUpCallback { _, _ ->
                listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0
            }
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().nestedScroll(rememberNestedScrollInteropConnection()).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("回收站")
                }
                if (status.isNotBlank() && entries.isNotEmpty()) Text(status)
                if (entries.isEmpty() && !loading) Text(if (status.isNotBlank()) status else "回收站为空", Modifier.padding(16.dp))
                else LazyColumn(Modifier.weight(1f), state = listState) {
                    items(entries, key = { it.fsId }) { entry -> RecycleCard(entry, listState) }
                    if (hasMore) item { TextButton("加载更多", { loadPage() }, modifier = Modifier.fillMaxWidth()) }
                    if (selectMode) item { androidx.compose.foundation.layout.Spacer(Modifier.size(70.dp)) }
                }
            }
            if (selectMode) {
                Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp).width(maxWidth * 0.30f + 128.dp).height(56.dp).shadow(8.dp, RoundedCornerShape(32.dp)).background(Color(0xFFFAFAFA), RoundedCornerShape(32.dp)), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                    SelectionAction(MiuixIcons.Delete, "永久删除") { confirmBulkDelete() }
                    SelectionAction(MiuixIcons.Undo, "还原") { confirmBulkRestore() }
                    SelectionAction(MiuixIcons.SelectAll, "全选") { selected = if (selected.size == entries.size) emptySet() else entries.mapTo(LinkedHashSet()) { it.fsId } }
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
    private fun SelectionAction(icon: ImageVector, label: String, action: () -> Unit) {
        Column(Modifier.size(56.dp).clickable(onClick = action).semantics { contentDescription = label }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Image(rememberVectorPainter(icon), contentDescription = null, modifier = Modifier.size(24.dp), colorFilter = ColorFilter.tint(Color(0xFF333333)))
            Text(label, fontSize = 10.sp, color = Color(0xFF666666), maxLines = 1)
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun RecycleCard(entry: RecycleEntry, listState: LazyListState) {
        val thumbnailUrl = entry.thumbnailUrl?.takeIf {
            !entry.isDir && PreviewSupport.hasThumbnail(entry.filename) && it.isNotBlank()
        }
        var offset by remember(entry.fsId) { mutableFloatStateOf(0f) }
        val scope = rememberCoroutineScope()
        var animation by remember(entry.fsId) { mutableStateOf<Job?>(null) }
        val density = LocalDensity.current
        val maxOffset = with(density) { 76.dp.toPx() }
        LaunchedEffect(selectMode) { if (selectMode) offset = 0f }
        Box(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp)) {
            if (!selectMode) Box(Modifier.matchParentSize(), contentAlignment = Alignment.CenterEnd) {
                Box(Modifier.width(76.dp).fillMaxHeight().clickable { offset = 0f; confirmRestore(entry) }, contentAlignment = Alignment.Center) {
                    Text("恢复", color = Color(0xFF386BDB))
                }
            }
            Card(Modifier.fillMaxWidth().offset { IntOffset(offset.roundToInt(), 0) }
                .pointerInput(selectMode, maxOffset) {
                    if (!selectMode) awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var lastPosition = down.position
                        var horizontal = false
                        try {
                            while (true) {
                                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) break
                                val dx = change.position.x - down.position.x
                                val dy = change.position.y - down.position.y
                                if (!horizontal) {
                                    if (change.isConsumed || (abs(dy) > viewConfiguration.touchSlop && abs(dy) * 1.5f >= abs(dx))) break
                                    if (abs(dx) > viewConfiguration.touchSlop * 2 && abs(dx) > abs(dy) * 1.5f) {
                                        horizontal = true
                                        animation?.cancel()
                                        offset = (offset + dx).coerceIn(-maxOffset, 0f)
                                        change.consume()
                                    }
                                } else {
                                    offset = (offset + change.position.x - lastPosition.x).coerceIn(-maxOffset, 0f)
                                    change.consume()
                                }
                                lastPosition = change.position
                            }
                        } finally {
                            if (horizontal) {
                                val target = if (offset < -maxOffset / 4) -maxOffset else 0f
                                animation = scope.launch { animate(offset, target, animationSpec = tween(240)) { value, _ -> offset = value } }
                            }
                        }
                    }
                }.combinedClickable(
                    onClick = { if (selectMode) toggleSelected(entry.fsId) else if (offset != 0f) offset = 0f },
                    onLongClick = { if (!selectMode) { selectMode = true; selected = setOf(entry.fsId) } },
                )) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MediaThumbnail(thumbnailUrl, Modifier.size(36.dp)) {
                        Text(if (entry.isDir) "📁" else "📄", Modifier.fillMaxSize())
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(entry.filename, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("删除时间：${entry.deleteTime?.let(::formatEpochSec) ?: "未知"}", fontSize = 12.sp, color = Color.Gray)
                    }
                    Text(entry.remainingDays?.let { "剩余${it}天" } ?: "到期时间未知", fontSize = 12.sp, color = Color.Gray)
                    if (selectMode) {
                        var pointerY by remember(entry.fsId) { mutableFloatStateOf(0f) }
                        Box(Modifier.width(56.dp).height(54.dp).pointerInput(entry.fsId, listState) {
                            detectDragGestures(
                                onDragStart = { position ->
                                    pointerY = (listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == entry.fsId }?.offset ?: 0) + position.y
                                    selected = selected + entry.fsId
                                },
                                onDrag = { change, drag ->
                                    pointerY += drag.y
                                    val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { pointerY >= it.offset && pointerY < it.offset + it.size }
                                    val id = item?.key as? Long
                                    if (id != null) selected = selected + id
                                    change.consume()
                                },
                            )
                        }, contentAlignment = Alignment.Center) {
                            Checkbox(state = if (entry.fsId in selected) ToggleableState.On else ToggleableState.Off, onClick = { toggleSelected(entry.fsId) }, modifier = Modifier.size(28.dp).graphicsLayer { scaleX = 0.77f; scaleY = 0.77f })
                        }
                    }
                }
            }
        }
    }

    private fun toggleSelected(id: Long) { selected = if (id in selected) selected - id else selected + id }

    override fun onSystemBack(): Boolean {
        if (!selectMode) return false
        selectMode = false
        selected = emptySet()
        return true
    }

    private fun refresh() {
        if (loading) {
            // SwipeRefreshLayout starts its spinner before invoking onRefresh. If another
            // request is already in flight, this refresh is ignored, so stop that spinner
            // explicitly instead of leaving the view stuck in its optimistic state.
            refreshing = false
            refreshHost.isRefreshing = false
            Log.i(TAG, "refresh ignored: request already loading")
            return
        }
        Log.i(TAG, "refresh started")
        refreshing = true
        loadPage(replaceFirstPage = true)
    }

    private fun loadPage(replaceFirstPage: Boolean = false) {
        if (loading || (!replaceFirstPage && !hasMore)) return
        val store = CredentialsStore(this)
        val raw = store.load()
        if (raw == null) {
            status = "未登录，请先在首页登录百度账号"
            refreshing = false
            return
        }
        loading = true
        val requestStartedAt = android.os.SystemClock.elapsedRealtime()
        Log.i(TAG, "list request started: start=${if (replaceFirstPage) 0 else nextStart}, limit=$PAGE_SIZE")
        pageScope.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                    val cred = CoreBridge.ensureUid(raw, store)
                    RecycleBinCoreBridge.list(cred, if (replaceFirstPage) 0 else nextStart, PAGE_SIZE)
                }
                Log.i(TAG, "list request completed: received=${page.size}, elapsedMs=${android.os.SystemClock.elapsedRealtime() - requestStartedAt}")
                if (replaceFirstPage) {
                    entries.clear()
                    selected = emptySet()
                    selectMode = false
                    nextStart = 0
                }
                val known = entries.mapTo(HashSet()) { it.fsId }
                val newEntries = page.filter { known.add(it.fsId) }
                entries.addAll(newEntries)
                nextStart += page.size
                hasMore = page.size == PAGE_SIZE && newEntries.isNotEmpty()
                if (replaceFirstPage) RecycleBinPageCache.save(raw, entries.take(PAGE_SIZE))
                status = if (entries.isEmpty()) "回收站为空" else "已加载 ${entries.size} 项${if (hasMore) "，可继续加载" else ""}"
            } catch (e: Exception) {
                Log.e(TAG, "list request failed: elapsedMs=${android.os.SystemClock.elapsedRealtime() - requestStartedAt}", e)
                status = "无法获取回收站：${e.message ?: "未知错误"}"
            } finally {
                loading = false
                refreshing = false
                refreshHost.isRefreshing = false
                Log.i(TAG, "list request finished: elapsedMs=${android.os.SystemClock.elapsedRealtime() - requestStartedAt}")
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
        const val TAG = "RecycleBin"
        const val PAGE_SIZE = 100
    }
}
