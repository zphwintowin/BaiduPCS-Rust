package com.baidupcs.rust.backup

import android.content.Intent
import android.os.Bundle
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.ui.BackgroundPower
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.PcsMiuixTheme
import com.baidupcs.rust.ui.PcsConfirmDialog
import com.baidupcs.rust.upload.UploadListActivity
import com.baidupcs.rust.upload.UploadRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collect

/**
 * 相册自动备份设置页（plan §UI，按"单功能=单配置"重做）。
 *
 * 相册是一个「备份功能」，只对应**一条**固定配置（[BackupConfig.ALBUM_ID]），不做多条——本页直接编辑那一份。
 * 「备份哪些目录」交相册选择器：按当前 [BackupSource] 的媒体维度枚举本机相册
 * （[MediaStoreSource.listAlbums]，按 `BUCKET_ID` 聚合），勾选要备份的相册 → 存进 `params.albumIds`。
 *
 * 本类只负责**装配与生命周期**（本页原 655 行拆成四块）：
 * - 表单 → [BackupForm]（控件、回显、校验、组装配置）
 * - 机型目录按百度网盘 App 规则自动识别或创建，只读展示
 * - 状态行内容 → [buildBackupStatus]
 * - 相册选择器 → [AlbumChooseDialog]
 *
 * 存储：配置落 [BackupConfigStore]、台账 [BackupRecordStore]、运行快照 [BackupRunStore]、
 * 周期调度 [BackupScheduler]、编排 [BackupEngine]。
 */
class BackupActivity : BaseActivity() {

    private data class AlbumPickerState(
        val albums: List<MediaStoreSource.Album>,
        val all: Boolean,
        val selected: Set<Long>,
    )

    private lateinit var configStore: BackupConfigStore
    private lateinit var recordStore: BackupRecordStore
    private lateinit var runStore: BackupRunStore

    private lateinit var form: BackupForm

    /** 相册权限引导每次进页面最多一次（拒绝后再点相关按钮仍会再要） */
    private var mediaGuideShown = false

    private var pendingAfterPermission: (() -> Unit)? = null
    private var mediaGuideDialog by mutableStateOf(false)
    private var albumPicker by mutableStateOf<AlbumPickerState?>(null)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configStore = BackupConfigStore(this)
        recordStore = BackupRecordStore(this)
        runStore = BackupRunStore(this)
        // 上传记录跨进程恢复：状态行的「进行中/失败」要能反映进程被杀前的真实队列
        UploadRepository.hydrate(this)

        form = BackupForm(this, object : BackupForm.Callbacks {
            override fun onViewDirClick() = openBackupDir()
            override fun onPickAlbumsClick() = showAlbumPicker()
            override fun onSaveClick() = save()
            override fun onRunNowClick() = runBackupNow()
            override fun onEnabledChanged(enabled: Boolean) = onEnableToggled(enabled)
            override fun onOpenUploadsClick() = startActivity(Intent(this@BackupActivity, UploadListActivity::class.java))
            override fun currentOwnerUid(): Long = CredentialsStore(this@BackupActivity).load()?.uid ?: 0L
        })

        setContentView(ComposeView(this).apply {
            setContent {
                PcsMiuixTheme {
                    Box(Modifier.fillMaxSize()) {
                        form.Content()
                        PcsConfirmDialog(
                            show = mediaGuideDialog,
                            title = "需要相册权限",
                            message = "自动备份要读取本机的照片/视频清单，才知道哪些还没传过。\n\n授权后只读取文件名、大小、所在相册这些元数据用于备份；不授权则无法备份相册（其它功能不受影响）。",
                            confirmLabel = "去授权",
                            cancelLabel = "稍后",
                            onConfirm = {
                                mediaGuideDialog = false
                                ensureMediaPermission()
                            },
                            onDismiss = { mediaGuideDialog = false },
                        )
                        val picker = albumPicker
                        AlbumChooseDialog(
                            show = picker != null,
                            albums = picker?.albums.orEmpty(),
                            currentAll = picker?.all ?: true,
                            currentSelected = picker?.selected.orEmpty(),
                            onDismiss = { albumPicker = null },
                            onInvalidSelection = { toastLong("请至少勾选一个相册，或选择「全部相册」") },
                            onConfirm = { all, ids ->
                                albumPicker = null
                                form.setAlbums(all, ids)
                            },
                        )
                    }
                }
            }
        })

        form.fill(configStore.find(BackupConfig.ALBUM_ID))
        renderStatus()
        pageScope.launch { BackupEngine.progress.collect { renderStatus() } }
        pageScope.launch { UploadRepository.items.collect { renderStatus() } }
    }

    override fun onResume() {
        super.onResume()
        // 系统授权弹窗不返回 result：回到前台只能此刻回读豁免状态
        form.refreshBattery()
        // 状态行会变的两处：上传队列的进行中/失败（别的页面触发的）与权限状态
        renderStatus()
        maybeGuideMediaPermission()
        if (form.enabled && !MediaStoreSource.isReady(this)) {
            form.revertEnabled(false)
            configStore.setEnabled(BackupConfig.ALBUM_ID, false)
            BackupScheduler.sync(this)
            BackupSessionTimer.restart(this)
        }
    }

    /**
     * 相册权限的**唯一**引导：没授权时先讲清楚为什么要，再一键申请。
     *
     * 通知权限与电池豁免不在此列——它们各自有入口（保存/立即备份时按需申请、电池行常驻），
     * 弹一个三合一向导只会让用户一次面对三个系统弹窗。
     */
    private fun maybeGuideMediaPermission() {
        if (mediaGuideShown || MediaStoreSource.isReady(this)) return
        mediaGuideShown = true
        mediaGuideDialog = true
    }

    // ---------------------------------------------------------------- 读写

    /** 「保存」按钮：落盘 + 按需申请权限 + 提示。 */
    private fun save() {
        if (form.enabled && !MediaStoreSource.isReady(this)) {
            form.revertEnabled(false)
            pendingEnableAfterPermission = true
            ensureMediaPermission()
            return
        }
        if (!persistConfig()) return
        if (form.enabled) {
            ensureMediaPermission()
            // 通知权限与媒体权限串行申请：媒体对话框未结束时不叠加第二个请求
            if (MediaStoreSource.isReady(this)) BackgroundPower.ensureNotificationPermission(this)
        }
        toast("已保存")
    }

    /** 把当前表单落盘并同步调度/观察者。返回 false = 表单校验没过（已提示）。 */
    private fun persistConfig(): Boolean {
        val config = form.buildConfig() ?: return false
        configStore.upsert(config)
        BackupScheduler.sync(this)
        BackupSessionTimer.restart(this)
        BackupEngine.syncObservers(this)
        form.updateAlbumSummary()
        renderStatus()
        return true
    }

    /**
     * 用户直接切换了「启用相册自动备份」：立刻落盘并给出明确反馈。
     *
     * 真机上最容易踩的一步就是"开了开关却没点保存"，而备份引擎只看落盘的 `enabled`，
     * 于是页面上看着是开的、后台一周都没动静。这里把开关变成即时生效的动作。
     */
    private fun onEnableToggled(enabled: Boolean) {
        if (enabled && !MediaStoreSource.isReady(this)) {
            form.revertEnabled(false)
            pendingEnableAfterPermission = true
            ensureMediaPermission()
            return
        }
        if (!persistConfig()) {
            form.revertEnabled(!enabled)
            return
        }
        if (enabled) {
            BackgroundPower.ensureNotificationPermission(this)
            toastLong("已开启自动备份：配置已保存，接下来会按「后台周期」与相册变更自动同步")
        } else {
            toast("已关闭自动备份（配置已保存）")
        }
    }

    private var pendingEnableAfterPermission = false

    private fun openBackupDir() {
        val path = form.targetDir()
        if (!path.startsWith("/来自：")) {
            toastLong("机型备份目录尚未识别")
            return
        }
        startActivity(Intent(this, com.baidupcs.rust.files.FilesActivity::class.java).apply {
            putExtra(com.baidupcs.rust.files.FilesActivity.EXTRA_OPEN_DIR, path)
        })
    }

    // ---------------------------------------------------------------- 相册选择

    private fun showAlbumPicker() {
        val mediaType = form.mediaType
        if (!MediaStoreSource.isReady(this)) {
            ensureMediaPermissionThen { showAlbumPickerInternal(mediaType) }
            return
        }
        showAlbumPickerInternal(mediaType)
    }

    private fun showAlbumPickerInternal(mediaType: String) {
        pageScope.launch {
            val albums = withContext(Dispatchers.IO) { MediaStoreSource.listAlbums(this@BackupActivity, mediaType) }
            if (isFinishing || isDestroyed) return@launch
            if (albums.isEmpty()) {
                toastLong("未发现相册（可能未授权或该类型相册为空）")
                return@launch
            }
            albumPicker = AlbumPickerState(albums, form.allAlbums, form.selectedAlbumIds.toSet())
        }
    }

    // ---------------------------------------------------------------- 触发 / 状态

    /** 手动触发一轮：直接跑引擎（前台窗口由上传服务自管），完成后刷新状态。 */
    private fun runBackupNow() {
        ensureMediaPermissionThen {
            // 通知是「立即备份」唯一的反馈渠道（Android 13+ 未授权时进度/完成通知全不可见）
            BackgroundPower.ensureNotificationPermission(this@BackupActivity)
            if (CredentialsStore(this).load() == null) {
                toast("未登录：请先回首页完成登录")
                return@ensureMediaPermissionThen
            }
            pageScope.launch {
                val summary = withContext(Dispatchers.IO) {
                    runCatching {
                        BackupEngine.runOnce(this@BackupActivity, BackupEngine.TRIGGER_MANUAL)
                    }
                        .getOrElse { BackupEngine.RunSummary() }
                }
                if (isFinishing || isDestroyed) return@launch
                renderStatus()
                toast(
                    when {
                        summary.busy -> "备份正在运行，请稍后查看结果"
                        summary.failed > 0 && summary.errors.any { it.startsWith("未能获取云端目录") } ->
                            "${summary.errors.first { it.startsWith("未能获取云端目录") } }；已取消本轮上传"
                        summary.enqueued > 0 && summary.failed > 0 ->
                            "需备份 ${summary.enqueued} 个文件，另有 ${summary.failed} 项失败（见状态行）"
                        summary.enqueued > 0 -> "扫描完成，需备份 ${summary.enqueued} 个文件"
                        summary.failed > 0 -> "${summary.failed} 项失败（见状态行）"
                        else -> "扫描完成，无新增文件"
                    },
                )
            }
        }
    }

    /** 状态行 = 台账总数 + 上次备份时间 + 进行中 + 两类失败（文案由 [buildBackupStatus] 生成） */
    private fun renderStatus() {
        form.updateStatus(buildBackupStatus(
            backed = recordStore.countByKindPrefix(MediaStoreSource.KEY_PREFIX),
            run = runStore.load(),
            lastRunAtMillis = BackupEngine.lastRunAtMillis,
            mediaReady = MediaStoreSource.isReady(this),
            tally = UploadRepository.transferTally(),
            uploadFailureDetails = UploadRepository.failedSummary(),
            progress = BackupEngine.progress.value,
            uploadItems = UploadRepository.items.value,
        ))
    }

    // ---------------------------------------------------------------- 权限

    private fun ensureMediaPermissionThen(block: () -> Unit) {
        if (MediaStoreSource.isReady(this)) {
            block()
            return
        }
        pendingAfterPermission = block
        ensureMediaPermission()
    }

    private fun ensureMediaPermission() {
        if (MediaStoreSource.isReady(this)) return
        requestPermissions(MediaStoreSource.permissions().toTypedArray(), REQ_MEDIA)
    }

    @Suppress("DEPRECATION")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_MEDIA) return
        BackupEngine.syncObservers(this)
        renderStatus()
        if (MediaStoreSource.isReady(this)) {
            // 媒体权限刚到手，接着申请通知权限（串行，避免两个对话框互相覆盖）；
            // 有挂起动作时（如「立即备份」）由那个动作自己申请，这里不重复弹
            if (pendingAfterPermission == null) BackgroundPower.ensureNotificationPermission(this)
            pendingAfterPermission?.invoke()
            if (pendingEnableAfterPermission) {
                pendingEnableAfterPermission = false
                form.revertEnabled(true)
                persistConfig()
                BackgroundPower.ensureNotificationPermission(this)
            }
        } else {
            if (pendingEnableAfterPermission) {
                pendingEnableAfterPermission = false
                form.revertEnabled(false)
                configStore.find(BackupConfig.ALBUM_ID)?.let { configStore.upsert(it.copy(enabled = false)) }
                toastLong("需要允许照片和视频的完整访问，取消授权后备份不会开启")
            }
            toastLong("未授予媒体权限，无法扫描相册")
        }
        pendingAfterPermission = null
    }

    private companion object {
        const val REQ_MEDIA = 2301
    }
}
