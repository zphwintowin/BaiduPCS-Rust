package com.baidupcs.rust

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.webkit.CookieManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import com.baidupcs.rust.archive.ArchiveManager
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.data.AppSettings
import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.data.MappingStore
import com.baidupcs.rust.data.SettingsStore
import com.baidupcs.rust.data.ShareSubscriptionStore
import com.baidupcs.rust.files.FilesActivity
import com.baidupcs.rust.files.RecycleBinActivity
import com.baidupcs.rust.log.Logger
import com.baidupcs.rust.login.LoginActivity
import com.baidupcs.rust.settings.SettingsActivity
import com.baidupcs.rust.share.ShareSessionTimer
import com.baidupcs.rust.share.ShareSubscriptionScheduler
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.BottomNavigation
import com.baidupcs.rust.ui.PcsMiuixTheme
import com.baidupcs.rust.ui.PcsConfirmDialog
import com.baidupcs.rust.ui.formatEpochMillis
import com.baidupcs.rust.ui.humanSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 首页：展示当前账号状态，并按用途分组提供账号、网盘与传输、分享、备份和系统功能入口。
 *
 * 系统栏避让 / 状态栏配色 / 返回分发均由 [BaseActivity] 统一处理，本页不感知。
 */
class MainActivity : BaseActivity() {

    private lateinit var store: CredentialsStore
    private var statusText by mutableStateOf("")
    private var myPageInstalled = false
    /** 核心状态查询当前任务：切目录/退页时取消，避免旧结果覆盖新状态 */
    private var coreJob: Job? = null

    /** 本会话是否已尝试过自动备份（§B6 debounce：每活跃会话最多一次，不随每次 onResume 反复上传） */
    private var autoBackupThisSession = false

    /** 初次首页显示后的备份由 post 触发；之后仅在再次回到前台时检查间隔。 */
    private var hasEnteredForeground = false

    /** 本进程是否已弹过一次「检测到云端存档」恢复提示（仅冷启动一次，不反复打扰） */
    private var restorePrompted = false
    private var restoreDialogVisible by mutableStateOf(false)

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = CredentialsStore(this)
        if (!intent.getBooleanExtra(BottomNavigation.EXTRA_MY_TAB, false)) {
            // Build and draw the My page under an invisible window before opening Files.
            // The Activity remains in the task and is brought forward by the bottom tab,
            // so its Compose tree is already warm on the first switch.
            intent.putExtra(BottomNavigation.EXTRA_MY_TAB, true)
            intent.putExtra(BottomNavigation.EXTRA_WARMING_MY_PAGE, true)
            window.decorView.alpha = 0f
            showMyPage(savedInstanceState)
            window.decorView.post {
                if (!isFinishing && !isDestroyed) {
                    startActivity(Intent(this, RecycleBinActivity::class.java)
                        .putExtra(BottomNavigation.EXTRA_WARM_PAGE, true))
                }
            }
            return
        }

        showMyPage(savedInstanceState)
    }

    @SuppressLint("SetTextI18n")
    private fun showMyPage(savedInstanceState: Bundle?) {
        val page = ComposeView(this).apply {
            setContent {
                PcsMiuixTheme {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Card(Modifier.fillMaxWidth()) { Text(statusText, Modifier.padding(8.dp)) }
                        @Composable fun group(title: String, actions: List<Pair<String, () -> Unit>>) {
                            SmallTitle(title)
                            Card(Modifier.fillMaxWidth()) {
                                actions.forEach { (label, action) -> TextButton(label, action, modifier = Modifier.fillMaxWidth()) }
                            }
                        }
                        group("账号", listOf(
                            "登录 / 添加账号" to { startActivity(Intent(this@MainActivity, LoginActivity::class.java).putExtra(LoginActivity.EXTRA_ADD_ACCOUNT, true)) },
                            "账号管理（切换 / 移除）" to { startActivity(Intent(this@MainActivity, com.baidupcs.rust.account.AccountActivity::class.java)) },
                            "退出当前账号" to { logout() },
                        ))
                        group("网盘与传输", listOf(
                            "回收站" to { startActivity(Intent(this@MainActivity, RecycleBinActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)) },
                        ))
                        group("分享", listOf(
                            "分享管理" to { startActivity(Intent(this@MainActivity, com.baidupcs.rust.share.ShareManageActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)) },
                            "分享订阅" to { startActivity(Intent(this@MainActivity, com.baidupcs.rust.share.ShareSubscriptionActivity::class.java)) },
                        ))
                        group("备份", listOf("自动备份设置" to { startActivity(Intent(this@MainActivity, com.baidupcs.rust.backup.BackupActivity::class.java)) }))
                        group("系统", listOf("系统设置" to { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }))
                    }
                    PcsConfirmDialog(
                        show = restoreDialogVisible,
                        title = "检测到云端存档",
                        message = "本机订阅/映射为空，但百度网盘上存在你的备份。\n存档为明文 zip，无需口令；恢复时会按内容合并（新者胜，本机独有的保留）。",
                        confirmLabel = "恢复",
                        cancelLabel = "以后再说",
                        onConfirm = { restoreDialogVisible = false; runRestore() },
                        onDismiss = { restoreDialogVisible = false },
                    )
                }
            }
        }
        myPageInstalled = true
        setContentView(BottomNavigation.wrapContent(this, page, selected = 1))

        // 分享订阅调度装配（A4）：按当前间隔同步周期任务；启动即查一次；OFF 模式起应用内定时器。
        ShareSubscriptionScheduler.sync(this)
        ShareSubscriptionScheduler.checkOnBoot(this)
        ShareSessionTimer.restart(this)

        // 相册自动备份：按启用配置同步 WorkManager 周期；在进程入口挂实时观察（Watchable 源，进程存活期生效）。
        com.baidupcs.rust.backup.BackupScheduler.sync(this)
        // 关掉周期档的配置由「存活期 15 分钟一拍」兜底（进程被杀即停，与分享订阅同一套 SessionTicker）
        com.baidupcs.rust.backup.BackupSessionTimer.restart(this)
        com.baidupcs.rust.backup.BackupEngine.syncObservers(this)

        // 冷启动恢复提示（§B6）：已选百度网盘备份、但本机订阅/映射皆空 → 问是否从云端恢复
        if (savedInstanceState == null) maybePromptRestore()

        // 首次备份放到 onResume 的 View.post：等首页首帧绘制后再走独立后台协程。
        Logger.i(
            TAG,
            "启动装配：订阅调度 + 备份调度 + 存活期定时器已同步" +
                if (savedInstanceState == null) "，首页首帧后检查自动备份" else "（页面重建）",
        )
    }

    override fun onResume() {
        super.onResume()
        window.decorView.alpha = if (intent.getBooleanExtra(BottomNavigation.EXTRA_WARMING_MY_PAGE, false)) 0f else 1f
        // 隐藏预热期间不做前台态处理；首次切回「我的」页时会收到不带此标记的新 Intent。
        if (!intent.getBooleanExtra(BottomNavigation.EXTRA_MY_TAB, false) || !myPageInstalled) return
        val firstForeground = !hasEnteredForeground
        hasEnteredForeground = true
        val cred = store.load()
        val cachedStatus = cred?.let(::recentAccountStatus)
        if (cachedStatus != null) {
            statusText = cachedStatus
        } else {
            renderLocalStatus(cred)
            if (cred != null) refreshFromCore(cred)
        }
        maybeAutoBackup()
        window.decorView.post {
            if (!isFinishing && !isDestroyed) {
                store.load()?.let(com.baidupcs.rust.share.ShareManagePreloader::preload)
            }
        }
        window.decorView.post {
            if (!isFinishing && !isDestroyed) {
                maybeRunAlbumBackupIfDue(
                    if (firstForeground) com.baidupcs.rust.backup.BackupEngine.TRIGGER_BOOT
                    else com.baidupcs.rust.backup.BackupEngine.TRIGGER_SESSION,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(BottomNavigation.EXTRA_MY_TAB, false)) {
            // 首次启动时页面已在后台组合；后续只重用已有 View，不 recreate。
            if (!myPageInstalled) showMyPage(null)
        }
    }

    /** 首页绘制后或再次回到前台时，按既有 15 分钟节流在独立后台线程补跑。 */
    private fun maybeRunAlbumBackupIfDue(trigger: String) {
        val backup = com.baidupcs.rust.backup.BackupEngine
        if (!backup.shouldRunOnBoot(this)) return
        backup.runOnceAsync(this, trigger)
    }

    /** 调 Rust 核心验证 BDUSS，把首页从“凭证已存”升级成“已登录：xxx (SVIP) + 容量” */
    private fun refreshFromCore(cred: BaiduCredentials) {
        coreJob = pageScope.launch {
            try {
                val account = CoreBridge.verifyLoginCore(cred)
                // 回填当前账号的 uid/username/vipType（登录前可能是旧凭证未带），供账号列表直接显示
                store.save(cred.copy(uid = account.uid, username = account.username, vipType = account.vipType))
                val tier = when (account.vipType) {
                    2 -> "SVIP"; 1 -> "VIP"; else -> "普通用户"
                }
                statusText = buildString {
                    appendLine("${account.username}（$tier）")
                    appendLine()
                    appendLine("容量   : ${humanSize(account.usedSpace)} / ${humanSize(account.totalSpace)}")
                }
                rememberAccountStatus(cred, statusText, ACCOUNT_STATUS_TTL_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                statusText = buildString {
                    appendLine("当前状态：凭证已保存，但核心验证失败")
                    appendLine()
                    appendLine("原因：${e.message?.take(200)}")
                    appendLine("（若 BDUSS 过期，可点击下方重新登录）")
                }
                rememberAccountStatus(cred, statusText, ACCOUNT_ERROR_TTL_MS)
            }
        }
    }

    /** 本地展示（不联网）：核心结果返回前的即时状态 */
    private fun renderLocalStatus(cred: BaiduCredentials?) {
        if (cred == null) {
            statusText = "当前状态：未登录\n\n请点击上方按钮，使用百度官方手机版页面登录" +
                "（支持 手机号验证码 / 扫码 / 账号密码）。"
            return
        }
        val time = formatEpochMillis(cred.savedAt)
        statusText = buildString {
            appendLine("当前状态：已登录")
            appendLine()
            appendLine("STOKEN   : ${if (cred.stoken != null) "已有" else "缺失"}")
            appendLine("保存时间 : $time")
        }
    }

    /** 退出当前账号：仅移除活跃账号（自动切到下一个），并清 WebView 会话；保留其余已登录账号 */
    private fun logout() {
        coreJob?.cancel()
        val active = store.activeBduss()
        if (active != null) store.removeAccount(active)
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        renderLocalStatus(store.load())
    }

    // ---------------------------------------------------------------- 存档自动备份 / 恢复提示（§B6）

    /**
     * App 活跃时机会式自动同步（非后台常驻）：已选目标 + 本会话未试过 + 距上次同步超阈 →
     * 后台**下载合并再回传**（syncNow，非盲覆盖）。存档为明文 zip、无口令。**失败静默**（下次会话再试），不打扰当前操作。
     */
    private fun maybeAutoBackup() {
        if (autoBackupThisSession) return
        val settings = SettingsStore(this).load()
        if (settings.archiveTarget == AppSettings.ARCHIVE_NONE) return
        if (store.load() == null) return
        val now = System.currentTimeMillis()
        if (settings.lastArchiveBackupAt > 0 && now - settings.lastArchiveBackupAt < AUTO_BACKUP_MIN_INTERVAL_MS) {
            autoBackupThisSession = true
            return
        }
        autoBackupThisSession = true
        pageScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching { ArchiveManager.syncNow(this@MainActivity) }
            }
            // 页面上静默（不打扰），但日志必须留痕：备份失败是「换机后订阅没了」的典型原因
            r.onSuccess { Logger.i(TAG, "会话内自动同步备份：${it.message}") }
                .onFailure { Logger.e(TAG, "会话内自动同步备份异常", it) }
        }
    }

    /** 冷启动恢复提示：已选百度网盘备份、但本机订阅/映射皆空 → 弹一次「是否从云端恢复」 */
    private fun maybePromptRestore() {
        if (restorePrompted) return
        val settings = SettingsStore(this).load()
        if (settings.archiveTarget != AppSettings.ARCHIVE_BAIDU) return
        val subsEmpty = ShareSubscriptionStore(this).all().isEmpty()
        val mapEmpty = MappingStore(this).all().isEmpty()
        if (!(subsEmpty && mapEmpty)) return
        restorePrompted = true
        promptRestore()
    }

    private fun promptRestore() {
        restoreDialogVisible = true
    }

    private fun runRestore() {
        toast("正在从云端恢复…")
        pageScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching { ArchiveManager.restoreNow(this@MainActivity) }
            }
            if (isFinishing || isDestroyed) return@launch
            r.onSuccess { outcome ->
                if (outcome.ok) Logger.i(TAG, "云端恢复：${outcome.message}") else Logger.w(TAG, "云端恢复失败：${outcome.message}")
                toastLong(if (outcome.ok) outcome.message else "恢复失败：${outcome.message}")
            }.onFailure {
                Logger.e(TAG, "云端恢复异常", it)
                toastLong("恢复异常：${it.message?.take(80)}")
            }
        }
    }

    private fun recentAccountStatus(cred: BaiduCredentials): String? {
        val key = cred.bduss
        if (key != cachedAccountStatusKey) return null
        if (SystemClock.elapsedRealtime() - cachedAccountStatusAt >= cachedAccountStatusTtlMs) return null
        return cachedAccountStatus
    }

    private fun rememberAccountStatus(cred: BaiduCredentials, text: String, ttlMs: Long) {
        cachedAccountStatusKey = cred.bduss
        cachedAccountStatus = text
        cachedAccountStatusAt = SystemClock.elapsedRealtime()
        cachedAccountStatusTtlMs = ttlMs
    }

    private companion object {
        const val TAG = "MainActivity"

        // Tab recreation keeps the last verified account summary in-process; cold process startup always verifies once.
        const val ACCOUNT_STATUS_TTL_MS = 2 * 60 * 60_000L
        const val ACCOUNT_ERROR_TTL_MS = 30_000L
        var cachedAccountStatusKey: String? = null
        var cachedAccountStatus: String? = null
        var cachedAccountStatusAt: Long = 0L
        var cachedAccountStatusTtlMs: Long = 0L

        /** 自动备份的最小间隔：距上次成功备份不足此间隔则本次会话跳过（避免无变化反复上传） */
        const val AUTO_BACKUP_MIN_INTERVAL_MS = 60L * 60_000L
    }
}
