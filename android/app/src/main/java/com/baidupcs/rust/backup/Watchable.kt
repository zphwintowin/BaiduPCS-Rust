package com.baidupcs.rust.backup

import android.content.Context

/**
 * 可选的**实时观察能力**缝（开闭原则在触发层的落点）：只有"能被系统推送变化"的源才实现它。
 *
 * - 媒体源实现 → 挂 [android.database.ContentObserver] 到 MediaStore，新图入库即回调（进程存活期实时）；
 * - 文件夹/纯轮询源**不实现**本接口 → 引擎自然跳过，仅走 WorkManager 周期。
 *
 * 引擎 [BackupEngine] 用 `if (source is Watchable)` 判定，不对任何具体源类型做 `when`，加新源不改触发逻辑。
 */
interface Watchable {
    /**
     * 注册对该源数据变化的观察。[onChange] 由实现方在检测到变化时回调（引擎侧已接去抖）。
     * 返回一个可关闭句柄用于注销；注册失败/无权限时返回 `null`（引擎退化为仅周期兜底）。
     */
    fun observe(context: Context, onChange: () -> Unit): AutoCloseable?
}
