package com.baidupcs.rust.share

import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.core.CoreCallException
import com.baidupcs.rust.core.CoreException
import com.baidupcs.rust.core.ShareContext
import com.baidupcs.rust.core.ShareEntry
import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.ShareSubscription
import com.baidupcs.rust.data.ShareSubscriptionStore
import com.baidupcs.rust.log.Logger

/**
 * 分享订阅检查器：枚举一条分享的**当前全部文件**，与订阅基线 [ShareSubscription.seenFsIds] 比对得出新增，
 * 并识别分享是否已失效。被 [ShareCheckWorker]（后台周期）与 [ShareSubscriptionActivity]（页内立即检查）共用。
 *
 * 全程复用 §7 已验收的分享枚举 FFI（[CoreBridge.sharePreviewCore]/[shareListRootCore]/[shareListDirCore]），
 * 零改核心。多次阻塞网络调用，**必须在 IO 线程调**。
 */
object ShareUpdateChecker {

    private const val TAG = "ShareUpdateChecker"

    private const val PAGE_NUM = 100
    private const val MAX_FILES = 5000
    private const val MAX_DEPTH = 6
    private const val MAX_NODES = 300

    /** 单条订阅的一次检查结果 */
    sealed class CheckResult {
        /** 首次建立基线：不算新增、不通知 */
        object Baseline : CheckResult()

        /** 无变化 */
        object Unchanged : CheckResult()

        /** 有新增：[count] 个新文件，[sampleNames] 至多数个样例名（供通知文案） */
        data class New(val count: Int, val sampleNames: List<String>) : CheckResult()

        /** 分享确定性失效：链接不存在/已取消/需提取码/提取码错误等（据此标「已失效」并停检） */
        data class Expired(val reason: String) : CheckResult()

        /** 瞬时错误（网络抖动/百度 5xx 等）：不判失效，交调用方退避重试 */
        data class Transient(val message: String) : CheckResult()

        /** 账号凭证失效（BDUSS 过期）：非单条分享问题，跳过本轮 */
        data class AuthFailed(val message: String) : CheckResult()
    }

    /**
     * 检查一条订阅并按结果落库：
     * - Baseline/Unchanged/New → [ShareSubscriptionStore.markSeen]（写新基线、清失效标记）；New 同时返回供通知；
     * - Expired → [ShareSubscriptionStore.markInvalid]；
     * - Transient/AuthFailed → 不落库（交调用方退避重试/跳过）。
     *
     * @param forceRecheck 手动重试：先清失效标记再判（避免上次失效残留影响本轮）。
     */
    suspend fun checkAndPersist(
        cred: BaiduCredentials,
        sub: ShareSubscription,
        store: ShareSubscriptionStore,
        forceRecheck: Boolean = false,
    ): CheckResult {
        if (forceRecheck) store.clearInvalid(sub.id)
        val target = if (forceRecheck) (store.find(sub.id) ?: sub) else sub
        val outcome = inspect(cred, target)
        val result = outcome.result
        when (result) {
            is CheckResult.Baseline, is CheckResult.Unchanged, is CheckResult.New ->
                store.markSeen(target.id, outcome.currentFsIds, outcome.totalCount)
            is CheckResult.Expired -> store.markInvalid(target.id, result.reason)
            is CheckResult.Transient, is CheckResult.AuthFailed -> Unit
        }
        return result
    }

    /**
     * 检查一条订阅，返回结果**与**当前文件集合（供调用方写基线，避免二次枚举）。
     *
     * Worker 与页内检查都调这个：拿到 [InspectOutcome.result] 决定是否通知，拿到 [InspectOutcome.currentFsIds]/
     * [InspectOutcome.totalCount] 调 [ShareSubscriptionStore.markSeen] 写回基线。
     */
    data class InspectOutcome(
        val result: CheckResult,
        val currentFsIds: Set<Long>,
        val totalCount: Int,
    )

    suspend fun inspect(cred: BaiduCredentials, sub: ShareSubscription): InspectOutcome {
        // 1) 预览解析分享（建 ctx）；失败按错误类型分流
        val ctx: ShareContext = try {
            CoreBridge.sharePreviewCore(cred, sub.url, sub.password).context
        } catch (e: Exception) {
            // 分享解析失败是最常见的「订阅不出更新」原因，必须留痕（分类结果决定是停检还是重试）
            Logger.w(TAG, "订阅解析失败：${classifyFailure(e).javaClass.simpleName}（${e.message?.take(120)}）")
            return InspectOutcome(classifyFailure(e), emptySet(), sub.lastSeenCount)
        }

        // 2) BFS 全量枚举分享树，收集当前全部文件 fsId
        val currentFsIds = HashSet<Long>()
        val newFileNames = ArrayList<String>()
        var totalFiles = 0
        var truncated = false
        val dirs = ArrayDeque<Pair<String, Int>>() // (分享内目录绝对路径, 深度)；root 用 null 路径标记
        // 根：走 shareListRootCore（个人版根不是可列 dir）
        var page = 0
        while (true) {
            page++
            val list: List<ShareEntry> = try {
                CoreBridge.shareListRootCore(cred, ctx, page, PAGE_NUM)
            } catch (e: Exception) {
                if (page == 1) {
                    Logger.w(TAG, "分享根目录列举失败：${classifyFailure(e).javaClass.simpleName}（${e.message?.take(120)}）")
                    return InspectOutcome(classifyFailure(e), emptySet(), sub.lastSeenCount)
                }
                break
            }
            for (entry in list) {
                if (entry.isDir) {
                    dirs.add(entry.path to 1)
                } else {
                    totalFiles++
                    currentFsIds.add(entry.fsId)
                    if (totalFiles >= MAX_FILES) { truncated = true; break }
                }
            }
            if (truncated || list.size < PAGE_NUM) break
        }
        // 子目录逐层下钻
        var nodes = 0
        outer@ while (dirs.isNotEmpty()) {
            val (dir, depth) = dirs.removeFirst()
            if (depth > MAX_DEPTH) { truncated = true; continue }
            if (++nodes > MAX_NODES) { truncated = true; break }
            var p = 0
            while (true) {
                p++
                val list = try {
                    CoreBridge.shareListDirCore(cred, ctx, dir, p, PAGE_NUM)
                } catch (e: Exception) {
                    // 子目录列举失败：跳过该子树（不判整条失效），但要能在日志里看出「这次基线不完整」
                    Logger.w(TAG, "子目录列举失败，已跳过该子树：${e.message?.take(120)}")
                    break
                }
                for (entry in list) {
                    if (entry.isDir) {
                        if (depth + 1 <= MAX_DEPTH) dirs.add(entry.path to (depth + 1))
                    } else {
                        totalFiles++
                        currentFsIds.add(entry.fsId)
                        if (totalFiles >= MAX_FILES) { truncated = true; break@outer }
                    }
                }
                if (list.size < PAGE_NUM) break
            }
        }

        // 3) diff
        val isFirstCheck = sub.lastCheckedAt == 0L && sub.seenFsIds.isEmpty() && sub.lastSeenCount == 0
        if (isFirstCheck) {
            return InspectOutcome(CheckResult.Baseline, currentFsIds, totalFiles)
        }
        val seen = sub.seenFsIds.toHashSet()
        val newIds = currentFsIds - seen
        // 截断基线时 seen 不完整，newIds 可能虚高：用计数增量兜底
        val effectiveNewCount = if (sub.seenTruncated || truncated) {
            maxOf(newIds.size, totalFiles - sub.lastSeenCount)
        } else {
            newIds.size
        }
        return if (effectiveNewCount <= 0) {
            InspectOutcome(CheckResult.Unchanged, currentFsIds, totalFiles)
        } else {
            // 样例名：截断时 currentFsIds 无按 fsId 反查名的索引，给空（文案退化为「有 N 个新文件」）
            InspectOutcome(CheckResult.New(effectiveNewCount, newFileNames), currentFsIds, totalFiles)
        }
    }

    /**
     * 把 [CoreCallException] 的失败按「失效 / 鉴权 / 瞬时」三类归。
     *
     * 仅当是**确定性业务错误**（ApiException/Internal）且文案命中百度分享失效特征才判 [CheckResult.Expired]；
     * 网络类（Network）与拿不准的一律 [CheckResult.Transient]（交退避重试，不误标失效）。
     */
    private fun classifyFailure(e: Throwable): CheckResult {
        val core = (e as? CoreCallException)?.cause as? CoreException ?: e as? CoreException
        return when (core) {
            is CoreException.LoginInvalid -> CheckResult.AuthFailed(core.detail)
            is CoreException.Network -> CheckResult.Transient(core.detail)
            is CoreException.ApiException ->
                if (looksLikeExpiredShare(core.detail)) CheckResult.Expired(core.detail) else CheckResult.Transient(core.detail)
            is CoreException.Internal ->
                if (looksLikeExpiredShare(core.detail)) CheckResult.Expired(core.detail) else CheckResult.Transient(core.detail)
            is CoreException.Cancelled -> CheckResult.Transient(core.detail)
            else -> CheckResult.Transient(e.message ?: "未知错误")
        }
    }

    /** 百度分享失效特征：链接不存在/已取消、提取码错误、需密码等确定性错误（errno -9/-12 等或对应文案） */
    private fun looksLikeExpiredShare(detail: String): Boolean {
        val d = detail.lowercase()
        val errnoHit = listOf("errno=-9", "errno:-9", "-9", "errno=-12", "errno:-12", "errno=2", "errno:2")
            .any { d.contains(it) }
        val textHit = listOf(
            "链接不存在", "不存在", "已取消", "取消", "分享已", "已过期的", "提取码", "密码错误", "请输入密码", "访问密码",
        ).any { detail.contains(it) }
        return errnoHit || textHit
    }
}
