package com.baidupcs.rust.transfer

import android.annotation.SuppressLint
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.core.ShareContext
import com.baidupcs.rust.core.ShareEntry
import com.baidupcs.rust.data.ArchiveVisibility
import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.data.SafCopy
import com.baidupcs.rust.data.SettingsStore
import com.baidupcs.rust.download.DownloadRepository
import com.baidupcs.rust.download.DownloadRequest
import com.baidupcs.rust.files.FilesActivity
import com.baidupcs.rust.ui.BackgroundPower
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.PcsConfirmDialog
import com.baidupcs.rust.ui.humanSize
import java.io.File
import com.baidupcs.rust.log.Logger
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.window.WindowDialog

private const val TAG = "ShareTransferActivity"

/**
 * 分享转存页：粘贴分享链接（+提取码）→ 预览分享内文件 → 在分享里浏览/多选 → 选自己网盘的目标目录 →
 * 转存，并可选「转存后同时下载到本机」。
 *
 * 姿态与上传/下载切片一致：**零改后端**——所有分享能力复用核心既有的 `netdisk::share` 策略层
 * （经 [CoreBridge.sharePreviewCore]/[shareListDirCore]/[shareTransferCore] 三个薄封装 FFI），个人版/企业版
 * 差异由核心内化，本页只编排交互。「下载到本机」直接复用已验收的下载前台服务链（§5，喂 [DownloadRepository]），
 * 不在本页重跑下载逻辑。
 *
 * 状态：预览拿到 [ShareContext] 后全程持有，浏览子目录与转存都靠它回传，不重复访问分享页。
 */
class ShareTransferController(private val activity: BaseActivity, initialLink: String = "", private val onFocusChange: (Boolean) -> Unit = {}, private val onClose: () -> Unit) {
    private val pageScope get() = activity.pageScope
    private val isFinishing get() = activity.isFinishing
    private val isDestroyed get() = activity.isDestroyed
    private fun toast(message: String) = activity.toast(message)
    private fun runOnUiThread(action: () -> Unit) = activity.runOnUiThread(action)
    private lateinit var credentialsStore: CredentialsStore
    private lateinit var settingsStore: SettingsStore
    private var cred: BaiduCredentials? = null

    // 顶部输入
    private val linkValue = TextFieldState(initialLink)
    private val passwordValue = TextFieldState()
    private var linkFocused by mutableStateOf(false)
    private var passwordFocused by mutableStateOf(false)
    private var statusText by mutableStateOf("粘贴分享链接后点「预览分享」")

    // 预览后出现的浏览区
    private var browseVisible by mutableStateOf(false)
    private var pathText by mutableStateOf("")
    private var downloadLocal by mutableStateOf(false)
    private var selectionRevision by mutableStateOf(0)
    private var pickerVisible by mutableStateOf(false)
    private var pickerStatus by mutableStateOf("")
    private var pickerLoading by mutableStateOf(false)
    private val pickerEntries = mutableStateListOf<com.baidupcs.rust.core.FileEntry>()
    private var newFolderVisible by mutableStateOf(false)
    private var newFolderName by mutableStateOf("")

    /** 预览拿到的分享态；null = 尚未预览成功 */
    private var ctx: ShareContext? = null

    /** 当前浏览的分享内目录（预览时为分享根） */
    private var currentShareDir = "/"

    /** 分享根标签（来自预览 share_root_path，缺省 "/"）；根列表分页靠 shareListRootCore，不再缓存首页 */
    private var shareRoot = "/"

    private val entries = mutableStateListOf<ShareEntry>()

    /** 当前视图已加载的原始项（接口返回顺序）；[entries] 是其目录置顶重排后的展示序 */
    private val rawView = ArrayList<ShareEntry>()

    // —— 分享列表分页状态（根 / 子目录共用，解决「单页 300 不分页」）——
    /** 当前视图已加载页数（从 1 起） */
    private var page = 1
    /** 是否还有下一页（按「上次返回是否满 [num]」判） */
    private var hasMore by mutableStateOf(false)
    /** 当前视图是否为分享根（决定「加载更多」走 shareListRootCore 还是 shareListDirCore） */
    private var viewIsRoot = true
    /** 「加载更多」进行中标记，防重入 */
    private var loadingMore by mutableStateOf(false)

    /** 已选中项（fsId → 条目），跨目录浏览保持；转存按插入顺序传给核心，与返回的 transferredPaths 对齐 */
    private val selected = LinkedHashMap<Long, ShareEntry>()


    /** 目标目录弹框当前浏览的网盘目录（仅弹框存续期用） */
    private var pickerDir = "/"

    /** 一次浏览最多取的条目数（分享列表接口单页上限内的安全值） */
    private val num = 300

    init {
        credentialsStore = CredentialsStore(activity)
        settingsStore = SettingsStore(activity)
        cred = credentialsStore.load()
        if (cred == null) statusText = "未登录：请先回首页完成登录后再转存"
    }

    @Composable
    fun Page() {
        val selectedCount = selectionRevision.let { selected.size }
        Column(
            Modifier.fillMaxWidth().heightIn(max = 500.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            TextField(
                state = linkValue,
                label = "分享链接",
                useLabelAsPlaceholder = true,
                lineLimits = TextFieldLineLimits.SingleLine,
                modifier = Modifier.fillMaxWidth().onFocusChanged {
                    linkFocused = it.isFocused
                    onFocusChange(linkFocused || passwordFocused)
                },
            )
            TextField(
                state = passwordValue,
                label = "提取码（可留空）",
                useLabelAsPlaceholder = true,
                lineLimits = TextFieldLineLimits.SingleLine,
                modifier = Modifier.fillMaxWidth().onFocusChanged {
                    passwordFocused = it.isFocused
                    onFocusChange(linkFocused || passwordFocused)
                },
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                TextButton("预览分享", { doPreview() })
            }
            if (statusText != "粘贴分享链接后点「预览分享」") Text(statusText)
            if (browseVisible) {
                Card(Modifier.fillMaxWidth()) { Text(pathText, Modifier.padding(12.dp)) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton("回分享根", { goShareRoot() })
                    TextButton("上一级", { goUpOneLevel() })
                    TextButton("刷新", { loadShareDir(currentShareDir) })
                    if (hasMore || loadingMore) TextButton(if (loadingMore) "加载中…" else "加载更多（已 ${rawView.size} 项）", { loadMore() }, enabled = hasMore && !loadingMore)
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    items(entries, key = { it.fsId }) { entry -> ShareEntryCard(entry) }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("转存后同时下载到本机（仅文件）")
                    Switch(checked = downloadLocal, onCheckedChange = { downloadLocal = it })
                }
                TextButton("选目标目录并转存（已选 $selectedCount 项）", { promptTransferTarget() }, enabled = selectedCount > 0)
            }
        }
        WindowDialog(
            show = pickerVisible,
            title = "选择转存目标目录（我的网盘）",
            summary = "转存到：$pickerDir\n$pickerStatus",
            onDismissRequest = { pickerVisible = false },
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton("回根目录", { loadPickerDir("/") })
                    TextButton("上一级", { loadPickerDir(parentOf(pickerDir)) })
                    TextButton("刷新", { loadPickerDir(pickerDir) })
                }
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp).padding(vertical = 4.dp)) {
                    items(pickerEntries, key = { it.fsId }) { folder ->
                        Card(Modifier.fillMaxWidth()) {
                            TextButton("📁 ${folder.filename}", { loadPickerDir(folder.path) }, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton("新建文件夹", { newFolderName = ""; newFolderVisible = true })
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton("取消", { pickerVisible = false })
                        TextButton(if (pickerLoading) "读取中…" else "转存到此目录", {
                            pickerVisible = false
                            doTransfer(pickerDir)
                        }, enabled = !pickerLoading)
                    }
                }
            }
        }
        PcsConfirmDialog(
            show = newFolderVisible,
            title = "在 $pickerDir 下新建文件夹",
            message = "名称不能包含 /。",
            confirmLabel = "创建",
            onConfirm = { newFolderVisible = false; createNetdiskFolder() },
            onDismiss = { newFolderVisible = false },
            content = {
                TextField(newFolderName, { newFolderName = it }, label = "文件夹名称", useLabelAsPlaceholder = true, singleLine = true, modifier = Modifier.fillMaxWidth())
            },
        )
    }

    @Composable
    private fun ShareEntryCard(entry: ShareEntry) {
        val selectedNow = selectionRevision.let { selected.containsKey(entry.fsId) }
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Checkbox(
                    state = if (selectedNow) ToggleableState.On else ToggleableState.Off,
                    onClick = { toggleSelection(entry, !selectedNow) },
                )
                Column(Modifier.weight(1f).padding(vertical = 3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text((if (entry.isDir) "📁 " else "📄 ") + entry.name)
                    Text(if (entry.isDir) "目录" else humanSize(entry.size))
                }
                if (entry.isDir) TextButton("进入", { loadShareDir(entry.path) })
            }
        }
    }

    private fun toggleSelection(entry: ShareEntry, checked: Boolean) {
        if (checked) selected[entry.fsId] = entry else selected.remove(entry.fsId)
        selectionRevision++
    }

    /** 逐级上跳回分享根。 */


    /**
     * 逐级上跳。个人版条目路径在 `/sharelink<uk>-<shareid>/…` 命名空间、apaas 在原生路径，
     * 逐级 parentOf 到顶都会落到 `/`——而 `/` 不是合法的子目录请求（个人版 `dir=/` 会被百度判错、
     * apaas 虽归一为根但无谓再请求）。故到顶统一走 [goShareRoot] 用预览缓存回根，继不发 `dir=/`；
     * 已在分享根（缓存态）返回 false 交基类 finish。
     */
    private fun goUpOneLevel(): Boolean {
        if (ctx == null || currentShareDir == shareRoot) return false
        val parent = parentOf(currentShareDir)
        if (parent == "/" || parent.isEmpty() || parent == shareRoot) goShareRoot()
        else loadShareDir(parent)
        return true
    }

    // ---------------------------------------------------------------- 预览

    @SuppressLint("SetTextI18n")
    private fun doPreview() {
        val c = cred ?: run { toast("未登录"); return }
        val url = linkValue.text.toString().trim()
        if (url.isEmpty()) {
            toast("请粘贴分享链接")
            return
        }
        val pwd = passwordValue.text.toString().trim().takeIf { it.isNotEmpty() }
        statusText = "正在解析并预览分享…"
        pageScope.launch {
            val filled = CoreBridge.ensureUid(c, credentialsStore)
            cred = filled
            val result = runCatching { CoreBridge.sharePreviewCore(filled, url, pwd) }
            if (isFinishing || isDestroyed) return@launch
            result.exceptionOrNull()?.let {
                Logger.e(TAG, "转存：预览分享失败", it)
                statusText = "预览失败：${it.message?.take(200) ?: "未知错误"}"
                return@launch
            }
            val preview = result.getOrThrow()
            ctx = preview.context
            selected.clear()
            selectionRevision++
            shareRoot = preview.shareRootPath ?: "/"
            currentShareDir = shareRoot
            browseVisible = true
            pathText = "分享目录：$shareRoot（点目录进入下级，勾选加入转存）"
            statusText = "已预览：根目录 ${preview.files.size} 项，勾选要转存的项后点「选目标目录并转存」" +
                (preview.shareRootPath?.let { "（分享根：$it）" } ?: "") +
                (if (preview.files.size == num) "（满 300 项，可「加载更多」翻页）" else "")
            // 根列表首页随预览返回，无需再请求；分页状态按首页是否满 num 起算
            showFirstPage(preview.files, isRoot = true)
        }
    }

    /** 回到分享根：重取根首页（分页需在根视图下自洽，仅缓存首页无法支撑「加载更多」的页码） */
    private fun goShareRoot() = loadRoot()

    @SuppressLint("SetTextI18n")
    private fun loadRoot() {
        val c = cred ?: return
        val context = ctx ?: return
        currentShareDir = shareRoot
        pathText = "分享目录：$shareRoot（点目录进入下级，勾选加入转存）"
        statusText = "加载分享根…"
        pageScope.launch {
            val result = runCatching { CoreBridge.shareListRootCore(c, context, 1, num) }
            if (isFinishing || isDestroyed) return@launch
            result.exceptionOrNull()?.let {
                Logger.e(TAG, "转存：加载分享列表失败", it)
                statusText = "加载失败：${it.message?.take(160) ?: "未知错误"}"
                return@launch
            }
            val list = result.getOrThrow()
            showFirstPage(list, isRoot = true)
            statusText = "$shareRoot —— ${list.size} 项" + (if (hasMore) "（可加载更多）" else "")
        }
    }

    // ---------------------------------------------------------------- 浏览子目录

    @SuppressLint("SetTextI18n")
    private fun loadShareDir(dir: String) {
        val c = cred ?: return
        val context = ctx ?: return
        // 目标即分享根：走根分页接口（个人版根不是可列的 list_dir 路径）
        if (dir == shareRoot) {
            loadRoot()
            return
        }
        currentShareDir = dir
        pathText = "分享目录：$dir（点目录进入下级，勾选加入转存）"
        statusText = "加载中…"
        pageScope.launch {
            val result = runCatching { CoreBridge.shareListDirCore(c, context, dir, 1, num) }
            if (isFinishing || isDestroyed) return@launch
            result.exceptionOrNull()?.let {
                Logger.e(TAG, "转存：加载分享列表失败", it)
                statusText = "加载失败：${it.message?.take(160) ?: "未知错误"}"
                return@launch
            }
            val list = result.getOrThrow()
            showFirstPage(list, isRoot = false)
            statusText = "$dir —— ${list.size} 项" + (if (hasMore) "（可加载更多）" else "")
        }
    }

    /** 首页/新视图：重置分页状态并用 [list] 作为当前视图已加载项 */
    private fun showFirstPage(list: List<ShareEntry>, isRoot: Boolean) {
        rawView.clear()
        rawView.addAll(list)
        viewIsRoot = isRoot
        page = 1
        hasMore = list.size == num
        loadingMore = false
        resortEntries()
    }

    /** 追加一页：累加进当前视图、页码 +1、按本页是否满 [num] 决定还有没有下一页 */
    private fun appendPage(list: List<ShareEntry>) {
        rawView.addAll(list)
        page += 1
        hasMore = list.size == num
        loadingMore = false
        resortEntries()
    }

    /** 目录置顶稳定重排已加载项到展示序（翻页追加后不让目录散落到文件后面） */
    private fun resortEntries() {
        entries.clear()
        entries.addAll(rawView.sortedByDescending { it.isDir })
    }

    /** 拉下一页：根走 [CoreBridge.shareListRootCore]、子目录走 [CoreBridge.shareListDirCore]，追加到当前视图 */
    @SuppressLint("SetTextI18n")
    private fun loadMore() {
        if (!hasMore || loadingMore) return
        val c = cred ?: return
        val context = ctx ?: return
        loadingMore = true
        val nextPage = page + 1
        pageScope.launch {
            val result = runCatching {
                if (viewIsRoot) CoreBridge.shareListRootCore(c, context, nextPage, num)
                else CoreBridge.shareListDirCore(c, context, currentShareDir, nextPage, num)
            }
            if (isFinishing || isDestroyed) return@launch
            result.exceptionOrNull()?.let {
                loadingMore = false
                Logger.e(TAG, "转存：加载分享列表失败", it)
                statusText = "加载失败：${it.message?.take(160) ?: "未知错误"}"
                return@launch
            }
            val list = result.getOrThrow()
            appendPage(list)
            val where = if (viewIsRoot) shareRoot else currentShareDir
            statusText = "$where —— 已加载 ${rawView.size} 项" + (if (hasMore) "" else "（已到末尾）")
        }
    }

    // ---------------------------------------------------------------- 目标目录选择（自己网盘）

    /** 打开 Miuix 目标目录选择器；每次从根开始，只允许选择普通目录。 */
    private fun promptTransferTarget() {
        if (selected.isEmpty()) {
            toast("请先勾选要转存的项")
            return
        }
        pickerDir = "/"
        pickerVisible = true
        loadPickerDir("/")
    }

    private fun loadPickerDir(dir: String) {
        val c = cred ?: return
        pickerDir = dir
        pickerLoading = true
        pickerStatus = "正在读取目录…"
        pickerEntries.clear()
        pageScope.launch {
            val settings = settingsStore.load()
            val result = runCatching {
                CoreBridge.listFilesCore(c, dir, 1, num).filter { it.isDir }
                    .let { ArchiveVisibility.filterPickerDirs(it, settings) }
            }
            if (isFinishing || isDestroyed) return@launch
            pickerLoading = false
            result.onSuccess { dirs ->
                pickerEntries.addAll(dirs)
                pickerStatus = if (dirs.isEmpty()) "此目录下没有可选子目录" else "点目录继续浏览；当前路径可直接作为转存目标"
            }.onFailure { error ->
                Logger.e(TAG, "转存：目标目录加载失败", error)
                pickerStatus = "加载失败：${error.message?.take(120) ?: "未知错误"}"
            }
        }
    }

    /** 在网盘当前选择目录下新建文件夹；成功后就地刷新目录。 */
    private fun createNetdiskFolder() {
        val c = cred ?: return
        val parent = pickerDir
        // 同目标目录选择器：备份目录是 App 托管的存档位，「删除备份」会整目录递归删，不允许在其下新建
        if (ArchiveVisibility.isProtectedSubtree(parent, settingsStore.load())) {
            toast("不能在备份目录内新建目录")
            return
        }
        val name = newFolderName.trim().replace("/", "")
        if (name.isEmpty()) { toast("名称不能为空"); return }
        val path = if (parent == "/") "/$name" else "$parent/$name"
        pageScope.launch {
            val filled = CoreBridge.ensureUid(c, credentialsStore)
            cred = filled
            val result = runCatching { CoreBridge.createFolderCore(filled, path) }
            if (isFinishing || isDestroyed) return@launch
            result.onSuccess {
                com.baidupcs.rust.files.FilesPageMemoryCache.invalidate()
                toast("已创建 $path")
                loadPickerDir(parent)
            }.onFailure { error ->
                Logger.e(TAG, "转存：新建目录失败", error)
                toast("新建失败：${error.message?.take(120) ?: "未知错误"}")
            }
        }
    }

    // ---------------------------------------------------------------- 转存 + 可选下载

    @SuppressLint("SetTextI18n")
    private fun doTransfer(targetDir: String) {
        val c = cred ?: return
        val context = ctx ?: return
        val picked = ArrayList(selected.values)
        val fsIds = picked.map { it.fsId }
        statusText = "正在转存 ${picked.size} 项到 $targetDir…"
        pageScope.launch {
            val filled = CoreBridge.ensureUid(c, credentialsStore)
            cred = filled
            val result = runCatching {
                CoreBridge.shareTransferCore(filled, context, fsIds, targetDir) { percent ->
                    // 回调在 Rust 工作线程（核心轮询 taskquery 的 running 时发出），刷 UI 须切回主线程
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            statusText = "正在转存 ${picked.size} 项到 $targetDir… ${percent.coerceAtMost(100u)}%"
                        }
                    }
                }
            }
            if (isFinishing || isDestroyed) return@launch
            result.exceptionOrNull()?.let {
                Logger.e(TAG, "转存失败", it)
                statusText = "转存失败：${it.message?.take(200) ?: "未知错误"}"
                return@launch
            }
            val outcome = result.getOrThrow()
            if (!outcome.success) {
                statusText = "转存失败：${outcome.error ?: "百度未返回成功"}"
                return@launch
            }
            // 转存会新增云端文件；缓存的目录快照必须作废，避免返回网盘页展示旧目录。
            com.baidupcs.rust.files.FilesPageMemoryCache.invalidate()
            // 转存已成功：清空选择，避免同页二次点「转存」重复转存已选项（ondup=newcopy 会生成副本）
            selected.clear()
            selectionRevision++
            val paths = outcome.transferredPaths
            if (paths.isEmpty()) {
                statusText = "已转存到 $targetDir（百度未回传成品路径）"
                toast("转存完成")
                onClose()
                return@launch
            }
            // 反查每个选中项的成品路径：优先按 from_paths（分享内原路径，与 ShareEntry.path 同源）精确匹配，
            // 下标对齐仅在「项数相等」时兜底——百度对 transferred 顺序无强契约，纯下标会名实错位。
            val fromTo = outcome.fromPaths.zip(paths).associate { (f, t) -> f to t }
            val aligned = paths.size == picked.size
            fun transferredFor(i: Int, item: ShareEntry): String? =
                fromTo[item.path] ?: if (aligned) paths.getOrNull(i) else null
            // 仅文件项可本机下载（单文件引擎不下转存的目录）；记录 (成品路径, 原始大小)
            val fileResults = ArrayList<Pair<String, Long>>()
            picked.forEachIndexed { i, item ->
                if (item.isDir) return@forEachIndexed
                val remote = transferredFor(i, item) ?: return@forEachIndexed
                fileResults += remote to item.size
            }
            val wantDownload = downloadLocal
            var downloaded = 0
            if (wantDownload && fileResults.isNotEmpty()) {
                ensureNotificationPermission()
                for ((remote, size) in fileResults) {
                    if (enqueueLocalDownload(filled, remote, size)) downloaded++
                }
            }
            statusText = buildString {
                append("已转存 ${paths.size} 项到 $targetDir")
                if (wantDownload && downloaded > 0) append("；已加入 $downloaded 个下载任务（见下载列表/通知栏）")
                else if (downloadLocal && fileResults.size < picked.count { !it.isDir })
                    append("；部分项转存返回与选择不符，未自动下载")
            }
            toast("转存完成")
            onClose()
        }
    }

    /**
     * 转存后把某个网盘成品路径加入既有下载链（复用 §5 下载前台服务）。字段计算与
     * [FilesActivity] 的下载发起同源（官方直写/SAF 中转判定、resume 快照、wal 命名）。
     * 目标名占用时加后缀另存（转存成品一般不与本机同名件冲突，此处仅兜底）。
     */
    private fun enqueueLocalDownload(c: BaiduCredentials, remotePath: String, size: Long): Boolean {
        val s = settingsStore.load()
        val official = s.officialDownload && SafCopy.isAllFilesAccessGranted()
        val absDir = if (official && s.downloadTreeUri != null) SafCopy.treeUriToAbsolutePath(s.downloadTreeUri) else null
        val viaDirectWrite = official && absDir != null
        val destDir: File = if (viaDirectWrite) {
            File(absDir).apply { mkdirs() }
        } else {
            activity.getExternalFilesDir("Download") ?: activity.getExternalFilesDir(null) ?: return false
        }
        // 目标名取成品 basename（百度重名会改名，用原选项名会与远端成品不符）
        val name = remotePath.substringAfterLast('/').ifBlank { "download_${System.currentTimeMillis()}" }
        val destFile = uniqueFile(destDir, name)
        val resume = s.resumeDownload
        val walDir = if (resume) File(activity.filesDir, "downloads_resume").apply { mkdirs() }.absolutePath else ""
        val resumeId = if (resume) "dl_" + md5Hex(remotePath) else ""
        // 主键走与浏览页同源的选型（未完成同键替换、已完成另起 #n），避免覆盖既有下载记录索引
        val taskId = DownloadRepository.nextTaskId(remotePath)
        DownloadRepository.submit(
            activity,
            DownloadRequest(
                id = taskId,
                cred = c,
                remotePath = remotePath,
                filename = name,
                localPath = destFile.absolutePath,
                totalSize = size,
                fsId = 0,
                viaDirectWrite = viaDirectWrite,
                treeUri = s.downloadTreeUri,
                resumeEnabled = resume,
                resumeId = resumeId,
                walDir = walDir,
                overwrite = false,
            ),
        )
        return true
    }

    // ---------------------------------------------------------------- 小工具

    /** `/a/b` → `/a`；`/a` 与 `/` → `/`（与 [FilesActivity] 同源规则） */
    private fun parentOf(dir: String): String {
        val cut = dir.trimEnd('/').lastIndexOf('/')
        return if (cut <= 0) "/" else dir.trimEnd('/').substring(0, cut)
    }

    private fun uniqueFile(dir: File, name: String): File {
        if (!File(dir, name).exists()) return File(dir, name)
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var n = 1
        while (true) {
            val candidate = if (ext.isEmpty()) "$base($n)" else "$base($n).$ext"
            val f = File(dir, candidate)
            if (!f.exists()) return f
            n++
        }
    }

    private fun md5Hex(input: String): String =
        java.security.MessageDigest.getInstance("MD5")
            .digest(input.toByteArray())
            .joinToString("") { "%02x".format(it) }

    /** Android 13+ 发起转存/下载时申请通知权限；实现与「未授予也能跑、只是没通知」的取舍见 [BackgroundPower]。 */
    private fun ensureNotificationPermission() = BackgroundPower.ensureNotificationPermission(activity)

}
