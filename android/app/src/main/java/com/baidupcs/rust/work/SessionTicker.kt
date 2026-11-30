package com.baidupcs.rust.work

import com.baidupcs.rust.log.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 「App 存活期」定时器：进程活着就按固定间隔触发，进程被杀即停。
 *
 * 之所以需要它：国内没有 GMS，「后台被清」之后系统不会替我们把进程拉起来，
 * `ContentObserver` 这类依赖进程活着的回调也会随之失效。所以在「关闭周期档 / 周期档迟到」
 * 的场景下，唯一还能保证的节奏就是「App 在前台或刚退到后台的这段时间里每 N 分钟补一次」。
 *
 * 刻意不做成 WorkManager 周期任务：那会变成两个周期任务互相打架（也绕不开 Doze 的
 * 维护窗口），这里要的恰恰是「只在存活期生效」这个更弱的语义。
 *
 * 用法：`restart(key) { ... }` 幂等（先取消旧 job）；条件不满足时用 `stop(key)`。
 */
object SessionTicker {

    /** 默认 15 分钟（与 WorkManager 的周期下界一致，便于两套节奏对齐） */
    const val DEFAULT_INTERVAL_MS = 15L * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val jobs = HashMap<String, Job>()

    /**
     * 按 [key] 启动（或重启）一个存活期定时器：每 [intervalMs] 执行一次 [action]，
     * 单次异常吞掉（不能让一次网络抖动把整条节奏打断）。
     */
    @Synchronized
    fun restart(key: String, intervalMs: Long = DEFAULT_INTERVAL_MS, action: suspend () -> Unit) {
        jobs.remove(key)?.cancel()
        Logger.d(TAG, "启动存活期定时器 $key，间隔 ${intervalMs / 60_000} 分钟")
        jobs[key] = scope.launch {
            while (isActive) {
                delay(intervalMs)
                // 吞异常是为了不让一次网络抖动打断整条节奏，但必须留痕：
                // 否则「定时器在跑但什么都没做」会成为最难查的一类问题。
                runCatching { action() }.onFailure {
                    Logger.e(TAG, "定时器 $key 本轮执行失败", it)
                }
            }
        }
    }

    @Synchronized
    fun stop(key: String) {
        if (jobs.remove(key) != null) Logger.d(TAG, "停止存活期定时器 $key")
    }

    private const val TAG = "SessionTicker"
}
