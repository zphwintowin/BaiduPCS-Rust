package com.baidupcs.rust.share

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.app.ActivityOptions
import android.os.Bundle
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.core.ShareSummary
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.files.MediaThumbnail
import com.baidupcs.rust.ui.PreviewSupport
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.BottomNavigation
import com.baidupcs.rust.ui.PcsConfirmDialog
import com.baidupcs.rust.ui.PcsMiuixTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text

/** Owned shares: compact link list with long-press copy and swipe-to-cancel. */
class ShareManageActivity : BaseActivity() {
    private val items = mutableStateListOf<ShareSummary>()
    private var page by mutableStateOf(0)
    private var hasMore by mutableStateOf(false)
    private var loading by mutableStateOf(false)
    private var status by mutableStateOf("")
    private var cancelTarget by mutableStateOf<ShareSummary?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(ComposeView(this).apply { setContent { PcsMiuixTheme { Page() } } })
        val cred = CredentialsStore(this).load()
        val preloaded = cred?.let(ShareManagePreloader::peek)
        if (cred != null && preloaded != null) applyPage(1, preloaded)
        else loadPage()
        if (intent.getBooleanExtra(BottomNavigation.EXTRA_WARM_PAGE, false)) {
            window.decorView.post {
                if (!isFinishing && !isDestroyed) startActivity(Intent(this, com.baidupcs.rust.files.FilesActivity::class.java))
            }
        }
    }

    @Composable
    private fun Page() {
        val listState = rememberLazyListState()
        LaunchedEffect(listState) {
            snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
                .distinctUntilChanged()
                .collect { lastVisible ->
                    if (hasMore && !loading && lastVisible >= items.lastIndex - 3) loadPage()
                }
        }
        Column(Modifier.fillMaxSize()) {
            Box(
                Modifier.fillMaxWidth().height(40.dp).padding(start = 28.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text("长按分享项复制链接", maxLines = 1, fontSize = 16.sp, color = Color(0xFF666666))
            }
            if (status.isNotBlank()) Text(status, Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
            if (items.isEmpty() && !loading && status.isBlank()) {
                Text("暂无分享记录", Modifier.padding(16.dp))
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    items(items, key = { it.shareId }) { ShareRow(it) }
                    if (loading && items.isNotEmpty()) item { Text("正在加载…", Modifier.fillMaxWidth().padding(14.dp), color = Color.Gray, fontSize = 12.sp) }
                }
            }
        }
        cancelTarget?.let { share ->
            PcsConfirmDialog(
                show = true,
                title = "取消分享",
                message = "确定取消分享「${share.title.ifBlank { share.path }}」？\n取消后该链接立即失效，不可恢复。",
                confirmLabel = "取消分享",
                onConfirm = { cancelTarget = null; doCancel(share) },
                onDismiss = { cancelTarget = null },
                cancelLabel = "返回",
            )
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun ShareRow(share: ShareSummary) {
        val thumbnailUrl = share.thumbnailUrl?.takeIf {
            PreviewSupport.hasThumbnail(share.title) && it.isNotBlank()
        }
        var offset by remember(share.shareId) { mutableFloatStateOf(0f) }
        val scope = rememberCoroutineScope()
        var animation by remember(share.shareId) { mutableStateOf<Job?>(null) }
        val maxOffset = with(LocalDensity.current) { 78.dp.toPx() }
        Box(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 1.dp)) {
            if (offset < 0f) {
                Box(Modifier.matchParentSize(), contentAlignment = Alignment.CenterEnd) {
                    Box(
                        Modifier.width(78.dp).height(64.dp).clickable { offset = 0f; cancelTarget = share },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("取消分享", fontSize = 13.sp, color = Color(0xFFB3261E))
                    }
                }
            }
            Card(
                Modifier.fillMaxWidth().offset { IntOffset(offset.roundToInt(), 0) }
                    .pointerInput(share.shareId, maxOffset) {
                        if (offset == 0f || offset < 0f) detectHorizontalDragGestures(
                            onDragStart = { animation?.cancel() },
                            onHorizontalDrag = { change, amount ->
                                offset = (offset + amount).coerceIn(-maxOffset, 0f)
                                change.consume()
                            },
                            onDragEnd = {
                                val target = if (offset < -maxOffset / 3) -maxOffset else 0f
                                animation = scope.launch { animate(offset, target, animationSpec = tween(220)) { value, _ -> offset = value } }
                            },
                            onDragCancel = {
                                animation = scope.launch { animate(offset, 0f, animationSpec = tween(220)) { value, _ -> offset = value } }
                            },
                        )
                    }
                    .combinedClickable(
                        onClick = { if (offset != 0f) offset = 0f },
                        onLongClick = { copyCompleteLink(share) },
                    ),
            ) {
                val name = share.title.ifBlank { share.path.substringAfterLast('/') }
                val isProbablyFolder = '.' !in name.substringAfterLast('/')
                val directoryPath = share.path.substringBeforeLast('/').ifEmpty { "/" }
                val displayPath = if (directoryPath == "/") "我的网盘/" else "我的网盘$directoryPath"
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    MediaThumbnail(thumbnailUrl, Modifier.size(36.dp)) {
                        Text(if (isProbablyFolder) "📁" else "📄", Modifier.fillMaxSize(), fontSize = 22.sp)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            name,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = displayPath,
                            modifier = Modifier.widthIn(max = 280.dp).combinedClickable(
                                onClick = { openCloudPath(share.path, share.fsId) },
                                onLongClick = { copyCompleteLink(share) },
                            ),
                            color = Color(0xFF1677FF),
                            fontSize = 12.sp,
                            textDecoration = TextDecoration.Underline,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        shareRemainingTime(share),
                        fontSize = 12.sp,
                        color = Color.Gray,
                        maxLines = 1,
                    )
                }
            }
        }
    }

    private fun shareRemainingTime(share: ShareSummary): String {
        if (share.expiredType == -1) return "已过期"
        if (share.expiredType == 1) return "永久有效"
        if (share.expireAt <= 0L) return "有效期未知"
        val remainingSeconds = share.expireAt - System.currentTimeMillis() / 1000L
        if (remainingSeconds <= 0L) return "已过期"
        val remainingDays = (remainingSeconds + 86_399L) / 86_400L
        return "剩余${remainingDays}天"
    }

    private fun openCloudPath(path: String, fsId: Long) {
        val intent = Intent(this, com.baidupcs.rust.files.FilesActivity::class.java).apply {
            putExtra(com.baidupcs.rust.files.FilesActivity.EXTRA_LOCATE_PATH, path)
            putExtra(com.baidupcs.rust.files.FilesActivity.EXTRA_LOCATE_FS_ID, fsId)
            putExtra(com.baidupcs.rust.files.FilesActivity.EXTRA_RETURN_TO_SHARE_MANAGER, true)
            addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(intent, ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle())
    }

    private fun copyCompleteLink(share: ShareSummary) {
        val cred = CredentialsStore(this).load() ?: run { toast("未登录"); return }
        pageScope.launch {
            val result = runCatching { CoreBridge.shareDetailCore(cred, share.shareId) }
            if (isFinishing || isDestroyed) return@launch
            result.onSuccess { detail ->
                val value = if (detail.pwd.isBlank()) share.link else "${share.link}?pwd=${detail.pwd}\n提取码：${detail.pwd}"
                val manager = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                manager.setPrimaryClip(ClipData.newPlainText("分享口令", value))
                toast("链接和提取码已复制")
            }.onFailure { toast("获取提取码失败：${it.message}") }
        }
    }

    private fun loadPage() {
        if (loading || !hasMore && page > 0) return
        val cred = CredentialsStore(this).load()
        if (cred == null) { status = "未登录，请先在首页登录百度账号"; return }
        loading = true
        val target = page + 1
        pageScope.launch {
            val result = runCatching { CoreBridge.shareListCore(cred, target) }
            if (isFinishing || isDestroyed) return@launch
            loading = false
            result.onSuccess { response ->
                applyPage(target, response)
                if (target == 1) ShareManagePreloader.save(cred, response)
            }.onFailure { status = "加载失败：${it.message}" }
        }
    }

    private fun doCancel(share: ShareSummary) {
        val cred = CredentialsStore(this).load() ?: return
        status = "正在取消分享…"
        pageScope.launch {
            val result = runCatching { CoreBridge.shareCancelCore(cred, listOf(share.shareId)) }
            if (isFinishing || isDestroyed) return@launch
            result.onSuccess {
                ShareManagePreloader.invalidate()
                items.remove(share)
                status = ""
                toast("分享已取消")
            }.onFailure { status = "取消失败：${it.message}" }
        }
    }

    private fun applyPage(target: Int, response: com.baidupcs.rust.core.SharePage) {
        val known = if (target == 1) HashSet() else items.mapTo(HashSet()) { it.shareId }
        if (target == 1) items.clear()
        items.addAll(response.shares.filter { known.add(it.shareId) })
        page = target
        hasMore = response.shares.isNotEmpty() && items.size < response.total
        status = ""
    }
}
