package com.baidupcs.rust

import android.app.Application
import android.os.Build
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.data.EncryptionKeyStore
import com.baidupcs.rust.data.SecurePrefs
import com.baidupcs.rust.data.SettingsStore
import com.baidupcs.rust.log.CrashHandler
import com.baidupcs.rust.log.Logger

/**
 * 应用入口：只做启动期的两件"必须早于任何页面"的事。
 *
 * 1. **初始化落盘日志**（[Logger.init]）并读设置生效（报错记录/详细日志）；
 * 2. **安装崩溃钩子**（[CrashHandler.install]）——必须在这里装，装晚一步就漏掉启动期崩溃，
 *    而启动期恰恰是最容易崩的阶段（加密存储初始化、FFI 加载）。
 *
 * 不在这里做凭证校验等重业务；这里只观察应用前后台切换，用于安排两小时后的尽力目录刷新。
 */
class PcsApp : Application() {

    private var startedActivityCount = 0

    override fun onCreate() {
        super.onCreate()
        Logger.init(this)
        // 设置读取失败（首次安装、存储损坏）时按默认值走：报错开、详细关。
        val settings = runCatching { SettingsStore(this).load() }.getOrNull()
        Logger.configure(
            errors = settings?.logErrors ?: true,
            verbose = settings?.logVerbose ?: false,
        )
        CrashHandler.install(this)
        // 整个应用退到后台后安排 2 小时后的单次刷新；回前台立即取消，下一次后台重新计时。
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) {
                if (startedActivityCount == 0) {
                    com.baidupcs.rust.files.NetdiskRefreshScheduler.cancel(this@PcsApp)
                }
                startedActivityCount++
            }

            override fun onActivityStopped(activity: android.app.Activity) {
                startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
                if (startedActivityCount == 0) com.baidupcs.rust.files.NetdiskRefreshScheduler.schedule(this@PcsApp)
            }

            override fun onActivityCreated(activity: android.app.Activity, state: android.os.Bundle?) = Unit
            override fun onActivityResumed(activity: android.app.Activity) = Unit
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, state: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
        })
        Logger.i(
            TAG,
            "启动：sdk=${Build.VERSION.SDK_INT}，型号=${Build.MODEL}，进程重启",
        )

        // 预热加密偏好：`EncryptedSharedPreferences.create()` 冷启动首次要 ~85ms（Keystore 解主密钥 +
        // 逐条解密）。首页一打开就要读凭证，放主线程会顶在冷启动关键路径上；这里丢到后台线程先解掉，
        // 页面里的 `SecurePrefs.get()` 命中缓存即可（[SecurePrefs] 自身线程安全）。
        Thread({
            val t0 = System.nanoTime()
            val ok = runCatching {
                SecurePrefs.get(this@PcsApp, CredentialsStore.PREFS_FILE)
                SecurePrefs.get(this@PcsApp, EncryptionKeyStore.PREFS_FILE)
            }.isSuccess
            Logger.d(TAG, "加密偏好预热完成（${(System.nanoTime() - t0) / 1_000_000}ms，ok=$ok）")
        }, "secure-prefs-warmup").apply { isDaemon = true }.start()
    }

    companion object {
        const val TAG = "PcsApp"
    }
}
