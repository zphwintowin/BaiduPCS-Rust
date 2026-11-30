package com.baidupcs.rust.backup

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.baidupcs.rust.log.Logger
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.data.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 备份编排核心：按配置路由源/去向，并协调媒体增量游标、远端核对、镜像删除和上传队列。
 *
 * 相册变化观察、应用启动/回前台补跑、手动操作和 WorkManager 周期任务都汇聚到 [runOnce]。
 * 源与去向由 [BackupSources.of]/[BackupSinks.of] 路由；媒体扫描游标和失败上传补偿则由本编排器与
 * `MediaStoreSource`、`UploadRepository` 协作维护。
 *
 * 数据流：逐启用配置 → 全量扫描或媒体游标增量查询，并合入可复传失败任务 → 预读取本轮涉及的云端目录 →
 * 比较同名文件及大小（异大小按镜像覆盖；无法核对时停止上传）→ 检查网络限制 → [BackupSink.submit]。
 * 上传最终成功后由上传服务写入映射与台账。同刻只跑一份（[runMutex]）。
 *
 * 每轮结果都落 [BackupRunStore]（上次时间 / 计数 / 失败原因），并按触发来源决定是否发
 * [BackupNotifier] 汇总通知——本机 `logcat` 读不到东西，UI 是唯一的可观测面。
 */
object BackupEngine {

    private const val TAG = "BackupEngine"

    /** 触发来源标记：只用于落库/日志/通知取舍，不影响任何行为分支。 */
    const val TRIGGER_BOOT = "boot"
    const val TRIGGER_PAGE = "page"
    const val TRIGGER_MANUAL = "manual"
    const val TRIGGER_SESSION = "session"
    const val TRIGGER_PERIODIC = "periodic"
    const val TRIGGER_OBSERVER = "observer"

    /** 实时观察触发后的去抖窗口：MediaStore 一批变更会连发多次 onChange，合并成一次 [runOnce]。 */
    private const val DEBOUNCE_MS = 3_000L

    /** 远端目录探测的分页大小/翻页上限（与百度列表页一致，上限只防异常循环）。 */
    private const val REMOTE_PAGE_SIZE = 1000
    private const val REMOTE_MAX_PAGES = 20

    private val runMutex = Mutex()
    private val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _progress = MutableStateFlow(BackupProgress())

    /** 当前媒体扫描、核对和入队进度，供备份页实时渲染。 */
    val progress: StateFlow<BackupProgress> = _progress.asStateFlow()

    /** configId → 观察句柄；[syncObservers] 据此增删，进程存活期生效。 */
    private val observers = HashMap<String, AutoCloseable>()
    private var debounceJob: Job? = null

    /** 供 UI 展示的最近一次运行完成时刻（0 = 本进程尚未跑过）。 */
    @Volatile
    var lastRunAtMillis: Long = 0L
        private set

    /**
     * 按配置策略跑一轮备份（游标增量或全量核对）。返回 [RunSummary]（候选/新入队/跳过/失败计数 + 失败原因），异常逐项吞掉并计数、
     * 不阻断其余配置/项。并发保护：已有实例在跑则返回 busy 标记，避免把“正在运行”误报成空备份结果。
     *
     * @param trigger 触发来源（[TRIGGER_*]），落库并决定是否发通知，不影响备份行为本身
     */
    suspend fun runOnce(context: Context, trigger: String = TRIGGER_MANUAL): RunSummary {
        if (!runMutex.tryLock()) return RunSummary(busy = true)
        return try {
            val app = context.applicationContext
            com.baidupcs.rust.upload.UploadRepository.hydrate(app)
            _progress.value = BackupProgress(running = true, phase = BackupPhase.SCANNING)
            val configs = BackupConfigStore(app).enabled()
            val records = BackupRecordStore(app)
            var scanned = 0
            var enqueued = 0
            var skipped = 0
            var failed = 0
            var deleted = 0
            val errors = ArrayList<String>()
            for (cfg in configs) {
                try {
                    val counts = runConfig(app, cfg, records)
                    scanned += counts.scanned
                    enqueued += counts.enqueued
                    skipped += counts.skipped
                    failed += counts.failed
                    deleted += counts.deleted
                    errors += counts.errors
                    if (counts.aborted) break
                } catch (e: BackupRouteException) {
                    Logger.w(TAG, "配置 ${cfg.id} 路由失败，跳过：${e.message}")
                } catch (e: Exception) {
                    Logger.e(TAG, "配置 ${cfg.id} 本轮异常", e)
                    failed++
                    errors += "${cfg.name}：${e.message ?: "本轮异常"}"
                    _progress.value = _progress.value.copy(phase = BackupPhase.FAILED)
                }
            }
            if (_progress.value.phase == BackupPhase.SCANNING) {
                _progress.value = _progress.value.copy(phase = BackupPhase.NO_CHANGES)
            }
            val summary = RunSummary(scanned, enqueued, skipped, failed, errors, deleted = deleted)
            lastRunAtMillis = System.currentTimeMillis()
            // 落盘给下一次打开页面看（进程重启后 lastRunAtMillis 归零，只有这里能跨重启）
            BackupRunStore(app).save(
                BackupRunState(
                    atMillis = lastRunAtMillis,
                    trigger = trigger,
                    scanned = scanned,
                    enqueued = enqueued,
                    skipped = skipped,
                    failed = failed,
                    errors = errors.map { it.take(MAX_ERROR_CHARS) },
                    deleted = deleted,
                ),
            )
            BackupNotifier.notifyResult(app, summary, trigger)
            _progress.update { it.copy(running = false, currentFile = "") }
            Logger.i(TAG, "本轮备份[${trigger}]：扫到 ${summary.scanned} / 入队 ${summary.enqueued} / 跳过 ${summary.skipped} / 失败 ${summary.failed}")
            summary
        } finally {
            _progress.update { if (it.running) it.copy(running = false) else it }
            runMutex.unlock()
        }
    }

    /** 失败原因单条最大长度：够定位是哪张图/哪个目录，又不至于把状态行撑爆。 */
    private const val MAX_ERROR_CHARS = 120

    /** 首页首帧及重新回到前台时，按配置周期决定是否补跑；OFF 配置沿用 15 分钟存活期节奏。 */
    fun shouldRunOnBoot(context: Context): Boolean {
        val app = context.applicationContext
        val enabled = BackupConfigStore(app).enabled()
        if (enabled.isEmpty()) return false
        val anyReady = enabled.any { cfg ->
            runCatching { BackupSources.of(cfg.sourceKind).isReady(app) }.getOrDefault(false)
        }
        if (!anyReady) return false
        val gapMillis = enabled.minOf { cfg ->
            if (cfg.interval == AppSettings.INTERVAL_OFF) {
                com.baidupcs.rust.work.SessionTicker.DEFAULT_INTERVAL_MS
            } else {
                AppSettings.intervalMinutes(cfg.interval) * 60_000L
            }
        }
        return BackupRunStore(app).millisSinceLastRun() >= gapMillis
    }

    /** 异步触发一轮备份；异常只记日志，不阻塞页面启动或其他前台交互。 */
    fun runOnceAsync(context: Context, trigger: String) {
        val app = context.applicationContext
        observerScope.launch {
            runCatching { runOnce(app, trigger) }
                .onFailure { Logger.w(TAG, "异步补跑[$trigger]失败", it) }
        }
    }

    private class ConfigCounts(
        val scanned: Int,
        val enqueued: Int,
        val skipped: Int,
        val failed: Int,
        val errors: List<String> = emptyList(),
        val aborted: Boolean = false,
        val deleted: Int = 0,
    )

    private data class PlannedUpload(
        val item: BackupItem,
        val remotePath: String,
        val overwrite: Boolean,
        val failedTask: com.baidupcs.rust.upload.UploadItem? = null,
    )

    /** 单配置数据流（只经抽象）。源未就绪 / 无凭证则整条跳过（不报错，UI 侧另作提示）。 */
    private suspend fun runConfig(context: Context, cfg: BackupConfig, records: BackupRecordStore): ConfigCounts {
        val source = BackupSources.of(cfg.sourceKind)
        if (!source.isReady(context)) {
            Logger.i(TAG, "配置 ${cfg.id} 源未就绪（缺权限），跳过")
            return ConfigCounts(0, 0, 0, 0)
        }
        val cred = CredentialsStore(context).credForOwner(cfg.ownerUid)
        if (cred == null) {
            Logger.i(TAG, "配置 ${cfg.id} 归属账号 uid=${cfg.ownerUid} 已不在本机，跳过")
            return ConfigCounts(0, 0, 0, 0)
        }
        val sink = BackupSinks.of(cfg.direction)

        val mediaSource = source === MediaStoreSource
        val retryableFailures = if (mediaSource) com.baidupcs.rust.upload.UploadRepository.failedBackupItems(cred.uid) else emptyList()
        val scanStateStore = if (mediaSource) MediaStoreScanStateStore(context) else null
        val currentMediaPoints = if (mediaSource) MediaStoreSource.generationSnapshot(context) else null
        val fallbackCursorMillis = System.currentTimeMillis()
        val fullScan = if (mediaSource) {
            scanStateStore!!.requiresFullScan(
                cfg,
                forceEachRun = cfg.params.optBoolean(BackupConfig.P_FULL_SYNC_EACH_RUN, false),
                currentPoints = currentMediaPoints,
            )
        } else true
        val savedMediaState = if (mediaSource) scanStateStore!!.load(cfg.id) else null
        val scannedItems = if (mediaSource && !fullScan && savedMediaState != null) {
            if (currentMediaPoints != null) {
                MediaStoreSource.scanChangesSince(cfg, context, savedMediaState.points)
            } else {
                MediaStoreSource.scanChangesSinceMillis(cfg, context, savedMediaState.fallbackCursorMillis)
            }
        } else {
            source.scan(cfg, context)
        }
        val retryItems = if (mediaSource && retryableFailures.isNotEmpty()) {
            MediaStoreSource.scanRetrySources(cfg, context, retryableFailures.map { it.request.sourceUri })
        } else emptyList()
        val items = (scannedItems + retryItems).distinctBy { it.stableKey }
        _progress.value = BackupProgress(running = true, phase = BackupPhase.CHECKING, scanned = items.size, total = items.size)
        val mappings = BackupMappingStore(context)
        val legacyTracked = records.keysByKindPrefix(MediaStoreSource.KEY_PREFIX)
        val localModelPath = BaiduAlbumDir.defaultTargetDir()
        if (localModelPath.isEmpty()) return ConfigCounts(items.size, 0, 0, 1, listOf("无法识别本机型号，未启动相册备份"))
        val configuredPath = cfg.targetDir.takeIf { it.startsWith("/来自：") } ?: localModelPath
        // Expected policy: only a full reconciliation lists root directories and re-matches the device folder.
        // Incremental runs reuse the persisted target path to avoid a root listing on every backup trigger.
        val rootDirs = if (fullScan) try {
            BaiduAlbumDir.listRootDirsStrict(cred)
        } catch (e: Exception) {
            Logger.w(TAG, "读取百度网盘根目录失败", e)
            _progress.value = _progress.value.copy(phase = BackupPhase.FAILED, running = false)
            return ConfigCounts(items.size, 0, 0, 1, listOf("未能获取云端目录 /，原因是${e.message ?: "网盘请求失败"}"), aborted = true)
        } else emptyList()
        val match = if (fullScan) BaiduAlbumDir.matchDeviceDir(rootDirs, BaiduAlbumDir.localModelName()) else null
        val alignedPath = match?.let { "/${it.trim()}" } ?: configuredPath
        if (fullScan && match == null) runCatching { CoreBridge.createFolderCore(cred, alignedPath) }.getOrElse { e ->
            return ConfigCounts(items.size, 0, 0, 1, listOf("创建机型备份目录失败：${e.message ?: "网盘请求失败"}"))
        }
        if (cfg.targetDir != alignedPath) {
            BackupConfigStore(context).upsert(cfg.copy(targetDir = alignedPath, groupBy = BackupConfig.GROUP_MIRROR))
        }
        val targetCfg = cfg.copy(targetDir = alignedPath, groupBy = BackupConfig.GROUP_MIRROR)
        val refreshedRetryItems = retryItems.associateBy { it.contentUri }
        for (task in retryableFailures) {
            val refreshed = refreshedRetryItems[task.request.sourceUri] ?: continue
            val currentPath = remotePathOf(targetCfg, refreshed)
            if (task.request.backupSourceKey != refreshed.stableKey || task.request.remotePath != currentPath) {
                // Source metadata, album path, or target directory changed; discard the stale snapshot and
                // let this run submit the refreshed MediaStore row as a new request.
                com.baidupcs.rust.upload.UploadRepository.discardFailed(context, task.request.id)
            }
        }
        val mirrorDeletionSafe = cfg.sourceKind == MediaStoreSource.kind &&
            cfg.params.optString(BackupConfig.P_MEDIA_TYPE, BackupConfig.MEDIA_BOTH) == BackupConfig.MEDIA_BOTH &&
            BackupConfig.albumIdsOf(cfg.params).isEmpty() && cfg.params.optLong(BackupConfig.P_SINCE_MILLIS, 0L) == 0L &&
            !cfg.params.optBoolean(BackupConfig.P_SKIP_SCREENSHOTS, false)
        var deletedFiles = 0
        // A missing MediaStore row is a terminal source deletion, not an upload failure. Keep only the
        // cloud-delete retry marker if the remote delete cannot be completed; remove the upload task either way.
        for (task in retryableFailures.filter { MediaStoreSource.sourceUriExists(context, it.request.sourceUri) == false }) {
            mappings.savePendingDeletes(listOf(task.request.remotePath))
            runCatching { CoreBridge.deleteFilesCore(cred, listOf(task.request.remotePath)) }
                .onSuccess { mappings.removePendingDelete(task.request.remotePath) }
                .onFailure { Logger.w(TAG, "本地源已消失，云端删除待后续同步重试：${task.request.remotePath}", it) }
            mappings.findByRemotePath(task.request.remotePath)?.let { mappings.remove(it.stableKey) }
            records.remove(task.request.backupSourceKey)
            com.baidupcs.rust.upload.UploadRepository.forgetMissingBackupSource(context, task.request.id)
        }
        if (fullScan && mirrorDeletionSafe && legacyTracked.isNotEmpty() && mappings.all().isEmpty()) {
            Logger.i(TAG, "检测到升级前的相册台账，首次镜像删除只使用已存映射")
        }
        if (fullScan && mirrorDeletionSafe && source.isReady(context) && rootDirs.isNotEmpty() &&
            (mappings.all().isNotEmpty() || mappings.pendingDeletes().isNotEmpty())
        ) {
            try {
                deletedFiles += syncRemovedRemoteFiles(context, targetCfg, cred, items, mappings, records)
            } catch (e: CloudDirectoryException) {
                _progress.value = _progress.value.copy(phase = BackupPhase.FAILED, running = false)
                return ConfigCounts(items.size, 0, 0, 1, listOf(cloudDirectoryFailure(e)), aborted = true)
            }
        }
        if (fullScan && mirrorDeletionSafe) records.retainKindKeys(MediaStoreSource.KEY_PREFIX, items.mapTo(HashSet()) { it.stableKey })
        var enqueued = 0
        var skipped = 0
        var failed = 0
        val errors = ArrayList<String>()
        val planned = ArrayList<PlannedUpload>()
        var checkpointSafe = true
        val wifiGate = cfg.wifiOnly && !isUnmeteredNetwork(context)
        // 台账只是本地映射/计数缓存，**远端才是真相**：先预读本轮涉及的目录，再逐文件比较名称和大小。
        // 云端已有的同名同大小文件（含其他客户端上传）不重复传；空增量没有目标目录，因此不会发目录请求。
        val remote = RemoteIndex(cred)
        // 先读取本轮涉及的全部云端目录，再提交上传。清单有任何错误就中止整轮，
        // 避免先上传一部分、随后才发现云端目录不可核对。
        val targetDirs = items.map { remoteDirOf(targetCfg, it) }.distinct()
        try {
            targetDirs.forEach { remote.loadRequired(it) }
        } catch (e: CloudDirectoryException) {
            _progress.value = _progress.value.copy(phase = BackupPhase.FAILED, running = false)
            return ConfigCounts(items.size, 0, 0, 1, listOf(cloudDirectoryFailure(e)), aborted = true)
        }
        for ((index, item) in items.withIndex()) {
            _progress.value = _progress.value.copy(phase = BackupPhase.CHECKING, current = index + 1, currentFile = item.displayName)
            // 上传最终成功后由 UploadService 写台账；这里仅在确认远端同名同大小时写映射，失败项由补偿队列重试。
            val remotePath = remotePathOf(targetCfg, item)
            val targetDir = remotePath.substringBeforeLast('/')
            val dir = targetDir
            var failedTask = com.baidupcs.rust.upload.UploadRepository.find(remotePath)
                ?.takeIf { it.stage == com.baidupcs.rust.upload.UploadStage.FAILED }
            if (failedTask != null && failedTask.request.backupSourceKey != item.stableKey) {
                // The same MediaStore row changed while the previous snapshot was failing; retry the current content.
                com.baidupcs.rust.upload.UploadRepository.discardFailed(context, failedTask!!.request.id)
                failedTask = null
            }
            var overwriteTarget = false
            if (records.contains(item.stableKey) && failedTask == null) {
                when (remote.check(remotePath.substringBeforeLast('/'), item.displayName, item.size)) {
                    RemoteHit.ABSENT -> {
                        records.remove(item.stableKey)
                        mappings.remove(item.stableKey)
                    }
                    RemoteHit.SAME -> {
                        mappings.put(BackupMappingStore.Entry(item.stableKey, remotePath, item.size, item.contentUri.orEmpty()))
                        records.add(item.stableKey)
                        skipped++
                        continue
                    }
                    RemoteHit.UNKNOWN -> {
                        failed++
                        errors += "${remotePath.substringBeforeLast('/')}：无法核对云端目录"
                        skipped++
                        continue
                    }
                    RemoteHit.DIFFERENT -> {
                        records.remove(item.stableKey)
                        mappings.remove(item.stableKey)
                        overwriteTarget = true
                    }
                }
            }
            if (failedTask != null) {
                if (wifiGate) {
                    skipped++
                    checkpointSafe = false
                    continue
                }
                when (remote.check(remotePath.substringBeforeLast('/'), item.displayName, item.size)) {
                    RemoteHit.SAME -> {
                        mappings.put(BackupMappingStore.Entry(item.stableKey, remotePath, item.size, item.contentUri.orEmpty()))
                        records.add(item.stableKey)
                        com.baidupcs.rust.upload.UploadRepository.purgeFailed(context, failedTask.request.id)
                        skipped++
                    }
                    RemoteHit.ABSENT -> {
                        planned += PlannedUpload(item, remotePath, overwrite = false, failedTask = failedTask)
                    }
                    RemoteHit.DIFFERENT -> {
                        planned += PlannedUpload(item, remotePath, overwrite = true, failedTask = failedTask)
                    }
                    RemoteHit.UNKNOWN -> {
                        failed++
                        errors += "$dir：无法核对失败任务的云端状态，已停止该目录本轮上传"
                    }
                }
                continue
            }
            if (wifiGate) {
                // wifiOnly 且当前非免计量网络：本轮不入队（交周期 WiFi 约束或下次 WiFi 时补），不计失败
                skipped++
                checkpointSafe = false
                continue
            }
            when (remote.check(dir, item.displayName, item.size)) {
                RemoteHit.SAME -> {
                    // 远端已有同名同大小的文件（多半是百度网盘 App 传的）：记账后跳过，别再传一份 xxx(1)
                    skipped++
                    mappings.put(BackupMappingStore.Entry(item.stableKey, remotePath, item.size, item.contentUri.orEmpty()))
                    continue
                }
                RemoteHit.DIFFERENT -> {
                    // 同名异大小表示本机内容已变化；按镜像语义覆盖旧远端文件。
                    Logger.i(TAG, "本机文件与云端同名但大小不同，覆盖云端旧文件：$remotePath")
                    overwriteTarget = true
                }
                RemoteHit.ABSENT -> Unit
                RemoteHit.UNKNOWN -> {
                    failed++
                    errors += "$dir：无法读取网盘目录，已停止该目录本轮上传"
                    continue
                }
            }
            planned += PlannedUpload(item, remotePath, overwriteTarget)
        }

        try {
            planned.map { it.remotePath.substringBeforeLast('/') }.distinct().forEach { dir ->
                remote.ensureDirectoryPath(alignedPath.trimEnd('/'), dir)
            }
        } catch (e: CloudDirectoryException) {
            _progress.value = _progress.value.copy(phase = BackupPhase.FAILED, running = false)
            return ConfigCounts(items.size, 0, skipped, failed + 1, listOf(cloudDirectoryFailure(e)), aborted = true)
        } catch (e: Exception) {
            _progress.value = _progress.value.copy(phase = BackupPhase.FAILED, running = false)
            return ConfigCounts(items.size, 0, skipped, failed + 1, listOf("创建云端备份目录失败，原因是${e.message ?: "网盘请求失败"}"), aborted = true)
        }

        // 到这里已完成本轮候选扫描、云端核对并确定待备份数量，之后才启动上传队列。
        val toSubmit = planned.distinctBy { it.remotePath }
        val plannedPaths = toSubmit.mapTo(LinkedHashSet()) { it.remotePath }
        _progress.value = BackupProgress(
            running = toSubmit.isNotEmpty(),
            phase = if (toSubmit.isEmpty()) BackupPhase.NO_CHANGES else BackupPhase.UPLOADING,
            scanned = items.size,
            total = toSubmit.size,
            uploadPaths = plannedPaths,
            deleted = deletedFiles,
        )
        for ((index, candidate) in toSubmit.withIndex()) {
            _progress.update { it.copy(current = index + 1, currentFile = candidate.item.displayName) }
            try {
                val ok = candidate.failedTask?.let { task ->
                    com.baidupcs.rust.upload.UploadRepository.resumeFailed(context, task.request.id, overwrite = candidate.overwrite)
                    true
                } ?: sink.submit(context, candidate.item, candidate.remotePath, cred, overwrite = candidate.overwrite)
                if (ok) {
                    enqueued++
                } else {
                    skipped++
                    excludeUploadPath(candidate.remotePath)
                }
            } catch (e: Exception) {
                Logger.w(TAG, "入队失败 ${candidate.item.displayName}", e)
                failed++
                errors += "${candidate.item.displayName}：${e.message ?: "入队失败"}"
                recordUploadFinished(candidate.remotePath, succeeded = false)
            }
        }
        _progress.update { it.copy(running = false, current = 0, currentFile = "") }
        if (failed == 0 && checkpointSafe && mediaSource) {
            scanStateStore!!.commit(cfg, currentMediaPoints, fullScan, fallbackCursorMillis)
        }
        return ConfigCounts(items.size, enqueued, skipped, failed, errors, deleted = deletedFiles)
    }

    /** 上传仓库回报本轮文件终态，历史任务裁剪不会影响当前进度。 */
    fun recordUploadFinished(remotePath: String, succeeded: Boolean) {
        _progress.update { state ->
            if (state.phase != BackupPhase.UPLOADING || remotePath !in state.uploadPaths) return@update state
            if (succeeded) {
                state.copy(succeededPaths = state.succeededPaths + remotePath, failedPaths = state.failedPaths - remotePath)
            } else {
                state.copy(failedPaths = state.failedPaths + remotePath, succeededPaths = state.succeededPaths - remotePath)
            }
        }
    }

    private fun excludeUploadPath(remotePath: String) {
        _progress.update { state ->
            if (remotePath !in state.uploadPaths) return@update state
            val remaining = state.uploadPaths - remotePath
            state.copy(
                uploadPaths = remaining,
                total = remaining.size,
                succeededPaths = state.succeededPaths - remotePath,
                failedPaths = state.failedPaths - remotePath,
                phase = if (remaining.isEmpty()) BackupPhase.NO_CHANGES else state.phase,
            )
        }
    }

    /** 全媒体镜像模式下，删除本地扫描范围内已消失的远端文件；保护共享目录中的其他内容。 */
    private suspend fun syncRemovedRemoteFiles(
        context: Context,
        cfg: BackupConfig,
        cred: BaiduCredentials,
        current: List<BackupItem>,
        mappings: BackupMappingStore,
        records: BackupRecordStore,
    ): Int {
        val base = cfg.targetDir.trimEnd('/')
        val remoteFiles = ArrayList<String>()
        val remoteDirs = ArrayList<String>()
        val pending = mappings.pendingDeletes()
        suspend fun collect(dir: String, depth: Int) {
            require(depth <= 8) { "云端目录层级超过限制" }
            for (page in 1..REMOTE_MAX_PAGES) {
                val entries = CoreBridge.listFilesCore(cred, dir, page, REMOTE_PAGE_SIZE)
                if (entries.isEmpty()) break
                for (entry in entries) {
                    val path = "$dir/${entry.filename}".replace("//", "/")
                    if (entry.isDir) {
                        remoteDirs += path
                        collect(path, depth + 1)
                    } else remoteFiles += path
                }
                if (entries.size < REMOTE_PAGE_SIZE) break
                require(page < REMOTE_MAX_PAGES) { "云端目录超过分页限制" }
            }
        }
        try {
            collect(base, 0)
        } catch (e: Exception) {
            Logger.w(TAG, "镜像删除跳过：无法读取目标目录 $base", e)
            throw CloudDirectoryException(base, e)
        }
        val currentKeys = current.mapTo(HashSet()) { it.stableKey }
        val currentPaths = current.mapTo(HashSet()) { remotePathOf(cfg, it) }
        val currentPathByKey = current.associate { it.stableKey to remotePathOf(cfg, it) }
        val activePaths = com.baidupcs.rust.upload.UploadRepository.items.value
            .filter { it.stage.isActive && it.request.remotePath.startsWith("$base/") }
            .mapTo(HashSet()) { it.request.remotePath }
        val staleMappings = mappings.all().filter {
            it.stableKey.startsWith(MediaStoreSource.KEY_PREFIX) &&
                (it.stableKey !in currentKeys || currentPathByKey[it.stableKey] != it.remotePath) &&
                it.remotePath.startsWith("$base/") && it.remotePath !in activePaths
        }
        val existing = remoteFiles.toHashSet()
        val existingDirs = remoteDirs.toHashSet()
        var deletedCount = 0
        if (pending.isNotEmpty()) {
            CoreBridge.deleteFilesCore(cred, pending.filter { it in existing || it in existingDirs })
            deletedCount += pending.count { it in existing }
            mappings.clearPendingDeletes()
        }
        val toDelete = staleMappings.map { it.remotePath }
            .filter { it in existing && it !in currentPaths }.distinct()
        if (toDelete.isNotEmpty()) {
            mappings.savePendingDeletes(toDelete)
            CoreBridge.deleteFilesCore(cred, toDelete)
            deletedCount += toDelete.size
            mappings.clearPendingDeletes()
        }
        // 目录不作为备份对象：文件删除后自底向上清理空目录；目录删除失败留在同一待删队列，后续继续重试。
        val remainingFiles = (existing - toDelete - pending).toMutableSet()
        val remainingDirs = existingDirs.toMutableSet()
        val emptyDirs = ArrayList<String>()
        for (dir in remoteDirs.sortedByDescending { it.count { ch -> ch == '/' } }) {
            val hasFiles = remainingFiles.any { it.startsWith("$dir/") }
            val hasChildDirs = remainingDirs.any { it != dir && it.startsWith("$dir/") }
            if (!hasFiles && !hasChildDirs && dir != base) {
                emptyDirs += dir
                remainingDirs.remove(dir)
            }
        }
        if (emptyDirs.isNotEmpty()) {
            mappings.savePendingDeletes(emptyDirs)
            try {
                CoreBridge.deleteFilesCore(cred, emptyDirs)
                mappings.clearPendingDeletes()
            } catch (e: Exception) {
                Logger.w(TAG, "空备份目录删除失败，将在后续同步重试", e)
            }
        }
        staleMappings.filter { it.remotePath !in existing || it.remotePath in toDelete || it.remotePath in currentPaths }.forEach {
            mappings.remove(it.stableKey)
            records.remove(it.stableKey)
        }
        return deletedCount
    }

    private class CloudDirectoryException(val dir: String, cause: Throwable) :
        Exception(cause.message ?: "网盘请求失败", cause)

    private fun cloudDirectoryFailure(error: CloudDirectoryException): String =
        "未能获取云端目录 ${error.dir}，原因是${error.cause?.message ?: error.message ?: "网盘请求失败"}"

    /** 远端目录内"同名文件"的比对结果。 */
    private enum class RemoteHit { SAME, DIFFERENT, ABSENT, UNKNOWN }

    /**
     * 单个配置在本轮内的远端目录索引：`目录 → (文件名 → 大小)`。
     *
     * 每个目录本轮只拉一次。当前运行会在提交前预读取本轮涉及的目录；目录不存在（百度返回 -9/31066/404）
     * 视为空目录，其他读取错误抛出 [CloudDirectoryException] 并中止本轮上传，避免在远端状态未知时重复上传或覆盖。
     */
    private class RemoteIndex(private val cred: BaiduCredentials) {
        private val cache = HashMap<String, Map<String, Long>>()
        private val missingDirs = HashSet<String>()
        suspend fun check(dir: String, name: String, size: Long): RemoteHit {
            val listing = cache[dir] ?: load(dir).also { cache[dir] = it }
            val remoteSize = listing[name] ?: return RemoteHit.ABSENT
            return if (remoteSize == size) RemoteHit.SAME else RemoteHit.DIFFERENT
        }

        suspend fun loadRequired(dir: String) {
            if (cache.containsKey(dir)) return
            cache[dir] = load(dir)
        }

        suspend fun ensureDirectoryPath(base: String, target: String) {
            if (target == base || !target.startsWith("$base/")) return
            var current = base
            for (segment in target.removePrefix("$base/").split('/').filter { it.isNotBlank() }) {
                current = "$current/$segment"
                if (!cache.containsKey(current)) loadRequired(current)
                if (current in missingDirs) {
                    try {
                        CoreBridge.createFolderCore(cred, current)
                    } catch (e: Exception) {
                        throw IllegalStateException("创建目录 $current 失败：${e.message ?: "网盘请求失败"}", e)
                    }
                    missingDirs.remove(current)
                    cache[current] = emptyMap()
                }
            }
        }

        private suspend fun load(dir: String): Map<String, Long> {
            val out = HashMap<String, Long>()
            for (page in 1..REMOTE_MAX_PAGES) {
                val entries = try {
                    CoreBridge.listFilesCore(cred, dir, page, REMOTE_PAGE_SIZE)
                } catch (e: Exception) {
                    val message = e.message.orEmpty()
                    if (message.contains("API error -9") || message.contains("31066") || message.contains("404")) {
                        missingDirs += dir
                        return emptyMap()
                    }
                    throw CloudDirectoryException(dir, e)
                }
                if (entries.isEmpty()) break
                for (e in entries) if (!e.isDir) out[e.filename] = e.size
                if (entries.size < REMOTE_PAGE_SIZE) break
            }
            return out
        }
    }

    /**
     * 远端路径 = `targetDir[/子目录]/文件名`，子目录按 [BackupConfig.groupBy]：
     * 平铺 / 还原本机目录（`DCIM/Camera`）/ `yyyy-MM-dd` / `yyyy-MM` / 本机相册名（相册名为空则该模式下也平铺）。
     */
    private fun remotePathOf(cfg: BackupConfig, item: BackupItem): String =
        "${remoteDirOf(cfg, item)}/${item.displayName}"

    /** 该项落到的远端**目录**（去重按目录预拉清单时用它，与 [remotePathOf] 同源，避免两处算歪）。 */
    private fun remoteDirOf(cfg: BackupConfig, item: BackupItem): String {
        val base = cfg.targetDir.trimEnd('/')
        return when (cfg.groupBy) {
            BackupConfig.GROUP_DAY -> item.dateTakenMillis?.let { "$base/${formatDate(it, "yyyy-MM-dd")}" } ?: base
            BackupConfig.GROUP_MONTH -> item.dateTakenMillis?.let { "$base/${formatDate(it, "yyyy-MM")}" } ?: base
            BackupConfig.GROUP_MIRROR -> item.relativePath?.let { rel ->
                // 逐段清洗（源侧目录名也可能带/或控制字符），空段丢掉，避免拼出 `//` 或坏路径
                val segs = rel.split('/')
                    .map { BaiduAlbumDir.sanitizePathSegment(it) }
                    .filter { it.isNotEmpty() }
                if (segs.isEmpty()) base else "$base/${segs.joinToString("/")}"
            } ?: base
            BackupConfig.GROUP_ALBUM -> item.groupName?.let {
                BaiduAlbumDir.sanitizePathSegment(it).takeIf { seg -> seg.isNotEmpty() }?.let { seg -> "$base/$seg" }
            } ?: base
            else -> base // GROUP_NONE 及未知值（旧配置）都平铺
        }
    }

    private fun formatDate(millis: Long, pattern: String): String =
        SimpleDateFormat(pattern, Locale.US).format(Date(millis))

    /**
     * 依当前启用配置**挂/摘**实时观察者（`Watchable` 源）。在进程入口（[com.baidupcs.rust.MainActivity]）
     * 与配置变更后调用；纯轮询源（不实现 [Watchable]）自然不入 [observers]，仅靠 WorkManager 兜底。
     */
    fun syncObservers(context: Context) {
        val app = context.applicationContext
        val enabled = BackupConfigStore(app).enabled()
        val desired = HashMap<String, BackupSource>()
        for (cfg in enabled) {
            val source = runCatching { BackupSources.of(cfg.sourceKind) }.getOrNull() ?: continue
            if (source is Watchable && source.isReady(app)) desired[cfg.id] = source
        }
        // 摘掉不再需要的
        val it = observers.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (!desired.containsKey(e.key)) {
                runCatching { e.value.close() }
                it.remove()
            }
        }
        // 挂上新增的
        for ((id, source) in desired) {
            if (observers.containsKey(id)) continue
            val handle = (source as Watchable).observe(app) { scheduleDebouncedRun(app) }
            if (handle != null) {
                observers[id] = handle
            } else {
                Logger.i(TAG, "配置 $id 观察注册失败/无权限，退化为仅周期兜底")
            }
        }
    }

    /** 释放全部观察者（一般随进程结束，测试/退出可调）。 */
    fun shutdown() {
        debounceJob?.cancel()
        debounceJob = null
        observers.values.forEach { runCatching { it.close() } }
        observers.clear()
    }

    /** 去抖：MediaStore 连发 onChange 合并成一次 [runOnce]（在 [observerScope] 上跑，不占 UI）。 */
    private fun scheduleDebouncedRun(app: Context) {
        debounceJob?.cancel()
        debounceJob = observerScope.launch {
            delay(DEBOUNCE_MS)
            runCatching { runOnce(app, TRIGGER_OBSERVER) }.onFailure { Logger.w(TAG, "去抖触发的一轮备份失败", it) }
        }
    }

    /** 当前是否"免计量"（WiFi/以太）网络：wifiOnly 配置的实时/开屏路径据此放行或跳过。 */
    private fun isUnmeteredNetwork(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    /**
     * 一轮备份的计数汇总（UI/Worker 反馈用）。
     *
     * [failed] 只涵盖**扫描/探测/入队**阶段的失败；真正"传到一半挂了"发生在上传服务层，
     * 计入 [com.baidupcs.rust.upload.UploadStage.FAILED]，由 UI 另行读 `UploadRepository` 展示。
     */
    data class RunSummary(
        val scanned: Int = 0,
        val enqueued: Int = 0,
        val skipped: Int = 0,
        val failed: Int = 0,
        val errors: List<String> = emptyList(),
        val busy: Boolean = false,
        val deleted: Int = 0,
    )

    enum class BackupPhase { IDLE, SCANNING, CHECKING, QUEUEING, UPLOADING, NO_CHANGES, FAILED }

    data class BackupProgress(
        val running: Boolean = false,
        val phase: BackupPhase = BackupPhase.IDLE,
        val scanned: Int = 0,
        val current: Int = 0,
        val total: Int = 0,
        val currentFile: String = "",
        val uploadPaths: Set<String> = emptySet(),
        val succeededPaths: Set<String> = emptySet(),
        val failedPaths: Set<String> = emptySet(),
        val deleted: Int = 0,
        val failedBeforeUpload: Int = 0,
    )
}
