package com.baidupcs.rust.download

import android.content.Context
import com.baidupcs.rust.core.TransferControl
import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.data.DownloadRecordStore
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 下载任务的**进程级单一真源**：Activity（观察者）与 [DownloadService]（执行者）共用同一份状态。
 *
 * 为什么要有它（前台服务的架构意义）：
 * - 下载执行不能再挂在 Activity 的协程作用域上——那样一旦离开页面/进程被降级就中断；
 *   搬进前台 Service 后，执行不受页面生命周期牵制，而 Service 与 Activity 之间需要一个
 *   不随页面销毁而丢失的共享状态，就是这个 [StateFlow]（进程存活期间一直在，前台服务又保证进程不被回收）；
 * - UI 只做「订阅 + 渲染」，发起动作退化成一次 [submit]。
 *
 * **持久化（断点续传 + 下载记录页的地基）**：内存列表每次 [submit]/[patch] 变更都会节流落盘到
 * [DownloadRecordStore]，进程重启后由 [hydrate] 读回（RUNNING/COPYING 冷启动降级 INTERRUPTED/FAILED）。
 * 磁盘记录是比内存更长期的真源；本类的 [StateFlow] 承载全部未删除记录 + 本次会话的进行中任务。
 *
 * **不落盘的例外**：[DownloadRequest.previewCache] 为真的「打开」临时缓存任务只在内存里流转
 * （见 [submit]/[patch]/[claimQueued] 的跳过逻辑）——它是可随时重建的临时缓存，没有续传/恢复语义，
 * 也不该污染用户的下载记录列表。
 *
 * 状态全部经 [MutableStateFlow.update] 原子更新（CAS 循环），Service 工作线程与主线程并发读写安全。
 */
object DownloadRepository {

    private val _items = MutableStateFlow<List<DownloadItem>>(emptyList())

    /** 对外只读的下载列表快照（包含全部未删除记录 + 本次会话进行中任务） */
    val items: StateFlow<List<DownloadItem>> = _items.asStateFlow()

    /** 落盘 store：首次 submit/hydrate（带 Context）时惰性建，之后 Service 无 Context 也能复用同一份 */
    private var store: DownloadRecordStore? = null

    /** 每个 id 最近一次落盘时间戳：进度类 patch 限流用，避免 500ms 一次刷爆 SharedPreferences */
    private val lastPersistMs = mutableMapOf<String, Long>()

    /** 是否已从磁盘恢复过一次，防重复 hydrate 覆盖本次会话的进行中任务 */
    private var hydrated = false

    /** 在飞任务的 FFI 控制句柄注册表（id → [TransferControl]）：Service 调 FFI 前注册、返回后置灰 */
    private val controls = ConcurrentHashMap<String, TransferControl>()

    /** 用户对在飞任务的中止意图：pause/cancel 登记，FFI 抛回「已中止」后由 Service 消费分流 */
    private val intents = ConcurrentHashMap<String, TransferIntent>()

    private fun storeFor(context: Context): DownloadRecordStore =
        store ?: DownloadRecordStore(context.applicationContext).also { store = it }

    /**
     * 进程启动后从磁盘恢复记录（幂等，仅首次生效）。由入口（Application / 首个 Activity）带 Context 调。
     *
     * 凭证不入库：按每条记录的 ownerUid 从 [CredentialsStore] 回填**发起账号**的凭证（多账号：切换
     * 活跃不劫持旧任务）；owner 已移除或未登录时用空凭证占位（仅影响「继续」，
     * DONE 记录照常展示，点继续会因凭证无效得到真实报错，符合预期）。
     */
    fun hydrate(context: Context) {
        if (hydrated) return
        hydrated = true
        val s = storeFor(context)
        val records = s.loadAll()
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
     * 入队一次下载并拉起前台服务。
     *
     * 同「远端路径」已有进行中的任务则忽略重复提交（任务主键可能已带 #n 编号，故按路径判而非按 id）。
     * 旧记录是否被同键替换由发起方（FilesActivity.nextTaskId）决定主键选型：未完成记录交接同键替换，
     * 已完成记录另起新键——**任何成品都不会因这次提交而丢索引**（不留游离文件）。
     */
    fun submit(context: Context, request: DownloadRequest) {
        val s = storeFor(context)
        intents.remove(request.id)
        var submitted: DownloadItem? = null
        _items.update { list ->
            val alreadyActive = list.any { it.request.remotePath == request.remotePath && it.stage.isActive }
            if (alreadyActive) {
                list
            } else {
                submitted = DownloadItem(request, DownloadStage.QUEUED)
                list.filterNot { it.request.id == request.id } + submitted!!
            }
        }
        submitted?.let { if (!it.request.previewCache) s.upsert(DownloadRecord.fromItem(it)) }
        DownloadService.start(context)
    }

    /** 领取所有 QUEUED 任务并原子置为 RUNNING，返回被领取的请求（Service 每次 onStartCommand 调） */
    internal fun claimQueued(): List<DownloadRequest> {
        var claimed: List<DownloadRequest> = emptyList()
        _items.update { list ->
            val toStart = list.filter { it.stage == DownloadStage.QUEUED }
            claimed = toStart.map { it.request }
            if (toStart.isEmpty()) list else list.map { if (it.stage == DownloadStage.QUEUED) it.copy(stage = DownloadStage.RUNNING) else it }
        }
        // 阶段流转必须落盘：崩溃后这条 RUNNING 记录才能被 hydrate 识别为 INTERRUPTED/PENDING_PURGE
        // （「打开」用的临时缓存任务不落盘：它没有续传/恢复语义，缓存本身可随时重下或清理）
        claimed.forEach { req -> if (!req.previewCache) find(req.id)?.let { store?.upsert(DownloadRecord.fromItem(it)) } }
        return claimed
    }

    /** 就地改某一项（进度回调、阶段流转、终态回填都走这里）；阶段变化立即落盘，纯进度按 2s 节流 */
    internal fun patch(id: String, transform: (DownloadItem) -> DownloadItem) {
        var patched: DownloadItem? = null
        var stageChanged = false
        _items.update { list ->
            list.map {
                if (it.request.id != id) return@map it
                val next = transform(it)
                stageChanged = next.stage != it.stage
                patched = next
                next
            }
        }
        val item = patched ?: return
        // 「打开」的临时缓存任务不落盘：不产生下载记录、不进下载列表，进程重启即消失（缓存文件仍可被重新命中）
        if (item.request.previewCache) return
        if (stageChanged) {
            store?.upsert(DownloadRecord.fromItem(item))
            lastPersistMs[id] = System.currentTimeMillis()
        } else {
            val now = System.currentTimeMillis()
            if (now - (lastPersistMs[id] ?: 0L) >= 2000L) {
                store?.upsert(DownloadRecord.fromItem(item))
                lastPersistMs[id] = now
            }
        }
    }

    /**
     * 立即硬删记录（从内存列表摘除 + 从磁盘移除）。
     * 调用方须**先即时删文件、确认工件确已消失后**再调本方法（保证「文件先没、记录后删」，不自产游离）；
     * DONE 但用户选择保留成品、或成品已不在本地时，也可直接调本方法仅移出记录。
     */
    fun purgeNow(id: String) {
        _items.update { list -> list.filterNot { it.request.id == id } }
        store?.hardDelete(id)
        lastPersistMs.remove(id)
        controls.remove(id)
        intents.remove(id)
    }

    // ---------------------------------------------------------------- 暂停/取消（控制通道）

    /** Service 调 FFI 前注册控制句柄（同工作线程成对调用，ConcurrentHashMap 足够） */
    internal fun registerControl(id: String, control: TransferControl) {
        controls[id] = control
    }

    /** FFI 返回后置灰：暂停过的下载终态已落 PAUSED/工件保留，句柄无用 */
    internal fun unregisterControl(id: String) {
        controls.remove(id)
    }

    /** Service 进 FFI 前自查：用户在「领取后、进 FFI 前」的窗口已点取消 → 立即 cancel 刚注册的句柄 */
    internal fun cancelRequested(id: String): Boolean = intents[id] == TransferIntent.CANCEL

    /** Service 消费一次中止意图（null = 完成/失败与用户中止无关） */
    internal fun consumeIntent(id: String): TransferIntent? = intents.remove(id)

    /**
     * 暂停：QUEUED（未开工）直接置 PAUSED；RUNNING 翻句柄——下载引擎无暂停位，pause 会中止引擎，
     * FFI 抛回「已中止」后 [DownloadService] 按意图置 PAUSED（工件 `.downloading`+`.wal` 保留，可续）。
     * COPYING 是收尾拷贝（已下完），不可中断，忽略。
     */
    fun pause(id: String) {
        val item = find(id) ?: return
        when (item.stage) {
            DownloadStage.QUEUED -> patch(id) { it.copy(stage = DownloadStage.PAUSED, message = "已暂停") }
            DownloadStage.RUNNING -> {
                val control = controls[id]
                if (control != null) {
                    intents[id] = TransferIntent.PAUSE
                    control.pause()
                } else {
                    // 领取后尚未进 FFI 的极小窗口：直接置 PAUSED，Service 进 FFI 前会自查工件状态
                    patch(id) { it.copy(stage = DownloadStage.PAUSED, message = "已暂停") }
                }
            }
            else -> {}
        }
    }

    /**
     * 取消＝完成后的删除语义：有在飞句柄则翻意图 + cancel，由 Service 在异常路径删工件并移记录；
     * QUEUED 无工件，直接移记录；COPYING 收尾中不受理（文件即将产出，走完成后的「删除」）。
     */
    fun cancel(id: String) {
        val item = find(id) ?: return
        val control = controls[id]
        when {
            control != null -> {
                intents[id] = TransferIntent.CANCEL
                control.cancel()
            }
            item.stage == DownloadStage.QUEUED -> purgeNow(id)
            item.stage == DownloadStage.RUNNING -> intents[id] = TransferIntent.CANCEL
            else -> {}
        }
    }

    /** 当前「进行中」任务数；0 时 Service 可安全停止前台 */
    internal fun activeCount(): Int = _items.value.count { it.stage.isActive }

    /** 按 id 取当前项（渲染/通知构造用） */
    fun find(id: String): DownloadItem? = _items.value.firstOrNull { it.request.id == id }

    /** 该远端路径是否有进行中的任务（浏览页长按防重用；主键可带 #n 编号，故按路径判） */
    fun hasActiveFor(remotePath: String): Boolean =
        _items.value.any { it.request.remotePath == remotePath && it.stage.isActive }

    /**
     * 计算一次下载的任务主键（[com.baidupcs.rust.files.FilesActivity] 浏览页与
     * [com.baidupcs.rust.transfer.ShareTransferController] 转存后本机下载共用）：
     * **我们产出的任何文件，任何时刻都至少有一条记录索引它**（不自产游离文件）。
     * - 同路径有「未完成」旧记录（INTERRUPTED/FAILED）→ 接管其主键同键替换：`.downloading`/`.wal`
     *   工件的所有权自然由新记录延续（resumeId 本就按远端路径哈希），索引链不断；
     * - 同路径已有「已完成」记录 → 另起新主键（`路径#2`、`#3`…）：旧记录继续索引旧成品，
     *   新任务索引新产物，两条各自可独立删除。
     */
    fun nextTaskId(remotePath: String): String {
        val list = _items.value
        val incomplete = list.firstOrNull {
            it.request.remotePath == remotePath &&
                !it.stage.isActive &&
                it.stage != DownloadStage.SUCCESS && it.stage != DownloadStage.SUCCESS_DIRECT
        }
        if (incomplete != null) return incomplete.request.id
        val used = list.mapTo(HashSet()) { it.request.id }
        if (remotePath !in used) return remotePath
        var n = 2
        while ("$remotePath#$n" in used) n++
        return "$remotePath#$n"
    }

    /**
     * 从展示列表按「目标文件（localPath）」归组，每组只留活跃代表：进行中优先，其次版本号大者。
     *
     * - **覆盖重下**复用同名目标（同 localPath）→ 历史版本被隐藏，但仍受「删除整组全扫」保护，绝不游离；
     * - **加后缀重下**目标名不同（不同 localPath）→ 各自独立可见，互不影响。
     */
    internal fun activePerTarget(items: List<DownloadItem>): List<DownloadItem> =
        items.groupBy { it.request.localPath }.map { (_, group) -> pickActive(group) }

    private fun pickActive(group: List<DownloadItem>): DownloadItem =
        group.sortedWith(
            compareByDescending<DownloadItem> { it.stage.isActive }
                .thenByDescending { versionOf(it.request.id) }
                .thenByDescending { it.request.id },
        ).first()

    /** 同一目标（localPath）的全部版本记录，用于「删除整组全扫」与「中转覆盖收尾时退役旧版本」。 */
    internal fun versionsOf(items: List<DownloadItem>, localPath: String): List<DownloadItem> =
        items.filter { it.request.localPath == localPath }

    /** 从任务主键解析版本号：基名（无 #n）记为 1，`路径#n` 记为 n（覆盖/加后缀重下会追加 #n）。 */
    internal fun versionOf(id: String): Int = id.substringAfterLast('#', "").toIntOrNull() ?: 1
}
