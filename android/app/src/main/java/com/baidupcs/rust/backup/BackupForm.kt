package com.baidupcs.rust.backup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.unit.dp
import com.baidupcs.rust.data.AppSettings
import com.baidupcs.rust.ui.BackgroundPower
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.indexOfKey
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton

/** 相册备份的 Miuix 表单。仅管理编辑态与校验，存储、权限和调度仍由 Activity 编排。 */
class BackupForm(
    private val activity: BaseActivity,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun onViewDirClick()
        fun onPickAlbumsClick()
        fun onSaveClick()
        fun onRunNowClick()
        fun onEnabledChanged(enabled: Boolean)
        fun onOpenUploadsClick()
        fun currentOwnerUid(): Long
    }

    var statusText by mutableStateOf("")
        private set
    var statusHasWarnings by mutableStateOf(false)
        private set
    var statusHasFailures by mutableStateOf(false)
        private set
    private var batteryExempt by mutableStateOf(false)

    private var enabledValue by mutableStateOf(false)
    private var targetDirValue by mutableStateOf(BaiduAlbumDir.defaultTargetDir())
    private var mediaIndex by mutableStateOf(0)
    private var intervalIndex by mutableStateOf(0)
    private var skipScreenshots by mutableStateOf(false)
    private var fullSyncEachRun by mutableStateOf(false)
    private var wifiOnly by mutableStateOf(true)
    private var albumSummary by mutableStateOf("全部相册")

    var allAlbums: Boolean = true
        private set
    val selectedAlbumIds = LinkedHashSet<Long>()
    private var loadedOwnerUid: Long = 0L
    private var suppressToggle = false

    val mediaType: String get() = MEDIA_KEYS[mediaIndex]
    val enabled: Boolean get() = enabledValue

    internal fun updateStatus(content: BackupStatusContent) {
        statusText = content.text
        statusHasWarnings = content.hasWarnings
        statusHasFailures = content.hasFailures
    }

    fun refreshBattery() {
        batteryExempt = BackgroundPower.isIgnoringBatteryOptimizations(activity)
    }

    @Composable
    fun Content() {
        val intervals = AppSettings.intervalLabels(OFF_INTERVAL_LABEL)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(statusText, color = if (statusHasWarnings) androidx.compose.ui.graphics.Color(0xFFC62828) else androidx.compose.ui.graphics.Color.Unspecified)
                    if (statusHasFailures) TextButton("查看上传失败项", { callbacks.onOpenUploadsClick() })
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("启用相册自动备份")
                        Text("授权完整访问后才能开启相册备份")
                    }
                    Switch(checked = enabledValue, onCheckedChange = { checked ->
                        enabledValue = checked
                        if (!suppressToggle) callbacks.onEnabledChanged(checked)
                    })
                }
            }
            SmallTitle("网盘目标目录")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(targetDirValue)
                    TextButton("查看目录内容", { callbacks.onViewDirClick() })
                }
            }
            SmallTitle("备份内容")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(8.dp)) {
                    MEDIA_LABELS.forEachIndexed { index, label ->
                        TextButton("${if (mediaIndex == index) "●" else "○"} $label", { mediaIndex = index })
                    }
                }
            }
            SmallTitle("后台周期")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(8.dp)) {
                    intervals.forEachIndexed { index, label ->
                        TextButton("${if (intervalIndex == index) "●" else "○"} $label", { intervalIndex = index })
                    }
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(if (batteryExempt) "已豁免电池优化" else "未豁免：息屏或深度省电时后台备份可能延迟")
                    TextButton(if (batteryExempt) "已豁免（复查）" else "允许后台及时备份", {
                        if (!BackgroundPower.requestIgnoreBatteryOptimizations(activity)) activity.toastLong("本设备没有电池优化设置页，无法在此授权")
                    })
                    Text("周期备份与 App 存活期补传都受省电策略影响。")
                }
            }
            SmallTitle("目录结构：还原本机目录")
            SettingSwitch("过滤截图（不备份 DCIM/Screenshots）", skipScreenshots) { skipScreenshots = it }
            SettingSwitch("每次备份都完整同步（关闭时按清单增量更新，每天全量核对一次）", fullSyncEachRun) { fullSyncEachRun = it }
            SettingSwitch("仅 WiFi 下上传", wifiOnly) { wifiOnly = it }
            SmallTitle("备份相册范围")
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(albumSummary, Modifier.weight(1f))
                    TextButton("选择相册", { callbacks.onPickAlbumsClick() })
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton("保存", { callbacks.onSaveClick() })
                TextButton("立即备份", { callbacks.onRunNowClick() })
            }
            Text("把本机相册（照片/视频）单向镜像到网盘。必须授权照片和视频的完整访问才能开启。开启后，App 存活期通过相册变更通知即时补传，并每 15 分钟检查一次；后台周期覆盖 App 被杀和息屏时段。已备份过的文件不会重复上传。\n\n备份目录按百度网盘 App 规则自动使用「来自：机型」目录，未找到时自动新建；目录只读查看，不提供修改入口。")
        }
    }

    @Composable
    private fun SettingSwitch(label: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(label, Modifier.weight(1f))
                Switch(checked = checked, onCheckedChange = onChecked)
            }
        }
    }

    fun fill(cfg: BackupConfig?) {
        suppressToggle = true
        if (cfg == null) {
            enabledValue = false
            targetDirValue = BaiduAlbumDir.defaultTargetDir()
            mediaIndex = 0
            intervalIndex = AppSettings.intervalIndex(AppSettings.INTERVAL_1H)
            skipScreenshots = false
            fullSyncEachRun = false
            wifiOnly = true
            allAlbums = true
            selectedAlbumIds.clear()
            updateAlbumSummary()
            suppressToggle = false
            return
        }
        enabledValue = cfg.enabled
        targetDirValue = cfg.targetDir.takeIf { it.startsWith("/来自：") } ?: BaiduAlbumDir.defaultTargetDir()
        mediaIndex = indexOfKey(MEDIA_KEYS, cfg.params.optString(BackupConfig.P_MEDIA_TYPE, BackupConfig.MEDIA_BOTH))
        intervalIndex = AppSettings.intervalIndex(cfg.interval)
        skipScreenshots = cfg.params.optBoolean(BackupConfig.P_SKIP_SCREENSHOTS, false)
        fullSyncEachRun = cfg.params.optBoolean(BackupConfig.P_FULL_SYNC_EACH_RUN, false)
        wifiOnly = cfg.wifiOnly
        loadedOwnerUid = cfg.ownerUid
        val ids = BackupConfig.albumIdsOf(cfg.params)
        allAlbums = ids.isEmpty()
        selectedAlbumIds.clear()
        selectedAlbumIds.addAll(ids)
        updateAlbumSummary()
        suppressToggle = false
    }

    fun revertEnabled(value: Boolean) {
        suppressToggle = true
        enabledValue = value
        suppressToggle = false
    }

    fun buildConfig(): BackupConfig? {
        val dir = targetDir()
        if (!dir.startsWith("/来自：")) {
            activity.toastLong("尚未识别到本机机型备份目录，请先登录并刷新目录")
            return null
        }
        val albumIds = JSONArray().apply { if (!allAlbums) selectedAlbumIds.forEach { put(it) } }
        val params = JSONObject()
            .put(BackupConfig.P_MEDIA_TYPE, mediaType)
            .put(BackupConfig.P_ALBUM_IDS, albumIds)
            .put(BackupConfig.P_SKIP_SCREENSHOTS, skipScreenshots)
            .put(BackupConfig.P_FULL_SYNC_EACH_RUN, fullSyncEachRun)
        return BackupConfig(
            id = BackupConfig.ALBUM_ID,
            name = "相册备份",
            enabled = enabledValue,
            sourceKind = MediaStoreSource.kind,
            direction = UploadSink.direction,
            ownerUid = loadedOwnerUid.takeIf { it != 0L } ?: callbacks.currentOwnerUid(),
            targetDir = dir,
            groupBy = BackupConfig.GROUP_MIRROR,
            wifiOnly = wifiOnly,
            interval = AppSettings.INTERVAL_KEYS[intervalIndex],
            params = params,
        )
    }

    fun applyDir(path: String) { targetDirValue = path }
    fun targetDir(): String = targetDirValue.takeIf { it.startsWith("/来自：") } ?: BaiduAlbumDir.defaultTargetDir()

    fun setAlbums(all: Boolean, ids: Set<Long>) {
        allAlbums = all
        selectedAlbumIds.clear()
        if (!all) selectedAlbumIds.addAll(ids)
        updateAlbumSummary()
    }

    fun updateAlbumSummary() {
        albumSummary = if (allAlbums) "全部相册" else "已选 ${selectedAlbumIds.size} 个相册"
    }

    companion object {
        const val OFF_INTERVAL_LABEL = "关闭（仅开屏/存活期补传）"
        val MEDIA_KEYS = arrayOf(BackupConfig.MEDIA_BOTH, BackupConfig.MEDIA_IMAGE, BackupConfig.MEDIA_VIDEO)
        val MEDIA_LABELS = arrayOf("照片+视频", "仅照片", "仅视频")
    }
}
