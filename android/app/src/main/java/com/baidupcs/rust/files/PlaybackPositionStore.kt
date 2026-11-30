package com.baidupcs.rust.files

import android.content.Context

import com.baidupcs.rust.log.Logger

/**
 * 在线播放的观看进度（按**远端路径**记，退出再进接着看）。
 *
 * 只存在本机 `shared_prefs/playback_positions.xml`，不上传、不参与备份。
 * 记的是「已播到第几毫秒」，与转码流的字节轴无关：重新取 m3u8 后按时间轴换算分片即可。
 * 日志只记时间点与条数，不记路径（路径交给 `log/Redactor` 也只会落指纹）。
 *
 * 三档保护，避免"记了个没用的位置"：
 * - 太靠前（< 5 秒）不记 —— 刚点开就退出不算看过；
 * - 太靠后（距结尾 < 30 秒）视为看完，**清掉**记录，下次从头播；
 * - 最多留 20 条，超了按最后观看时间淘汰最旧的。
 */
internal class PlaybackPositionStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 上次打 `记住进度` 的时间，用于 60 秒节流 */
    private var lastLogAt = 0L

    /** 上次看到哪；没有记录、或已经快看完时返回 0（表示从头播） */
    fun load(path: String, durationMs: Long): Long {
        val saved = prefs.getLong(POS_PREFIX + path, 0L)
        if (saved < KEEP_MIN_MS) return 0L
        if (durationMs > 0 && saved >= durationMs - KEEP_TAIL_MS) {
            Logger.d(TAG, "上次停在 ${mmss(saved)}，已接近结尾（${mmss(durationMs)}），从头播")
            return 0L
        }
        Logger.d(TAG, "续播位置 ${mmss(saved)} / ${mmss(durationMs)}")
        return saved
    }

    /** 退出/暂停时记一下；看完或太靠前就顺手把记录删掉 */
    fun save(path: String, positionMs: Long, durationMs: Long) {
        val finished = durationMs > 0 && positionMs >= durationMs - KEEP_TAIL_MS
        if (finished || positionMs < KEEP_MIN_MS) {
            if (finished) Logger.i(TAG, "已看完（${mmss(durationMs)}），清掉进度记录")
            clear(path)
            return
        }
        prefs.edit()
            .putLong(POS_PREFIX + path, positionMs)
            .putLong(AT_PREFIX + path, System.currentTimeMillis())
            .apply()
        // 播放中每 5 秒存一次，`d` 级也扛不住一小时 700 行：日志按 60 秒节流，
        // 落盘本身不节流（丢进度是要用户命的，日志丢几行无所谓）。
        val now = System.currentTimeMillis()
        if (now - lastLogAt >= LOG_GAP_MS) {
            lastLogAt = now
            Logger.d(TAG, "记住进度 ${mmss(positionMs)} / ${mmss(durationMs)}")
        }
        pruneIfNeeded()
    }

    fun clear(path: String) {
        prefs.edit().remove(POS_PREFIX + path).remove(AT_PREFIX + path).apply()
    }

    /** 条目只增不减会一直胖下去，超过上限按最后观看时间淘汰 */
    private fun pruneIfNeeded() {
        val stamps = prefs.all.filterKeys { it.startsWith(AT_PREFIX) }
        if (stamps.size <= MAX_ENTRIES) return
        val excess = stamps.size - MAX_ENTRIES
        stamps.entries
            .sortedBy { (it.value as? Long) ?: 0L }
            .take(excess)
            .forEach { clear(it.key.removePrefix(AT_PREFIX)) }
        Logger.i(TAG, "进度记录超过 $MAX_ENTRIES 条，淘汰最旧 $excess 条")
    }

    private fun mmss(ms: Long): String {
        if (ms <= 0) return "--:--"
        val total = ms / 1000
        return "%02d:%02d".format(total / 60, total % 60)
    }

    private companion object {
        const val TAG = "PlaybackPositionStore"
        const val PREFS_NAME = "playback_positions"
        const val POS_PREFIX = "pos:"
        const val AT_PREFIX = "at:"

        /** 不到 5 秒不算看过 */
        const val KEEP_MIN_MS = 5_000L

        /** 距结尾 30 秒内视为看完 */
        const val KEEP_TAIL_MS = 30_000L

        const val MAX_ENTRIES = 20

        /** `记住进度` 的日志间隔：落盘每 5 秒一次，日志一分钟一条就够定位 */
        const val LOG_GAP_MS = 60_000L
    }
}
