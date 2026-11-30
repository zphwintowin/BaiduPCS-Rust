package com.baidupcs.rust.share

import android.content.ClipData
import android.content.ClipboardManager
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.core.ShareSummary
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.PcsConfirmDialog
import com.baidupcs.rust.ui.PcsMiuixTheme
import com.baidupcs.rust.ui.formatEpochSec
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton

/** 我创建的分享列表。接口分页、去重、详情按需获取与取消逻辑保持原样，页面使用 Miuix Compose。 */
class ShareManageActivity : BaseActivity() {
    private val items = mutableStateListOf<ShareSummary>()
    private var page by mutableStateOf(0)
    private var total by mutableStateOf(0)
    private var hasMore by mutableStateOf(false)
    private var loading by mutableStateOf(false)
    private var status by mutableStateOf("")
    private var cancelTarget by mutableStateOf<ShareSummary?>(null)
    private var detailTarget by mutableStateOf<ShareSummary?>(null)
    private var detailPassword by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(ComposeView(this).apply { setContent { PcsMiuixTheme { Page() } } })
        refresh()
    }

    @Composable
    private fun Page() {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (status.isNotBlank()) Text(status)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton("刷新", { refresh() }, enabled = !loading)
                if (hasMore) TextButton(if (loading) "加载中…" else "加载更多", { loadPage() }, enabled = !loading)
            }
            if (items.isEmpty()) Text(if (loading) "加载中…" else "暂无分享记录", Modifier.padding(16.dp))
            else {
                Text(if (total > 0) "已加载 ${items.size} · 共 $total 条分享" else "已加载 ${items.size} 条分享")
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(items, key = { it.shareId }) { ShareCard(it) }
                }
            }
        }
        cancelTarget?.let { s ->
            PcsConfirmDialog(
                show = true,
                title = "取消分享",
                message = "确定取消分享「${s.title.ifBlank { s.path }}」？\n取消后该链接立即失效，不可恢复。",
                confirmLabel = "取消分享",
                onConfirm = { cancelTarget = null; doCancel(s) },
                onDismiss = { cancelTarget = null },
                cancelLabel = "返回",
            )
        }
        detailTarget?.let { s ->
            PcsConfirmDialog(
                show = true,
                title = "分享详情",
                message = "链接：${s.link}\n提取码：${if (detailPassword.isBlank()) "无（公开分享）" else detailPassword}",
                confirmLabel = if (detailPassword.isBlank()) "复制链接" else "复制+提取码",
                onConfirm = {
                    val text = if (detailPassword.isBlank()) s.link else "${s.link}?pwd=$detailPassword\n提取码：$detailPassword"
                    copyToClipboard("分享口令", text)
                    detailTarget = null
                    toast("已复制")
                },
                onDismiss = { detailTarget = null },
                cancelLabel = "关闭",
            )
        }
    }

    @Composable
    private fun ShareCard(s: ShareSummary) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(s.title.ifBlank { s.path })
                Text(s.link)
                Text(metaLine(s))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton("复制链接", { copyLink(s) })
                    TextButton("提取码", { revealPwd(s) })
                    TextButton("取消分享", { cancelTarget = s })
                }
            }
        }
    }

    private fun refresh() {
        items.clear()
        page = 0
        total = 0
        hasMore = false
        loadPage()
    }

    private fun loadPage() {
        if (loading) return
        val cred = CredentialsStore(this).load()
        if (cred == null) { status = "未登录，请先在首页登录百度账号"; return }
        loading = true
        val target = page + 1
        status = if (items.isEmpty()) "加载中…" else "加载更多…"
        pageScope.launch {
            val result = runCatching { CoreBridge.shareListCore(cred, target) }
            if (isFinishing || isDestroyed) return@launch
            loading = false
            result.onSuccess { p ->
                val known = items.mapTo(HashSet()) { it.shareId }
                val before = items.size
                items.addAll(p.shares.filter { it.shareId !in known })
                page = target
                total = p.total
                hasMore = p.shares.isNotEmpty() && items.size > before
                status = ""
            }.onFailure { e -> status = "加载失败：${e.message}" }
        }
    }

    private fun metaLine(s: ShareSummary): String = buildList {
        add(expiryLabel(s))
        statusLabel(s.status)?.let(::add)
        add("浏览 ${s.viewCount} 次")
    }.joinToString(" · ")

    private fun expiryLabel(s: ShareSummary): String = when {
        s.expiredType == -1 -> "已过期"
        s.expiredType == 1 -> "永久有效"
        s.expireAt > 0 -> "${formatEpochSec(s.expireAt)} 到期"
        else -> "有期限"
    }

    private fun statusLabel(status: Int): String? = when (status) {
        0 -> null
        1 -> "已失效"
        3 -> "审核中"
        else -> "状态异常($status)"
    }

    private fun copyLink(s: ShareSummary) {
        copyToClipboard("分享链接", s.link)
        toast("链接已复制")
    }

    private fun revealPwd(s: ShareSummary) {
        val cred = CredentialsStore(this).load() ?: return
        status = "正在获取「${s.title}」的提取码…"
        pageScope.launch {
            val result = runCatching { CoreBridge.shareDetailCore(cred, s.shareId) }
            if (isFinishing || isDestroyed) return@launch
            status = ""
            result.onSuccess { detail -> detailPassword = detail.pwd; detailTarget = s }
                .onFailure { e -> toast("获取提取码失败：${e.message}") }
        }
    }

    private fun doCancel(s: ShareSummary) {
        val cred = CredentialsStore(this).load() ?: return
        status = "正在取消「${s.title}」…"
        pageScope.launch {
            val result = runCatching { CoreBridge.shareCancelCore(cred, listOf(s.shareId)) }
            if (isFinishing || isDestroyed) return@launch
            result.onSuccess {
                items.remove(s)
                if (total > 0) total--
                status = ""
                toast("分享已取消")
            }.onFailure { e -> status = "取消失败：${e.message}" }
        }
    }

    private fun copyToClipboard(label: String, content: String) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, content))
    }
}
