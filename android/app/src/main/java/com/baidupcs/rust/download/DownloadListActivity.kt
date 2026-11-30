package com.baidupcs.rust.download

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.PcsConfirmDialog
import com.baidupcs.rust.ui.PcsMiuixTheme
import com.baidupcs.rust.ui.humanSize
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton

/**
 * 下载记录列表页：展示 [DownloadRepository] 里所有未删除的记录（跨进程重启由磁盘 hydrate 恢复）。
 *
 * 每条按阶段给动作：
 * - **进行中**（QUEUED/RUNNING）：「暂停」（引擎中止、半成品留在 `.downloading`+WAL）/「取消」（= 完成后的删除：删工件+移记录，二次确认）；
 * - **已暂停/中断可续传**（PAUSED/INTERRUPTED，开续传任务）：「继续」（原快照重新入队，核心据 `.downloading`+`.wal` 播种续传）/「删除」；
 * - **失败**（FAILED）：「重新下载」（先清半成品再从头下）/「删除」；
 * - **已完成**（SUCCESS/SUCCESS_DIRECT）：「删除」→ 若本地仍有成品，弹窗问「是否同时删除文件」
 *   （**不再提供「查看」**：页内查看器已按需求移除，看文件统一走浏览页的「打开」→ 系统查看器，见 §5J）；
 * - **拷贝收尾**（COPYING）：只读进度（成品已落盘，瞬时阶段不提供暂停/取消）。
 *
 * **删除=同步、先删文件后删记录**：动作发生时即时删文件，**确认工件确已消失才硬删记录**（顺序保证「文件先没、记录后删」，绝不自产游离）；
 * 删不掉（占用/权限）则报错、保留记录供用户重试。**不设后台 GC**。
 *
 * 列表和确认弹窗使用 Miuix Compose；任务数据与文件清理仍由原有 repository/helper 处理。
 */
class DownloadListActivity : BaseActivity() {

    private data class ConfirmActionState(
        val title: String,
        val message: String,
        val confirmLabel: String,
        val checkboxLabel: String? = null,
        val onConfirm: (Boolean) -> Unit,
    )

    private var confirmAction by mutableStateOf<ConfirmActionState?>(null)
    private var deleteLocalFiles by mutableStateOf(false)

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DownloadRepository.hydrate(this)
        handleAutoResume(intent)

        setContentView(ComposeView(this).apply {
            setContent { PcsMiuixTheme { DownloadListPage() } }
        })
    }

    /** 页面已在栈顶时通知点击走这里（Manifest singleTop + SINGLE_TOP），不重建、不堆叠 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAutoResume(intent)
    }

    /**
     * 暂停通知的 contentIntent 带着目标 id：进页即原快照重新入队自动续传（据 `.downloading`+`.wal` 播种）。
     * 只认「开了续传的 PAUSED」：关续传的暂停点继续会整份重下、INTERRUPTED/FAILED 需用户决断，都不擅自启动。
     */
    private fun handleAutoResume(intent: Intent?) {
        val id = intent?.getStringExtra(DownloadService.EXTRA_AUTO_RESUME) ?: return
        intent.removeExtra(DownloadService.EXTRA_AUTO_RESUME)
        val item = DownloadRepository.find(id) ?: return
        if (item.stage == DownloadStage.PAUSED && item.request.resumeEnabled) resume(item)
    }

    @Composable
    private fun DownloadListPage() {
        val list by DownloadRepository.items.collectAsState()
        var folderExpanded by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
        // 「打开」用的临时缓存任务不落盘、也不进这张表：它是可随时重下/清理的缓存，不是用户的下载记录
        // （进度只在发起页的「缓存后打开」对话框与通知栏可见）
        val visible = DownloadRepository.activePerTarget(list.filterNot { it.request.previewCache })
        // 单文件项与「文件夹卡片」归为可排序单元：活跃置顶、同层按 id/根路径倒序
        val (folderItems, singleItems) = visible.partition { it.request.folderRoot != null }
        val groups = folderItems.groupBy { it.request.folderRoot!! }
        val singles = singleItems.sortedWith(compareByDescending<DownloadItem> { it.stage.isActive }.thenByDescending { it.request.id })
        val orderedGroups = groups.entries.sortedWith(
            compareByDescending<Map.Entry<String, List<DownloadItem>>> { entry -> entry.value.any { it.stage.isActive } }
                .thenByDescending { it.key },
        )
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp)) {
            if (visible.isEmpty()) {
                Text("暂无下载记录", Modifier.padding(16.dp))
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(singles, key = { "single:${it.request.id}" }) { DownloadCard(it) }
                    items(orderedGroups, key = { "folder:${it.key}" }) { entry ->
                        val active = entry.value.any { it.stage.isActive }
                        val expanded = folderExpanded[entry.key] ?: active
                        DownloadFolderCard(
                            root = entry.key,
                            group = entry.value,
                            expanded = expanded,
                            onToggle = { folderExpanded = folderExpanded + (entry.key to !expanded) },
                        )
                    }
                }
            }
        }
        val dialog = confirmAction
        PcsConfirmDialog(
            show = dialog != null,
            title = dialog?.title.orEmpty(),
            message = dialog?.message.orEmpty(),
            confirmLabel = dialog?.confirmLabel ?: "确定",
            onConfirm = {
                confirmAction = null
                dialog?.onConfirm?.invoke(deleteLocalFiles)
            },
            onDismiss = { confirmAction = null },
            content = {
                dialog?.checkboxLabel?.let { label ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(label)
                        Checkbox(
                            state = if (deleteLocalFiles) ToggleableState.On else ToggleableState.Off,
                            onClick = { deleteLocalFiles = !deleteLocalFiles },
                        )
                    }
                }
            },
        )
    }

    @Composable
    private fun DownloadCard(item: DownloadItem) {
        ColumnCard {
            Text(item.request.filename)
            Text(statusLine(item))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                when (item.stage) {
                    DownloadStage.PAUSED, DownloadStage.INTERRUPTED -> TextButton("继续", { resume(item) })
                    DownloadStage.FAILED -> TextButton("重新下载", { redownload(item) })
                    DownloadStage.QUEUED, DownloadStage.RUNNING -> {
                        TextButton("暂停", { DownloadRepository.pause(item.request.id) })
                        TextButton("取消", { confirmCancel(item) })
                    }
                    else -> Unit
                }
                if (!item.stage.isActive) TextButton("删除", { delete(item) })
            }
        }
    }

    @Composable
    private fun ColumnCard(content: @Composable ColumnScope.() -> Unit) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp), content = content)
        }
    }

    @SuppressLint("SetTextI18n")
    private fun statusLine(item: DownloadItem): String {
        return when (item.stage) {
            DownloadStage.QUEUED -> "排队中"
            DownloadStage.RUNNING -> "下载中 ${item.percent}% · ${humanSize(item.downloaded)}/${humanSize(item.total)} · ${humanSize(item.speedBps)}/s"
            DownloadStage.COPYING -> "拷贝到自选目录…"
            DownloadStage.PAUSED -> item.message ?: "已暂停 ${item.percent}%（点「继续」断点续传）"
            DownloadStage.INTERRUPTED -> "未完成（可续传）${item.percent}%"
            DownloadStage.FAILED -> item.message ?: "下载失败"
            DownloadStage.SUCCESS, DownloadStage.SUCCESS_DIRECT ->
                "已完成" + (item.finalPath?.let { "\n$it" } ?: "")
        }
    }

    // ---------------------------------------------------------------- 文件夹卡片（递归下载的同组子任务聚合）

    /** 文件夹远端根路径的末段名（卡片标题用） */
    private fun folderNameOf(root: String): String =
        root.trimEnd('/').substringAfterLast('/').ifBlank { root }

    /** Miuix folder card for recursive downloads, preserving the existing expand/collapse preference. */
    @Composable
    private fun DownloadFolderCard(root: String, group: List<DownloadItem>, expanded: Boolean, onToggle: () -> Unit) {
        val hasActive = group.any { it.stage.isActive }
        ColumnCard {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("📁 ${folderNameOf(root)} · ${group.size} 个")
                TextButton(if (expanded) "收起" else "展开", onToggle)
            }
            Text(folderStatusLine(group))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (hasActive) TextButton("整组取消", { confirmCancelGroup(root, group) })
                else TextButton("整组删除", { confirmDeleteGroup(root, group) })
            }
            if (expanded) {
                Column(Modifier.padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    group.sortedWith(compareByDescending<DownloadItem> { it.stage.isActive }.thenByDescending { it.request.id })
                        .forEach { DownloadCard(it) }
                }
            }
        }
    }

    /** 卡片聚合状态行：活跃时给「下载中 x/N · 百分比 · 已下/总」；再附完成/失败/暂停计数。 */
    @SuppressLint("SetTextI18n")
    private fun folderStatusLine(group: List<DownloadItem>): String {
        val total = group.sumOf { it.total }
        val downloaded = group.sumOf { it.downloaded }
        val pct = if (total > 0) (downloaded * 100 / total).coerceIn(0L, 100L).toInt() else 0
        val active = group.count { it.stage.isActive }
        val done = group.count { it.stage == DownloadStage.SUCCESS || it.stage == DownloadStage.SUCCESS_DIRECT }
        val failed = group.count { it.stage == DownloadStage.FAILED }
        val paused = group.count { it.stage == DownloadStage.PAUSED || it.stage == DownloadStage.INTERRUPTED }
        return buildString {
            if (active > 0) append("下载中 $active/${group.size} \u00b7 $pct% \u00b7 ${humanSize(downloaded)}/${humanSize(total)}\n")
            append("完成 $done/${group.size}")
            if (failed > 0) append(" \u00b7 失败 $failed")
            if (paused > 0) append(" \u00b7 暂停/中断 $paused")
        }
    }

    /** 整组取消的二次确认（逐个对活跃子项 [DownloadRepository.cancel]，删半成品+移记录） */
    private fun confirmCancelGroup(root: String, group: List<DownloadItem>) {
        val active = group.filter { it.stage.isActive }
        if (active.isEmpty()) return
        confirmAction = ConfirmActionState(
            "取消整个文件夹",
            "确定取消「${folderNameOf(root)}」的 ${active.size} 个进行中下载？\n已下载进度作废，半成品将被删除且不可恢复。",
            "全部取消",
        ) { active.forEach { DownloadRepository.cancel(it.request.id) } }
    }

    /**
     * 整组删除的二次确认：已完成项可选「同时删除本地文件」（不勾只移记录、留用户文件）；
     * 未完成项总是先删半成品再移记录（与单条删除同语义）。逐子项处理，删不掉留记录重试。
     */
    private fun confirmDeleteGroup(root: String, group: List<DownloadItem>) {
        val hasFile = group.any { DownloadCleanup.hasDeletableFinal(DownloadRecord.fromItem(it)) }
        deleteLocalFiles = false
        confirmAction = ConfirmActionState(
            title = "删除整个文件夹",
            message = "确定删除「${folderNameOf(root)}」的全部 ${group.size} 条下载记录？",
            confirmLabel = "删除",
            checkboxLabel = if (hasFile) "同时删除本地文件" else null,
            onConfirm = { alsoDelete -> deleteGroup(group, alsoFiles = hasFile && alsoDelete) },
        )
    }

    /**
     * 逐子项删：已完成且不勾删文件 → 仅 [DownloadRepository.purgeNow] 留成品；否则先即时删内部工件
     * （已完成再删成品 File/SAF 文档），确认没了才移记录；任一删不掉计入 fail、保留记录供重试。
     */
    private fun deleteGroup(group: List<DownloadItem>, alsoFiles: Boolean) {
        var fail = 0
        for (item in group) {
            val r = DownloadRecord.fromItem(item)
            val done = item.stage == DownloadStage.SUCCESS || item.stage == DownloadStage.SUCCESS_DIRECT
            val gone = if (done && !alsoFiles) {
                true // 保留成品，仅移记录（已完成无遗留内部工件）
            } else {
                val internalsGone = DownloadCleanup.deleteAll(DownloadCleanup.ownedInternals(r))
                if (done) internalsGone && DownloadCleanup.deleteFinal(this, r) else internalsGone
            }
            if (gone) DownloadRepository.purgeNow(item.request.id) else fail++
        }
        if (fail > 0) toast("有文件删不掉（占用/权限），已保留 $fail 条记录可稍后重试")
        else toast("已删除该文件夹的下载记录")
    }

    /**
     * 取消的**二次确认**（删半成品+移记录，不可恢复）；确认后 [DownloadRepository.cancel]：
     * 在飞引擎翻 cancel 由 Service 删工件并移记录；排队无工件直接移记录。
     */
    private fun confirmCancel(item: DownloadItem) {
        confirmAction = ConfirmActionState(
            "取消下载",
            "确定取消下载「${item.request.filename}」？\n已下载进度作废，半成品文件将被删除且不可恢复。",
            "取消下载",
        ) { DownloadRepository.cancel(item.request.id) }
    }

    /** 继续（PAUSED/INTERRUPTED）：用记录里固化的原快照（同 localPath/resumeId/walDir）重新入队，核心据 `.downloading`+`.wal` 播种续传 */
    private fun resume(item: DownloadItem) {
        val cred = CredentialsStore(this).credForOwner(item.request.cred.uid) ?: item.request.cred
        DownloadRepository.submit(this, item.request.copy(cred = cred))
        toast("已继续下载")
    }

    /** 重新下载（FAILED）：先即时清掉本次失败留下的半成品（`.downloading`+`.wal`/`.meta`），再用原快照从头入队 */
    private fun redownload(item: DownloadItem) {
        DownloadCleanup.deleteAll(DownloadCleanup.ownedInternals(DownloadRecord.fromItem(item)))
        val cred = CredentialsStore(this).credForOwner(item.request.cred.uid) ?: item.request.cred
        DownloadRepository.submit(this, item.request.copy(cred = cred))
        toast("已清空半成品，重新加入下载队列")
    }

    /**
     * 删除：**追版本号全扫**——同目标（localPath）的所有版本记录一并清理，杜绝隐藏版本沦为游离文件。
     * 同步删除：逐版本**先即时删文件、确认工件确已消失后才 `purgeNow` 移除记录**；任一删不掉则报错、保留记录供重试。
     * - **只有「已完成」的记录才弹框确认**；未完成默认立即删内部工件（半成品+记账）、不弹框；
     * - 已完成弹框可勾「同时删除本地文件」：选中则连成品（File 与 SAF 文档两路）一起删，不勾则仅移出记录、保留用户文件。
     */
    private fun delete(item: DownloadItem) {
        val group = DownloadRepository.versionsOf(DownloadRepository.items.value, item.request.localPath)
        if (!isDone(item.stage)) {
            // 未完成：逐版本即时删内部工件（半成品+记账），确认没了才硬删记录；删不掉留记录重试
            group.forEach { g ->
                if (DownloadCleanup.deleteAll(DownloadCleanup.ownedInternals(DownloadRecord.fromItem(g)))) {
                    DownloadRepository.purgeNow(g.request.id)
                } else {
                    toast("有文件删不掉（占用/权限），已保留记录，可稍后重试")
                }
            }
            return
        }
        // 已完成：弹框确认是否删除，并给「同时删除本地文件」勾选
        // hasFile：直写/私有成品看 File 存在；SAF 中转成品看有无文档 URI（中转后私有副本已删，光靠 File 看不到）
        val hasFile = group.any { DownloadCleanup.hasDeletableFinal(DownloadRecord.fromItem(it)) }
        deleteLocalFiles = false
        confirmAction = ConfirmActionState(
            title = "删除下载记录",
            message = "「${item.request.filename}」已完成。确定删除这条记录？",
            confirmLabel = "删除",
            checkboxLabel = if (hasFile) "同时删除本地文件（${item.request.filename}）" else null,
            onConfirm = { alsoDelete ->
                if (hasFile && alsoDelete) {
                    // 勾了删文件：逐版本即时删内部工件 + 成品（File 与 SAF 文档两路），确认全没了才硬删记录
                    group.forEach { g ->
                        val r = DownloadRecord.fromItem(g)
                        val gone = DownloadCleanup.deleteAll(DownloadCleanup.ownedInternals(r)) &&
                            DownloadCleanup.deleteFinal(this, r)
                        if (gone) DownloadRepository.purgeNow(g.request.id)
                        else toast("有文件删不掉（占用/权限），已保留记录，可稍后重试")
                    }
                } else {
                    // 未勾或无可删成品：用户文件保留，仅逐版本移出记录
                    group.forEach { DownloadRepository.purgeNow(it.request.id) }
                }
            },
        )
    }

    private fun isDone(stage: DownloadStage): Boolean =
        stage == DownloadStage.SUCCESS || stage == DownloadStage.SUCCESS_DIRECT
}
