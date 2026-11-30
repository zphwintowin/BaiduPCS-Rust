package com.baidupcs.rust.upload

import android.content.Context
import com.baidupcs.rust.core.TransferControl
import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.data.UploadRecordStore
import com.baidupcs.rust.log.Logger
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 上传任务的**进程级单一真源**：Activity（观察者）与 [UploadService]（执行者）共用同一份状态。
 *
 * 与 [com.baidupcs.rust.download.DownloadRepository] 同构：
 * - 执行搬进前台 Service，不挂 Activity 协程作用域——离开页面/进程降级都不中断在传的文件；
 * - Service 写、Activity 读，靠这份进程级 [StateFlow] 通信（前台服务保证进程不被回收）；
 * - 每次 [submit]/[patch] 变更节流落盘到 [UploadRecordStore]，进程重启后由 [hydrate] 读回
 *   （QUEUED/STAGING/UPLOADING 冷启动降级 INTERRUPTED）。
 *
 * 状态全部经 [MutableStateFlow.update] 原子更新（CAS 循环），Service 工作线程与主线程并发读写安全。
 */
object UploadRepository {

    private const val TAG = "UploadRepository"

    /// 每类历史记录（已完成 / 失败 / 上次进程在飞的）保留的条数；PAUSED 不裁
    private const val KEEP_PER_KIND = 30

    private val _items = MutableStateFlow<List<UploadItem>>(emptyList())

    /** 对外只读的上传列表快照（包含全部未删除记录 + 本次会话进行中任务） */
    val items: StateFlow<List<UploadItem>> = _items.asStateFlow()

    /** 落盘 store：首次 submit/hydrate（带 Context）时惰性建，之后 Service 无 Context 也能复用同一份 */
    private var store: UploadRecordStore? = null

    /** 每个 id 最近一次落盘时间戳：进度类 patch 限流用，避免 500ms 一次刷爆 SharedPreferences */
    private val lastPersistMs = mutableMapOf<String, Long>()

    /** 是否已从磁盘恢复过一次，防重复 hydrate 覆盖本次会话的进行中任务 */
    private var hydrated = false

    /** 在飞上传的 FFI 控制句柄注册表（id → [TransferControl]）：暂停/继续靠它驱动引擎保活挂起 */
    private val controls = ConcurrentHashMap<String, TransferControl>()

    /** 用户对在飞任务的中止意图：目前只有 CANCEL 走它（引擎中止后 Service 消费分流），暂停不碰令牌 */
    private val intents = ConcurrentHashMap<String, TransferIntent>()

    private fun storeFor(context: Context): UploadRecordStore =
        store ?: UploadRecordStore(context.applicationContext).also { store = it }

    /**
     * 进程启动后从磁盘恢复记录（幂等，仅首次生效）。由入口（首个 Activity）带 Context 调。
     *
     * 凭证不入库：按每条记录的 ownerUid 从 [CredentialsStore] 回填**发起账号**的凭证（多账号：切换
     * 活跃不劫持旧任务）；owner 已移除或未登录时用空凭证占位（仅影响「重新上传」，
     * DONE 记录照常展示，点重新上传会因凭证无效得到真实报错，符合预期）。
     */
    fun hydrate(context: Context) {
        if (hydrated) return
        hydrated = true
        val s = storeFor(context)
        val records = pruneRecords(context, s.loadAll())
        if (records.isEmpty()) return
        val credStore = CredentialsStore(context)
        val emptyCred = BaiduCredentials(
            bduss = "",
            ptoken = null,
            stoken = null,
            baiduid = null,
            passid = null,
            panpsc = null,
            csrfToken = null,
            rawCookie = "",
            userAgent = "",
            savedAt = 0,
        )
        _items.update { current ->
            val liveIds = current.mapTo(HashSet()) { it.request.id }
            current + records.filterNot { it.id in liveIds }.map {
                it.toItem(credStore.credForOwner(it.ownerUid) ?: emptyCred)
            }
        }
    }

    /**
     * 冷启动裁剪：**每类历史记录只留最近 [KEEP_PER_KIND] 条**（一次写盘），其余连临时件一起清掉。
     *
     * 真机教训：单次相册备份两千多张，进程被杀时磁盘上留下一千多条
     * `QUEUED/STAGING/UPLOADING` 记录（它们不会变成 SUCCESS，只会在 hydrate 时降级成
     * INTERRUPTED）—— 打开上传列表就是一千多行「未完成（可续传）0%」，卡好几秒，
     * 而备份本来就会重扫、这些「续传」对用户毫无价值。
     *
     * 分档规则（够用就停，不做全量历史）：
     * - SUCCESS / 普通 FAILED / 上次进程里在飞的（QUEUED|STAGING|UPLOADING）→ 各留最近 30 条；
     * - 相册备份 FAILED 是待重试工作项，直到成功、源被确认删除或被新媒体快照替换才清理；
     * - PAUSED 全留（用户显式暂停，要能回来续）；
     * - 裁剪掉的记录**先一次写盘删记录**，再在后台线程删它们的 staging/会话文件
     *   （删不掉的由「清理缓存 → 上传暂存/续传会话」兜底，不阻塞启动）。
     */
    private fun pruneRecords(context: Context, records: List<UploadRecord>): List<UploadRecord> {
        if (records.isEmpty()) return records
        val byRecent = compareByDescending<UploadRecord> { it.updatedAt }
        fun keepOf(predicate: (UploadRecord) -> Boolean): Set<String> =
            records.filter(predicate).sortedWith(byRecent).take(KEEP_PER_KIND).mapTo(HashSet()) { it.id }

        val kept = HashSet<String>()
        kept += keepOf { it.stage == UploadStage.SUCCESS }
        kept += keepOf { it.stage == UploadStage.FAILED }
        // Failed album-backup tasks are the durable retry queue; keep them until the backup engine resolves them.
        kept += records.filter {
            it.stage == UploadStage.FAILED && it.backupSourceKey.startsWith(com.baidupcs.rust.backup.MediaStoreSource.KEY_PREFIX)
        }.map { it.id }
        // 上次进程里在飞的记录：只有**临时件还在**才算真能续传，否则是死记录（备份会重扫重传，留着只会堆列表）
        kept += records.filter {
            (it.stage == UploadStage.QUEUED ||
                it.stage == UploadStage.STAGING ||
                it.stage == UploadStage.UPLOADING) &&
                it.stagingPath.isNotEmpty() &&
                java.io.File(it.stagingPath).exists()
        }.sortedWith(byRecent).take(KEEP_PER_KIND).mapTo(HashSet()) { it.id }
        records.filter { !it.stage.isActive && it.stage != UploadStage.SUCCESS && it.stage != UploadStage.FAILED }
            .mapTo(kept) { it.id } // PAUSED / INTERRUPTED（上次已降级过的）全留

        val dropped = records.filterNot { it.id in kept }
        if (dropped.isEmpty()) return records
        store?.retain { it.id in kept }
        Logger.i(TAG, "上传记录裁剪：保留 ${kept.size} 条，丢弃 ${dropped.size} 条历史记录")
        // 临时件回收放后台：可能上千个文件，绝不能卡启动
        Thread {
            var ok = 0
            dropped.forEach { rec ->
                if (runCatching { UploadCleanup.deleteStaging(context.applicationContext, rec) }
                        .getOrDefault(false)
                ) ok++
            }
            Logger.i(TAG, "旧上传记录的临时件回收：${dropped.size} 条，成功 $ok")
        }.apply { name = "upload-record-sweep"; isDaemon = true }.start()
        return records.filter { it.id in kept }
    }

    /**
     * **已完成的记录只留最近 [KEEP_PER_KIND] 条**（运行期用：一次备份两千多张时，
     * 每成功一张就往内存+磁盘加一条，不限住会让落盘 JSON 涨到 1MB+、
     * 每次进度落盘都整表回写，打开记录页还要全量解析）。
     *
     * 裁剪必须**一次写盘**（[com.baidupcs.rust.data.JsonListStore.retain]）而不是逐条删：
     * 两千条逐条 hardDelete 是 O(n²) 次整表回写，首次启动会卡死。
     */
    private fun trimSuccess() {
        val successes = _items.value.filter { it.stage == UploadStage.SUCCESS }
        if (successes.size <= KEEP_PER_KIND) return
        val keepIds = successes.takeLast(KEEP_PER_KIND).mapTo(HashSet()) { it.request.id }
        _items.update { cur ->
            cur.filter { it.stage != UploadStage.SUCCESS || it.request.id in keepIds }
        }
        val dropped = store?.retain { it.stage != UploadStage.SUCCESS || it.id in keepIds } ?: 0
        if (dropped > 0) Logger.i(TAG, "已完成的上传记录只保留最近 $KEEP_PER_KIND 条，已丢弃 $dropped 条")
    }

    /**
     * 入队一次上传并拉起前台服务。
     *
     * 同「网盘目标路径」已有进行中的任务则忽略重复提交（任务主键可能已带 #n 编号，故按路径判而非按 id）。
     * 旧记录是否被同键替换由发起方（FilesActivity.nextTaskId）决定主键选型：未完成记录交接同键替换，
     * 已完成记录另起新键——**任何记录都不会因这次提交而丢索引**。
     */
    fun submit(context: Context, request: UploadRequest) {
        val s = storeFor(context)
        intents.remove(request.id)
        var submitted: UploadItem? = null
        _items.update { list ->
            val alreadyActive = list.any { it.request.remotePath == request.remotePath && it.stage.isActive }
            if (alreadyActive) {
                list
            } else {
                submitted = UploadItem(request, UploadStage.QUEUED)
                list.filterNot { it.request.id == request.id } + submitted!!
            }
        }
        submitted?.let { s.upsert(UploadRecord.fromItem(it)) }
        UploadService.start(context)
    }

    /** 领取所有 QUEUED 任务并原子置为 STAGING，返回被领取的请求（Service 每次 onStartCommand 调） */
    internal fun claimQueued(): List<UploadRequest> {
        var claimed: List<UploadRequest> = emptyList()
        _items.update { list ->
            val toStart = list.filter { it.stage == UploadStage.QUEUED }
            claimed = toStart.map { it.request }
            if (toStart.isEmpty()) list else list.map { if (it.stage == UploadStage.QUEUED) it.copy(stage = UploadStage.STAGING) else it }
        }
        // 阶段流转必须落盘：崩溃后这条记录才能被 hydrate 识别为 INTERRUPTED
        claimed.forEach { req -> find(req.id)?.let { store?.upsert(UploadRecord.fromItem(it)) } }
        return claimed
    }

    /** 就地改某一项（进度回调、阶段流转、终态回填都走这里）；阶段变化立即落盘，纯进度按 2s 节流 */
    internal fun patch(id: String, transform: (UploadItem) -> UploadItem) {
        var patched: UploadItem? = null
        var stageChanged = false
        var totalChanged = false
        _items.update { list ->
            list.map {
                if (it.request.id != id) return@map it
                val next = transform(it)
                stageChanged = next.stage != it.stage
                totalChanged = next.total != it.total
                patched = next
                next
            }
        }
        val item = patched ?: return
        if (stageChanged || totalChanged) {
            store?.upsert(UploadRecord.fromItem(item))
            lastPersistMs[id] = System.currentTimeMillis()
            if (stageChanged && item.request.backupSourceKey.startsWith(com.baidupcs.rust.backup.MediaStoreSource.KEY_PREFIX) &&
                item.stage in setOf(UploadStage.SUCCESS, UploadStage.FAILED)
            ) {
                com.baidupcs.rust.backup.BackupEngine.recordUploadFinished(
                    item.request.remotePath,
                    succeeded = item.stage == UploadStage.SUCCESS,
                )
            }
            if (item.stage == UploadStage.SUCCESS) trimSuccess()
        } else {
            val now = System.currentTimeMillis()
            if (now - (lastPersistMs[id] ?: 0L) >= 2000L) {
                store?.upsert(UploadRecord.fromItem(item))
                lastPersistMs[id] = now
            }
        }
    }

    /**
     * 立即硬删记录（从内存列表摘除 + 从磁盘移除）。
     * 调用方须**先即时删私有临时件、确认工件确已消失后**再调本方法（保证「文件先没、记录后删」，不自产游离）；
     * SUCCESS（无本地工件）时也可直接调本方法仅移出记录。
     */
    fun purgeNow(id: String) {
        _items.update { list -> list.filterNot { it.request.id == id } }
        store?.hardDelete(id)
        lastPersistMs.remove(id)
        controls.remove(id)
        intents.remove(id)
    }

    /** 清理已失败上传的私有工件并移除记录（远端核对确认文件已存在后调用）。 */
    fun purgeFailed(context: Context, id: String) {
        val item = find(id) ?: return
        if (item.stage != UploadStage.FAILED) return
        if (UploadCleanup.deleteStaging(context, UploadRecord.fromItem(item))) purgeNow(id)
    }

    /** Drop a non-retryable missing-source task from the upload UI; cloud cleanup is tracked separately. */
    fun forgetMissingBackupSource(context: Context, id: String) {
        val item = find(id) ?: return
        if (!item.request.backupSourceKey.startsWith(com.baidupcs.rust.backup.MediaStoreSource.KEY_PREFIX)) return
        if (!UploadCleanup.deleteStaging(context, UploadRecord.fromItem(item))) {
            Logger.w(TAG, "本地源已消失，上传工件未能完全清理：${item.request.remotePath}")
        }
        purgeNow(id)
    }

    /** Replace or forget a terminal failed task; do not retain stale retry metadata. */
    fun discardFailed(context: Context, id: String) {
        val item = find(id) ?: return
        if (item.stage != UploadStage.FAILED) return
        if (!UploadCleanup.deleteStaging(context, UploadRecord.fromItem(item))) {
            Logger.w(TAG, "失败上传工件未能完全清理：${item.request.remotePath}")
        }
        purgeNow(id)
    }

    /** 失败任务经远端核对确实缺失后重新入队。 */
    fun resumeFailed(context: Context, id: String, overwrite: Boolean = false) {
        val item = find(id) ?: return
        if (item.stage != UploadStage.FAILED) return
        val cred = CredentialsStore(context).credForOwner(item.request.cred.uid) ?: item.request.cred
        submit(context, item.request.copy(cred = cred, resume = false, overwrite = overwrite, retryCount = 0))
    }

    // ---------------------------------------------------------------- 暂停/取消/继续（控制通道）

    /** Service 调 FFI 前注册控制句柄 */
    internal fun registerControl(id: String, control: TransferControl) {
        controls[id] = control
    }

    /** FFI 返回后置灰 */
    internal fun unregisterControl(id: String) {
        controls.remove(id)
    }

    /** Service 进 FFI 前自查：用户在「领取后、进 FFI 前」窗口已点取消 */
    internal fun cancelRequested(id: String): Boolean = intents[id] == TransferIntent.CANCEL

    /** Service 消费一次中止意图（null = 完成/失败与用户中止无关） */
    internal fun consumeIntent(id: String): TransferIntent? = intents.remove(id)

    /**
     * 暂停：UPLOADING 且有在飞句柄 → 翻引擎暂停位（**引擎保活**、uploadid/分片态驻内存，
     * 会话文件同步落盘保跨进程可续）并立即置 PAUSED；QUEUED/STAGING（引擎未起）直接置 PAUSED，
     * Service 进 FFI 前自查阶段、不强行开工。
     */
    fun pause(id: String) {
        val item = find(id) ?: return
        when (item.stage) {
            UploadStage.QUEUED, UploadStage.STAGING ->
                patch(id) { it.copy(stage = UploadStage.PAUSED, message = "已暂停") }
            UploadStage.UPLOADING -> {
                val control = controls[id]
                if (control != null) {
                    control.pause()
                    patch(id) { it.copy(stage = UploadStage.PAUSED, message = "已暂停（点继续即续，断点已落盘）") }
                } else {
                    patch(id) { it.copy(stage = UploadStage.PAUSED, message = "已暂停") }
                }
            }
            else -> {}
        }
    }

    /**
     * 取消＝完成后的删除语义：有在飞句柄则翻意图 + cancel，由 Service 在异常路径删 staging+会话并移记录；
     * QUEUED 无工件直接移记录；STAGING 登记意图由 Service 在进 FFI 前消费（已拷的 staging 顺手删）。
     */
    fun cancel(id: String) {
        val item = find(id) ?: return
        val control = controls[id]
        when {
            control != null -> {
                intents[id] = TransferIntent.CANCEL
                control.cancel()
            }
            item.stage == UploadStage.QUEUED -> purgeNow(id)
            item.stage == UploadStage.STAGING || item.stage == UploadStage.UPLOADING ->
                intents[id] = TransferIntent.CANCEL
            else -> {}
        }
    }

    /**
     * 继续：优先走**保活引擎秒续**（本进程句柄还在，翻暂停位即继续）；
     * 否则（进程重启后的 PAUSED/INTERRUPTED）用原快照重新入队并置 resume=true，
     * 核心据会话文件断点续传（会话失效则静默从头传，staging 由 Service 重拷保在）。
     */
    fun resume(context: Context, id: String) {
        val item = find(id) ?: return
        val control = controls[id]
        if (control != null && item.stage == UploadStage.PAUSED) {
            control.resume()
            patch(id) { it.copy(stage = UploadStage.UPLOADING, message = null) }
            // 全部暂停时前台服务可能已自停；重拉一次恢复常驻通知（先置 UPLOADING 再拉，
            // 避免 onStartCommand 末尾因 activeCount==0 又把它收掉；已在跑则仅多一次空领取，无副作用）
            UploadService.start(context)
            return
        }
        if (item.stage != UploadStage.PAUSED && item.stage != UploadStage.INTERRUPTED) return
        val cred = CredentialsStore(context).credForOwner(item.request.cred.uid) ?: item.request.cred
        submit(context, item.request.copy(cred = cred, resume = true))
    }

    /** 当前「进行中」任务数；0 时 Service 可安全停止前台 */
    internal fun activeCount(): Int = _items.value.count { it.stage.isActive }

    /** 某状态的任务数（`_items` 由 [hydrate] 从 [UploadRecordStore] 恢复，跨进程重启有效）。 */
    fun countByStage(stage: UploadStage): Int = _items.value.count { it.stage == stage }

    /**
     * (进行中, 失败) 两个数——备份页状态行据此回答"照片到底传上去没有"。
     *
     * 备份引擎的 [com.baidupcs.rust.backup.BackupEngine.RunSummary.failed] 只覆盖扫描/入队阶段；
     * 真正传到一半失败（断网、鉴权过期、目标目录被删）只落在 [UploadStage.FAILED] 里，必须从这边读。
     */
    fun transferTally(): Pair<Int, Int> {
        val backupItems = _items.value.filter {
            it.request.backupSourceKey.startsWith(com.baidupcs.rust.backup.MediaStoreSource.KEY_PREFIX)
        }
        return backupItems.count { it.stage.isActive } to backupItems.count { it.stage == UploadStage.FAILED }
    }

    fun failedSummary(limit: Int = 3): String = _items.value
        .filter {
            it.stage == UploadStage.FAILED &&
                it.request.backupSourceKey.startsWith(com.baidupcs.rust.backup.MediaStoreSource.KEY_PREFIX)
        }
        .take(limit)
        .joinToString("；") { "${it.request.filename}：${it.message ?: "上传未完成"}" }

    /** 按 id 取当前项（渲染/通知构造用） */
    fun find(id: String): UploadItem? = _items.value.firstOrNull { it.request.id == id }

    /** Failed album uploads for this account; the backup engine refreshes their source before retry. */
    fun failedBackupItems(ownerUid: Long): List<UploadItem> = _items.value.filter {
        it.stage == UploadStage.FAILED &&
            it.request.backupSourceKey.startsWith(com.baidupcs.rust.backup.MediaStoreSource.KEY_PREFIX) &&
            (ownerUid == 0L || it.request.cred.uid == ownerUid)
    }

    /** 该网盘目标路径是否有进行中的任务（浏览页防重复上传；主键可带 #n 编号，故按路径判） */
    fun hasActiveFor(remotePath: String): Boolean =
        _items.value.any { it.request.remotePath == remotePath && it.stage.isActive }

    /**
     * 从展示列表按「网盘目标（remotePath）」归组，每组只留活跃代表：进行中优先，其次版本号大者。
     *
     * - **覆盖重传**复用同名目标（同 remotePath）→ 历史版本被隐藏，但仍受「删除整组全扫」保护；
     * - 加后缀走百度自动改名（新 remotePath 未知）→ 各记录 remotePath 相同，同组按版本倒序取活跃代表。
     */
    internal fun activePerTarget(items: List<UploadItem>): List<UploadItem> =
        items.groupBy { it.request.remotePath }.map { (_, group) -> pickActive(group) }

    private fun pickActive(group: List<UploadItem>): UploadItem =
        group.sortedWith(
            compareByDescending<UploadItem> { it.stage.isActive }
                .thenByDescending { versionOf(it.request.id) }
                .thenByDescending { it.request.id },
        ).first()

    /** 同一目标（remotePath）的全部版本记录，用于「删除整组全扫」。 */
    internal fun versionsOf(items: List<UploadItem>, remotePath: String): List<UploadItem> =
        items.filter { it.request.remotePath == remotePath }

    /** 从任务主键解析版本号：基名（无 #n）记为 1，`路径#n` 记为 n（覆盖重传会追加 #n）。 */
    internal fun versionOf(id: String): Int = id.substringAfterLast('#', "").toIntOrNull() ?: 1
}
