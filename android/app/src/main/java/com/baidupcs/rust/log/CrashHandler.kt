package com.baidupcs.rust.log

import android.content.Context
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 全局崩溃钩子：把未捕获异常写进 `crash.log` 再交回系统默认处理。
 *
 * 注意两点：
 * 1. 必须**先落盘再转交**——转交后进程立刻结束，晚一步就什么都留不下；
 * 2. 不能吞掉异常（不 return）。吞掉会让系统以为"已处理"，既不弹崩溃提示也不重建进程，
 *    App 会停在半死状态，比崩溃更难查。
 *
 * 与「记录报错信息」开关联动：用户关掉开关后不再记录（尊重显式选择）。
 */
object CrashHandler {

    private val installed = AtomicBoolean(false)

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is CrashHandlerDelegate) return
        Thread.setDefaultUncaughtExceptionHandler(CrashHandlerDelegate(app, previous))
    }

    /** 记录设备与应用版本，供导出包里的 info.txt 复用它，避免两处口径不一致。 */
    fun describe(context: Context): String = buildString {
        append("android ").append(Build.VERSION.RELEASE)
        append(" (sdk ").append(Build.VERSION.SDK_INT).append(")")
        append(", ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
        append(", abi=").append(Build.SUPPORTED_ABIS.joinToString("/"))
        append(", app=").append(
            runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
            }.getOrDefault("?"),
        )
        append(" (").append(context.packageName).append(')')
    }

    private class CrashHandlerDelegate(
        private val app: Context,
        private val previous: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, error: Throwable) {
            // 这里绝不能再抛异常：一旦抛出，原始崩溃会变成"记录崩溃时又崩了"。
            runCatching {
                if (Logger.isErrorsEnabled()) Logger.writeCrash(app, thread, error)
            }
            if (previous != null && previous !is CrashHandlerDelegate) {
                previous.uncaughtException(thread, error)
            } else {
                // 没有上一层处理器时手动走一遍系统默认行为（结束进程），避免 App 卡死。
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }
}
