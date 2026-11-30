package com.baidupcs.rust.login

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Base64
import com.baidupcs.rust.log.Logger
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.core.QrLogin
import com.baidupcs.rust.core.ScanOutcome
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.PcsConfirmDialog
import com.baidupcs.rust.ui.PcsMiuixTheme
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 安卓端登录入口：两条登录方式，页内按钮切换。
 *
 * 1. **网页登录（默认）**：WebView 打开手机版 pan.baidu.com，未登录时百度自动跳转 passport
 *    移动快捷登录页（页面原生自带 手机号+短信验证码 / 账号密码），后台每秒轮询 CookieManager，
 *    检测到「新的 BDUSS」即视为登录成功；宽限数秒等 STOKEN/PANPSC 补齐，flush 后加密落盘。
 * 2. **扫码登录**：走 Rust 核心 `QrLogin`（对齐 backend/auth/qrcode.rs，桌面 passport 流程）。
 *    generate 出二维码 + sign，页内轮询 poll(sign) 状态，成功后核心内部换到 BDUSS/PTOKEN/uid 直接落盘。
 *    **需另一台装了百度/百度网盘 App 的设备扫码**（本机无法扫自己屏幕）。
 *
 * STOKEN/PANPSC/csrfToken 若没拿到不影响：后续 Rust 核心用 BDUSS+PTOKEN 走桌面 UA 预热补齐
 * （对齐 backend warmup_and_get_cookies 的职责划分）。
 */
class LoginActivity : BaseActivity() {

    companion object {
        private const val TAG = "LoginActivity"
        /** 以「添加新账号」模式进入：先清空 WebView Cookie，使任何 resulting BDUSS 都视为新登录 */
        const val EXTRA_ADD_ACCOUNT = "add_account"
        private const val LOGIN_ENTRY_URL = "https://pan.baidu.com/"
        private const val POLL_INTERVAL_MS = 1000L
        /** 登录成功后补跳网盘主页，触发 pan 域令牌（STOKEN/PANPSC/csrfToken）种下 */
        private const val AFTER_LOGIN_URL = "https://pan.baidu.com/disk/main"
        /** 附属 Cookie 弹性等待：最长等待时长与轮询间隔 */
        private const val AUX_WAIT_MS = 8000L
        private const val AUX_POLL_MS = 500L
        /** 齐了就提前结束等待的附属 Cookie（实测移动登录不签发 PTOKEN，故不列入） */
        private val AUX_REQUIRED_COOKIES = setOf("STOKEN", "PANPSC")

        /** 扫码轮询间隔与二维码有效期（对齐 backend constants：3s 轮询、120s 过期） */
        private const val QR_POLL_MS = 3000L
        private const val QR_EXPIRE_MS = 120_000L
    }

    private lateinit var webView: WebView
    private lateinit var store: CredentialsStore

    private var showingQr by mutableStateOf(false)
    private var qrBitmap by mutableStateOf<Bitmap?>(null)
    private var qrStatus by mutableStateOf("扫码登录会话尚未启动")
    private var webLoading by mutableStateOf(true)
    private var backConfirmVisible by mutableStateOf(false)

    @Volatile private var finished = false
    /** 进入页面时已有的 BDUSS，用于区分「复用旧会话」与「本次完成登录」 */
    private var baselineBduss: String? = null
    /** 添加新账号模式：清 WebView 会话，保证能捕获到另一个账号的新 BDUSS */
    private var addAccountMode = false

    // 扫码会话状态：generate 与 poll 必须复用同一个 QrLogin（passport 会话绑定），用完 close
    private var qrLogin: QrLogin? = null
    private var qrJob: Job? = null
    @Volatile private var qrRunning = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = CredentialsStore(this)
        addAccountMode = intent.getBooleanExtra(EXTRA_ADD_ACCOUNT, false)
        if (addAccountMode) {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            baselineBduss = null
        } else {
            baselineBduss = currentBduss()
        }
        setContentView(ComposeView(this).apply { setContent { PcsMiuixTheme { Page() } } })
        // 等待登录期间保持屏幕常亮（Window 无 setKeepScreenOn，用 FLAG 实现）
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    @Composable
    private fun Page() {
        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(if (showingQr) "切换到网页登录" else "切换到扫码登录", { toggleMode() }, modifier = Modifier.fillMaxWidth())
            if (webLoading && !showingQr) Text("正在加载登录页面…", Modifier.padding(horizontal = 8.dp))
            Box(Modifier.fillMaxWidth().weight(1f)) {
                AndroidView(
                    factory = { context ->
                        WebView(context).also {
                            webView = it
                            setupWebView()
                            startCookiePolling()
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
                if (showingQr) {
                    Card(Modifier.fillMaxSize()) {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text("请用另一台设备打开「百度 / 百度网盘」App 的扫一扫，扫描二维码完成登录。本机无法扫描自己的屏幕；没有第二台设备请改用网页登录。")
                                qrBitmap?.let { Image(it.asImageBitmap(), contentDescription = "百度扫码登录二维码", modifier = Modifier.size(260.dp)) }
                                Text(qrStatus, Modifier.fillMaxWidth())
                                TextButton("刷新二维码", { manualRefreshQr() })
                            }
                        }
                    }
                }
            }
        }
        PcsConfirmDialog(
            show = backConfirmVisible,
            title = "未完成登录",
            message = "当前尚未检测到登录完成，确定要退出登录页吗？",
            confirmLabel = "退出",
            onConfirm = { backConfirmVisible = false; finish() },
            onDismiss = { backConfirmVisible = false },
            cancelLabel = "继续登录",
        )
    }

    /** 网页 / 扫码 两页互斥显隐；切走扫码时关掉它的会话与轮询，切回网页时不动 WebView 轮询 */
    private fun toggleMode() {
        showingQr = !showingQr
        if (showingQr) {
            startQrFlow()
        } else {
            closeQrSession()
        }
    }

    private fun manualRefreshQr() {
        // 复用同一 QrLogin 会话（cookie_store 连续），只是重新出一张码
        stopQrLoop()
        startQrFlow()
    }

    /** 启动/续跑扫码轮询主循环；已在跑则忽略（防重入）。全程在 pageScope(Main)，FFI 走 IO。 */
    private fun startQrFlow() {
        if (qrRunning || finished) return
        qrRunning = true
        qrJob = pageScope.launch {
            while (isActive && qrRunning && !finished) {
                val login = ensureLogin()
                if (login == null) {
                    setStatus("扫码会话创建失败，请点击「刷新二维码」重试")
                    break
                }
                setStatus("正在获取二维码…")
                val gen = runCatching { CoreBridge.qrGenerate(login) }
                val qr = gen.getOrNull()
                if (qr == null) {
                    setStatus("二维码获取失败：${gen.exceptionOrNull()?.message?.take(160) ?: "未知错误"}\n请点击「刷新二维码」重试")
                    break
                }
                qrBitmap = decodeQr(qr.imageBase64)
                setStatus("等待扫码…（用另一台设备百度 App 扫一扫）")

                val deadline = System.currentTimeMillis() + QR_EXPIRE_MS
                var terminal = false
                while (isActive && qrRunning && !finished && System.currentTimeMillis() < deadline) {
                    delay(QR_POLL_MS)
                    val polled = runCatching { CoreBridge.qrPoll(login, qr.sign) }
                    when (val outcome = polled.getOrNull()) {
                        is ScanOutcome.Scanned -> setStatus("已扫码，请在手机上确认登录…")
                        is ScanOutcome.Waiting -> {
                            val left = ((deadline - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
                            setStatus("等待扫码…（约 ${left}s 后自动刷新）")
                        }
                        is ScanOutcome.Expired -> {
                            setStatus("二维码已过期，正在刷新…")
                            break // 回到外层循环重新 generate
                        }
                        is ScanOutcome.Failed -> {
                            setStatus("登录失败：${outcome.reason}\n请点击「刷新二维码」重试")
                            terminal = true
                            break
                        }
                        is ScanOutcome.Success -> {
                            onQrSuccess(outcome.account.username, outcome.account)
                            terminal = true
                            break
                        }
                        // 轮询本身抛异常（多为网络抖动）：不清屏，继续下一轮
                        null -> setStatus("轮询暂时失败：${polled.exceptionOrNull()?.message?.take(120) ?: "未知错误"}，重试中…")
                    }
                }
                if (terminal) break // 成功 / 失败：结束自动循环
                // 否则为过期或超时：外层 regenerate
            }
            qrRunning = false
        }
    }

    /** 扫码成功：核心已换到完整凭证，转成 BaiduCredentials 落盘并结束登录 */
    @SuppressLint("SetTextI18n")
    private fun onQrSuccess(username: String, account: com.baidupcs.rust.core.QrAccount) {
        finished = true
        qrRunning = false
        store.addAccount(CoreBridge.qrAccountToCredentials(account).copy(username = username))
        setStatus("登录成功：$username")
        toast("扫码登录成功，凭证已保存")
        finish()
    }

    @SuppressLint("SetTextI18n")
    private fun setStatus(text: String) {
        qrStatus = text
    }

    /** 去掉 "data:image/png;base64," 前缀后解码为 Bitmap；失败返回 null。 */
    private fun decodeQr(dataUrl: String): Bitmap? = try {
        val b64 = dataUrl.substringAfter(",", dataUrl)
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (e: Exception) {
        Logger.w(TAG, "二维码解码失败", e)
        null
    }

    private fun ensureLogin(): QrLogin? = qrLogin ?: runCatching { CoreBridge.newQrLogin() }
        .onFailure { Logger.e(TAG, "扫码会话创建失败", it) }
        .getOrNull()
        ?.also { qrLogin = it }

    private fun stopQrLoop() {
        qrRunning = false
        qrJob?.cancel()
        qrJob = null
    }

    private fun closeQrSession() {
        stopQrLoop()
        runCatching { qrLogin?.close() }
        qrLogin = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        // 保持默认移动 UA —— 登录页移动版显示正常；
        // 桌面 UA 只会让页面变丑，STOKEN 缺口由 Rust 核心预热补齐，不在此切 UA
        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            // 登录链路跨 passport/pan 子域，放行第三方 Cookie：
            // WebView 静态版已在 android.jar 36 删除，现存 API 为 CookieManager 实例方法（API 26+）
            setAcceptThirdPartyCookies(webView, true)
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                val host = request.url.host ?: return false
                // 只允许停留在 baidu.com 系域名内，其余一律拦截
                val allowed = host == "baidu.com" || host.endsWith(".baidu.com")
                if (!allowed) Logger.w(TAG, "拦截站外跳转: $host")
                return !allowed
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                webLoading = true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                webLoading = false
            }
        }
        webView.loadUrl(LOGIN_ENTRY_URL)
    }

    /** 轮询 Cookie：出现「不同于进入时基线的 BDUSS」→ 宽限期 → flush → 抓取保存 */
    private fun startCookiePolling() {
        pageScope.launch(Dispatchers.IO) {
            while (isActive && !finished) {
                delay(POLL_INTERVAL_MS)
                val bduss = currentBduss()
                if (bduss != null && bduss != baselineBduss) {
                    Logger.i(TAG, "检测到新 BDUSS，开始附属 Cookie 收集")
                    // 登录后主动再访问一次网盘主页：STOKEN/PANPSC/csrfToken 等 pan 域令牌
                    // 依赖网页应用初始化请求才会种下
                    withContext(Dispatchers.Main) {
                        if (!isFinishing) webView.loadUrl(AFTER_LOGIN_URL)
                    }
                    val cookieManager = CookieManager.getInstance()
                    // 弹性等待：最多 AUX_WAIT_MS，三项附属 Cookie 齐了提前结束
                    val deadline = System.currentTimeMillis() + AUX_WAIT_MS
                    while (System.currentTimeMillis() < deadline) {
                        delay(AUX_POLL_MS)
                        if (BaiduCookieCollector.cookieNames(cookieManager)
                                .containsAll(AUX_REQUIRED_COOKIES)
                        ) {
                            break
                        }
                    }
                    // flush 必须在非主线程调用，异步 Cookie 落盘后再导出
                    cookieManager.flush()
                    val credentials = BaiduCookieCollector.collect(
                        cookieManager,
                        withContext(Dispatchers.Main) { webView.settings.userAgentString },
                    )
                    if (credentials != null) {
                        Logger.i(
                            TAG,
                            "登录成功，凭证已收集: STOKEN=${credentials.stoken != null} " +
                                "PANPSC=${credentials.panpsc != null} csrfToken=${credentials.csrfToken != null}",
                        )
                        // 登录时即做一次 verify_login 补齐 uid/username/vipType（避免旧凭证 uid 恒 0 与账号列表无名）；
                        // 校验失败不阻断落盘（保留 cookie 凭证，后续 ensureUid 会再补）
                        val enriched = runCatching {
                            val info = CoreBridge.verifyLoginCore(credentials)
                            credentials.copy(uid = info.uid, vipType = info.vipType, username = info.username)
                        }.getOrDefault(credentials)
                        store.addAccount(enriched)
                        finished = true
                        withContext(Dispatchers.Main) {
                            toast("登录成功，凭证已保存")
                            finish()
                        }
                        return@launch
                    }
                    Logger.w(TAG, "收集后仍未拿到完整凭证，继续轮询")
                }
            }
        }
    }

    /** 从 pan 探测 URL 的 Cookie 串里取 BDUSS 值（getCookie 可读 HttpOnly） */
    private fun currentBduss(): String? {
        val raw = CookieManager.getInstance().getCookie("https://pan.baidu.com/") ?: return null
        return raw.split(";")
            .map { it.trim() }
            .firstOrNull { it.startsWith("BDUSS=") }
            ?.substringAfter("=")
            ?.takeIf { it.isNotEmpty() }
    }

    /**
     * 尚未登录成功时拦下返回，弹框确认避免误退丢失正在进行的验证流程（消费这次返回）；
     * 已拿到凭证则返回 false，交基类 finish。
     */
    override fun onSystemBack(): Boolean {
        if (finished) return false
        backConfirmVisible = true
        return true
    }

    override fun onDestroy() {
        finished = true
        qrRunning = false
        // 必须在 webView.destroy() 之前断掉轮询与会话：协程里还可能有 `withContext(Main) { webView… }`，
        // 基类的兜底 cancel 要到 super.onDestroy() 才跑，这里来不及
        stopQrLoop()
        runCatching { qrLogin?.close() }
        qrLogin = null
        pageScope.cancel()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }
}
