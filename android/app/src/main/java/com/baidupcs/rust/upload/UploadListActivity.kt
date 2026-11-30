package com.baidupcs.rust.upload

import android.annotation.SuppressLint
import android.content.Intent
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.log.Logger
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.PcsMiuixTheme
import com.baidupcs.rust.ui.PcsConfirmDialog
import com.baidupcs.rust.ui.humanSize
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton

/**
 * 上传列表页：**只列未完成的上传**（排队/准备/上传中/已暂停/中断/失败）。
 *
 * 为什么不再列「已完成」：
 * 单次相册备份就是两千多张 —— 两千多条 SUCCESS 记录把这一页铺成两千多行，
 * 打开要建 6000+ 个 View（真机实测卡好几秒），而用户后续并不会回来查这堆历史。
 * 于是两头一起收：页面只留未完成的；记录层也只留最近
 * [UploadRepository] 里 `KEEP_SUCCESS` 条 SUCCESS（超出的在 hydrate/成功时一次裁掉）。
 * SUCCESS 因此不再有「查看」动作 —— 要看成品直接去网盘目录。
 *
 * 仍未完成时按阶段给动作：
 * - **进行中**（QUEUED/STAGING/UPLOADING）：「暂停」/「取消」（= 完成后的删除：删工件+移记录，二次确认）；
 * - **已暂停**（PAUSED）：「继续」（本进程保活秒续，否则据会话文件断点续传）/「删除」；
 * - **中断/失败**（INTERRUPTED/FAILED）：「继续」/「重新上传」/「删除」。
 *
 * **删除=同步、先删文件后删记录**：即时删私有临时件、**确认工件确已消失才硬删记录**；
 * 删不掉则报错、保留记录供重试。**不设后台 GC**。
 *
 * 列表用 Compose [LazyColumn]，只组合可见任务卡片；取消上传的二次确认也由 Miuix Compose 承载。
 */
class UploadListActivity : BaseActivity() {

    private var cancelDialogItem by mutableStateOf<UploadItem?>(null)

    /** 只在「未完成条数」变化时打一次日志，避免进度回调把日志刷爆 */
    private var renderLogged = false
    private var lastVisibleCount = -1

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UploadRepository.hydrate(this)
        handleAutoResume(intent)

        setContentView(ComposeView(this).apply {
            setContent { PcsMiuixTheme { UploadListPage() } }
        })
    }

    /** 页面已在栈顶时通知点击走这里（Manifest singleTop + SINGLE_TOP），不重建、不堆叠 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAutoResume(intent)
    }

    /**
     * 暂停通知的 contentIntent 带着目标 id：进页即自动续传（保活句柄在则秒续，否则据会话文件跨进程续）。
     * 只认 PAUSED：INTERRUPTED/FAILED 语义需要用户决断（继续/重新上传），不擅自启动。
     */
    private fun handleAutoResume(intent: Intent?) {
        val id = intent?.getStringExtra(UploadService.EXTRA_AUTO_RESUME) ?: return
        intent.removeExtra(UploadService.EXTRA_AUTO_RESUME)
        val item = UploadRepository.find(id) ?: return
        if (item.stage == UploadStage.PAUSED) UploadRepository.resume(this, id)
    }

    @Composable
    private fun UploadListPage() {
        val list by UploadRepository.items.collectAsState()
        // 同目标（remotePath）只展示活跃版本：覆盖重传的历史版本隐藏但仍受「删除整组全扫」保护
        val visible = UploadRepository.activePerTarget(list)
            .filter { it.stage != UploadStage.SUCCESS }
        if (!renderLogged || visible.size != lastVisibleCount) {
            // 只在条数变化时记一次：进度回调极频繁，逐次打会把日志刷爆
            renderLogged = true
            lastVisibleCount = visible.size
            Logger.i(TAG, "上传列表：未完成 ${visible.size} 条，记录总 ${list.size} 条")
        }
        // 进行中的置顶，其余按版本号倒序
        val sorted = visible.sortedWith(compareByDescending<UploadItem> { it.stage.isActive }.thenByDescending { it.request.id })
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (visible.isEmpty()) "已完成的上传不再列出" else "未完成 ${visible.size} 条 · 已完成的不再列出")
            if (visible.isEmpty()) {
                Text("暂无未完成的上传", Modifier.padding(16.dp))
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(sorted, key = { it.request.id }) { item -> UploadCard(item) }
                }
            }
        }
        val cancelItem = cancelDialogItem
        PcsConfirmDialog(
            show = cancelItem != null,
            title = "取消上传",
            message = "确定取消上传「${cancelItem?.request?.filename.orEmpty()}」？\n已上传进度作废，本次临时文件将被删除且不可恢复。",
            confirmLabel = "取消上传",
            onConfirm = {
                cancelDialogItem = null
                cancelItem?.let { UploadRepository.cancel(it.request.id) }
            },
            onDismiss = { cancelDialogItem = null },
        )
    }

    @Composable
    private fun UploadCard(item: UploadItem) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(item.request.filename)
                Text(statusLine(item))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    when (item.stage) {
                        UploadStage.PAUSED -> TextButton("继续", { UploadRepository.resume(this@UploadListActivity, item.request.id) })
                        UploadStage.INTERRUPTED -> {
                            TextButton("继续", { UploadRepository.resume(this@UploadListActivity, item.request.id) })
                            TextButton("重新上传", { reupload(item) })
                        }
                        UploadStage.FAILED -> if (item.request.backupSourceKey.startsWith(com.baidupcs.rust.backup.MediaStoreSource.KEY_PREFIX)) {
                            TextButton("继续", { continueBackup() })
                        } else TextButton("重新上传", { reupload(item) })
                        UploadStage.QUEUED, UploadStage.STAGING, UploadStage.UPLOADING -> {
                            TextButton("暂停", { UploadRepository.pause(item.request.id) })
                            TextButton("取消", { confirmCancel(item) })
                        }
                        UploadStage.SUCCESS -> Unit
                    }
                    if (!item.stage.isActive) TextButton("删除", { delete(item) })
                }
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun statusLine(item: UploadItem): String {
        return when (item.stage) {
            UploadStage.QUEUED -> "排队中"
            UploadStage.STAGING -> "准备上传…"
            UploadStage.UPLOADING -> "上传中 ${item.percent}% · ${humanSize(item.uploaded)}/${humanSize(item.total)} · ${humanSize(item.speedBps)}/s"
            UploadStage.PAUSED -> item.message ?: "已暂停 ${item.percent}%（点「继续」断点续传）"
            UploadStage.INTERRUPTED -> "未完成（可续传）${item.percent}%"
            UploadStage.FAILED -> item.message ?: "上传失败"
            UploadStage.SUCCESS -> item.message ?: "已上传"
        }
    }

    /** 重新上传（INTERRUPTED/FAILED）：用记录里固化的原快照重新入队，Service 会从 sourceUri 重拷临时件 + 从头传 */
    private fun reupload(item: UploadItem) {
        val cred = CredentialsStore(this).credForOwner(item.request.cred.uid) ?: item.request.cred
        UploadRepository.submit(this, item.request.copy(cred = cred))
        toast("已重新加入上传队列")
    }

    /** 失败任务统一回到备份引擎：先核对机型目录与源文件，再决定删除云端或续传。 */
    private fun continueBackup() {
        pageScope.launch {
            val count = withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.baidupcs.rust.backup.BackupEngine.runOnce(this@UploadListActivity, com.baidupcs.rust.backup.BackupEngine.TRIGGER_MANUAL)
            }
            toast(if (count.busy) "备份正在运行，请稍后" else if (count.enqueued > 0) "已继续 ${count.enqueued} 项上传" else "已完成本轮核对")
        }
    }

    /**
     * 取消的**二次确认**（删工件+移记录、进度作废，不可恢复）；确认后 [UploadRepository.cancel]：
     * 在飞引擎翻 cancel 由 Service 删 staging+会话并移记录；排队无工件直接移记录。
     */
    private fun confirmCancel(item: UploadItem) {
        cancelDialogItem = item
    }

    /**
     * 删除：**追版本号全扫**——同目标（remotePath）的所有版本记录一并清理，杜绝隐藏版本沦为游离临时件。
     * 同步删除：逐版本**先即时删私有临时件、确认消失后才 `purgeNow` 移除记录**；任一删不掉则报错、保留记录供重试。
     * SUCCESS 成品在网盘、正常已由 Service 当场删临时件——仍走一次 [UploadCleanup.deleteStaging]（件不在即返 true、
     * 幂等），万一残留也能确认删除后才移记录，**绝不留孤儿临时件**；不动网盘。
     */
    private fun delete(item: UploadItem) {
        val group = UploadRepository.versionsOf(UploadRepository.items.value, item.request.remotePath)
        group.forEach { g ->
            val record = UploadRecord.fromItem(g)
            if (UploadCleanup.deleteStaging(this, record)) {
                UploadRepository.purgeNow(g.request.id)
            } else {
                toast("有临时文件删不掉（占用/权限），已保留记录，可稍后重试")
            }
        }
    }

    private companion object {
        const val TAG = "UploadListActivity"
    }
}
