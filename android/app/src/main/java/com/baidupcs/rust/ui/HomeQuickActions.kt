package com.baidupcs.rust.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import androidx.compose.ui.graphics.Color

private const val AUTO_DISMISS_MS = 20_000L
private const val TOP_BUTTON_SCROLL_ITEMS = 5

/** Compact, pass-through quick actions for the netdisk home page. */
@Composable
fun HomeQuickActions(
    listState: LazyListState?,
    onOfflineDownload: () -> Unit,
    onTransfer: () -> Unit,
    onUpload: () -> Unit,
    onCreateDirectory: () -> Unit,
    onTransferCenter: () -> Unit,
    onScan: () -> Unit,
    sortKey: String,
    sortAsc: Boolean,
    onSort: (String, Boolean) -> Unit,
    onMenuBackChanged: ((() -> Unit)?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var sortExpanded by remember { mutableStateOf(false) }
    var timerKey by remember { mutableStateOf(0) }
    var dismissedAtItem by remember(listState) { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    val firstVisibleItem = listState?.firstVisibleItemIndex ?: 0
    val isAtTop = listState == null || (firstVisibleItem == 0 && listState.firstVisibleItemScrollOffset == 0)
    LaunchedEffect(isAtTop) {
        if (isAtTop) dismissedAtItem = null
    }
    LaunchedEffect(firstVisibleItem, dismissedAtItem) {
        val dismissed = dismissedAtItem
        if (dismissed != null && firstVisibleItem >= dismissed + TOP_BUTTON_SCROLL_ITEMS) dismissedAtItem = null
    }
    val showTopButton = firstVisibleItem >= TOP_BUTTON_SCROLL_ITEMS && dismissedAtItem == null

    LaunchedEffect(expanded, timerKey) {
        if (expanded) {
            delay(AUTO_DISMISS_MS)
            if (sortExpanded) {
                sortExpanded = false
                delay(180)
            }
            expanded = false
        }
    }
    SideEffect {
        onMenuBackChanged(if (expanded) {
            { if (sortExpanded) sortExpanded = false else expanded = false; timerKey++ }
        } else null)
    }
    DisposableEffect(Unit) { onDispose { onMenuBackChanged(null) } }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        var menuWidth by remember { mutableStateOf(56.dp) }
        val rightInset = maxWidth * 0.05f
        val bottomInset = (maxHeight * 0.20f - 28.dp).coerceAtLeast(8.dp)
        AnimatedVisibility(
            visible = showTopButton,
            modifier = Modifier.align(Alignment.TopEnd).padding(top = maxHeight * 0.20f, end = rightInset),
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Row(
                modifier = Modifier.shadow(5.dp, CircleShape).clip(CircleShape).background(Color(0xFFFDFDFD)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier.size(44.dp)
                        .clickable { listState?.let { state -> scope.launch { state.animateScrollToItem(0) } } }
                        .semantics { contentDescription = "返回顶部"; role = Role.Button },
                    contentAlignment = Alignment.Center,
                ) { Text("↑", color = Color(0xFF386BDB), fontSize = 18.sp) }
                Box(
                    modifier = Modifier.width(32.dp).height(44.dp)
                        .clickable { dismissedAtItem = firstVisibleItem }
                        .semantics { contentDescription = "隐藏返回顶部按钮"; role = Role.Button },
                    contentAlignment = Alignment.Center,
                ) { Text("×", color = Color(0xFF666666), fontSize = 18.sp) }
            }
        }
        AnimatedVisibility(
            visible = expanded && sortExpanded,
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = rightInset + menuWidth + 8.dp, bottom = bottomInset + 116.dp),
            enter = fadeIn() + slideInVertically { -it / 4 },
            exit = fadeOut() + slideOutVertically { -it / 4 },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.End) {
                listOf("名称" to "name", "大小" to "size", "时间" to "time").forEach { (label, key) ->
                    listOf(true, false).forEach { ascending ->
                        val selected = key == sortKey && ascending == sortAsc
                        QuickAction(label + if (selected) " ✓" else "", if (ascending) "↑" else "↓", {
                            onSort(key, ascending)
                            timerKey++
                        }) { sortExpanded = false }
                    }
                }
            }
        }
        Column(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = rightInset, bottom = bottomInset)
                .onSizeChanged { menuWidth = with(density) { it.width.toDp() } },
            horizontalAlignment = Alignment.End,
        ) {
            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn() + slideInVertically { it / 2 },
                exit = fadeOut() + slideOutVertically { it / 2 },
            ) {
                Column(
                    modifier = Modifier.padding(bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.End,
                ) {
                    QuickAction("排序", "↕", {
                        sortExpanded = !sortExpanded
                        timerKey++
                    }) {}
                    QuickAction("新建目录", "▱", onCreateDirectory) { sortExpanded = false; expanded = false }
                    QuickAction("上传", "↑", onUpload) { sortExpanded = false; expanded = false }
                    QuickAction("转存", "⇄", onTransfer) { sortExpanded = false; expanded = false }
                    QuickAction("离线下载", "⇩", onOfflineDownload) { sortExpanded = false; expanded = false }
                    QuickAction("扫一扫", "⌗", onScan) { sortExpanded = false; expanded = false }
                    QuickAction("传输中心", "⇅", onTransferCenter) { sortExpanded = false; expanded = false }
                }
            }

            Box(
                modifier = Modifier
                    .size(56.dp)
                    .shadow(8.dp, CircleShape)
                    .clip(CircleShape)
                    .background(Color(0xFF386BDB))
                    .clickable {
                        if (sortExpanded) sortExpanded = false else expanded = !expanded
                        if (expanded) timerKey++
                    }
                    .semantics {
                        contentDescription = if (expanded) "收起快捷操作" else "展开快捷操作"
                        role = Role.Button
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text("+", color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Light)
            }
        }
    }
}

@Composable
private fun QuickAction(label: String, icon: String, onClick: () -> Unit, closeMenu: () -> Unit) {
    Row(
        modifier = Modifier
            .height(42.dp)
            .shadow(5.dp, RoundedCornerShape(22.dp))
            .clip(RoundedCornerShape(22.dp))
            .background(Color(0xFFFDFDFD))
            .clickable {
                closeMenu()
                onClick()
            }
            .semantics {
                contentDescription = label
                role = Role.Button
            }
            .padding(horizontal = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(icon, color = Color(0xFF386BDB), fontSize = 19.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.width(7.dp))
        Text(label, color = Color(0xFF252525), fontSize = 14.sp)
    }
}
