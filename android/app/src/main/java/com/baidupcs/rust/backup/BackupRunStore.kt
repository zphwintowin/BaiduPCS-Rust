package com.baidupcs.rust.backup

import android.content.Context
import org.json.JSONArray

/**
 * 「最近一轮备份」的结果快照（落 SharedPreferences，键见 companion）。
 *
 * 为什么需要落盘：`BackupEngine.lastRunAtMillis` 只是内存字段，进程一重启，状态行的
 * 「上次备份 …」就消失；而失败数原本只写进 Log——本机 ROM 的 `logcat` 读不到任何东西，
 * 等于「照片没传上去」在界面上完全不可见。这份快照让**所有触发路径**（冷启动 / 存活期 /
 * 周期 / 相册变更）的结果都能在下次打开页面时看到。
 */
data class BackupRunState(
    val atMillis: Long,
    val trigger: String,
    val scanned: Int,
    val enqueued: Int,
    val skipped: Int,
    val failed: Int,
    /** 失败项的可读原因（最多 [BackupRunStore.MAX_ERRORS] 条，每条已在引擎侧截断）。 */
    val errors: List<String>,
    /** 本轮从云端删除的文件数。目录不计数。 */
    val deleted: Int = 0,
)

/** [BackupRunState] 的 SharedPreferences 读写（与台账/上传记录同一套存法，不引 DataStore）。 */
class BackupRunStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 无历史（或记录损坏）时返回 null，调用方按「本进程还没跑过」处理。 */
    fun load(): BackupRunState? {
        val at = prefs.getLong(KEY_AT, 0L)
        if (at <= 0L) return null
        return BackupRunState(
            atMillis = at,
            trigger = prefs.getString(KEY_TRIGGER, "") ?: "",
            scanned = prefs.getInt(KEY_SCANNED, 0),
            enqueued = prefs.getInt(KEY_ENQUEUED, 0),
            skipped = prefs.getInt(KEY_SKIPPED, 0),
            failed = prefs.getInt(KEY_FAILED, 0),
            errors = decodeErrors(prefs.getString(KEY_ERRORS, null)),
            deleted = prefs.getInt(KEY_DELETED, 0),
        )
    }

    fun save(state: BackupRunState) {
        prefs.edit()
            .putLong(KEY_AT, state.atMillis)
            .putString(KEY_TRIGGER, state.trigger)
            .putInt(KEY_SCANNED, state.scanned)
            .putInt(KEY_ENQUEUED, state.enqueued)
            .putInt(KEY_SKIPPED, state.skipped)
            .putInt(KEY_FAILED, state.failed)
            .putInt(KEY_DELETED, state.deleted)
            .putString(KEY_ERRORS, encodeErrors(state.errors))
            .apply()
    }

    /** 距上一轮完成的时间（无历史视为「很久以前」，让开屏补跑放行）。 */
    fun millisSinceLastRun(): Long {
        val at = prefs.getLong(KEY_AT, 0L)
        if (at <= 0L) return Long.MAX_VALUE
        return (System.currentTimeMillis() - at).coerceAtLeast(0L)
    }

    private fun encodeErrors(errors: List<String>): String =
        JSONArray(errors.take(MAX_ERRORS)).toString()

    private fun decodeErrors(raw: String?): List<String> {
        if (raw.isNullOrEmpty()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotEmpty() }
        }.getOrDefault(emptyList())
    }

    companion object {
        private const val PREFS_NAME = "backup_run"
        private const val KEY_AT = "at"
        private const val KEY_TRIGGER = "trigger"
        private const val KEY_SCANNED = "scanned"
        private const val KEY_ENQUEUED = "enqueued"
        private const val KEY_SKIPPED = "skipped"
        private const val KEY_FAILED = "failed"
        private const val KEY_DELETED = "deleted"
        private const val KEY_ERRORS = "errors"

        /** 状态行最多展示 2 条，多留一条给排查；不做无界增长。 */
        const val MAX_ERRORS = 3
    }
}
