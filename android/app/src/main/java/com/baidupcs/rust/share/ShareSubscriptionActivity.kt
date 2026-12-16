package com.baidupcs.rust.share

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.weight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import com.baidupcs.rust.data.AppSettings
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.data.SettingsStore
import com.baidupcs.rust.data.ShareSubscription
import com.baidupcs.rust.data.ShareSubscriptionStore
import com.baidupcs.rust.ui.BackgroundPower
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.PcsConfirmDialog
import com.baidupcs.rust.ui.PcsMiuixTheme
import com.baidupcs.rust.ui.formatEpochMillis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.DropdownArrowEndAction
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.overlay.OverlayListPopup

/**
 * 分享订阅页（§模块 A5）：列出本机订阅的分享链接，逐条「立即检查 / 编辑 / 删除」，失效的标「已失效」并停检。
 *
 * 页内还可调「检查间隔」四档下拉选择与打开「允许后台及时检查」（电池豁免）。数据存 [ShareSubscriptionStore]（本机），
 * 检查复用 [ShareUpdateChecker]（走 §7 分享枚举 FFI）；周期/一次性调度交 [ShareSubscriptionScheduler]。
 *
 * 页面使用 Miuix Compose；检查与调度继续由原本地存储和 Worker 承担。
 */
class ShareSubscriptionActivity : BaseActivity() {

    private lateinit var store: ShareSubscriptionStore
    private lateinit var settingsStore: SettingsStore

    private var subscriptions by mutableStateOf<List<ShareSubscription>>(emptyList())
    private var status by mutableStateOf("")
    private var interval by mutableStateOf(AppSettings.INTERVAL_KEYS.first())
    private var intervalMenuVisible by mutableStateOf(false)
    private var editorVisible by mutableStateOf(false)
    private var editorTarget by mutableStateOf<ShareSubscription?>(null)
    private var editorName by mutableStateOf("")
    private var editorUrl by mutableStateOf("")
    private var editorPassword by mutableStateOf("")
    private var passwordInUrl by mutableStateOf(true)
    private var deleteTarget by mutableStateOf<ShareSubscription?>(null)
    private var batteryExempt by mutableStateOf(false)

    /** 正在页内即时检查的订阅 id（防重入 + 置灰按钮） */
    private val checking = mutableStateListOf<String>()

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ShareSubscriptionStore(this)
        settingsStore = SettingsStore(this)

        interval = settingsStore.load().shareCheckInterval

        batteryExempt = BackgroundPower.isIgnoringBatteryOptimizations(this)
        setContentView(ComposeView(this).apply { setContent { PcsMiuixTheme { Page() } } })
        render()
    }

    override fun onResume() {
        super.onResume()
        // 系统授权弹窗不返回 result：回到前台只能此刻回读豁免状态
        batteryExempt = BackgroundPower.isIgnoringBatteryOptimizations(this)
        // 同步页会改 syncTargetDir 与索引计数，回来要重画一次订阅行（否则“同步到哪”永远是旧值）
        render()
    }

    // ---------------------------------------------------------------- 渲染

    @Composable
    private fun Page() {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(status)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton("新增订阅", { showEditor(null) })
                TextButton("检查全部", { checkAll() })
            }
            Card(Modifier.fillMaxWidth()) {
                Box(Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .clickable { intervalMenuVisible = true }
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("检查间隔")
                        Spacer(Modifier.weight(1f))
                        Text(AppSettings.intervalLabel(interval))
                        DropdownArrowEndAction(actionColor = Color.Gray, modifier = Modifier.padding(start = 8.dp))
                    }
                    OverlayListPopup(
                        show = intervalMenuVisible,
                        enableWindowDim = false,
                        onDismissRequest = { intervalMenuVisible = false },
                        maxHeight = 240.dp,
                    ) {
                        ListPopupColumn {
                            AppSettings.INTERVAL_KEYS.forEachIndexed { index, key ->
                                DropdownImpl(
                                    item = DropdownItem(text = AppSettings.intervalLabel(key)),
                                    optionSize = AppSettings.INTERVAL_KEYS.size,
                                    isSelected = interval == key,
                                    index = index,
                                    onSelectedIndexChange = { selectedIndex ->
                                        applyInterval(AppSettings.INTERVAL_KEYS[selectedIndex])
                                        intervalMenuVisible = false
                                    },
                                )
                            }
                        }
                    }
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(if (batteryExempt) "已豁免电池优化" else "未豁免：息屏或深度省电时后台可能延迟")
                    TextButton(if (batteryExempt) "已豁免（复查）" else "允许后台及时检查", {
                        if (!BackgroundPower.requestIgnoreBatteryOptimizations(this@ShareSubscriptionActivity)) {
                            toastLong("本设备没有电池优化设置页，无法在此授权")
                        }
                    })
                    Text("关闭间隔时：启动时和 App 存活期间周期检查；开启间隔档则交系统后台周期调度。")
                }
            }
            if (subscriptions.isEmpty()) Text("还没有订阅。点「新增订阅」粘贴分享链接，之后 App 会定时检查更新。", Modifier.padding(16.dp))
            else LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(subscriptions, key = { it.id }) { SubscriptionCard(it) }
            }
        }
        val editing = editorTarget
        PcsConfirmDialog(
            show = editorVisible,
            title = if (editing == null) "新增订阅" else "编辑订阅",
            message = "分享链接与提取码变化后会重新记录文件基线。",
            confirmLabel = "保存",
            onConfirm = {
                editorVisible = false
                saveEditor(editing, editorName, editorUrl, if (passwordInUrl) "" else editorPassword)
            },
            onDismiss = { editorVisible = false },
            content = {
                TextField(editorName, { editorName = it }, label = "备注名（可留空）", useLabelAsPlaceholder = true, singleLine = true, modifier = Modifier.fillMaxWidth())
                TextField(editorUrl, { editorUrl = it }, label = "分享链接", useLabelAsPlaceholder = true, singleLine = false, modifier = Modifier.fillMaxWidth())
                if (!passwordInUrl) TextField(editorPassword, { editorPassword = it }, label = "提取码", useLabelAsPlaceholder = true, singleLine = true, modifier = Modifier.fillMaxWidth())
                TextButton(if (passwordInUrl) "链接已包含提取码" else "单独填写提取码", { passwordInUrl = !passwordInUrl })
            },
        )
        deleteTarget?.let { sub ->
            PcsConfirmDialog(
                show = true,
                title = "删除订阅",
                message = "确定删除「${sub.name.ifBlank { sub.url }}」？仅删除本机订阅记录，不影响网盘内容。",
                confirmLabel = "删除",
                onConfirm = {
                    deleteTarget = null
                    store.remove(sub.id)
                    ShareSubscriptionScheduler.sync(this@ShareSubscriptionActivity)
                    render()
                },
                onDismiss = { deleteTarget = null },
            )
        }
    }

    @Composable
    private fun SubscriptionCard(s: ShareSubscription) {
        val isChecking = checking.contains(s.id)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(s.name.ifBlank { s.url })
                if (s.invalid) Text("已失效")
                Text(s.url)
                Text(metaLine(s))
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(if (isChecking) "检查中…" else "立即检查", { if (!isChecking) checkOneNow(s) }, enabled = !isChecking)
                    TextButton("同步…", { startActivity(Intent(this@ShareSubscriptionActivity, ShareSyncActivity::class.java).putExtra(ShareSyncActivity.EXTRA_SUBSCRIPTION_ID, s.id)) })
                    TextButton("编辑", { showEditor(s) })
                    TextButton("删除", { deleteTarget = s })
                    if (s.invalid) TextButton("重试", { confirmRetry(s) })
                }
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun render() {
        subscriptions = store.all()
        status = if (subscriptions.isEmpty()) "" else "共 ${subscriptions.size} 条订阅 · ${subscriptions.count { it.invalid }} 条已失效"
    }

    private fun updateStatus(text: String) {
        status = text
    }

    private fun metaLine(s: ShareSubscription): String {
        val parts = mutableListOf<String>()
        parts.add(if (s.lastCheckedAt > 0) "上次检查 ${formatEpochMillis(s.lastCheckedAt)}" else "尚未检查")
        if (s.lastSeenCount > 0) parts.add("已见 ${s.lastSeenCount} 个文件")
        if (s.invalid) parts.add(s.invalidReason?.take(40) ?: "分享已失效")
        return parts.joinToString(" · ")
    }

    // ---------------------------------------------------------------- 检查

    /** 页内即时检查一条（走 IO 调 FFI，结果直接反馈），复用 [ShareUpdateChecker.checkAndPersist] */
    private fun checkOneNow(s: ShareSubscription) {
        val cred = CredentialsStore(this).load()
        if (cred == null) {
            toast("未登录：请先回首页完成登录")
            return
        }
        BackgroundPower.ensureNotificationPermission(this)
        checking.add(s.id)
        render()
        updateStatus("正在检查「${s.name.ifBlank { s.url }}」…")
        pageScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching { ShareUpdateChecker.checkAndPersist(cred, s, store, forceRecheck = true) }
            }
            checking.remove(s.id)
            if (isFinishing || isDestroyed) return@launch
            updateStatus("")
            r.onSuccess { result ->
                when (result) {
                    is ShareUpdateChecker.CheckResult.New -> toast("「${s.name}」有 ${result.count} 个新文件")
                    is ShareUpdateChecker.CheckResult.Unchanged -> toast("「${s.name}」无新增")
                    is ShareUpdateChecker.CheckResult.Baseline -> toast("已记录基线，后续新增将通知")
                    is ShareUpdateChecker.CheckResult.Expired -> toast("该分享已失效：${result.reason.take(60)}")
                    is ShareUpdateChecker.CheckResult.Transient -> toast("检查失败（稍后重试）：${result.message.take(60)}")
                    is ShareUpdateChecker.CheckResult.AuthFailed -> toast("登录已过期，请重新登录")
                }
            }.onFailure { toast("检查异常：${it.message?.take(80)}") }
            render()
        }
    }

    private fun checkAll() {
        val subs = store.all().filterNot { it.invalid }
        if (subs.isEmpty()) {
            toast("没有可检查的订阅")
            return
        }
        ShareSubscriptionScheduler.checkOnBoot(this)
        val cap = ShareCheckWorker.MAX_CHECKED_SUBSCRIPTIONS
        val pending = minOf(subs.size, cap)
        toast(
            if (subs.size > cap) "已排入后台检查（按序号仅查最新 $cap 条，共 ${subs.size} 条仅逐条「立即检查」）"
            else "已排入后台检查（$pending 条），完成后通知",
        )
    }

    // ---------------------------------------------------------------- 增删改

    @SuppressLint("SetTextI18n")
    private fun showEditor(existing: ShareSubscription?) {
        editorTarget = existing
        editorName = existing?.name ?: ""
        editorUrl = existing?.url ?: ""
        editorPassword = existing?.password ?: ""
        passwordInUrl = existing?.password.isNullOrEmpty()
        editorVisible = true
    }

    private fun saveEditor(existing: ShareSubscription?, name: String, url: String, pwd: String) {
        val link = url.trim()
        if (!link.startsWith("http")) {
            toastLong("请填写有效的分享链接（以 http 开头）")
            return
        }
        val password = pwd.trim().takeIf { it.isNotEmpty() }
        // 链接/提取码变了 → 基线作废（不同分享内容，旧 fsId 无意义），重建基线由下次检查完成
        val urlChanged = existing == null || existing.url != link || existing.password != password
        val base = existing ?: ShareSubscription(
            id = UUID.randomUUID().toString(), name = "", url = "", password = null,
            seenFsIds = emptyList(), seenTruncated = false, createdAt = System.currentTimeMillis(),
            lastCheckedAt = 0, lastSeenCount = 0, invalid = false, invalidReason = null, invalidSince = 0,
        )
        val saved = base.copy(
            name = name.trim().ifBlank { base.name },
            url = link,
            password = password,
            seenFsIds = if (urlChanged) emptyList() else base.seenFsIds,
            seenTruncated = if (urlChanged) false else base.seenTruncated,
            lastCheckedAt = if (urlChanged) 0 else base.lastCheckedAt,
            lastSeenCount = if (urlChanged) 0 else base.lastSeenCount,
            invalid = if (urlChanged) false else base.invalid,
            invalidReason = if (urlChanged) null else base.invalidReason,
            invalidSince = if (urlChanged) 0 else base.invalidSince,
        )
        BackgroundPower.ensureNotificationPermission(this)
        store.upsert(saved)
        ShareSubscriptionScheduler.sync(this)
        ShareSessionTimer.restart(this)
        render()
        toast("已保存")
    }

    private fun confirmRetry(s: ShareSubscription) {
        checkOneNow(s)
    }

    // ---------------------------------------------------------------- 间隔

    private fun applyInterval(key: String) {
        interval = key
        settingsStore.update { it.copy(shareCheckInterval = key) }
        ShareSubscriptionScheduler.sync(this)
        ShareSessionTimer.restart(this)
        val label = AppSettings.intervalLabel(key)
        toast("检查间隔已设为「$label」")
    }

}
