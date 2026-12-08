package com.baidupcs.rust.ui

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.content.Intent
import android.os.Build
import android.util.TypedValue
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentDialog
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton

/**
 * 全 App 页面基类：把「与业务无关、但每页都必须做」的系统级适配收敛到一处。
 *
 * 收敛的三件事都是 targetSdk 36 的强制项，漏一页就是一个真机 bug：
 * 1. **edge-to-edge 避让**：Android 15+ 对 targetSdk 35+ 强制内容延伸到系统栏底下
 *    （`windowOptOutEdgeToEdgeEnforcement` 已失效）。这里重写 [setContentView]，
 *    自动给根视图加上系统栏内边距，页面照常 `setContentView(root)` 即可，无需感知；
 * 2. **状态栏图标配色**：浅色背景下必须切深色图标，否则时间/信号白压白不可读；
 * 3. **返回分发**：targetSdk 36 起 `onBackPressed()` 不再被调用（预测式返回），
 *    统一在此注册 [OnBackInvokedCallback]，页面只覆写 [onSystemBack] 表态「这次返回我消费了吗」。
 *
 * 另外提供页面级公共设施，避免各页各抄一份：[pageScope]（等价 androidx 的 lifecycleScope）、
 * [dp]、[toast]/[toastLong]、Miuix 提示入口。
 *
 * 关于机型兼容：状态栏/刘海/手势条的高度**不在本类硬编码**，全部由系统按当前设备与
 * 当前方向派发（[WindowInsets]），所以横竖屏切换、打孔屏、三键导航、全面屏手势都自动跟随。
 *
 * 系统栏 inset 继续用 framework 的 `View.setOnApplyWindowInsetsListener` 统一处理；
 * Compose/Miuix 控件通过 [ComponentActivity] 获得 ViewTree 生命周期所有者，但导航栏关闭自身 inset，
 * 避免根视图与组件重复计算手势条区域。
 */
abstract class BaseActivity : ComponentActivity() {

    /** API 33+ 的返回回调实例；注册与注销必须是同一个对象 */
    private var backCallback: OnBackInvokedCallback? = null
    private var systemBarInsetsHost: SystemBarInsetsHost? = null

    /**
     * 页面级协程作用域（本工程无 androidx，等价于 `lifecycleScope`）。
     * 主线程立即调度，网络/FFI 调用自行 `launch(Dispatchers.IO)` 或走 `withContext`。
     */
    val pageScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * 页面唯一需要做的：把根视图交给它，系统栏避让与图标配色自动完成。
     *
     * 所有页面先统一启用 edge-to-edge，再套稳定的 [SystemBarInsetsHost]。
     * inset 监听不能绑在 ComposeView 上：Compose 会安装自己的监听，可能覆盖页面避让逻辑。
     */
    override fun setContentView(view: View?) {
        if (view == null) {
            systemBarInsetsHost = null
            super.setContentView(null as View?)
            applyLightStatusBarIcons()
            return
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val host = SystemBarInsetsHost(this, view)
        systemBarInsetsHost = host
        super.setContentView(host)
        applyLightStatusBarIcons()
    }

    /** Full-bleed landscape players draw beneath side cutouts; controls handle their own safe area. */
    protected fun setHorizontalSystemBarInsetsEnabled(enabled: Boolean) {
        systemBarInsetsHost?.setHorizontalInsetsEnabled(enabled)
    }

    // ---------------------------------------------------------------- 返回分发

    /**
     * 系统返回（物理键 / 手势 / 三键）。
     *
     * @return true 表示页面已自行处理，不关页；false 表示交回默认行为（finish）。
     *         33+ 由 [OnBackInvokedCallback] 进来，低版本由 `onBackPressed()` 进来。
     */
    protected open fun onSystemBack(): Boolean = false

    override fun onResume() {
        super.onResume()
        window.decorView.alpha = if (intent.getBooleanExtra(BottomNavigation.EXTRA_WARM_PAGE, false) ||
            intent.getBooleanExtra(BottomNavigation.EXTRA_WARMING_MY_PAGE, false)) 0f else 1f
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val callback = OnBackInvokedCallback { if (!onSystemBack()) finish() }
            backCallback = callback
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                callback,
            )
        }
    }

    override fun onStop() {
        super.onStop()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            backCallback = null
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        // 仅 API < 33 会走到这里；33+ 由 onStart 注册的回调接管
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && !onSystemBack()) {
            super.onBackPressed()
        }
    }

    // ---------------------------------------------------------------- 生命周期

    /**
     * 兜底取消页面协程：漏写就是「Activity 已销毁还在回调里改 View」的泄漏。
     *
     * 已取消的 scope 重复 `cancel()` 无副作用；若子类必须在自身清理**之前**先停掉协程
     * （如 [com.baidupcs.rust.login.LoginActivity] 要在 `webView.destroy()` 前断掉轮询），
     * 仍应在自己的 `onDestroy` 里先 cancel 再调 super。
     */
    override fun onDestroy() {
        pageScope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 系统栏

    /**
     * 浅色背景下把状态栏图标改成深色。
     *
     * API 35+ 状态栏恒为透明（edge-to-edge），只需改图标外观；
     * 低版本状态栏有独立底色，需一并刷成窗口背景色，否则深色图标压在
     * Material Light 的深灰状态栏上反而看不见。
     */
    private fun applyLightStatusBarIcons() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.parseColor(WINDOW_BACKGROUND)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // 不是属性而是 setSystemBarsAppearance(appearance, mask)：mask 指定要改哪几条栏
            window.insetsController?.setSystemBarsAppearance(
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
            )
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }
    }

    // ---------------------------------------------------------------- 通用小工具
    //
    // 这些成员刻意是 **public 而不是 protected**：`backup/BackupForm`、`backup/BaiduDirAligner`
    // 这类「页面助手类」不是 BaseActivity 的子类，却同样要建视图、弹 toast；可见性的边界交给
    // module 边界（同一 App 模块内谁都能用，模块外看不到）。

    /** dp → px；原先在三个页面各抄了一份，收敛到此 */
    fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics,
    ).toInt()

    /** 短提示；原先各页各写一套 `Toast.makeText(this, …, LENGTH_…).show()` */
    fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    /** 长时提示：用于「授权失效」「需要用户接着做下一步」这类不该一闪而过的重要信息 */
    fun toastLong(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    /**
     * 「选择本机下载目录」前的统一引导弹框（首装引导 / 每次询问 / 设置页三处入口共用）：
     * 本 App 不自建本地目录浏览器，目录的新建直接交给系统 SAF 选择器（其工具栏自带
     * 「新建文件夹」），故拉起 `ACTION_OPEN_DOCUMENT_TREE` 前先提示一句去哪建、再选中新目录。
     * [onConfirm] 用户点「去选择」后拉起选择器；[onCancel] 取消回调（默认空，供带待下载状态的入口作废本次）。
     */
    protected fun showPickDownloadDirHint(onConfirm: () -> Unit, onCancel: () -> Unit = {}) {
        showMiuixPrompt(
            title = "选择下载目录",
            message = "接下来打开的是系统目录选择器。\n\n" +
                "需要一个新目录时：在选择器里点右上角菜单（或工具栏的「＋ / 新建文件夹」）先建好，" +
                "进入并选中它即可；也可直接选一个已有目录。",
            actions = listOf("去选择" to onConfirm, "取消" to onCancel),
            onCancel = onCancel,
        )
    }

    /** 用 Miuix 内容承载跨页面提示；按钮与系统返回统一关闭窗口。 */
    fun showMiuixPrompt(
        title: String,
        message: String,
        actions: List<Pair<String, () -> Unit>>,
        onCancel: () -> Unit = {},
    ) {
        // ComponentDialog installs LifecycleOwner/ViewModelStoreOwner/SavedStateRegistryOwner
        // on its separate window. A framework Dialog does not, so ComposeView crashes when
        // it creates the window recomposer.
        val dialog = ComponentDialog(this)
        val content = ComposeView(this).apply {
            setContent {
                PcsMiuixTheme {
                    Card(Modifier.fillMaxWidth().padding(20.dp)) {
                        Column(
                            Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()).padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(title)
                            Text(message)
                            actions.forEach { (label, action) ->
                                TextButton(label, {
                                    dialog.dismiss()
                                    action()
                                }, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            }
        }
        dialog.setContentView(content)
        dialog.setOnCancelListener { onCancel() }
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.9f).toInt(),
            android.view.WindowManager.LayoutParams.WRAP_CONTENT,
        )
    }

    private companion object {
        /** 窗口背景色（Theme.Material.Light 的底色），状态栏区域沿用它，避免色块断层 */
        const val WINDOW_BACKGROUND = "#FAFAFA"
    }
}
