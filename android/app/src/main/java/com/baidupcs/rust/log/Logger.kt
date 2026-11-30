package com.baidupcs.rust.log

import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * App 内唯一的日志出口。
 *
 * 为什么不用 `android.util.Log`：本机（以及多数国产 ROM 的正式包）`logcat -d` 读不到应用日志，
 * 崩溃后更是无从追溯；所以日志必须自己落盘，再由用户显式「导出日志」。
 *
 * 两档开关（用户在设置页控制）：
 * - **记录报错信息**（默认开，errors）：`w`/`e`/崩溃栈。这是排查故障的底线，关掉等于放弃诊断。
 * - **详细运行日志**（默认关，verbose）：`v`/`d`/`i` 的逐步骤流水。脱敏强度与默认档一致（文件名只留指纹）。
 *
 * 所有落盘内容都先过 [Redactor]：磁盘上不会有明文 BDUSS/令牌/密码/手机号/文件名（详细档除外）。
 *
 * 写入策略：`e`/崩溃走同步写（进程可能马上死，异步会丢最后一行），其余走单线程队列，
 * 避免主线程 IO。文件 512KB × 3 轮转，崩溃日志单独一份 256KB。
 */
object Logger {

    const val DIR_NAME = "logs"
    private const val RUN_LOG = "app.log"
    private const val CRASH_LOG = "crash.log"
    private const val MAX_BYTES = 512L * 1024L
    private const val MAX_FILES = 3
    private const val MAX_CRASH_BYTES = 256L * 1024L
    private const val MAX_FRAMES = 40

    @Volatile private var errorsEnabled = true
    @Volatile private var verboseEnabled = false
    @Volatile private var dir: File? = null
    @Volatile private var writtenBytes = 0L
    private val inited = AtomicBoolean(false)
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "log-writer").apply { isDaemon = true }
    }
    private val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    /** 在 `Application.onCreate` 里调一次；重复调用无副作用。 */
    fun init(context: Context) {
        if (!inited.compareAndSet(false, true)) return
        val target = File(context.applicationContext.filesDir, DIR_NAME)
        runCatching { target.mkdirs() }
        dir = target.takeIf { it.isDirectory }
        writtenBytes = File(target, RUN_LOG).let { if (it.exists()) it.length() else 0L }
    }

    /** 设置页保存时调用，立即生效（不必重启进程）。 */
    fun configure(errors: Boolean, verbose: Boolean) {
        errorsEnabled = errors
        verboseEnabled = verbose
        i("Logger", "配置更新：记录报错=$errors，详细日志=$verbose")
    }

    fun isErrorsEnabled(): Boolean = errorsEnabled

    fun isVerboseEnabled(): Boolean = verboseEnabled

    fun v(tag: String, msg: String) {
        if (verboseEnabled) write("V", tag, msg, null, false)
    }

    fun d(tag: String, msg: String) {
        if (verboseEnabled) write("D", tag, msg, null, false)
    }

    fun i(tag: String, msg: String) {
        if (verboseEnabled) write("I", tag, msg, null, false)
    }

    fun w(tag: String, msg: String, tr: Throwable? = null) {
        if (errorsEnabled) write("W", tag, msg, tr, false)
    }

    fun e(tag: String, msg: String, tr: Throwable? = null) {
        if (errorsEnabled) write("E", tag, msg, tr, true)
    }

    /** 当前所有日志文件（导出用），按新到旧。 */
    fun logFiles(context: Context): List<File> {
        val base = File(context.applicationContext.filesDir, DIR_NAME)
        if (!base.isDirectory) return emptyList()
        return base.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".log") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    fun totalBytes(context: Context): Long = logFiles(context).sumOf { it.length() }

    /**
     * 未捕获异常的落盘。**不看 errors 开关**：用户关掉「记录报错信息」后崩溃就不该留痕，
     * 但这里由 [CrashHandler] 先行判断；保留无参调用是为了崩溃路径尽量简单、不再抛二次异常。
     */
    internal fun writeCrash(context: Context, thread: Thread, error: Throwable) {
        val base = dir ?: return
        val text = buildString {
            append("===== crash ").append(stamp.format(Date())).append(" =====\n")
            append("app=").append(versionName(context)).append('\n')
            append("device=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" / android ").append(Build.VERSION.RELEASE)
                .append(" (sdk ").append(Build.VERSION.SDK_INT).append(")\n")
            append("thread=").append(thread.name).append('\n')
            append("verbose=").append(verboseEnabled).append(" errors=").append(errorsEnabled).append('\n')
            append("type=").append(error.javaClass.name).append('\n')
            append(Redactor.sanitize(error.toString())).append('\n')
            error.stackTrace.take(MAX_FRAMES).forEach {
                append("    at ").append(Redactor.sanitize(it.toString())).append('\n')
            }
            var cause = error.cause
            var depth = 0
            while (cause != null && depth < 5) {
                append("caused by: ").append(Redactor.sanitize(cause.toString())).append('\n')
                cause = cause.cause
                depth++
            }
            append('\n')
        }
        synchronized(this) {
            runCatching {
                if (!ensureDir(base)) return
                val file = File(base, CRASH_LOG)
                if (file.length() > MAX_CRASH_BYTES) {
                    val old = File(base, "crash.1.log")
                    old.delete()
                    file.renameTo(old)
                }
                file.appendText(text)
            }
        }
    }

    private fun write(level: String, tag: String, msg: String, tr: Throwable?, sync: Boolean) {
        val base = dir ?: return
        val head = buildString {
            append(stamp.format(Date())).append(' ').append(level)
            append('/').append(tag)
            append(" [").append(Thread.currentThread().name).append("] ")
        }
        val body = buildString {
            append(Redactor.sanitize(msg))
            if (tr != null) {
                append('\n').append("    ").append(Redactor.sanitize(tr.toString()))
                tr.stackTrace.take(MAX_FRAMES).forEach {
                    append('\n').append("    at ").append(Redactor.sanitize(it.toString()))
                }
            }
        }
        val line = head + body + "\n"
        val task = Runnable { appendLine(base, line) }
        if (sync) {
            task.run()
        } else {
            runCatching { writer.execute(task) }
        }
    }

    private fun appendLine(base: File, line: String) {
        synchronized(this) {
            runCatching {
                if (!ensureDir(base)) return
                if (writtenBytes > MAX_BYTES) rotate(base)
                File(base, RUN_LOG).appendText(line)
                writtenBytes += line.length.toLong()
            }
        }
    }

    /**
     * 日志目录可能被设置页的「清理缓存」整目录删掉（`init` 有 `inited` 闸门，不会二次建）。
     * 每次写之前确认一次：否则 `appendText` 抛 `FileNotFoundException`，被外层 `runCatching` 静默吞掉，
     * 用户开着「记录报错信息」却什么都收不到。
     */
    private fun ensureDir(base: File): Boolean {
        if (base.isDirectory) return true
        runCatching { base.mkdirs() }
        return base.isDirectory
    }

    /** app.log → app.1.log → app.2.log，最旧的丢弃。 */
    private fun rotate(base: File) {
        File(base, "app.${MAX_FILES - 1}.log").delete()
        for (i in MAX_FILES - 2 downTo 1) {
            val from = File(base, "app.$i.log")
            if (from.exists()) from.renameTo(File(base, "app.${i + 1}.log"))
        }
        val current = File(base, RUN_LOG)
        if (current.exists()) current.renameTo(File(base, "app.1.log"))
        writtenBytes = 0L
    }

    private fun versionName(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
    }.getOrDefault("?")
}
