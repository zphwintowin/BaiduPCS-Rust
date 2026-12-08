package com.baidupcs.rust.files

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.ui.platform.rememberNestedScrollInteropConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.core.FileEntry
import com.baidupcs.rust.download.DownloadItem
import com.baidupcs.rust.download.DownloadRepository
import com.baidupcs.rust.download.DownloadRequest
import com.baidupcs.rust.download.DownloadStage
import com.baidupcs.rust.data.AppSettings
import com.baidupcs.rust.data.ArchiveVisibility
import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.data.EncryptionKeyStore
import com.baidupcs.rust.data.EncryptionNaming
import com.baidupcs.rust.data.MappingStore
import com.baidupcs.rust.data.SafCopy
import com.baidupcs.rust.data.SettingsStore
import com.baidupcs.rust.ui.BackgroundPower
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.BottomNavigation
import com.baidupcs.rust.ui.HomeQuickActions
import com.baidupcs.rust.clouddl.CloudDlController
import com.baidupcs.rust.transfer.ShareTransferController
import com.baidupcs.rust.ui.PreviewSupport
import com.baidupcs.rust.ui.PcsMiuixTheme
import com.baidupcs.rust.ui.PageFadeContainer
import com.baidupcs.rust.ui.PageFadeTransition
import com.baidupcs.rust.ui.rememberPageFadeTransition
import com.baidupcs.rust.ui.SystemViewer
import com.baidupcs.rust.ui.formatEpochSec
import com.baidupcs.rust.ui.humanSize
import com.baidupcs.rust.upload.UploadRepository
import com.baidupcs.rust.upload.UploadRequest
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.baidupcs.rust.log.Logger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.window.WindowDialog
import com.baidupcs.rust.ui.PcsConfirmDialog

private const val TAG = "FilesActivity"

/**
 * 网盘文件浏览页：进目录 / 返回上一级 / 翻页加载 / 点文件查看已下载成品 / 长按文件下载落盘。
 *
 * 数据全部来自 Rust 核心（UniFFI 的 `list_files` 等文件接口；下载取链与分片下载在前台服务侧调 `get_download_url`/`download_file`，见 core-android/src/lib.rs），
 * 本页不含任何百度 API 逻辑（签名/风控退避/分片下载都在核心侧）。
 *
 * 排序说明：百度 `xpan/file?method=list` 支持 `order`（name/size/time）+ `desc`，且排序对象是
 * **当前目录下全部文件**而非当前分页，故分页拉回的每页都是全局正确序的切片。本页把用户的排序偏好
 * 作为 order/desc 传给 `list_files`（见 [loadNextPage]），展示层再做「文件夹置顶」、**每加载完一页就按同键整体重排**
 * （已加载项全在内存里），否则翻页追加后会出现「文件后面又冒出文件夹」。
 *
 * 导航不维护目录栈，而是**由当前路径推导父目录**（[parentOf]）：
 * 实测 Activity 被系统回收重建后栈状态会丢，而网盘路径本身就是完整的层级信息，无需额外状态。
 *
 * 返回事件由基类转成 [onSystemBack]：本工程 targetSdk 36，Android 15+ 对 targetSdk 36
 * 默认启用预测式返回，**`onBackPressed()` 已不再被调用**（实测：深层目录按返回直接 finish 了页面）；
 * 注册/注销 [android.window.OnBackInvokedCallback] 的样板已在 [BaseActivity] 里统一做完。
 *
 * 分类态（顶部「分类」下拉）：与百度官方 app 分类 tab 同语义——以当前 [currentDir] 为作域根、
 * `recursion=true` 递归拉该类文件（非“仅本层”）。默认「全部」即常规列目录；面包屑不特别区分（作用域根就
 * 是 [currentDir]）；切目录保留分类态（[openDir] 不中 [categoryFilter]）、进搜索自动退出（[doSearch] 中
 * [categoryFilter]）。分类作域拉到的深层文件长按菜单额外提供「跳到所在目录」（同层不推此选项）。
 */
class FilesActivity : BaseActivity() {

    private data class Crumb(val label: String, val targetDir: String?, val current: Boolean)

    private class StatusLabel {
        var text by mutableStateOf("")
    }

    private data class ChoiceDialogState(
        val title: String,
        val options: List<String>,
        val onSelect: (Int) -> Unit,
        val onCancel: () -> Unit = {},
    )

    private data class ConfirmDialogState(
        val title: String,
        val message: String,
        val confirmLabel: String,
        val onCancel: () -> Unit = {},
        val onConfirm: () -> Unit,
    )

    private data class InputDialogState(
        val title: String,
        val label: String,
        val initialValue: String,
        val isCreateFolder: Boolean = false,
        val onSubmit: (String) -> Unit,
    )

    private data class ShareDialogState(
        val title: String,
        val onSubmit: (Int, String) -> Unit,
    )

    private data class NetdirPickerState(
        val title: String,
        val positiveLabel: String,
        val onCancel: () -> Unit,
        val onPicked: (String) -> Unit,
    )


    // 对外只暴露 EXTRA_OPEN_DIR / EXTRA_LOCATE_PATH（转存完成开目录、按完整路径定位单个文件）；
    // 浏览步长与枚举护栏（PAGE_SIZE / MAX_FOLDER_*）是 internal 的——DownloadPlanner 会在另一个文件里用它们
    companion object {
        /**
         * 每页项数。取 200：单页就填满数屏、减少浏览超长目录的翻页往返（跨页定位见 [tryLocatePending]，
         * 与步长无关，目标不在已加载页会自动续页翻找）。
         */
        internal const val PAGE_SIZE = 200
        /**
         * 搜索每页项数：取 100（与 Web 端 searchFiles 同源值）。百度 search 接口按 num 分页，
         * 末页判定沿用「本页数量 < num」（[loadNextPage] 里 `list.size < pageSizeUsed`），与浏览一样自然翻页。
         */
        private const val SEARCH_NUM = 100
        /** 距底部不足这么多行时触发自动加载下一页 */
        private const val LOAD_AHEAD = 3
        /** 首次进浏览页引导选下载目录 */
        private const val REQ_ONBOARD_DIR = 2001
        /** 「每次询问」开启时，每次下载前拉目录选择器 */
        private const val REQ_PICK_DOWNLOAD_DIR = 2002
        /** SAF 选本地文件上传（单文件，ACTION_OPEN_DOCUMENT） */
        private const val REQ_PICK_UPLOAD_FILE = 2004
        /** 「每次询问」批量下载前拉目录选择器 */
        private const val REQ_PICK_BATCH_DOWNLOAD_DIR = 2005
        /** 按完整路径定位单个文件（进其所在目录并把目标行滚到屏幕中部）；上传列表已不再用它（只列未完成） */
        const val EXTRA_LOCATE_PATH = "locate_path"
        const val EXTRA_LOCATE_FS_ID = "locate_fs_id"
        /** 从分享管理的路径链接进入；返回直接回到分享管理页。 */
        const val EXTRA_RETURN_TO_SHARE_MANAGER = "return_to_share_manager"
        /** 转存完成跳转：只打开这个网盘目录（不定位具体文件，让用户看整批成品） */
        const val EXTRA_OPEN_DIR = "open_dir"
        /** 提取码格式：4 位 ASCII 字母或数字（与核心 create_share / Web validate_pwd 同规则） */
        private val PWD_REGEX = Regex("^[A-Za-z0-9]{4}$")
        /**
         * 「打开」临时缓存任务的**主键前缀**：与正式下载记录（远端路径 / `路径#n`）分处两个命名空间，
         * 既不进下载列表、也不会被 [DownloadRepository.nextTaskId] 选中当交接键。
         */
        private const val PREVIEW_ID_PREFIX = "preview:"

        /**
         * 「打开」单个文件的**确认阈值**：超过就先问一句。
         *
         * 「打开」必须先把整份文件缓存到 `cacheDir/preview/`（系统查看器只认完整文件，我们不做流式代理），
         * 所以视频/大包的代价是「占等量空间 + 等下载」。超过 100MB 一律先提示，
         * 避免用户点一下 3.3GB 的片子就把缓存目录塞满（想长期保留该走「下载到本机」）。
         */
        private const val OPEN_CONFIRM_BYTES = 100L * 1024 * 1024

        /**
         * 文件夹递归枚举的**文件数软上限**：超限即停止收集并提示「进入子目录分批下载」，
         * 不静默截断成一半（避免用户以为整目录已入队）。
         */
        internal const val MAX_FOLDER_FILES = 2000
        /** 文件夹递归枚举的**深度软上限**（root=0）：超深的子目录不再下钻并置 truncated。 */
        internal const val MAX_FOLDER_DEPTH = 12

        /**
         * 顶栏「分类」下拉的选项表（与百度官方 app 分类 tab 语义一致）：
         * - `"全部" → null`：当前目录正常列目录（[searchKey] 也为空时走 [CoreBridge.listFilesCore]）
         * - 其他 7 项 → 百度 category 串（1视频/2音频/3图片/4文档/5应用/6其他/7种子），走
         *   [CoreBridge.listByCategoryCore]，作用域根为 `currentDir` + `recursion=true`（子孙目录同类文件一并拉到）。
         */
        private val CATEGORIES: List<Pair<String, String?>> = listOf(
            "全部" to null,
            "视频" to "1",
            "音频" to "2",
            "图片" to "3",
            "文档" to "4",
            "应用" to "5",
            "其他" to "6",
            "种子" to "7",
        )

        /**
         * 分类作域会话内缓存的 LRU 上限：防止用户无目的乱翻页把内存吃满。
         * 每页 ≤ 200 项、单项约 100–200B，实际占用上限 ≈ 6MB；命中后才归位 LRU，命中项几乎不会逐出。
         */
        private const val MAX_CATEGORY_CACHE = 60

        /**
         * 分类查询缓存的键：`dir + category + page`。
         *
         * **不含 sortKey/desc**——百度 categorylist 服务端的 `order` 直接决定“哪一项属于第几页”
         * （先全局排、再按页切），故排序不同→同页内容集合也不同，缓存同键不同排序会串位。
         * 取舍：排序不入键，但 [applySort] 当选定新排序时会先 [categoryCache.clear]，
         * 这样键空维从 `dir×category×sortKey×desc×page` 降到 `dir×category×page`，LRU 容量同预算下能容纳多 6 倍的目录/分类组合。
         */
        private data class CategoryCacheKey(
            val dir: String,
            val category: String,
            val page: Int,
        )
    }

    private lateinit var credentialsStore: CredentialsStore
    private lateinit var settingsStore: SettingsStore
    /** 加密：总开关/密钥存在性判断用 [encryptionKeyStore]，浏览回填原名用 [mappingStore] */
    private lateinit var encryptionKeyStore: EncryptionKeyStore
    private lateinit var mappingStore: MappingStore

    private lateinit var listContent: ComposeView
    private var lazyListState by mutableStateOf<LazyListState?>(null)
    private var pageFadeTransition: PageFadeTransition? = null
    private var itemsRevision by mutableIntStateOf(0)
    private var listFooterVisible by mutableStateOf(true)
    private var startupMaskVisible by mutableStateOf(true)
    private var startupMaskPending = true
    private var pendingScrollRestore by mutableStateOf<Pair<Int, Int>?>(null)
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var breadcrumbView: ComposeView
    private val breadcrumbItems = mutableStateOf<List<Crumb>>(emptyList())
    private val statusText = StatusLabel()
    private var choiceDialog by mutableStateOf<ChoiceDialogState?>(null)
    private var confirmDialog by mutableStateOf<ConfirmDialogState?>(null)
    private var quickDialog by mutableStateOf<String?>(null)
    private var scannedContent by mutableStateOf("")
    private val qrScanner = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val value = result.data?.getStringExtra(QrScanActivity.EXTRA_RESULT)?.trim().orEmpty()
        if (result.resultCode == RESULT_OK && value.isNotEmpty()) {
            val candidate = Regex("https?://[^\\s]+", RegexOption.IGNORE_CASE).find(value)?.value
                ?: value.takeIf { it.startsWith("magnet:?", true) || it.startsWith("ed2k://", true) }
            val uri = candidate?.let { runCatching { Uri.parse(it) }.getOrNull() }
            val host = uri?.host.orEmpty().lowercase(Locale.ROOT)
            val share = (host == "pan.baidu.com" || host == "yun.baidu.com") && uri?.path.orEmpty().startsWith("/s/")
            when {
                share -> { scannedContent = value; quickDialog = "transfer" }
                host == "passport.baidu.com" || host.endsWith(".passport.baidu.com") ->
                    toast("暂不支持扫描百度登录二维码")
                candidate != null && (uri?.scheme?.lowercase(Locale.ROOT) in setOf("http", "https", "magnet", "ed2k")) -> {
                    if (ArchiveVisibility.isProtectedSubtree(currentDir, settingsStore.load())) {
                        toast("不能在备份目录内离线下载，请先退到其他目录")
                    } else { scannedContent = candidate; quickDialog = "offline" }
                }
                else -> toast("暂不支持该二维码；百度扫码登录尚未接入")
            }
        }
    }
    private var quickMenuBack: (() -> Unit)? = null
    private var inputDialog by mutableStateOf<InputDialogState?>(null)
    private var dialogImeFraction by mutableStateOf(0f)
    private var transferImeLift by mutableStateOf(0.dp)
    private var transferNavigationInset by mutableStateOf(0.dp)
    private var transferInputFocused by mutableStateOf(false)

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun TrackDialogIme(holdTransferPosition: Boolean = false) {
        val density = LocalDensity.current
        val focusManager = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        val view = LocalView.current
        val bottom = WindowInsets.ime.getBottom(density)
        val target = WindowInsets.imeAnimationTarget.getBottom(density)
        val navigation = WindowInsets.navigationBars.getBottom(density)
        val fraction = if (target > 0) (bottom.toFloat() / target).coerceIn(0f, 1f) else if (bottom > 0) 1f else 0f
        BackHandler(enabled = bottom > 0) {
            focusManager.clearFocus()
            keyboard?.hide()
        }
        DisposableEffect(view, bottom > 0) {
            val dialogWindow = (view.parent as? DialogWindowProvider)?.window
            val dispatcher = if (Build.VERSION.SDK_INT >= 33 && bottom > 0) dialogWindow?.onBackInvokedDispatcher else null
            val callback = if (Build.VERSION.SDK_INT >= 33 && dispatcher != null) {
                OnBackInvokedCallback {
                    focusManager.clearFocus(force = true)
                    keyboard?.hide()
                }.also { dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, it) }
            } else null
            onDispose { if (Build.VERSION.SDK_INT >= 33 && callback != null) dispatcher?.unregisterOnBackInvokedCallback(callback) }
        }
        val navInset = with(density) { navigation.toDp() }
        SideEffect {
            dialogImeFraction = fraction
            if (holdTransferPosition) transferNavigationInset = navInset
        }
        val lift = with(density) { (bottom - navigation).coerceAtLeast(0).toDp() }
        LaunchedEffect(lift, holdTransferPosition, transferInputFocused) {
            if (holdTransferPosition) {
                if (!transferInputFocused || lift > transferImeLift) transferImeLift = lift
            }
        }
        DisposableEffect(Unit) { onDispose { dialogImeFraction = 0f; transferImeLift = 0.dp; transferNavigationInset = 0.dp; transferInputFocused = false } }
    }
    private var inputDialogDraft by mutableStateOf("")
    private var shareDialog by mutableStateOf<ShareDialogState?>(null)
    private var sharePeriodIndex by mutableIntStateOf(2)
    private var sharePasswordDraft by mutableStateOf("")
    private var netdirPicker by mutableStateOf<NetdirPickerState?>(null)
    private var pickerEntries by mutableStateOf<List<FileEntry>>(emptyList())
    private var pickerLoading by mutableStateOf(false)
    private var pickerError by mutableStateOf<String?>(null)
    private var pickerRequestSeq = 0
    private val sharePeriodOptions = listOf("永久有效", "1 天", "7 天", "30 天")
    private val sharePeriodValues = listOf(0, 1, 7, 30)

    /** 当前浏览目录；父级由它推导，不额外维护栈 */
    private var currentDir = "/"
    private val items = mutableListOf<FileEntry>()

    private var page = 0
    private var loading by mutableStateOf(false)
    private var endReached by mutableStateOf(false)
    private var preservingListDuringRefresh by mutableStateOf(false)
    private var preservingListDuringNavigation by mutableStateOf(false)
    private var pendingDirectoryPath: String? = null
    private var requestSeq = 0
    private var lastDirectoryRefreshElapsedMs = 0L
    private var lastDirectoryRefreshRequestStartedAtNs = 0L

    private var loadJob: Job? = null
    private var categoryPreloadJob: Job? = null
    private var categoryPreloadKey: List<String>? = null
    /** 文件/分类/搜索列表共用同一页面状态；序列化阻塞 FFI 请求，避免快速切模式时并发打到百度接口。 */
    private val pageRequestMutex = Mutex()
    private var cred: BaiduCredentials? = null

    /** 下载观察协程：订阅 DownloadRepository，把前台服务写入的进度/终态刷到状态行 */
    private var observeJob: Job? = null

    /** 当前 UI 跟踪的下载任务主键（nextTaskId 算出，可能是路径或路径#n）；发起新下载即切到它 */
    private var watchingId: String? = null

    /** 「每次询问」下，已拉起目录选择器、等选完后继续下载的那个文件 */
    private var pendingDownloadEntry: FileEntry? = null

    /** 「每次询问」批量下载：已拉起目录选择器、等选完后继续下载的那批选中项 */
    private var pendingBatchEntries: List<FileEntry>? = null

    /** 上传列表「查看」跳转带进来的目标：首页加载完成后定位到它并清空（只消费一次） */
    private var pendingLocatePath by mutableStateOf<String?>(null)
    private var pendingLocateFsId: Long = 0L
    /** 独立的请求序号，清空 pendingLocatePath 时不取消正在执行的 LazyList 滚动动画。 */
    private var locateRequestVersion by mutableIntStateOf(0)

    /** 非空即处于全盘搜索结果模式：[loadNextPage] 走 searchFilesCore 而非列目录；回退/进入子目录会清空回到浏览 */
    private var searchKey: String? = null

    /**
     * 浏览排序键（name/size/time）与升降序，来自 [AppSettings] 全局偏好（跨目录/重启保留）。
     * 同时作为 `list_files` 的 order/desc 传服务端做整目录排序；展示层仍「文件夹置顶」，组内按此键排。
     */
    private var sortKey by mutableStateOf("name")
    private var sortAsc by mutableStateOf(true)

    /** 排序按钮引用：选完排序后刷新其文字（“排序：名称↑”等） */

    /**
     * 当前分类过滤（百度 category 串，1–7）；`null` = 「全部」模式，走当前目录常规列目录。
     * 非空时走 [CoreBridge.listByCategoryCore]，作用域根 = [currentDir]、`recursion=true`（百度 app分类 tab 语义）。
     * 切目录保留分类态（[openDir] 不清）、进搜索自动退出（[doSearch] 清）；顶栏「分类」按钮与面包屑一同体现。
     */
    private var categoryFilter by mutableStateOf<String?>(null)

    /** 分类按钮引用：选完分类后刷新其文字（“分类：全部”/“分类：图片”等） */

    /**
     * 分类查询会话内缓存：同 (dir, category, page) 命中就不再打网络。
     *
     * 适用场景：分类作域来回切换（图片↔视频↔图片） / 面包屑同目录来回切回原分类。LRU 上限 [MAX_CATEGORY_CACHE]。
     * **失效时机**：
     * 1. 任何走 [reloadCurrentDir] 的回刷路径（下拉刷新 / 删除后 / 重命名后 / 新建后 / 移动后 / 复制后）先 [categoryCache.clear]
     * 2. [applySort] 当选定新排序时先 [categoryCache.clear]（排序不入键 → 旧项已不适用新排序，直接清）
     *
     * 进程重建自然丢（Kotlin 成员变量、不落盘），与“关 App 就自动删了”同语义。
     */
    private val categoryCache = object : java.util.LinkedHashMap<CategoryCacheKey, List<FileEntry>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CategoryCacheKey, List<FileEntry>>?): Boolean =
            size > MAX_CATEGORY_CACHE
    }

    /**
     * 「打开」正在处理的临时缓存任务主键（[PREVIEW_ID_PREFIX] + 远端路径）。
     * 非空表示等它下完就拉系统查看器；任务本身不落盘，退出即无痕。
     */
    private var openingId: String? = null

    /** 进度对话框里的展示名（加密件用原名，不用远端 UUID.bin 名） */
    private var openingLabel: String? = null
    private var openingProgress by mutableStateOf<String?>(null)

    // ---------------------------------------------------------------- 多选批量（网盘内：删除 / 移动 / 复制 / 分享）

    /** 是否处于多选模式：true 时点按条目=切换勾选，底部浮出批量操作栏 */
    private var selectMode = false

    /** 已选条目 fsId（跨翻页/合并稳定；实际路径/名从 [items] 反查） */
    private val selectedIds = LinkedHashSet<Long>()

    /** 批量操作栏（多选模式才可见；按钮偏多，用 HorizontalScrollView 包一层防横向溢出屏外点不到） */
    private var batchBar: View? = null

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        credentialsStore = CredentialsStore(this)
        settingsStore = SettingsStore(this)
        encryptionKeyStore = EncryptionKeyStore(this)
        mappingStore = MappingStore(this)

        // 先读入排序全局偏好（须早于构建排序按钮，保证首屏标签即用户上次选择）
        settingsStore.load().let {
            sortKey = it.netdiskSortKey
            sortAsc = it.netdiskSortAsc
        }

        val pad = dp(12)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // The outer SystemBarInsetsHost already places the page below the status bar.
            // Keep horizontal spacing here; another top inset-sized gap made the breadcrumb
            // look detached from the status bar.
            setPadding(pad, 0, pad, 0)
        }
        val t0 = System.nanoTime()

        breadcrumbView = ComposeView(this).apply {
            setContent {
                PcsMiuixTheme {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        breadcrumbItems.value.forEachIndexed { index, crumb ->
                            if (index > 0) Text("›", Modifier.padding(horizontal = 4.dp))
                            Text(
                                crumb.label,
                                Modifier.padding(horizontal = 4.dp, vertical = 5.dp).then(
                                    if (crumb.targetDir != null) Modifier.clickable { openDir(crumb.targetDir) } else Modifier,
                                ),
                                color = if (crumb.current) androidx.compose.ui.graphics.Color(0xFF202124) else androidx.compose.ui.graphics.Color(0xFF1976D2),
                            )
                        }
                    }
                }
            }
        }
        val statusView = ComposeView(this).apply {
            setContent {
                PcsMiuixTheme {
                    if (statusText.text.isNotBlank()) {
                        Text(statusText.text, Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 6.dp))
                    }
                }
            }
        }

        listContent = ComposeView(this).apply {
            setContent { PcsMiuixTheme { FileList() } }
        }

        root.addView(
            breadcrumbView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(4) },
        )
        root.addView(statusView)
        // 下拉刷新：Google SwipeRefreshLayout 包一层 Compose LazyColumn。
        // 刷新时保留现有行，只显示此处的进度圈；第一页成功后再替换列表。
        swipeRefresh = DirectionalSwipeRefreshLayout(this).apply {
            setColorSchemeColors(0xFF1A73E8.toInt())
            // ComposeView 不一定把 LazyColumn 的竖向滚动状态暴露给 View.canScrollVertically；
            // 显式告诉 SwipeRefreshLayout：列表未回到顶部时由列表消费下拉手势，不启动刷新。
            setOnChildScrollUpCallback { _, _ ->
                val state = lazyListState
                state != null && (state.firstVisibleItemIndex > 0 || state.firstVisibleItemScrollOffset > 0)
            }
            setOnRefreshListener {
                if (cred == null) isRefreshing = false else reloadCurrentDir()
            }
            addView(
                listContent,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        root.addView(
            swipeRefresh,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
        // 批量操作栏：默认隐藏，进多选模式才可见（放在列表之后 = 贴底）
        val bar = buildBatchBar()
        batchBar = bar
        root.addView(
            bar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        val requestedSearch = intent.getStringExtra(BottomNavigation.EXTRA_SEARCH_QUERY).orEmpty()
        setContentView(
            BottomNavigation.wrapContent(
                activity = this,
                content = root,
                selected = 0,
                initialQuery = requestedSearch,
                revealSearchOnEntry = intent.getBooleanExtra(BottomNavigation.EXTRA_REVEAL_SEARCH, false),
                homeOverlay = {
                    HomeQuickActions(
                        listState = lazyListState,
                        onOfflineDownload = {
                            if (ArchiveVisibility.isProtectedSubtree(currentDir, settingsStore.load())) {
                                this@FilesActivity.toast("不能在备份目录内离线下载，请先退到其他目录")
                            } else {
                                quickDialog = "offline"
                            }
                        },
                        onTransfer = { quickDialog = "transfer" },
                        onUpload = { launchUploadPicker() },
                        onCreateDirectory = { promptCreateFolderIn(currentDir) { openDir(it) } },
                        onTransferCenter = { startActivity(Intent(this@FilesActivity, com.baidupcs.rust.transfer.TransferCenterActivity::class.java)) },
                        onScan = { qrScanner.launch(Intent(this@FilesActivity, QrScanActivity::class.java)) },
                        sortKey = sortKey,
                        sortAsc = sortAsc,
                        onSort = { key, ascending -> applySort(key, ascending) },
                        onMenuBackChanged = { quickMenuBack = it },
                    )
                    when (quickDialog) {
                        "offline" -> {
                            val controller = remember(currentDir, scannedContent) { CloudDlController(this@FilesActivity, currentDir, true, scannedContent) { quickDialog = null; scannedContent = "" } }
                            WindowDialog(show = true, title = "离线下载", insideMargin = DpSize(20.dp, 16.dp), outsideMargin = DpSize(16.dp, 72.dp - 60.dp * dialogImeFraction), onDismissRequest = { quickDialog = null; scannedContent = ""; dialogImeFraction = 0f }) {
                                TrackDialogIme()
                                controller.CloudAddPage()
                            }
                        }
                        "transfer" -> {
                            val controller = remember(scannedContent) { ShareTransferController(this@FilesActivity, initialLink = scannedContent, onFocusChange = { transferInputFocused = it }) { closeTransferDialog() } }
                            WindowDialog(show = true, title = "分享转存", modifier = Modifier.offset(y = -transferNavigationInset - transferImeLift), defaultWindowInsetsPadding = false, insideMargin = DpSize(20.dp, 16.dp), outsideMargin = DpSize(16.dp, if (transferImeLift > 0.dp) 12.dp else 72.dp), onDismissRequest = { closeTransferDialog() }) {
                                TrackDialogIme(holdTransferPosition = true)
                                controller.Page()
                            }
                        }
                    }
                    LaunchedEffect(startupMaskVisible) {
                        if (startupMaskVisible) {
                            delay(10_000)
                            startupMaskVisible = false
                        }
                    }
                    AnimatedVisibility(
                        visible = startupMaskVisible,
                        modifier = Modifier.fillMaxSize().zIndex(100f),
                        enter = fadeIn(tween(120)),
                        exit = fadeOut(tween(180)),
                    ) {
                        Box(
                            Modifier.fillMaxSize().background(Color.White).clickable { },
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                Text("BaiduPCS", color = Color(0xFF202124), fontSize = 20.sp)
                                CircularProgressIndicator(size = 30.dp, strokeWidth = 3.dp)
                                Text("正在准备首页", color = Color(0xFF777777), fontSize = 13.sp)
                            }
                        }
                    }
                },
                onSearchSubmit = { query ->
                    if (cred == null) toast("未登录：请先回首页完成登录") else doSearch(query)
                },
            ),
        )

        cred = credentialsStore.load()
        if (cred == null) {
            startupMaskPending = false
            startupMaskVisible = false
            renderBreadcrumb()
            statusText.text = "未登录：请先回首页完成登录后再浏览"
            listFooterVisible = false
            return
        }
        // 记住上次浏览目录（AppSettings.rememberNetdiskPath，本次是该配置的首个消费方）；
        // 带「查看」目标时改开目标所在目录，首页加载完把目标行滚到屏幕中部
        val openDirTarget = intent?.getStringExtra(EXTRA_OPEN_DIR)
        val locate = intent?.getStringExtra(EXTRA_LOCATE_PATH)?.let(::normalizeLocatePath)
        if (requestedSearch.isNotBlank()) {
            currentDir = settingsStore.lastNetdiskPath() ?: "/"
            doSearch(requestedSearch)
        } else if (openDirTarget != null && openDirTarget.startsWith("/")) {
            // 转存完成：直接打开目标目录看整批成品，不定位单个文件
            openDir(openDirTarget)
        } else if (locate != null && !locate.startsWith("/")) {
            statusText.text = "查看目标无效：$locate"
            openDir(settingsStore.lastNetdiskPath() ?: "/")
        } else if (locate != null) {
            pendingLocatePath = locate
            pendingLocateFsId = intent?.getLongExtra(EXTRA_LOCATE_FS_ID, 0L) ?: 0L
            locateRequestVersion++
            // 首页往往装不下目标（目录项数 > 一页），交给 tryLocatePending 自动续页找
            openDir(parentOf(locate), keepLocate = true)
        } else {
            val initialDir = settingsStore.lastNetdiskPath() ?: "/"
            if (!restoreRecentDirectory(initialDir)) openDir(initialDir)
            else {
                startupMaskPending = false
                startupMaskVisible = false
            }
        }

        // 从磁盘恢复历史下载记录（冷启动 RUNNING/COPYING 降级 INTERRUPTED/FAILED；幂等，仅首次生效）
        DownloadRepository.hydrate(this)

        // 从磁盘恢复历史上传记录（冷启动 QUEUED/STAGING/UPLOADING 降级 INTERRUPTED；幂等，仅首次生效）
        UploadRepository.hydrate(this)

        // 订阅下载状态：下载已在前台服务执行，本页只渲染进度/终态（离开页面/后台由通知栏接力）
        observeDownloads()

        // 清掉上一次会话遗留的「打开」任务残留记录（本页被销毁时来不及收尾的终态项；不落盘，只是内存残留）
        purgeStalePreviewTasks()

        // 首帧耗时锚点：这条在"打开浏览页有点卡"时能直接看出是不是又在主线程读盘/解密码
        Logger.d(TAG, "首帧：onCreate 主线程 ${(System.nanoTime() - t0) / 1_000_000}ms")

        // 首次进浏览页引导选一次下载目录（只弹一次，之后可在系统设置改 / 开「每次询问」）
        if (!settingsStore.load().downloadDirPrompted) {
            settingsStore.update { it.copy(downloadDirPrompted = true) }
            showPickDownloadDirHint(onConfirm = { launchDirPicker(REQ_ONBOARD_DIR) })
        }
    }

    override fun onPause() {
        super.onPause()
        // 只有真拿到凭证才记录，避免未登录状态把 "/" 覆盖上去
        cred?.let { account ->
            settingsStore.saveNetdiskPath(currentDir)
            if (searchKey == null) FilesPageMemoryCache.updateScroll(
                accountKey = account.bduss,
                directory = currentDir,
                sortKey = sortKey,
                sortAsc = sortAsc,
                category = categoryFilter,
                firstVisiblePosition = lazyListState?.firstVisibleItemIndex ?: 0,
                firstVisibleScrollOffset = lazyListState?.firstVisibleItemScrollOffset ?: 0,
            )
        }
    }

    /** Share Manager navigation reuses this Activity so the directory cache and list state stay warm. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val locate = intent.getStringExtra(EXTRA_LOCATE_PATH)?.let(::normalizeLocatePath) ?: return
        if (!locate.startsWith("/")) return
        pendingLocatePath = locate
        pendingLocateFsId = intent.getLongExtra(EXTRA_LOCATE_FS_ID, 0L)
        locateRequestVersion++
        // Share destinations are not constrained by the previously selected category tab.
        categoryFilter = null
        statusText.text = ""
        openDir(parentOf(locate), keepLocate = true)
    }

    /**
     * 回到文件页时做一次**惰性**缓存淘汰（不跑后台任务、不装监控）。
     *
     * 挑这个时机是因为：用户刚看完预览回来，缓存里正好留着刚才那份；而过期/超量/视频条目的清理
     * 放在这里最自然，也不会在浏览目录时反复扫盘。淘汰规则见 [PreviewCache.evict]。
     */
    override fun onResume() {
        super.onResume()
        if (::listContent.isInitialized && cred != null && !loading && searchKey == null && !selectMode) {
            val invalidated = FilesPageMemoryCache.invalidatedAfter(lastDirectoryRefreshRequestStartedAtNs)
            val expired = lastDirectoryRefreshElapsedMs > 0L &&
                SystemClock.elapsedRealtime() - lastDirectoryRefreshElapsedMs >= FilesPageMemoryCache.REFRESH_INTERVAL_MS
            val updatedSnapshot = cred?.let {
                FilesPageMemoryCache.find(it.bduss, currentDir, sortKey, sortAsc, categoryFilter)
            }
            when {
                invalidated -> reloadCurrentDir()
                updatedSnapshot != null && updatedSnapshot.fetchedAtElapsedMs > lastDirectoryRefreshElapsedMs -> {
                    applySnapshot(updatedSnapshot)
                }
                expired -> reloadCurrentDir()
            }
        }
        // 淘汰过期/超额缓存：纯扫盘+删目录，不参与渲染，别放在主线程挡首帧
        pageScope.launch(Dispatchers.IO) { PreviewCache.evict(this@FilesActivity) }
    }

    /** Restore the last regular directory listing across tab Activity recreation while it is still fresh. */
    private fun restoreRecentDirectory(directory: String): Boolean {
        val account = cred ?: return false
        val cached = FilesPageMemoryCache.find(account.bduss, directory, sortKey, sortAsc, categoryFilter) ?: return false
        applySnapshot(cached)
        preloadCategories(directory)
        return true
    }

    private fun preloadCategories(directory: String) {
        val account = cred ?: return
        val key = listOf(account.bduss, directory, sortKey, sortAsc.toString())
        if (categoryPreloadKey == key && categoryPreloadJob?.isActive == true) return
        categoryPreloadJob?.cancel()
        categoryPreloadKey = key
        val order = sortKey
        val ascending = sortAsc
        categoryPreloadJob = pageScope.launch {
            CategoryPreloader.preload(applicationContext, account, directory, order, ascending, refresh = false)
        }
    }

    private fun applySnapshot(cached: FilesPageMemoryCache.Snapshot) {
        currentDir = cached.directory
        categoryFilter = cached.category
        items.clear()
        items.addAll(cached.items)
        page = cached.page
        endReached = cached.endReached
        lastDirectoryRefreshElapsedMs = cached.fetchedAtElapsedMs
        lastDirectoryRefreshRequestStartedAtNs = cached.refreshRequestStartedAtNs
        renderBreadcrumb()
        refreshFileList()
        renderStatus()
        // A recreated root/home page starts at the beginning of the listing. Keep the saved
        // position for subdirectories, where it helps return to a long directory in context.
        pendingScrollRestore = if (cached.directory == "/") {
            0 to 0
        } else {
            cached.firstVisiblePosition to cached.firstVisibleScrollOffset
        }
    }

    /** 搜索态下先退出搜索回到之前浏览的目录；否则非根目录逐级上跳（消费这次返回），根目录返回 false 交基类 finish */
    override fun onSystemBack(): Boolean {
        quickMenuBack?.let { it(); return true }
        if (selectMode) {
            exitSelectMode()
            return true
        }
        if (searchKey != null) {
            openDir(currentDir) // openDir 会清空 searchKey 并重拉当前浏览目录
            return true
        }
        if (intent.getBooleanExtra(EXTRA_RETURN_TO_SHARE_MANAGER, false)) {
            finish()
            overridePendingTransition(0, 0)
            return true
        }
        if (currentDir == "/") {
            // The pre-rendered My tab is retained below Files; the netdisk root still exits
            // the task instead of exposing that warm page as an unintended back destination.
            finishAffinity()
            return true
        }
        openDir(parentOf(currentDir))
        return true
    }

    /** 进入目录从第 1 页重拉；切换时先保留当前页，拿到新目录首批结果后整体替换。
     * [keepLocate] 为假时顺带作废未完成的「查看」定位。
     *
     * **不**清 [categoryFilter]：切目录即把分类作域根换到新目录（百度 app 语义——进入子目录后仍按当前分类过滤）；
     * **会**清 [searchKey]：进任何目录都退出全盘搜索态（搜索结果不局限于 [currentDir]，与“目录导航”语义相左）。
     */
    @SuppressLint("SetTextI18n")
    private fun openDir(
        dir: String,
        keepLocate: Boolean = false,
        preserveUntilFirstPage: Boolean = false,
    ) {
        cred?.let { account ->
            if (searchKey == null) FilesPageMemoryCache.updateScroll(
                account.bduss,
                currentDir,
                sortKey,
                sortAsc,
                categoryFilter,
                lazyListState?.firstVisibleItemIndex ?: 0,
                lazyListState?.firstVisibleItemScrollOffset ?: 0,
            )
        }
        val cachedTarget = if (preserveUntilFirstPage) null else cred?.let { account ->
            FilesPageMemoryCache.find(account.bduss, dir, sortKey, sortAsc, categoryFilter)
        }
        if (!keepLocate) {
            pendingLocatePath = null
            pendingLocateFsId = 0L
            locateRequestVersion++
        }
        loadJob?.cancel()
        searchKey = null // 进入任何目录即退出全盘搜索模式，回到常规浏览
        // 切目录即退出多选（跨目录勾选无意义，fsId 会指到别处的旧项）
        selectMode = false
        selectedIds.clear()
        batchBar?.visibility = View.GONE
        requestSeq++
        // 切目录不打断下载：执行已搬进前台服务，回本页或通知栏都能看到进度（见 download/DownloadService）
        val keepCurrentPage = items.isNotEmpty() && (preserveUntilFirstPage || dir != currentDir || keepLocate)
        preservingListDuringNavigation = keepCurrentPage && !preserveUntilFirstPage && (dir != currentDir || keepLocate)
        preservingListDuringRefresh = keepCurrentPage && preserveUntilFirstPage
        pendingDirectoryPath = dir.takeIf { preservingListDuringNavigation }
        if (!preservingListDuringNavigation) currentDir = dir
        if (!keepCurrentPage) {
            items.clear()
            refreshFileList()
            pendingScrollRestore = 0 to 0
        } else {
            if (preservingListDuringRefresh) swipeRefresh.isRefreshing = true
        }
        page = 0
        endReached = false
        loading = false
        if (!preservingListDuringNavigation) renderBreadcrumb()
        if (!keepCurrentPage) statusText.text = "加载中…"
        listFooterVisible = true
        if (cachedTarget != null && searchKey == null) {
            pendingDirectoryPath = null
            preservingListDuringNavigation = false
            preservingListDuringRefresh = false
            loading = false
            applySnapshot(cachedTarget)
            // A cached page is already ready: don't leave the cold-start mask over it, and don't
            // restore its old scroll position over an explicit share-item locator.
            startupMaskPending = false
            startupMaskVisible = false
            if (keepLocate && pendingLocatePath != null) {
                pendingScrollRestore = null
            }
            return
        }
        loadNextPage()
    }

    private fun reloadCurrentDir() {
        if (cred == null) {
            toast("未登录")
            return
        }
        // 用户显式回刷（下拉刷新 / 写操作后的自动回刷都走这里） → 分类作域缓存失效，
        // 下一回拉分类将真请求网络。面包屑切目录 (openDir) 不走此路径 → 缓存自然保留。
        categoryPreloadJob?.cancel()
        categoryCache.clear()
        FilesPageMemoryCache.invalidate()
        openDir(currentDir, preserveUntilFirstPage = searchKey == null)
    }

    private fun closeTransferDialog() {
        quickDialog = null
        scannedContent = ""
        dialogImeFraction = 0f
        if (cred != null && FilesPageMemoryCache.invalidatedAfter(lastDirectoryRefreshRequestStartedAtNs)) {
            reloadCurrentDir()
        }
    }

    /**
     * 顶部面包屑（取代旧的 pathText 单行文本 + 「回根目录」按钮）：
     * 顶层固定「我的网盘」（即根 `/`，兼作回根入口），其后按 [currentDir] 逐段可点跳转，
     * 末段为当前目录（加粗、不可点）。未登录退化为纯标题「网盘文件」；
     * 搜索态显示「我的网盘 › 全盘搜索：关键词」，点「我的网盘」即退出搜索回根目录。
     */
    @SuppressLint("SetTextI18n")
    private fun renderBreadcrumb() {
        val crumbs = mutableListOf<Crumb>()
        when {
            cred == null -> crumbs += Crumb("网盘文件", null, current = true)
            searchKey != null -> {
                crumbs += Crumb("我的网盘", "/", current = false)
                crumbs += Crumb("全盘搜索：$searchKey", null, current = true)
            }
            else -> {
                val segs = currentDir.trim('/').split('/').filter { it.isNotEmpty() }
                // 根目录时「我的网盘」就是当前段（不可点）；否则可点回根
                crumbs += Crumb("我的网盘", if (segs.isEmpty()) null else "/", current = segs.isEmpty())
                var prefix = ""
                segs.forEachIndexed { i, seg ->
                    prefix = "$prefix/$seg"
                    val current = i == segs.lastIndex
                    crumbs += Crumb(seg, if (current) null else prefix, current = current)
                }
            }
        }
        breadcrumbItems.value = crumbs
    }

    private fun selectCategory(index: Int) {
        val picked = CATEGORIES[index].second
        if (picked == categoryFilter && searchKey == null) return
        categoryFilter = picked
        val cached = cred?.let { FilesPageMemoryCache.find(it.bduss, currentDir, sortKey, sortAsc, picked) }
        if (cached != null && searchKey == null) {
            loadJob?.cancel()
            requestSeq++
            loading = false
            applySnapshot(cached)
        } else if (picked == null) openDir(currentDir) else reloadCategory()
    }

    /**
     * 重拉当前分类作域首页（不切 [currentDir]、不改 [categoryFilter]）。
     * 与 [openDir] 同构地重置分页/多选/搜索态，主要给选分类与选排序的后续刷新用。
     */
    @SuppressLint("SetTextI18n")
    private fun reloadCategory() {
        loadJob?.cancel()
        pendingLocatePath = null
        locateRequestVersion++
        searchKey = null
        selectMode = false
        selectedIds.clear()
        batchBar?.visibility = View.GONE
        requestSeq++
        items.clear()
        refreshFileList()
        pendingScrollRestore = 0 to 0
        page = 0
        endReached = false
        loading = false
        renderBreadcrumb()
        statusText.text = "加载中…"
        listFooterVisible = true
        loadNextPage()
    }

    /**
     * 排序选择：名称/大小/时间 × 升/降共 6 项。
     * 选定即写回 [AppSettings] 全局偏好，并重拉当前目录首页以应用新序。
     */
    private fun applySort(key: String, asc: Boolean) {
        if (key == sortKey && asc == sortAsc) return
        sortKey = key
        sortAsc = asc
        settingsStore.update { it.copy(netdiskSortKey = key, netdiskSortAsc = asc) }
        categoryCache.clear()
        if (categoryFilter != null) reloadCategory() else openDir(currentDir)
    }

    /**
     * 进入全盘搜索结果模式：重置分页/列表（与 [openDir] 同构）但**不改** [currentDir]，以便回退能回到之前浏览的目录；
     * 接下去 [loadNextPage] 因 [searchKey] 非空而走 [CoreBridge.searchFilesCore]（递归全盘），分页/去重/渲染完全复用现有基建。
     *
     * 进搜索即退出分类态（[categoryFilter] 置 null），与百度 app 行为对齐：搜索是全量跨目录跳分类的，
     * 不保留“当前作域只看图片”这层过滤；退出搜索后回到的仍是之前的 [currentDir]（已变“全部”模式）。
     */
    @SuppressLint("SetTextI18n")
    private fun doSearch(key: String) {
        if (cred == null) return
        loadJob?.cancel()
        requestSeq++
        pendingLocatePath = null
        locateRequestVersion++
        searchKey = key
        categoryFilter = null
        items.clear()
        refreshFileList()
        pendingScrollRestore = 0 to 0
        page = 0
        endReached = false
        loading = false
        renderBreadcrumb()
        statusText.text = "搜索中…"
        listFooterVisible = true
        loadNextPage()
    }

    /** 加载下一页；同一时刻只允许一个请求，且过期响应直接丢弃。数据源三分支：搜索 / 分类作域 / 当前目录 */
    @SuppressLint("SetTextI18n")
    private fun loadNextPage() {
        val c = cred ?: return
        if (loading || endReached) return
        val dir = pendingDirectoryPath ?: currentDir
        val key = searchKey
        val category = categoryFilter
        val pageSize = if (key != null) SEARCH_NUM else PAGE_SIZE
        val seq = requestSeq
        val cacheRequestStartedAtNs = SystemClock.elapsedRealtimeNanos()
        val nextPage = page + 1
        loading = true
        listFooterVisible = true
        loadJob = pageScope.launch {
            try {
                val list = pageRequestMutex.withLock {
                    // 在锁内再次检查序号：切换期间排队的旧请求不应再发往百度接口。
                    if (seq != requestSeq) return@launch
                    // CoreBridge list/search calls are synchronous FFI/network operations. Keep
                    // them off pageScope's main dispatcher so directory transitions stay touchable.
                    val categoryKey = category?.let { CategoryCacheKey(dir, it, nextPage) }
                    val cachedCategoryPage = categoryKey?.let(categoryCache::get)
                    if (cachedCategoryPage != null) {
                        cachedCategoryPage
                    } else {
                        withContext(Dispatchers.IO) {
                            when {
                                key != null -> CoreBridge.searchFilesCore(c, key, nextPage, pageSize, 1)
                                category != null -> CoreBridge.listByCategoryCore(
                                    c, category, dir, nextPage, PAGE_SIZE, sortKey, !sortAsc,
                                )
                                else -> CoreBridge.listFilesCore(c, dir, nextPage, pageSize, sortKey, !sortAsc)
                            }
                        }.also { result ->
                            if (categoryKey != null) categoryCache[categoryKey] = result
                        }
                    }
                }
                if (seq != requestSeq) return@launch // 用户已切换目录，本次结果作废
                val directoryBeingOpened = pendingDirectoryPath
                val applyPage = {
                    if (nextPage == 1 && directoryBeingOpened != null) {
                        currentDir = directoryBeingOpened
                        pendingDirectoryPath = null
                        pendingScrollRestore = 0 to 0
                        renderBreadcrumb()
                    }
                    if (nextPage == 1 && (preservingListDuringRefresh || directoryBeingOpened != null)) {
                        // Replace only after the new first page is ready; never flash an empty list.
                        items.clear()
                    }
                    page = nextPage
                    mergePage(list)
                    endReached = list.size < pageSize
                    if (nextPage == 1) {
                        lastDirectoryRefreshElapsedMs = SystemClock.elapsedRealtime()
                        lastDirectoryRefreshRequestStartedAtNs = cacheRequestStartedAtNs
                    }
                    if (searchKey == null) {
                        FilesPageMemoryCache.save(
                            FilesPageMemoryCache.Snapshot(
                                accountKey = c.bduss,
                                directory = currentDir,
                                sortKey = sortKey,
                                sortAsc = sortAsc,
                                category = categoryFilter,
                                items = items.toList(),
                                page = page,
                                endReached = endReached,
                                fetchedAtElapsedMs = lastDirectoryRefreshElapsedMs,
                                refreshRequestStartedAtNs = lastDirectoryRefreshRequestStartedAtNs,
                                firstVisiblePosition = lazyListState?.firstVisibleItemIndex ?: 0,
                                firstVisibleScrollOffset = lazyListState?.firstVisibleItemScrollOffset ?: 0,
                            ),
                        )
                    }
                    renderStatus()
                }
                if (nextPage == 1 && directoryBeingOpened != null) {
                    val transition = pageFadeTransition
                    if (transition == null) applyPage() else transition.swap(applyPage)
                } else {
                    applyPage()
                }
                if (nextPage == 1 && key == null) preloadCategories(dir)
            } catch (e: Exception) {
                if (seq != requestSeq) return@launch
                pendingDirectoryPath = null
                if (nextPage == 1 && !preservingListDuringRefresh && !preservingListDuringNavigation) {
                    items.clear()
                    refreshFileList()
                }
                endReached = true
                listFooterVisible = false
                Logger.e(TAG, "加载目录失败", e)
                statusText.text = if (preservingListDuringNavigation) {
                    "打开目录失败：${e.message?.take(180)}"
                } else {
                    "加载失败：${e.message?.take(180)}"
                }
            } finally {
                if (seq == requestSeq) {
                    loading = false
                    if (startupMaskPending && nextPage == 1) {
                        startupMaskPending = false
                        startupMaskVisible = false
                    }
                    preservingListDuringRefresh = false
                    preservingListDuringNavigation = false
                    swipeRefresh.isRefreshing = false
                }
            }
        }
    }

    /** 合并新一页：先过备份目录显隐规则，再按 fsId 去重（翻页期间网盘内容变化可能重复），最后整体重排 */
    private fun mergePage(incoming: List<FileEntry>) {
        // 备份目录显隐（§模块 B，见 [ArchiveVisibility]）：根列表隐掉目录本身，全盘搜索模式下
        // 连目录内部条目也剔掉（路径前缀）；仅展示层过滤，不影响按路径读写。
        val visible = ArchiveVisibility.filterForDisplay(incoming, settingsStore.load())
        val seen = items.mapTo(HashSet()) { it.fsId }
        visible.forEach { if (seen.add(it.fsId)) items.add(it) }
        // 展示层恒「文件夹置顶」；组内按当前排序键（名称/大小/时间）升降排。服务端已整目录排序，
        // 拉回的每页即全局正确序的切片，故对已加载项按同键重排与全局序一致。
        val byKey: Comparator<FileEntry> = when (sortKey) {
            AppSettings.SORT_SIZE -> compareBy { it.size }
            AppSettings.SORT_TIME -> compareBy { it.serverMtime }
            else -> compareBy { it.filename.lowercase(Locale.getDefault()) }
        }
        val oriented = if (sortAsc) byKey else byKey.reversed()
        items.sortWith(compareByDescending<FileEntry> { it.isDir }.then(oriented))
        refreshFileList()
    }

    @SuppressLint("SetTextI18n")
    private fun renderStatus() {
        statusText.text = searchKey?.let { "搜索「$it」结果" }.orEmpty()
    }

    /**
     * 上传/转存「查看」跳转的定位（消费一次）：目标可能不在已加载页里（目录项数超一页，或被百度改名/删除）。
     * 命中就把该行滚到可视区顶部；未命中且未到末尾则自动续页接着找，
     * 状态行显示进度——超长列表也够得着。用户中途切目录会经 [openDir] 清空 [pendingLocatePath] 取消本次定位。
     * Compose 状态切换后使用 LazyListState 异步定位，避免依赖原生 ListView 布局时序。
     */
    @SuppressLint("SetTextI18n")
    private suspend fun tryLocatePending() {
        val target = pendingLocatePath ?: return
        val name = target.substringAfterLast('/')
        val targetFsId = pendingLocateFsId
        val index = items.indexOfFirst {
            if (targetFsId > 0) it.fsId == targetFsId else normalizeLocatePath(it.path) == target
        }
        if (index >= 0) {
            pendingLocatePath = null
            pendingLocateFsId = 0L
            statusText.text = "已定位：$name"
            val state = lazyListState ?: return
            state.animateScrollToItem(index)
            withFrameNanos { }
            val rowHeight = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.size ?: return
            val centerOffset = -((state.layoutInfo.viewportSize.height - rowHeight).coerceAtLeast(0) / 2)
            state.scrollToItem(index, centerOffset)
            return
        }
        if (!endReached) {
            statusText.text = "定位中：已加载 ${items.size} 项，继续翻页找「$name」…"
            loadNextPage()
        } else {
            pendingLocatePath = null
            pendingLocateFsId = 0L
            statusText.text = "已在 $currentDir 翻到末尾仍未找到「$name」（可能在其它目录或已被改名/删除）"
        }
    }

    private fun normalizeLocatePath(path: String): String =
        path.trim().trimEnd('/').ifEmpty { "/" }

    /**
     * 点按条目：目录进目录；文件 = **「打开」**（对齐原生百度网盘 App 的手感）。
     *
     * 「打开」不再要求用户先「下载到本机」：没缓存就先下到 `cacheDir/preview/`，下完立刻用系统查看器显示
     * （见 [openInSystemViewer]）；已有缓存则直接秒开。取代了旧的「点文件取网盘直链」
     * （直链带 time/rand 临时签名、易过期，且非本机使用场景，已移除），也取代了早期自绘的页内查看器（已删除）。
     */
    private fun onItemClick(entry: FileEntry) {
        if (entry.isDir) {
            openDir(entry.path)
            return
        }
        openInSystemViewer(entry)
    }

    // ---------------------------------------------------------------- 打开（缓存即开）

    /**
     * 展示用名：加密文件（远端是 `.bin`）能查到本机映射时用**原名**，否则用远端名。
     * 只用于文案/标题——引擎落盘目标仍用远端名，因为收尾解密是「读到 `<原名>` 副本」的，两者同名会互相覆盖。
     */
    private fun displayNameOf(entry: FileEntry): String =
        if (isEncryptedFile(entry)) {
            mappingStore.find(entry.filename)?.originalName ?: entry.filename
        } else {
            entry.filename
        }

    /** 是否为「本项目加密上传 + 已拿到上传方加密名」的文件（只看名称启发式，不看文件内容） */
    private fun isEncryptedFile(entry: FileEntry): Boolean =
        !entry.isDir && EncryptionNaming.isEncryptedFileName(entry.filename)

    /**
     * **「打开」主流程**（纯 Kotlin + FileProvider，全程不碰 FFI）：
     *
     * 1. IO 线程上问 [PreviewCache] 要本地文件：命中（尺寸也对得上）→ 直接拉系统查看器，零网络、秒开；
     * 2. 未命中 → 清掉该子目录旧残料 + 顺手做 LRU/过期淘汰，拿到引擎要写的目标路径；
     * 3. 交给前台服务按 [DownloadRequest.previewCache] 快照下载（复用分片引擎、进度通知、下载后自动解密），
     *    本页弹「缓存中」对话框显示百分比、可取消；
     * 4. 服务置成功 → 拿 [DownloadItem.finalPath] 拉系统查看器，并把内存里的临时任务 `purgeNow`
     *    （缓存文件本身留着，下次点同一文件直接命中）。
     *
     * 失败兜底：只报错不自行解码（页内查看器已删除）——系统里没有能处理该类型的 App 时，提示用户去装一个。
     */
    @SuppressLint("SetTextI18n")
    private fun openInSystemViewer(entry: FileEntry) {
        if (cred == null) {
            toast("未登录：请先回首页完成登录")
            return
        }
        if (openingId != null) {
            toast("上一个文件还在缓存中，请稍候")
            return
        }
        val displayName = displayNameOf(entry)
        // 加密文件一律不给在线预览：远端是 AES-GCM 密文（.bin），要整份下载 + 校验 tag 才能解，
        // 「在线播放」根本无从谈起；缓存后解密再给查看器，等于把明文长期留在缓存里。
        // 统一指路「下载到本机」——下载收尾会自动解密还原原名（见 DownloadService 的加密还原段）。
        if (isEncryptedFile(entry)) {
            statusText.text = "加密文件不支持预览：$displayName"
            toastLong(
                "「$displayName」是加密文件，不支持在线预览。\n" +
                    "请长按 →「下载到本机」，下载完成后会自动解密还原成原文件。",
            )
            return
        }
        // 只放行「能直接看」的类型。zip/apk/bin/无扩展名这些丢给系统查看器，得到的只会是
        // 「没有能打开它的应用」——那是"手机缺 App"，会误导用户去装东西；这里改成直说"这个类型不支持预览"。
        if (!PreviewSupport.isPreviewable(displayName)) {
            statusText.text = "不可预览：$displayName"
            toastLong(PreviewSupport.unsupportedMessage(displayName))
            return
        }
        val kind = PreviewSupport.kindOf(displayName)
        statusText.text = if (kind == PreviewSupport.Kind.VIDEO) {
            "正在准备在线播放：$displayName…"
        } else {
            "正在检查查看缓存：$displayName…"
        }
        pageScope.launch {
            // 视频既不查缓存也不留缓存（视频一律走转码流在线播放）：
            // 「每次预览都重新取」比「省一次下载」更重要——视频体积大、留在缓存里最容易吃满限额。
            if (kind != PreviewSupport.Kind.VIDEO) {
                val cached = withContext(Dispatchers.IO) {
                    PreviewCache.lookup(this@FilesActivity, entry.path, entry.size)
                }
                if (isFinishing || isDestroyed) return@launch
                if (cached != null) {
                    statusText.text = "命中查看缓存，直接打开：${cached.name}"
                    launchViewer(cached)
                    return@launch
                }
            }
            // 视频：在线播放，什么都不落盘
            if (PreviewSupport.canStream(displayName)) {
                statusText.text = "在线播放：$displayName"
                val collectionPath = parentOf(entry.path)
                val queue = items.filter { sibling ->
                    !sibling.isDir &&
                        parentOf(sibling.path) == collectionPath &&
                        PreviewSupport.canStream(displayNameOf(sibling))
                }
                startActivity(
                    StreamVideoActivity.intent(
                        this@FilesActivity,
                        entry.path,
                        displayName,
                        entry.size,
                        collectionPath,
                        queue,
                        page + 1,
                        searchKey == null && categoryFilter == null && !endReached,
                        sortKey,
                        !sortAsc,
                    ),
                )
                return@launch
            }
            val prepared = withContext(Dispatchers.IO) {
                PreviewCache.prepare(this@FilesActivity, entry.path, entry.filename, entry.size)
            }
            if (isFinishing || isDestroyed) return@launch
            if (prepared == null) {
                statusText.text = "打开失败：查看缓存目录不可用（存储空间不足或权限异常）"
                toastLong("无法准备缓存目录，打开已取消")
                return@launch
            }
            if (prepared.hit) {
                statusText.text = "命中查看缓存，直接打开：${prepared.file.name}"
                launchViewer(prepared.file)
            } else {
                confirmLargeBeforeOpen(entry, prepared.file)
            }
        }
    }

    /**
     * 未命中缓存且文件较大时先确认一次（见 [OPEN_CONFIRM_BYTES]）：整份缓存要占等量空间，
     * 不能让「点一下 3.3GB 视频」静默把缓存目录塞满。小文件直接放行，不打扰。
     */
    @SuppressLint("SetTextI18n")
    private fun confirmLargeBeforeOpen(entry: FileEntry, target: File) {
        if (entry.size <= OPEN_CONFIRM_BYTES) {
            startPreviewDownload(entry, target)
            return
        }
        confirmDialog = ConfirmDialogState(
            title = "文件较大，确定要打开？",
            message = "「${displayNameOf(entry)}」有 ${humanSize(entry.size)}。\n\n「打开」需要先把整份文件缓存到 App 缓存目录（cacheDir/preview）再用系统查看器显示，期间会占用约等量空间（超过 300MB 时会自动淘汰旧缓存）。\n\n想长期保留这个文件，请改用长按菜单的「下载到本机」。",
            confirmLabel = "仍然打开",
            onConfirm = { startPreviewDownload(entry, target) },
            onCancel = { statusText.text = "已取消打开：${displayNameOf(entry)}" },
        )
    }

    /**
     * 入队一次「打开」临时缓存任务：目标就是 [target]（`cacheDir/preview/…`），无 SAF 中转、无直写、无续传。
     *
     * 同一远端路径若已有正式下载在飞，就不再并开一路（同一个文件两路下载既浪费带宽又会抢同一份成品）。
     */
    @SuppressLint("SetTextI18n")
    private fun startPreviewDownload(entry: FileEntry, target: File) {
        val c = cred ?: return
        if (DownloadRepository.hasActiveFor(entry.path)) {
            statusText.text = "「${displayNameOf(entry)}」已在下载中，请等它下完再打开"
            toast("该文件正在下载，稍后再点开")
            return
        }
        val id = PREVIEW_ID_PREFIX + entry.path
        openingId = id
        ensureNotificationPermission()
        showOpeningDialog(displayNameOf(entry))
        statusText.text = "缓存中以便打开：${displayNameOf(entry)}（${humanSize(entry.size)}）"
        DownloadRepository.submit(
            this,
            DownloadRequest(
                id = id,
                cred = c,
                remotePath = entry.path,
                filename = entry.filename,
                localPath = target.absolutePath,
                totalSize = entry.size,
                fsId = entry.fsId,
                // 缓存任务永远走「私有目录落盘」这一条：不直写、不拷 SAF、不续传（残料由 PreviewCache 自行清理）
                viaDirectWrite = false,
                treeUri = null,
                resumeEnabled = false,
                resumeId = "",
                walDir = "",
                overwrite = false,
                previewCache = true,
            ),
        )
    }

    /** 缓存进度对话框：显示百分比/速度，「取消」= 中止这次缓存（不留记录、工件由服务即时删） */
    private fun showOpeningDialog(filename: String) {
        dismissOpeningDialog()
        openingLabel = filename
        openingProgress = filename
    }

    private fun updateOpeningDialog(item: DownloadItem) {
        if (openingProgress == null) return
        // 用展示名而不是 item.request.filename：加密件的远端名是 UUID.bin，用户认的是原名
        openingProgress = "${openingLabel ?: item.request.filename}\n${item.percent}% · ${humanSize(item.downloaded)}/${humanSize(item.total)}" +
            " · ${humanSize(item.speedBps)}/s\n（缓存后再次点开可直接命中，无需重复下载）"
    }

    private fun dismissOpeningDialog() {
        openingProgress = null
        openingLabel = null
    }

    private fun cancelOpening() {
        val id = openingId
        val filename = openingLabel.orEmpty()
        openingId = null
        dismissOpeningDialog()
        id?.let { DownloadRepository.cancel(it) }
        if (filename.isNotEmpty()) statusText.text = "已取消打开：$filename"
    }

    /**
     * 用系统查看器打开本机文件（[SystemViewer] 走 FileProvider 发临时 `content://`）。
     *
     * 系统里没有任何 App 能处理该类型（或 URI 授权被拒）时**只报错不兜底**：页内查看器已按需求整体移除
     * （见 §5J），本 App 不再自带任何解码/渲染能力，看文件一律交给系统。
     */
    private fun launchViewer(file: File) {
        dismissOpeningDialog()
        if (SystemViewer.open(this, file, file.name)) return
        val ext = file.name.substringAfterLast('.', "").lowercase(Locale.US)
        val type = if (ext.isEmpty()) "该类型" else ".$ext 类型"
        toastLong("系统里没有能打开${type}文件的应用：装一个对应查看器后再试")
        statusText.text = "文件已缓存到本机，但系统没有可打开${type}的应用：${file.name}"
    }

    /**
     * 单个**文件**的下载入口（长按菜单的「下载到本机」落在文件行时走这里）。先决定「存到哪」，再交给 [startDownload]。
     *
     * 为什么不判 isDir：目录走另一条 [onFolderDownload]（递归枚举 + 逐项入队 + 聚合卡片），分流点在
     * [showEntryActions] 的 `else -> if (entry.isDir)`。这里再判一次就是死代码——旧版那句
     * “文件夹暂不支持下载”在文件夹下载做完之后已经永远走不到（唯一调用点先判了 isDir）。
     *
     * 两种落盘方式（均不申请敏感权限，除非用户主动开「官方方式」）：
     * - 「每次询问」开：先拉 SAF 目录选择器，选完在 [onActivityResult] 里续跑下载；
     * - 否则用设置里固定选的目录（可为空）。
     */
    @SuppressLint("SetTextI18n")
    private fun onFileLongPress(entry: FileEntry) {
        if (cred == null) return
        if (DownloadRepository.hasActiveFor(entry.path)) {
            toast("该文件下载中，请稍候")
            return
        }
        val s = settingsStore.load()
        if (s.askEachTime) {
            // 每次询问：先拉起目录选择器，选完在 onActivityResult 里续跑下载
            pendingDownloadEntry = entry
            statusText.text = "请选择「${entry.filename}」的保存目录…"
            showPickDownloadDirHint(
                onConfirm = { launchDirPicker(REQ_PICK_DOWNLOAD_DIR) },
                onCancel = {
                    pendingDownloadEntry = null
                    statusText.text = "已取消，未选择保存目录"
                },
            )
            return
        }
        startDownload(entry, s.downloadTreeUri)
    }
    
    /**
     * 长按任意条目弹操作菜单：文件「打开 / 下载到本机 / 分享 / 重命名 / 移动 / 复制 / 删除」，
     * 目录「打开 / 下载到本机 / 分享 / 重命名 / 移动 / 复制 / 删除」（目录的「下载到本机」= 递归下载整个文件夹）。
     *
     * 文件的「打开」= 缓存即开（见 [openInSystemViewer]）：没缓存就先下到 `cacheDir/preview/`，再用**系统查看器**显示；
     * 图片/PDF/文本/音视频全部交给系统（本 App 不再自带页内查看器，见 §5J）。
     * 删除统一走 [confirmDelete] 二次确认；点按（非长按）的「打开」走同一条链路。
     */
    private fun showEntryActions(entry: FileEntry) {
        if (cred == null) {
            toast("未登录：请先回首页完成登录")
            return
        }
        // 基础 8 项（多选/打开/下载到本机/分享/重命名/移动到…/复制到…/删除）
        val base = listOf("多选", "打开", "下载到本机", "分享", "重命名", "移动到…", "复制到…", "删除")
        // 分类态下，深层子目录里的文件与当前 [currentDir] 不同层 → 额外提供「跳到所在目录」方便回具上下文；
        // 同层文件（parentOf == currentDir）无需额外项，避免菜单无意义拉长。
        val inCategory = categoryFilter != null && parentOf(entry.path) != currentDir
        val actions = if (inCategory) {
            // 插到「打开」后面，与百度 app 习惯位置一致
            listOf("多选", "打开", "跳到所在目录", "下载到本机", "分享", "重命名", "移动到…", "复制到…", "删除")
        } else {
            base
        }
        fun runAction(action: String) {
            when (action) {
                "多选" -> enterSelectMode(entry)
                "删除" -> confirmDelete(entry)
                "打开" -> if (entry.isDir) openDir(entry.path) else openInSystemViewer(entry)
                "跳到所在目录" -> openDir(parentOf(entry.path))
                "分享" -> promptShare(entry)
                "重命名" -> promptRename(entry)
                "移动到…" -> promptPickMoveTarget(entry, isCopy = false)
                "复制到…" -> promptPickMoveTarget(entry, isCopy = true)
                else -> if (entry.isDir) onFolderDownload(entry) else onFileLongPress(entry)
            }
        }
        showMiuixPrompt(
            title = displayNameOf(entry),
            message = "选择操作",
            actions = actions.map { label -> label to { runAction(label) } } + ("取消" to {}),
        )
    }
    
    /**
     * 删除**二次确认**：文件提示“不可恢复”；目录额外警示「连同内部全部文件一起删」（网盘删除不走回收）。
     * 确认前不动任何数据；确认后调 [doDelete]。
     */
    private fun confirmDelete(entry: FileEntry) {
        if (cred == null) return
        val warning = if (entry.isDir) {
            "确定删除目录「${entry.filename}」？\n该目录及其内部全部文件都会被删除，网盘删除不可恢复。"
        } else {
            "确定删除「${entry.filename}」？\n网盘删除不可恢复。"
        }
        confirmDialog = ConfirmDialogState(
            title = if (entry.isDir) "删除目录" else "删除文件",
            message = warning,
            confirmLabel = "删除",
            onConfirm = { doDelete(entry) },
        )
    }
    
    /** 执行删除：补 uid → 核心 deleteFiles（单路径）→ 成功回刷当前目录，失败展示原因 */
    @SuppressLint("SetTextI18n")
    private fun doDelete(entry: FileEntry) {
        val c = cred ?: return
        statusText.text = "正在删除：${entry.filename}…"
        pageScope.launch {
            val result = runCatching {
                val filled = CoreBridge.ensureUid(c, credentialsStore)
                cred = filled
                CoreBridge.deleteFilesCore(filled, listOf(entry.path))
            }
            if (isFinishing || isDestroyed) return@launch
            result.exceptionOrNull()?.let {
                Logger.e(TAG, "删除失败", it)
                statusText.text = "删除失败：${it.message?.take(200) ?: "未知错误"}"
                return@launch
            }
            toast("已删除：${entry.filename}")
            reloadCurrentDir()
            // 网盘 list 接口有最终一致性延迟：删后立刻回刷可能仍见到旧条目（滞后一拍），
            // 稍后再静默补刷一次，让列表自发收敛到删后状态（若用户已切目录，刷的也是新当前目录，无害）
            delay(1200)
            if (isFinishing || isDestroyed) return@launch
            reloadCurrentDir()
        }
    }

    /**
     * 重命名弹框用 Miuix [TextField] 预填当前名。新名与原名相同直接短路不请求；
     * 合法性（非法字符/长度/保留名）交后端 [CoreBridge.fileRenameCore]→`validate_filename` 把关，不合法以文案报出。
     */
    private fun promptRename(entry: FileEntry) {
        inputDialogDraft = entry.filename
        inputDialog = InputDialogState("重命名「${entry.filename}」", "新名称", entry.filename) { raw ->
            val newName = raw.trim()
            if (newName.isEmpty()) toast("名称不能为空")
            else if (newName == entry.filename) toast("名称未改变")
            else doRename(entry, newName)
        }
    }

    /** 执行重命名：补 uid → 核心 fileRenameCore → 成功回刷当前目录（rename 只影响当前条目，无需延迟补刷） */
    @SuppressLint("SetTextI18n")
    private fun doRename(entry: FileEntry, newName: String) {
        val c = cred ?: return
        statusText.text = "正在重命名：${entry.filename} → $newName…"
        pageScope.launch {
            val result = runCatching {
                val filled = CoreBridge.ensureUid(c, credentialsStore)
                cred = filled
                CoreBridge.fileRenameCore(filled, entry.path, entry.fsId, newName)
            }
            if (isFinishing || isDestroyed) return@launch
            result.exceptionOrNull()?.let {
                Logger.e(TAG, "重命名失败", it)
                statusText.text = "重命名失败：${it.message?.take(200) ?: "未知错误"}"
                return@launch
            }
            toast("已重命名为「$newName」")
            reloadCurrentDir()
        }
    }

    /**
     * 分享弹框：选**有效期**（永久/1/7/30 天，默认 7 天）+ **提取码**（留空自动生成 4 位）。
     * 提交前先本地校验提取码格式（4 位字母数字），再交 [doShare]。分享走 BDUSS（同 list/search），无需补 uid。
     */
    private fun promptShare(entry: FileEntry) {
        if (cred == null) {
            toast("未登录：请先回首页完成登录")
            return
        }
        sharePeriodIndex = 2
        sharePasswordDraft = ""
        shareDialog = ShareDialogState("分享「${entry.filename}」") { period, pwd -> doShare(entry, period, pwd) }
    }

    /** 执行生成分享：核心 createShareCore（仅 BDUSS、不 ensureUid）→ 成功后弹框展示链接+提取码，可一键复制。 */
    @SuppressLint("SetTextI18n")
    private fun doShare(entry: FileEntry, period: Int, pwd: String) {
        val c = cred ?: return
        statusText.text = "正在生成分享链接：${entry.filename}…"
        pageScope.launch {
            val result = runCatching { CoreBridge.createShareCore(c, listOf(entry.path), period, pwd) }
            if (isFinishing || isDestroyed) return@launch
            result.exceptionOrNull()?.let {
                Logger.e(TAG, "创建分享失败", it)
                statusText.text = "分享失败：${it.message?.take(200) ?: "未知错误"}"
                return@launch
            }
            val info = result.getOrThrow()
            statusText.text = "分享已生成（${periodLabel(period)}）：${entry.filename}"
            confirmDialog = ConfirmDialogState(
                title = "分享已生成：${entry.filename}",
                message = "链接：${info.link}\n提取码：${info.pwd}\n有效期：${periodLabel(period)}",
                confirmLabel = "复制链接+提取码",
                onConfirm = {
                    copyToClipboard("分享链接", "${info.link}\n提取码：${info.pwd}")
                    toast("已复制（链接+提取码）")
                },
            )
        }
    }

    /** 选移动/复制目标目录：复用通用网盘目录选择弹框 [showNetdirPicker]，选定后交 [doMoveCopy] */
    private fun promptPickMoveTarget(entry: FileEntry, isCopy: Boolean) {
        val verb = if (isCopy) "复制" else "移动"
        showNetdirPicker(
            title = "选择${verb}目标目录（网盘）",
            positiveLabel = "确定${verb}到此目录",
            onCancel = { statusText.text = "已取消，未${verb}「${entry.filename}」" },
        ) { dir -> doMoveCopy(entry, dir, isCopy) }
    }

    /**
     * 执行移动/复制：目标名沿用原名。成功后回刷当前目录 + 延迟补刷（与删除同为最终一致性场景）。
     * **移动**到源所在同一目录是空操作，先拦掉不请求。同名冲突（`ondup=newcopy`）实测只对**文件**生效（自动改名
     * 另存 `(1)`）；把**目录**复制到目标已有同名目录时，百度不走 newcopy、直接拒（`errno=12`），此错由百度透出到状态行、
     * 属网盘本身的行为限制（非本封装缺陷）。
     */
    @SuppressLint("SetTextI18n")
    private fun doMoveCopy(entry: FileEntry, destDir: String, isCopy: Boolean) {
        val c = cred ?: return
        val verb = if (isCopy) "复制" else "移动"
        if (!isCopy && destDir == parentOf(entry.path)) {
            toast("已在该目录，无需移动")
            return
        }
        statusText.text = "正在${verb}：${entry.filename} → $destDir…"
        pageScope.launch {
            val result = runCatching {
                val filled = CoreBridge.ensureUid(c, credentialsStore)
                cred = filled
                // ondup=1(newcopy)：目标已有同名时由网盘自动改名另存，不覆盖、不报错（最安全的非破坏默认）
                if (isCopy) CoreBridge.fileCopyCore(filled, entry.path, destDir, entry.filename, 1)
                else CoreBridge.fileMoveCore(filled, entry.path, destDir, entry.filename, 1)
            }
            if (isFinishing || isDestroyed) return@launch
            result.exceptionOrNull()?.let {
                Logger.e(TAG, "${verb}失败", it)
                statusText.text = "${verb}失败：${it.message?.take(200) ?: "未知错误"}"
                return@launch
            }
            toast("已${verb}到 $destDir")
            reloadCurrentDir()
            delay(1200)
            if (isFinishing || isDestroyed) return@launch
            reloadCurrentDir()
        }
    }
    
    // ---------------------------------------------------------------- 多选批量动作

    /** 构建底部批量操作栏（默认隐藏）：全选 / 删除 / 移动 / 复制 / 分享 / 退出。按钮多，横向滚动防溢出 */
    private fun buildBatchBar(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        row.addView(pageButton("全选") { selectAllLoaded() })
        row.addView(pageButton("删除") { batchDelete() })
        row.addView(pageButton("移动到…") { batchMoveCopy(isCopy = false) })
        row.addView(pageButton("复制到…") { batchMoveCopy(isCopy = true) })
        row.addView(pageButton("分享") { batchShare() })
        row.addView(pageButton("下载") { batchDownload() })
        row.addView(pageButton("退出多选") { exitSelectMode() })
        return HorizontalScrollView(this).apply {
            addView(row)
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
        }
    }

    /** 进多选模式：[initial] 非空则预勾选它（从长按菜单「多选」进来时的触发项） */
    private fun enterSelectMode(initial: FileEntry?) {
        selectMode = true
        selectedIds.clear()
        initial?.let { selectedIds.add(it.fsId) }
        batchBar?.visibility = View.VISIBLE
        refreshFileList()
        updateSelectSummary()
    }

    /** 退多选模式：清空勾选、收起批量栏、恢复常规状态行 */
    private fun exitSelectMode() {
        selectMode = false
        selectedIds.clear()
        batchBar?.visibility = View.GONE
        renderStatus()
        refreshFileList()
    }

    /** 切换单条勾选（fsId 为键，跨页稳定） */
    private fun toggleSelect(entry: FileEntry) {
        if (!selectedIds.remove(entry.fsId)) selectedIds.add(entry.fsId)
        refreshFileList()
        updateSelectSummary()
    }

    /** 全选当前已加载条目（翻页后可再点续选；[selectedIds] 按 fsId 去重） */
    private fun selectAllLoaded() {
        if (items.isEmpty()) return
        selectedIds.addAll(items.map { it.fsId })
        refreshFileList()
        updateSelectSummary()
    }

    /** 已选条目（按当前 [items] 反查 fsId→FileEntry，过滤掉已不在列表里的旧选） */
    private fun selectedEntries(): List<FileEntry> =
        items.filter { selectedIds.contains(it.fsId) }

    @SuppressLint("SetTextI18n")
    private fun updateSelectSummary() {
        if (selectMode) {
            statusText.text = "多选模式：已选 ${selectedIds.size} 项（点条目切换，底部执行批量操作）"
        } else {
            renderStatus()
        }
    }

    /** 批量删除：二次确认（含目录额外警示递归删）→ [doBatchDelete]。删除走后端现成批量 `delete_files` */
    private fun batchDelete() {
        val entries = selectedEntries()
        if (entries.isEmpty()) {
            toast("请先勾选要删除的项")
            return
        }
        val hasDir = entries.any { it.isDir }
        confirmDialog = ConfirmDialogState(
            title = "批量删除 ${entries.size} 项",
            message = "确定删除选中的 ${entries.size} 项？\n" +
                (if (hasDir) "其中含目录，将连同其内部全部内容一起删除。\n" else "") +
                "网盘删除不可恢复。",
            confirmLabel = "删除",
            onConfirm = { doBatchDelete(entries.map { it.path }) },
        )
    }

    @SuppressLint("SetTextI18n")
    private fun doBatchDelete(paths: List<String>) {
        val c = cred ?: return
        if (paths.isEmpty()) return
        statusText.text = "正在删除 ${paths.size} 项…"
        pageScope.launch {
            val result = runCatching {
                val filled = CoreBridge.ensureUid(c, credentialsStore)
                cred = filled
                CoreBridge.deleteFilesCore(filled, paths)
            }
            if (isFinishing || isDestroyed) return@launch
            result.exceptionOrNull()?.let {
                Logger.e(TAG, "批量删除失败", it)
                statusText.text = "批量删除失败：${it.message?.take(200) ?: "未知错误"}"
                return@launch
            }
            toast("已删除 ${paths.size} 项")
            exitSelectMode()
            reloadCurrentDir()
            delay(1200)
            if (isFinishing || isDestroyed) return@launch
            reloadCurrentDir()
        }
    }

    /** 批量移动/复制：选目标目录 → 后端批量接口一次搬多项（保留各自原名） */
    private fun batchMoveCopy(isCopy: Boolean) {
        val entries = selectedEntries()
        if (entries.isEmpty()) {
            toast(if (isCopy) "请先勾选要复制的项" else "请先勾选要移动的项")
            return
        }
        val verb = if (isCopy) "复制" else "移动"
        showNetdirPicker(
            title = "选择${verb}目标目录（批量 ${entries.size} 项）",
            positiveLabel = "确定${verb}到此目录",
            onCancel = { statusText.text = "已取消，未${verb}" },
        ) { dir -> doBatchMoveCopy(entries.map { it.path }, dir, isCopy) }
    }

    @SuppressLint("SetTextI18n")
    private fun doBatchMoveCopy(paths: List<String>, destDir: String, isCopy: Boolean) {
        val c = cred ?: return
        val verb = if (isCopy) "复制" else "移动"
        statusText.text = "正在批量${verb} ${paths.size} 项 → $destDir…"
        pageScope.launch {
            val result = runCatching {
                val filled = CoreBridge.ensureUid(c, credentialsStore)
                cred = filled
                // ondup=1(newcopy)：目标已有同名时由网盘自动改名另存（仅对文件生效；目录同名百度会拒 errno=12）
                if (isCopy) CoreBridge.fileCopyBatchCore(filled, paths, destDir, 1)
                else CoreBridge.fileMoveBatchCore(filled, paths, destDir, 1)
            }
            if (isFinishing || isDestroyed) return@launch
            result.exceptionOrNull()?.let {
                Logger.e(TAG, "批量${verb}失败", it)
                statusText.text = "批量${verb}失败：${it.message?.take(200) ?: "未知错误"}"
                return@launch
            }
            toast("已批量${verb} ${paths.size} 项")
            exitSelectMode()
            reloadCurrentDir()
            delay(1200)
            if (isFinishing || isDestroyed) return@launch
            reloadCurrentDir()
        }
    }

    /** 批量分享：有效期 + 提取码一次生成**一条**含多项的分享链接（`create_share` 本就支持多路径） */
    private fun batchShare() {
        val entries = selectedEntries()
        if (entries.isEmpty()) {
            toast("请先勾选要分享的项")
            return
        }
        sharePeriodIndex = 2
        sharePasswordDraft = ""
        shareDialog = ShareDialogState("批量分享 ${entries.size} 项") { period, pwd ->
            doBatchShare(entries.map { it.path }, period, pwd)
        }
    }

    @SuppressLint("SetTextI18n")
    private fun doBatchShare(paths: List<String>, period: Int, pwd: String) {
        val c = cred ?: return
        statusText.text = "正在生成分享链接（${paths.size} 项）…"
        pageScope.launch {
            val result = runCatching { CoreBridge.createShareCore(c, paths, period, pwd) }
            if (isFinishing || isDestroyed) return@launch
            result.exceptionOrNull()?.let {
                Logger.e(TAG, "创建分享失败", it)
                statusText.text = "分享失败：${it.message?.take(200) ?: "未知错误"}"
                return@launch
            }
            val info = result.getOrThrow()
            exitSelectMode()
            statusText.text = "已生成分享（${periodLabel(period)}，${paths.size} 项）"
            confirmDialog = ConfirmDialogState(
                title = "分享已生成（${paths.size} 项）",
                message = "链接：${info.link}\n提取码：${info.pwd}\n有效期：${periodLabel(period)}",
                confirmLabel = "复制链接+提取码",
                onConfirm = {
                    copyToClipboard("分享链接", "${info.link}\n提取码：${info.pwd}")
                    toast("已复制（链接+提取码）")
                },
            )
        }
    }

    /**
     * 发起下载的入口：先快照「官方直写 vs SAF 中转」与目标目录，再做**同名碰撞检测**：
     * - 目标目录已有同名成品（有同远端路径的已完成记录，或直写目录实存同名文件）→ 弹「覆盖 / 加后缀 / 取消」三选框；
     * - 无碰撞 → 直接按加后缀逻辑下（此时 uniqueFile 就取同名，等价旧行为）。
     * 执行搬进 [com.baidupcs.rust.download.DownloadService]（前台服务），本页只订阅状态渲染。
     */
    @SuppressLint("SetTextI18n")
    private fun startDownload(entry: FileEntry, treeUri: String?) {
        if (cred == null) return
        val official = settingsStore.load().officialDownload && SafCopy.isAllFilesAccessGranted()
        val absDir = if (official && treeUri != null) SafCopy.treeUriToAbsolutePath(treeUri) else null
        val viaDirectWrite = official && absDir != null
    
        val destDir: File = if (viaDirectWrite) {
            File(absDir).apply { mkdirs() }
        } else {
            getExternalFilesDir("Download") ?: getExternalFilesDir(null) ?: run {
                toast("无法获取应用私有目录，下载中止")
                return
            }
        }
    
        // 同名碰撞：① 有同远端路径的「已完成」记录（我们之前产出的成品）；② 直写目录已存在同名实体文件。
        // 注：只认正式下载记录——「打开」的临时缓存任务（previewCache）不算成品，不能触发覆盖询问
        val hasDone = DownloadRepository.items.value.any {
            it.request.remotePath == entry.path &&
                !it.request.previewCache &&
                (it.stage == DownloadStage.SUCCESS || it.stage == DownloadStage.SUCCESS_DIRECT)
        }
        val collideFile = viaDirectWrite && File(destDir, entry.filename).exists()
        if (hasDone || collideFile) {
            promptOverwrite(entry, treeUri, viaDirectWrite, destDir)
            return
        }
        launchDownload(entry, treeUri, viaDirectWrite, destDir, overwrite = false)
    }
    
    /**
     * 目标目录已有同名文件时的三选确认（对齐原版「覆盖 / 加后缀 / 取消」）：
     * - **覆盖**：替换现有同名成品（直写当场删旧、中转下载完成再替换）；
     * - **加后缀**：另存为新文件（沿用 uniqueFile / SAF (1)），旧成品与旧记录都不动；
     * - **取消**：放弃本次下载，不产生任何记录/文件。
     */
    private fun promptOverwrite(entry: FileEntry, treeUri: String?, viaDirectWrite: Boolean, destDir: File) {
        showChoices("目标目录下有同名文件：${entry.filename}", listOf("覆盖现有文件", "加后缀另存")) { choice ->
            if (choice == 0) applyOverwrite(entry, treeUri, viaDirectWrite, destDir)
            else launchDownload(entry, treeUri, viaDirectWrite, destDir, overwrite = false)
        }
    }
    
    /**
     * 选「覆盖」：目标复用同名（同 localPath），按下载方式分流——
     * - **官方直写**：当场删同名旧实体文件 + 物理清除占用该路径的旧完成记录（`purgeNow`）；
     * - **SAF 中转**：此刻不删旧成品，新内容下到私有暂存，**下载完成时**才在 Service 里删旧文档、替换同名。
     */
    private fun applyOverwrite(entry: FileEntry, treeUri: String?, viaDirectWrite: Boolean, destDir: File) {
        if (viaDirectWrite) {
            val targetPath = File(destDir, entry.filename).absolutePath
            runCatching { File(targetPath).takeIf { it.exists() }?.delete() }
            DownloadRepository.versionsOf(DownloadRepository.items.value, targetPath)
                .filter { it.stage == DownloadStage.SUCCESS || it.stage == DownloadStage.SUCCESS_DIRECT }
                .forEach { DownloadRepository.purgeNow(it.request.id) }
        }
        launchDownload(entry, treeUri, viaDirectWrite, destDir, overwrite = true)
    }
    
    /**
     * 真正入队：目标名按覆盖(同名)/加后缀(唯一化)确定，主键按 [nextTaskId] 选型，模式与续传快照一并固化进请求。
     * 断点续传主键按远端路径哈希，保证「同一路径重下/续下」命中同一份 `.downloading + .wal`（同键交接、索引不断）。
     */
    @SuppressLint("SetTextI18n")
    private fun launchDownload(entry: FileEntry, treeUri: String?, viaDirectWrite: Boolean, destDir: File, overwrite: Boolean) {
        val c = cred ?: return
        val destFile = if (overwrite) File(destDir, entry.filename) else uniqueFile(destDir, entry.filename, occupiedLocalPaths())
        val resume = settingsStore.load().resumeDownload
        val walDir = if (resume) {
            File(filesDir, "downloads_resume").apply { mkdirs() }.absolutePath
        } else {
            ""
        }
        val resumeId = if (resume) "dl_" + md5Hex(entry.path) else ""
        val taskId = nextTaskId(entry.path)
        watchingId = taskId
        ensureNotificationPermission()
        statusText.text = "下载中：${entry.filename}（${humanSize(entry.size)}）…\n（可离开本页/切后台，下载在通知栏继续）"
        DownloadRepository.submit(
            this,
            DownloadRequest(
                id = taskId,
                cred = c,
                remotePath = entry.path,
                filename = entry.filename,
                localPath = destFile.absolutePath,
                totalSize = entry.size,
                fsId = entry.fsId,
                viaDirectWrite = viaDirectWrite,
                treeUri = treeUri,
                resumeEnabled = resume,
                resumeId = resumeId,
                walDir = walDir,
                overwrite = overwrite,
            ),
        )
    }

    /**
     * 本次下载的任务主键选型（下沉至 [DownloadRepository.nextTaskId]，与转存后本机下载同源）：
     * 未完成旧记录同键替换、已完成另起 `#n`，保证任何成品都不因重新提交而丢索引（不自产游离文件）。
     */
    private fun nextTaskId(remotePath: String): String = DownloadRepository.nextTaskId(remotePath)

    // ---------------------------------------------------------------- 文件夹递归下载

    /**
     * 目录「下载到本机」入口：与文件版 [onFileLongPress] 同构——先决定「存到哪」（每次询问拉 SAF 选择器、
     * 否则用设置里的固定目录），再进 [startFolderDownload] 递归枚举。
     */
    @SuppressLint("SetTextI18n")
    private fun onFolderDownload(entry: FileEntry) {
        if (cred == null) {
            toast("未登录：请先回首页完成登录")
            return
        }
        val s = settingsStore.load()
        if (s.askEachTime) {
            pendingDownloadEntry = entry
            statusText.text = "请选择「${entry.filename}」的保存目录…"
            showPickDownloadDirHint(
                onConfirm = { launchDirPicker(REQ_PICK_DOWNLOAD_DIR) },
                onCancel = {
                    pendingDownloadEntry = null
                    statusText.text = "已取消，未选择保存目录"
                },
            )
            return
        }
        startFolderDownload(entry, s.downloadTreeUri)
    }

    /** 枚举 [entry] 目录（IO 线程、多次阻塞列目录）→ 成功进确认框；枚举失败/空目录各自回报，不静默。 */
    @SuppressLint("SetTextI18n")
    private fun startFolderDownload(entry: FileEntry, treeUri: String?) {
        val c = cred ?: return
        ensureNotificationPermission()
        statusText.text = "正在枚举「${entry.filename}」…"
        pageScope.launch {
            val outcome = runCatching { withContext(Dispatchers.IO) { enumerateFolder(settingsStore, c, entry.path) } }
            if (isFinishing || isDestroyed) return@launch
            val enum = outcome.getOrElse {
                Logger.e(TAG, "文件夹枚举失败", it)
                statusText.text = "枚举失败：${it.message?.take(180) ?: "未知错误"}"
                toast("文件夹枚举失败")
                return@launch
            }
            if (enum.files.isEmpty()) {
                statusText.text = "「${entry.filename}」内没有可下载的文件（可能为空或仅含空目录）"
                toast("该文件夹内没有文件")
                return@launch
            }
            promptConfirmFolderDownload(entry, treeUri, enum)
        }
    }

    /** 入队前一次确认：给「N 个文件 · 约总大小」与跳过/超限警示；确认后逐项入队。 */
    @SuppressLint("SetTextI18n")
    private fun promptConfirmFolderDownload(entry: FileEntry, treeUri: String?, enum: FolderEnum) {
        val msg = buildString {
            append("「${entry.filename}」共 ${enum.files.size} 个文件，约 ${humanSize(enum.totalBytes)}。\n")
            append("将按原层级逐个下载；同名自动加后缀另存，空目录不创建。")
            if (enum.skippedDirs > 0) append("\n⚠ 有 ${enum.skippedDirs} 个子目录无法访问，已跳过。")
            if (enum.truncated) append("\n⚠ 文件过多/层级过深，已在中途停止（可进入子目录分批下载）。")
        }
        confirmDialog = ConfirmDialogState("下载整个文件夹", msg, "开始下载") {
            enqueueFolderDownload(entry, treeUri, enum)
        }
    }

    /**
     * 逐个复用现有单文件下载链入队（对齐 [enqueueUploads] 的「循环 + 末尾一条汇总」）。
     *
     * **层级**：`relPath` 存「目录名/远端相对路径」（含被下载目录本身作顶层，如 `myvids/sub/a.mp4`）；
     * [baseDir] 只取所选下载根目录（直写=映射真实目录 / 中转或无目录=私有 Download），二者拼成 `localPath` 嵌套落盘。
     * 同名不覆盖（逐项 [uniqueFile] 加后缀），不弹框（N 项弹框不可接受）；每个子项独立 `resumeId`（同 path 哈希）。
     */
    @SuppressLint("SetTextI18n")
    private fun enqueueFolderDownload(entry: FileEntry, treeUri: String?, enum: FolderEnum) {
        val c = cred ?: return
        val s = settingsStore.load()
        val (baseDir, viaDirectWrite) = resolveDownloadBase(s, treeUri) ?: return
        val folderName = entry.path.trimEnd('/').substringAfterLast('/').ifBlank { entry.filename }
        val resume = s.resumeDownload
        val walDir = if (resume) File(filesDir, "downloads_resume").apply { mkdirs() }.absolutePath else ""
        val occupied = HashSet(occupiedLocalPaths())
        var queued = 0
        for ((leaf, rel) in enum.files) {
            submitDownloadLeaf(c, leaf, baseDir, "$folderName/$rel", viaDirectWrite, treeUri, resume, walDir, entry.path, occupied)
            queued++
        }
        // 文件夹不跟踪单条进度（watchingId 置空），只给一条汇总；详情见下载列表的聚合卡片/通知栏
        watchingId = null
        statusText.text = buildString {
            append("已加入 $queued 个下载任务（见下载列表/通知栏）")
            if (enum.truncated) append("；因超限中途停止，可进入子目录分批下载")
            if (enum.skippedDirs > 0) append("；${enum.skippedDirs} 个子目录无法访问已跳过")
        }
    }

    /**
     * 批量栏「下载」入口：把选中项整体搬到本机——文件直接下、目录走客户端递归枚举（复用 [enumerateFolder]）。
     * 与 [onFolderDownload] 同构决定「存到哪」：每次询问先拉 SAF 选择器（选完在 [onActivityResult] 续跑），否则用固定目录。
     */
    @SuppressLint("SetTextI18n")
    private fun batchDownload() {
        val entries = selectedEntries()
        if (entries.isEmpty()) {
            toast("请先勾选要下载的项")
            return
        }
        if (cred == null) {
            toast("未登录：请先回首页完成登录")
            return
        }
        ensureNotificationPermission()
        val s = settingsStore.load()
        if (s.askEachTime) {
            pendingBatchEntries = entries
            statusText.text = "请选择 ${entries.size} 项的保存目录…"
            showPickDownloadDirHint(
                onConfirm = { launchDirPicker(REQ_PICK_BATCH_DOWNLOAD_DIR) },
                onCancel = {
                    pendingBatchEntries = null
                    statusText.text = "已取消，未选择保存目录"
                },
            )
            return
        }
        startBatchDownload(entries, s.downloadTreeUri)
    }

    /** 统计选中项（IO 线程递归枚举其中的目录）→ 汇总一次确认 → 入队。枚举全失败/无可下载文件各自回报。 */
    @SuppressLint("SetTextI18n")
    private fun startBatchDownload(entries: List<FileEntry>, treeUri: String?) {
        val c = cred ?: return
        statusText.text = "正在统计选中的 ${entries.size} 项…"
        pageScope.launch {
            val outcome = runCatching { withContext(Dispatchers.IO) { buildDownloadPlans(settingsStore, c, entries) } }
            if (isFinishing || isDestroyed) return@launch
            val bp = outcome.getOrElse {
                Logger.e(TAG, "批量下载统计失败", it)
                statusText.text = "统计失败：${it.message?.take(180) ?: "未知错误"}"
                toast("批量下载统计失败")
                return@launch
            }
            if (bp.plans.isEmpty()) {
                statusText.text = if (bp.skippedDirs > 0) {
                    "选中项里没有可下载的文件（${bp.skippedDirs} 个目录无法访问）"
                } else {
                    "选中项里没有可下载的文件"
                }
                return@launch
            }
            confirmBatchDownload(bp, treeUri)
        }
    }

    /** 入队前一次确认（整批一框，非逐项）：给「N 个文件 · 约总大小」与跳过/超限警示。 */
    @SuppressLint("SetTextI18n")
    private fun confirmBatchDownload(bp: BatchPlan, treeUri: String?) {
        val msg = buildString {
            append("选中项共 ${bp.plans.size} 个文件，约 ${humanSize(bp.bytes)}。\n")
            append("将按原层级逐个下载；同名自动加后缀另存，空目录不创建。")
            if (bp.skippedDirs > 0) append("\n⚠ 有 ${bp.skippedDirs} 个目录无法访问，已跳过。")
            if (bp.truncated) append("\n⚠ 文件过多/层级过深，已在中途停止（可进入子目录分批下载）。")
        }
        confirmDialog = ConfirmDialogState("批量下载", msg, "开始下载") {
            enqueueBatchDownload(bp, treeUri)
        }
    }

    /** 逐项复用单文件链入队（同 [enqueueFolderDownload]）：散文件成普通行、目录各成聚合卡片；不跟踪单条进度，末尾退多选 + 一条汇总。 */
    @SuppressLint("SetTextI18n")
    private fun enqueueBatchDownload(bp: BatchPlan, treeUri: String?) {
        val c = cred ?: return
        val s = settingsStore.load()
        val (baseDir, viaDirectWrite) = resolveDownloadBase(s, treeUri) ?: return
        val resume = s.resumeDownload
        val walDir = if (resume) File(filesDir, "downloads_resume").apply { mkdirs() }.absolutePath else ""
        val occupied = HashSet(occupiedLocalPaths())
        var queued = 0
        for (p in bp.plans) {
            submitDownloadLeaf(c, p.leaf, baseDir, p.storeRel, viaDirectWrite, treeUri, resume, walDir, p.folderRoot, occupied)
            queued++
        }
        watchingId = null
        exitSelectMode()
        statusText.text = buildString {
            append("已加入 $queued 个下载任务（见下载列表/通知栏）")
            if (bp.truncated) append("；因超限中途停止，可进入子目录分批下载")
            if (bp.skippedDirs > 0) append("；${bp.skippedDirs} 个目录无法访问已跳过")
        }
    }

    /** Android 13+ 发起下载时申请通知运行时权限（低版本无需；拒绝也不阻断下载，仅不显示通知）。逻辑见 [BackgroundPower]。 */
    private fun ensureNotificationPermission() = BackgroundPower.ensureNotificationPermission(this)

    /**
     * 订阅下载仓库：把前台服务写入的进行中进度 / 终态刷进状态行（只渲染当前跟踪的那条）。
     *
     * 同一份订阅还兼任「打开」的收尾：临时缓存任务（[PREVIEW_ID_PREFIX]）进终态时
     * 成功 → 拉系统查看器并 `purgeNow` 摘掉内存记录（缓存文件保留，下次直接命中）；
     * 失败 → 报原因并摘记录。它不落盘，因此这里不必考虑冷启动恢复。
     */
    private fun observeDownloads() {
        observeJob = pageScope.launch {
            DownloadRepository.items.collect { list ->
                watchingId?.let { id ->
                    list.firstOrNull { it.request.id == id }?.let { renderDownloadItem(it) }
                }
                val opening = openingId ?: return@collect
                val item = list.firstOrNull { it.request.id == opening } ?: return@collect
                when (item.stage) {
                    DownloadStage.SUCCESS, DownloadStage.SUCCESS_DIRECT -> {
                        openingId = null
                        DownloadRepository.purgeNow(opening)
                        val file = item.finalPath?.let { File(it) }
                        if (file == null || !file.exists()) {
                            dismissOpeningDialog()
                            statusText.text = "缓存完成但找不到文件：${item.message ?: ""}"
                            toastLong("缓存完成的文件不见了，请重试")
                            return@collect
                        }
                        PreviewCache.markUsed(file)
                        statusText.text = "已缓存：${file.name}（${humanSize(file.length())}）"
                        launchViewer(file)
                    }
                    DownloadStage.FAILED -> {
                        openingId = null
                        dismissOpeningDialog()
                        DownloadRepository.purgeNow(opening)
                        Logger.w(TAG, "打开预览失败：${item.message}")
                        statusText.text = "打开失败：${item.message ?: "未知错误"}"
                        toastLong("打开失败：${item.message?.lineSequence()?.firstOrNull() ?: "未知错误"}")
                    }
                    else -> updateOpeningDialog(item)
                }
            }
        }
    }

    override fun onDestroy() {
        // 对话框挂的是本 Activity 的窗口：销毁前必须摘掉，否则 WindowLeaked
        dismissOpeningDialog()
        super.onDestroy()
    }

    /**
     * 清掉「打开」临时缓存任务的**残留记录**：任务本来就不落盘，但如果用户在本页缓存过程中离开，
     * 收尾的 `purgeNow` 就没人执行，那条 SUCCESS/FAILED 会一直躺在内存里（列表已过滤，无害但脏）。
     * 进页时扫一遍终态项清掉；进行中的（isActive）保留——它们还在前台服务里真跑着。
     */
    private fun purgeStalePreviewTasks() {
        DownloadRepository.items.value
            .filter { it.request.previewCache && !it.stage.isActive }
            .forEach { DownloadRepository.purgeNow(it.request.id) }
    }

    @SuppressLint("SetTextI18n")
    private fun renderDownloadItem(item: DownloadItem) {
        val req = item.request
        when (item.stage) {
            DownloadStage.QUEUED, DownloadStage.RUNNING -> statusText.text =
                "下载中：${req.filename}\n${item.percent}% · ${humanSize(item.downloaded)}/${humanSize(item.total)} · ${humanSize(item.speedBps)}/s"
            DownloadStage.COPYING -> statusText.text = "拷贝到自选目录：${req.filename}…"
            DownloadStage.PAUSED -> statusText.text = item.message ?: "已暂停：${req.filename}（见下载列表继续）"
            DownloadStage.SUCCESS, DownloadStage.SUCCESS_DIRECT ->
                statusText.text = item.message ?: "已下载：${req.filename}"
            DownloadStage.FAILED -> statusText.text = item.message ?: "下载失败：${req.filename}"
            // 冷启动恢复的未完成记录：浏览页不追进度，引导去「下载列表」处理
            DownloadStage.INTERRUPTED -> statusText.text = "未完成（可续传）：${req.filename}（见下载列表）"
        }
    }

    /** 拉起系统目录选择器（首装引导 / 每次询问共用）；不加 CATEGORY_OPENABLE，失败不崩 */
    private fun launchDirPicker(requestCode: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, requestCode)
        } catch (e: Exception) {
            Logger.w(TAG, "目录选择器不可用", e)
            toast("本设备没有可用的目录选择器：${e.javaClass.simpleName}")
            if (requestCode == REQ_PICK_DOWNLOAD_DIR) {
                pendingDownloadEntry = null
                statusText.text = "未能拉起目录选择器，下载取消"
            }
        }
    }

    @Deprecated("工程未引入 androidx.activity，暂用经典 onActivityResult 回调")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        // 上传选型回传：多选文件 content://，走独立链路（逐个取 persistable 读授权 + 查同名碰撞）
        if (requestCode == REQ_PICK_UPLOAD_FILE) {
            if (resultCode == RESULT_OK) onUploadFilesPicked(data)
            return
        }
        if (requestCode != REQ_ONBOARD_DIR &&
            requestCode != REQ_PICK_DOWNLOAD_DIR &&
            requestCode != REQ_PICK_BATCH_DOWNLOAD_DIR
        ) {
            return
        }
        if (resultCode != RESULT_OK) {
            // 取消：若为「每次询问」的待下载（单文件或批量），作废这次
            if (requestCode == REQ_PICK_DOWNLOAD_DIR) {
                pendingDownloadEntry = null
                statusText.text = "已取消，未选择保存目录"
            } else if (requestCode == REQ_PICK_BATCH_DOWNLOAD_DIR) {
                pendingBatchEntries = null
                statusText.text = "已取消，未选择保存目录"
            }
            return
        }
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (e: Exception) {
            Logger.e(TAG, "系统目录选择器授权失败", e)
            toast("目录授权失败：${e.message}")
            return
        }
        val treeUri = uri.toString()
        when (requestCode) {
            REQ_ONBOARD_DIR -> {
                settingsStore.update { it.copy(downloadTreeUri = treeUri) }
                toast("下载目录已设为「${SafCopy.displayName(treeUri)}」，可在系统设置修改")
            }
            REQ_PICK_DOWNLOAD_DIR -> {
                val entry = pendingDownloadEntry
                pendingDownloadEntry = null
                // 本次下载用刚选的目录，不覆盖设置里的默认目录；目录走递归、文件走单文件
                if (entry != null) {
                    if (entry.isDir) startFolderDownload(entry, treeUri) else startDownload(entry, treeUri)
                }
            }
            REQ_PICK_BATCH_DOWNLOAD_DIR -> {
                val entries = pendingBatchEntries
                pendingBatchEntries = null
                // 整批下载用刚选的目录作根（不覆盖默认目录）；目录项递归、文件项直下
                if (entries != null) startBatchDownload(entries, treeUri)
            }
        }
    }

    // ---------------------------------------------------------------- 上传入口（对齐下载全套 + 同名覆盖确认）
    
    /**
     * 「新建目录」：在当前浏览目录下新建一个子文件夹。
     *
     * 弹输入框取目录名（去首尾空白、禁含 `/`），拼成绝对路径后调 [CoreBridge.createFolderCore]；
     * 首次未补 uid 先 [CoreBridge.ensureUid]（建目录与取链一样要 uid）。成功后回调 [onCreated]（传完整路径）。
     * 浏览页与「上传目标目录」弹框共用：前者进新建目录，后者刷新弹框列表。
     */
    @SuppressLint("SetTextI18n")
    private fun promptCreateFolderIn(parent: String, onCreated: (String) -> Unit) {
        val c = cred ?: return
        // 备份目录（§模块 B，见 ArchiveVisibility）是 App 托管的存档位置，「删除备份」/迁移目标会整目录递归删掉，
        // 往里建目录等于把用户数据放到会被随时清空的地方——无论显隐开关开着还是关着都拦下。
        if (ArchiveVisibility.isProtectedSubtree(parent, settingsStore.load())) {
            toast("不能在备份目录内新建目录")
            return
        }
        val title = "在 ${parent.trimEnd('/').ifEmpty { "/" }} 下新建目录"
        inputDialogDraft = ""
        inputDialog = InputDialogState(title, "新目录名称（不含 /）", "", isCreateFolder = true) { raw ->
            val name = raw.trim()
            when {
                name.isEmpty() -> toast("目录名为空，已取消新建")
                name.contains('/') -> toast("目录名不能包含 /")
                else -> {
                    val path = parent.trimEnd('/') + "/" + name
                    toast("正在新建目录：$path…")
                    pageScope.launch {
                        val result = runCatching {
                            val filled = CoreBridge.ensureUid(c, credentialsStore)
                            cred = filled
                            CoreBridge.createFolderCore(filled, path)
                        }
                        if (isFinishing || isDestroyed) return@launch
                        result.exceptionOrNull()?.let {
                            Logger.e(TAG, "新建目录失败", it)
                            toast("新建目录失败：${it.message?.take(200) ?: "未知错误"}")
                            return@launch
                        }
                        FilesPageMemoryCache.invalidate()
                        categoryCache.clear()
                        toast("已创建：$path")
                        onCreated(path)
                    }
                }
            }
        }
    }

    /** 「上传」按钮：拉起 SAF **多选**文件选择器（ACTION_OPEN_DOCUMENT + ALLOW_MULTIPLE，任意类型、可打开）*/
    private fun launchUploadPicker() {
        val c = cred
        if (c == null) {
            toast("未登录：请先回首页完成登录")
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_UPLOAD_FILE)
        } catch (e: Exception) {
            Logger.w(TAG, "文件选择器不可用", e)
            toast("本设备没有可用的文件选择器：${e.javaClass.simpleName}")
        }
    }

    /** 一个 SAF 选中的待传文件（入队前快照：URI 串/展示名/大小） */
    private data class PickedUpload(val uri: String, val name: String, val size: Long)

    /** 从 ACTION_OPEN_DOCUMENT 结果提取全部选中 URI（多选走 clipData、单选走 data） */
    private fun extractUploadUris(data: Intent?): List<Uri> {
        val out = ArrayList<Uri>()
        val clip = data?.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { out.add(it) }
        } else {
            data?.data?.let { out.add(it) }
        }
        return out
    }

    /**
     * SAF 选中回传（多选，仅文件不含目录）：逐个取持久化读授权（重启后 Service 仍可重拷）→ 查展示名与大小 →
     * 弹「选择上传目标目录」（[promptUploadTarget]，每次从根目录开始，可进深层/新建文件夹），
     * 确定后才在所选目录查同名：命中则对**整批给一次**「覆盖/加后缀/取消」决策，无碰撞直接按 rtype=1 入队。
     */
    @SuppressLint("SetTextI18n")
    private fun onUploadFilesPicked(data: Intent?) {
        val uris = extractUploadUris(data)
        if (uris.isEmpty()) {
            statusText.text = "已取消，未选择上传文件"
            return
        }
        val picked = ArrayList<PickedUpload>(uris.size)
        for (uri in uris) {
            // 只需读权限（把内容拷进私有目录）；部分 provider 不支持 persist 时不阻断本次上传
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) {
                Logger.w(TAG, "文件读授权未能持久化", e)
                toast("有文件读授权未能持久化（重启后需重新选择），本次仍可上传")
            }
            val uriString = uri.toString()
            val (name, size) = SafCopy.queryNameSize(this, uriString)
            val filename = name?.takeIf { it.isNotBlank() }
                ?: uri.lastPathSegment?.substringAfterLast('/')
                ?: "未命名文件"
            picked.add(PickedUpload(uriString, filename, size))
        }
        routeUploadWithEncryptChoice(picked)
    }

    /**
     * 加密总开关决定上传前是否弹窗问“加密”：
     * - 总开关关（默认）：**不弹**，直接走普通上传（不打扰普通使用者）；
     * - 总开关开但未备密钥：提示去“设置→加密管理”生成/导入密钥，本次仍普通上传；
     * - 总开关开且已备密钥：弹「加密上传 / 普通上传 / 取消」。
     */
    private fun routeUploadWithEncryptChoice(picked: List<PickedUpload>) {
        if (!settingsStore.load().encryptionEnabled) {
            promptUploadTarget(picked)
            return
        }
        if (!encryptionKeyStore.hasKey()) {
            confirmDialog = ConfirmDialogState(
                "已开启加密，但未备好密钥",
                "加密上传需要主密钥。请先到「系统设置 → 加密 → 加密密钥与映射管理」生成或导入密钥。本次将按普通方式上传。",
                "按普通方式上传",
                onConfirm = { promptUploadTarget(picked) },
            )
            return
        }
        showChoices("本批上传方式（${picked.size} 个文件）", listOf("加密上传（AES-256-GCM）", "普通上传（原样上传）")) { choice ->
            if (choice == 0) promptUploadTargetEncrypted(picked) else promptUploadTarget(picked)
        }
    }

    /** 加密上传的目录选择：选定目标目录后每个文件生成一个 `UUID.bin` 上传（名称唯一、无需查同名） */
    private fun promptUploadTargetEncrypted(picked: List<PickedUpload>) {
        showNetdirPicker(
            title = "选择加密上传目标目录（网盘）",
            positiveLabel = "确定加密到此目录",
            onCancel = { statusText.text = "已取消，未上传（${picked.size} 个文件）" },
        ) { dir ->
            ensureNotificationPermission()
            var queued = 0
            for (p in picked) if (enqueueEncryptedUpload(p, dir)) queued++
            statusText.text = when {
                queued == 0 -> "未能入队（无法获取应用私有目录）"
                else -> "已加入 $queued/${picked.size} 个加密上传任务…\n（本地加密后上传，完成后自动记录原名）"
            }
        }
    }

    /**
     * 入队单个**加密**上传：目标名固定为新生成的 `UUID.bin`（上传时 Service 据 [UploadRequest.encrypt] 把明文加密成此名），
     * 原始名/目录随快照携带，供 Service 成功后记映射。不查同名（UUID 天然唯一）。
     */
    private fun enqueueEncryptedUpload(picked: PickedUpload, targetDir: String): Boolean {
        val c = cred ?: return false
        val encryptedName = EncryptionNaming.newEncryptedFileName()
        val remotePath = targetDir.trimEnd('/') + "/" + encryptedName
        val stagingDir = getExternalFilesDir("Upload") ?: run {
            toast("无法获取应用私有目录，上传中止")
            return false
        }
        val stagingPath = File(stagingDir, md5Hex(picked.uri)).absolutePath
        UploadRepository.submit(
            this,
            UploadRequest(
                id = remotePath,
                cred = c,
                remotePath = remotePath,
                filename = picked.name,
                sourceUri = picked.uri,
                stagingPath = stagingPath,
                totalSize = picked.size,
                overwrite = false,
                encrypt = true,
                originalDir = targetDir,
            ),
        )
        return true
    }

    // ---------------------------------------------------------------- 上传目标目录选择（每次从根目录开始）

    /** 网盘目录选择器当前浏览目录。 */
    private var pickerDir by mutableStateOf("/")

    /**
     * 上传目标目录选择器：**每次弹起都从网盘根目录开始**，只列目录不列文件；
     * 点目录进深层，顶部「回根目录/上一级」导航；底部动作：
     * - **确定**：以当前浏览目录为目标，去 [checkUploadCollision] 查同名后入队；
     * - **新建文件夹**：在弹框当前目录下建目录（不关框，建完就地刷新）；
     * - **取消**：作废本次全部上传（授权已取但未入队，不产生任何记录/临时件）。
     */
    @SuppressLint("SetTextI18n")
    private fun promptUploadTarget(picked: List<PickedUpload>) {
        showNetdirPicker(
            title = "选择上传目标目录（网盘）",
            positiveLabel = "确定上传到此目录",
            onCancel = { statusText.text = "已取消，未上传（${picked.size} 个文件）" },
        ) { dir -> checkUploadCollision(picked, dir) }
    }

    /**
     * 通用「选择网盘目录」弹框：**每次从根目录开始**、只列目录不列文件；点目录进深层，顶部「回根目录/上一级/刷新」导航，
     * 底部「新建文件夹」就地建目录不关框。选定后以当前浏览目录回调 [onPicked]；[onCancel] 供调用方回填各自取消文案。
     * 上传 / 移动 / 复制的目标选择共用此弹框（消除跨页重复）。
     */
    @SuppressLint("SetTextI18n")
    private fun showNetdirPicker(
        title: String,
        positiveLabel: String,
        onCancel: () -> Unit = {},
        onPicked: (String) -> Unit,
    ) {
        pickerDir = "/"
        netdirPicker = NetdirPickerState(title, positiveLabel, onCancel, onPicked)
        loadPickerDir("/")
    }

    /** 拉取当前网盘目录的子目录列表，丢弃过期导航请求的结果。 */
    private fun loadPickerDir(dir: String) {
        val c = cred ?: return
        pickerDir = dir
        pickerEntries = emptyList()
        pickerLoading = true
        pickerError = null
        val request = ++pickerRequestSeq
        pageScope.launch {
            val result = runCatching {
                val filled = CoreBridge.ensureUid(c, credentialsStore)
                cred = filled
                // 无论显隐开关，都不列 App 托管备份目录、不允许选定它。
                val settings = settingsStore.load()
                ArchiveVisibility.filterPickerDirs(
                    CoreBridge.listFilesCore(filled, dir, 1, PAGE_SIZE).filter { it.isDir },
                    settings,
                )
            }
            if (isFinishing || isDestroyed || request != pickerRequestSeq) return@launch
            pickerLoading = false
            result.onSuccess { pickerEntries = it }
                .onFailure { pickerError = it.message?.take(120) ?: "未知错误" }
        }
    }

    /** 在目标目录 [targetDir] 查网盘同名：命中则整批三选确认（只弹一次），无碰撞直接入队 */
    @SuppressLint("SetTextI18n")
    private fun checkUploadCollision(picked: List<PickedUpload>, targetDir: String) {
        val c = cred ?: return
        statusText.text = if (picked.size == 1) "正在检查网盘同名文件：${picked[0].name}…"
        else "正在检查 ${picked.size} 个文件的网盘同名…"
        pageScope.launch {
            val namesInDir = runCatching {
                CoreBridge.listFilesCore(c, targetDir, 1, PAGE_SIZE)
                    .filterNot { it.isDir }.map { it.filename }.toSet()
            }.getOrDefault(emptySet())
            if (isFinishing || isDestroyed) return@launch
            val collided = picked.filter { it.name in namesInDir }
            if (collided.isEmpty()) {
                enqueueUploads(picked, overwrite = false, targetDir = targetDir)
            } else {
                promptOverwriteUpload(picked, collided, targetDir)
            }
        }
    }

    /**
     * 网盘目标目录已有同名文件时的**整批**三选确认（对齐原版「覆盖 / 加后缀 / 取消」，多选只弹一次）：
     * - **覆盖**：overwrite=true → rtype=3，直接替换网盘同名；
     * - **加后缀**：overwrite=false → rtype=1，百度侧自动改名 `名(1).ext`，旧文件不动；
     * - **取消**：放弃本次全部上传，不产生任何记录/临时件。
     * 决策对整批生效（无碰撞的文件按所选策略一并入队，覆盖态对无同名目标无副作用）。
     */
    @SuppressLint("SetTextI18n")
    private fun promptOverwriteUpload(picked: List<PickedUpload>, collided: List<PickedUpload>, targetDir: String) {
        val names = collided.joinToString("、") { it.name }
        val detail = if (names.length > 60) names.take(60) + "…" else names
        val title = if (collided.size == 1) "网盘目录有同名文件" else "网盘目录有 ${collided.size} 个同名文件"
        choiceDialog = ChoiceDialogState(
            title = "$title\n「$detail」在 $targetDir 已存在。",
            options = listOf("覆盖现有文件", "加后缀另存"),
            onSelect = { choice -> enqueueUploads(picked, overwrite = choice == 0, targetDir = targetDir) },
            onCancel = { statusText.text = "已取消上传（${picked.size} 个文件）" },
        )
    }

    /** 整批入队：逐个走 [enqueueUpload]（活跃防重/临时件哈希名/主键选型都在其中），末尾给一条汇总状态 */
    @SuppressLint("SetTextI18n")
    private fun enqueueUploads(picked: List<PickedUpload>, overwrite: Boolean, targetDir: String) {
        ensureNotificationPermission()
        var queued = 0
        for (p in picked) if (enqueueUpload(p, overwrite, targetDir)) queued++
        statusText.text = when {
            queued == 0 -> "所选文件均在上传中，未重复入队"
            picked.size == 1 -> "上传中：${picked[0].name}…\n（可离开本页/切后台，上传在通知栏继续）"
            else -> "已加入 $queued/${picked.size} 个上传任务…\n（可离开本页/切后台，上传在通知栏继续）"
        }
    }

    /**
     * 入队单个上传（返回是否真正入队，活跃防重/无私有目录则返回 false）：
     * - 目标 = 弹框选定的 [targetDir] + 文件名（覆盖/加后缀都填同名，改名交百度 rtype=1 自动处理）；
     * - 私有临时件路径 = `getExternalFilesDir("Upload")/{md5(sourceUri)}`（用哈希名防中文名/特殊字符）；
     * - 主键按 [nextUploadTaskId] 选型（活跃防重、历史版本另起 `#n`）。
     * STAGING 段（Service）会把 SAF 内容拷进该临时件、以真实长度回填 total。
     */
    private fun enqueueUpload(picked: PickedUpload, overwrite: Boolean, targetDir: String): Boolean {
        val c = cred ?: return false
        val remotePath = targetDir.trimEnd('/') + "/" + picked.name
        if (UploadRepository.hasActiveFor(remotePath)) return false
        val stagingDir = getExternalFilesDir("Upload") ?: run {
            toast("无法获取应用私有目录，上传中止")
            return false
        }
        val stagingPath = File(stagingDir, md5Hex(picked.uri)).absolutePath
        val taskId = nextUploadTaskId(remotePath)
        UploadRepository.submit(
            this,
            UploadRequest(
                id = taskId,
                cred = c,
                remotePath = remotePath,
                filename = picked.name,
                sourceUri = picked.uri,
                stagingPath = stagingPath,
                totalSize = picked.size,
                overwrite = overwrite,
            ),
        )
        return true
    }

    /**
     * 计算本次上传的任务主键（同 [nextTaskId] 语义，按网盘目标路径归键；断点续传在核心侧，这里只管选型）：
     * - 同目标有「未完成」旧记录（INTERRUPTED/FAILED）→ 接管其主键同键替换；
     * - 同目标已有「已完成」记录 → 另起新主键（`路径#2`、`#3`…），旧记录仍可在上传列表独立删除。
     */
    private fun nextUploadTaskId(remotePath: String): String {
        val list = UploadRepository.items.value
        val incomplete = list.firstOrNull {
            it.request.remotePath == remotePath &&
                !it.stage.isActive &&
                it.stage != com.baidupcs.rust.upload.UploadStage.SUCCESS
        }
        if (incomplete != null) return incomplete.request.id
        val used = list.mapTo(HashSet()) { it.request.id }
        if (remotePath !in used) return remotePath
        var n = 2
        while ("$remotePath#$n" in used) n++
        return "$remotePath#$n"
    }

    @Composable
    private fun FileList() {
        val listState = rememberLazyListState()
        lazyListState = listState
        val fadeTransition = rememberPageFadeTransition()
        pageFadeTransition = fadeTransition
        val visibleItems = remember(itemsRevision) { items.toList() }

        LaunchedEffect(listState) {
            snapshotFlow {
                val info = listState.layoutInfo
                (info.visibleItemsInfo.lastOrNull()?.index ?: -1) to info.totalItemsCount
            }.distinctUntilChanged().collect { (lastVisible, totalItems) ->
                if (totalItems > 0 && lastVisible >= totalItems - LOAD_AHEAD && !loading && !endReached) loadNextPage()
            }
        }
        LaunchedEffect(locateRequestVersion) {
            // Keep this effect alive while tryLocatePending clears the request before scrolling.
            // Keying on pendingLocatePath/itemsRevision would cancel the scroll as soon as it
            // finds the row, or restart the lookup on every page update.
            val requestVersion = locateRequestVersion
            while (requestVersion == locateRequestVersion && pendingLocatePath != null) {
                withFrameNanos { }
                val previousRevision = itemsRevision
                tryLocatePending()
                if (pendingLocatePath == null) break
                snapshotFlow { Triple(itemsRevision, endReached, loading) }
                    .first { (revision, finished, isLoading) ->
                        revision != previousRevision || (finished && !isLoading)
                    }
            }
        }
        LaunchedEffect(pendingScrollRestore, itemsRevision) {
            val restore = pendingScrollRestore ?: return@LaunchedEffect
            // Wait for the first page before applying a restored/reset position. Calling
            // scrollToItem while the list is still empty leaves rememberLazyListState's
            // previously saved tail position in place when the rows arrive.
            if (page == 0 && !endReached) return@LaunchedEffect
            if (items.isEmpty()) {
                pendingScrollRestore = null
                return@LaunchedEffect
            }
            val maxIndex = (items.size - 1).coerceAtLeast(0)
            listState.scrollToItem(restore.first.coerceIn(0, maxIndex), restore.second.coerceAtLeast(0))
            pendingScrollRestore = null
        }

        val cacheRevision by FilesPageMemoryCache.revision.collectAsState()
        val selectedIndex = CATEGORIES.indexOfFirst { it.second == categoryFilter }.coerceAtLeast(0)
        val pager = rememberPagerState(initialPage = selectedIndex, pageCount = { CATEGORIES.size })
        val scope = rememberCoroutineScope()
        val categoryRequesters = remember { List(CATEGORIES.size) { BringIntoViewRequester() } }
        LaunchedEffect(pager.currentPage) {
            categoryRequesters[pager.currentPage].bringIntoView()
        }
        LaunchedEffect(pager.settledPage) { if (searchKey == null) selectCategory(pager.settledPage) }
        LaunchedEffect(categoryFilter) {
            val target = CATEGORIES.indexOfFirst { it.second == categoryFilter }.coerceAtLeast(0)
            if (!pager.isScrollInProgress && pager.currentPage != target) pager.scrollToPage(target)
        }
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CATEGORIES.forEachIndexed { index, category ->
                    val selected = pager.currentPage == index
                    Text(category.first, modifier = Modifier.bringIntoViewRequester(categoryRequesters[index]).background(if (selected) Color(0xFFE4EBFF) else Color(0xFFF1F1F1), RoundedCornerShape(16.dp))
                        .clickable { scope.launch { pager.animateScrollToPage(index) } }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                        color = if (selected) Color(0xFF386BDB) else Color(0xFF666666), fontSize = 13.sp)
                }
            }
            HorizontalPager(
                state = pager,
                modifier = Modifier.weight(1f),
                beyondViewportPageCount = 1,
                flingBehavior = PagerDefaults.flingBehavior(state = pager, snapPositionalThreshold = 0.1f),
                userScrollEnabled = searchKey == null && !selectMode,
            ) { index ->
                val active = index == selectedIndex
                val snapshot = remember(cacheRevision, currentDir, sortKey, sortAsc, index) {
                    cred?.let { FilesPageMemoryCache.find(it.bduss, currentDir, sortKey, sortAsc, CATEGORIES[index].second) }
                }
                val rows = if (active) visibleItems else snapshot?.items.orEmpty()
                val adjacentState = rememberLazyListState()
                PageFadeContainer(fadeTransition, Modifier.fillMaxSize()) {
                    if (!active && snapshot == null) {
                        androidx.compose.foundation.layout.Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("加载中…", color = Color.Gray, fontSize = 13.sp)
                        }
                    } else {
                        LazyColumn(
                            state = if (active) listState else adjacentState,
                            modifier = Modifier.fillMaxSize().nestedScroll(rememberNestedScrollInteropConnection()),
                        ) {
                            itemsIndexed(rows, key = { _, entry -> entry.fsId }) { _, entry -> FileRow(entry) }
                            if (active && listFooterVisible) {
                                item(key = "files-pagination-footer") {
                                    if (preservingListDuringRefresh || preservingListDuringNavigation) {
                                        Spacer(Modifier.fillMaxWidth().height(48.dp))
                                    } else if (endReached) {
                                        Text("— 已到末尾 —", Modifier.fillMaxWidth().padding(vertical = 12.dp), color = Color.Gray, fontSize = 12.sp, textAlign = TextAlign.Center)
                                    } else {
                                        TextButton(if (loading) "加载中…" else "加载更多", { if (!loading) loadNextPage() }, modifier = Modifier.fillMaxWidth(), enabled = !loading)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val choice = choiceDialog
        WindowDialog(
            show = choice != null,
            title = choice?.title.orEmpty(),
            summary = "",
            onDismissRequest = {
                choiceDialog = null
                choice?.onCancel?.invoke()
            },
        ) {
            Column(Modifier.fillMaxWidth().heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                choice?.options?.forEachIndexed { index, option ->
                    TextButton(
                        option,
                        {
                            choiceDialog = null
                            choice.onSelect(index)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton("取消", {
                        choiceDialog = null
                        choice?.onCancel?.invoke()
                    })
                }
            }
        }
        val confirm = confirmDialog
        PcsConfirmDialog(
            show = confirm != null,
            title = confirm?.title.orEmpty(),
            message = confirm?.message.orEmpty(),
            confirmLabel = confirm?.confirmLabel ?: "确定",
            onConfirm = { confirmDialog = null; confirm?.onConfirm?.invoke() },
            onDismiss = { confirmDialog = null; confirm?.onCancel?.invoke() },
        )
        val input = inputDialog
        WindowDialog(
            show = input != null,
            title = input?.title.orEmpty(),
            summary = null,
            insideMargin = DpSize(20.dp, 16.dp),
            outsideMargin = DpSize(16.dp, 72.dp - 60.dp * dialogImeFraction),
            onDismissRequest = { inputDialog = null; dialogImeFraction = 0f },
        ) {
            TrackDialogIme()
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                TextField(
                    inputDialogDraft,
                    { inputDialogDraft = it },
                    label = input?.label.orEmpty(),
                    useLabelAsPlaceholder = true,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = if (input?.isCreateFolder == true) Arrangement.Center else Arrangement.End) {
                    if (input?.isCreateFolder != true) TextButton("取消", { inputDialog = null })
                    TextButton("确定", {
                        val value = inputDialogDraft
                        inputDialog = null
                        input?.onSubmit?.invoke(value)
                    })
                }
            }
        }
        val share = shareDialog
        WindowDialog(
            show = share != null,
            title = share?.title.orEmpty(),
            summary = "选择有效期，提取码留空时自动生成。",
            onDismissRequest = { shareDialog = null },
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("有效期")
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    sharePeriodOptions.forEachIndexed { index, label ->
                        TextButton(if (index == sharePeriodIndex) "$label ✓" else label, { sharePeriodIndex = index })
                    }
                }
                TextField(
                    sharePasswordDraft,
                    { sharePasswordDraft = it.filter(Char::isLetterOrDigit).take(4) },
                    label = "提取码（留空自动生成 4 位）",
                    useLabelAsPlaceholder = true,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton("取消", { shareDialog = null })
                    TextButton("生成分享", {
                        val pwd = sharePasswordDraft.ifBlank { randomPwd() }
                        if (!PWD_REGEX.matches(pwd)) {
                            toast("提取码须为 4 位字母或数字")
                        } else {
                            val period = sharePeriodValues[sharePeriodIndex]
                            shareDialog = null
                            share?.onSubmit?.invoke(period, pwd)
                        }
                    })
                }
            }
        }
        WindowDialog(
            show = openingProgress != null,
            title = "缓存后打开",
            summary = openingProgress.orEmpty(),
            onDismissRequest = {},
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
                TextButton("取消", { cancelOpening() })
            }
        }
        val picker = netdirPicker
        WindowDialog(
            show = picker != null,
            title = picker?.title.orEmpty(),
            summary = "目标：$pickerDir（点目录进入下级）",
            onDismissRequest = {
                netdirPicker = null
                picker?.onCancel?.invoke()
            },
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton("回根目录", { loadPickerDir("/") })
                    TextButton("上一级", { loadPickerDir(parentOf(pickerDir)) })
                    TextButton("刷新", { loadPickerDir(pickerDir) })
                }
                when {
                    pickerLoading -> Text("正在读取目录…", Modifier.padding(vertical = 12.dp))
                    pickerError != null -> Text("加载失败：${pickerError}", Modifier.padding(vertical = 12.dp))
                    pickerEntries.isEmpty() -> Text("此目录下没有可选子目录", Modifier.padding(vertical = 12.dp))
                    else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                        itemsIndexed(pickerEntries, key = { _, entry -> entry.fsId }) { _, entry ->
                            TextButton(
                                "📁  ${entry.filename}",
                                { loadPickerDir(entry.path) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton("取消", {
                        netdirPicker = null
                        picker?.onCancel?.invoke()
                    })
                    TextButton("新建文件夹", {
                        promptCreateFolderIn(pickerDir) { loadPickerDir(pickerDir) }
                    })
                    TextButton(picker?.positiveLabel ?: "确定", {
                        netdirPicker = null
                        picker?.onPicked?.invoke(pickerDir)
                    })
                }
            }
        }
    }

    private fun showChoices(
        title: String,
        options: List<String>,
        onCancel: () -> Unit = {},
        onSelect: (Int) -> Unit,
    ) {
        choiceDialog = ChoiceDialogState(title, options, onSelect, onCancel)
    }

    @Composable
    private fun FileRow(entry: FileEntry) {
        val encFile = !entry.isDir && EncryptionNaming.isEncryptedFileName(entry.filename)
        val encDir = entry.isDir && EncryptionNaming.isEncryptedFolderName(entry.filename)
        val mapping = if (encFile) mappingStore.find(entry.filename) else null
        val icon = when {
            selectMode && selectedIds.contains(entry.fsId) -> "☑"
            selectMode -> "☐"
            encFile || encDir -> "🔒"
            entry.isDir -> "📁"
            else -> "📄"
        }
        val url = entry.thumbnailUrl?.takeIf {
            !entry.isDir && !encFile && PreviewSupport.hasThumbnail(entry.filename) && it.isNotBlank()
        }
        val thumbnail = remember(entry.fsId, url) { mutableStateOf<Bitmap?>(null) }
        LaunchedEffect(entry.fsId, url) {
            if (url != null) {
                thumbnail.value = runCatching {
                    withContext(Dispatchers.IO) {
                        ThumbnailCache.load(this@FilesActivity, url, settingsStore.load().cacheThumbnails)
                    }
                }.getOrNull()
            }
        }
        val meta = when {
            entry.isDir -> "更新时间：${formatEpochSec(entry.serverMtime)}" + if (encDir) " · 🔒加密目录" else ""
            mapping != null -> "${humanSize(mapping.fileSize)} · 🔒已加密（原名 ${mapping.originalName}）· ${formatEpochSec(entry.serverMtime)}"
            encFile -> "${humanSize(entry.size)} · 🔒加密·本机无映射 · ${formatEpochSec(entry.serverMtime)}"
            else -> "${humanSize(entry.size)} · ${formatEpochSec(entry.serverMtime)}"
        }
        Card(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp).combinedClickable(
                onClick = { if (selectMode) toggleSelect(entry) else onItemClick(entry) },
                onLongClick = { if (selectMode) toggleSelect(entry) else showEntryActions(entry) },
            ),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val bitmap = thumbnail.value
                if (bitmap != null) Image(bitmap.asImageBitmap(), contentDescription = null, modifier = Modifier.size(36.dp), contentScale = ContentScale.Crop)
                else Text(icon, Modifier.size(36.dp).padding(top = 3.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(mapping?.originalName ?: entry.filename, Modifier.fillMaxWidth())
                    Text(meta, Modifier.fillMaxWidth(), fontSize = 12.sp, color = Color.Gray)
                }
            }
        }
    }

    private fun refreshFileList() {
        itemsRevision++
    }
}
