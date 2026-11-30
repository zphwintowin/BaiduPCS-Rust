package com.baidupcs.rust.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.baidupcs.rust.log.Logger

/**
 * 业务参数配置持久化：明文 SharedPreferences。
 *
 * 与 [CredentialsStore] 的区别：这里存的是线程数 / 分片大小 / UI 开关等**非敏感**参数，
 * 不需要 Keystore 加密。暂不引入 Jetpack DataStore，是为了跟现有「纯 Activity + View 代码、
 * 无 Flow」的架构保持一致；将来要做「改一处全局实时响应」再评估换 DataStore。
 */
class SettingsStore(context: Context) {

    private companion object {
        const val TAG = "SettingsStore"
        const val PREFS_FILE = "baidupcs_settings.xml"
        const val KEY_SETTINGS = "app_settings"
        const val KEY_LAST_NETDISK_PATH = "last_netdisk_path"
    }

    private val appContext = context.applicationContext

    private val prefs = appContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

    /** 读取配置：从未保存过返回 [AppSettings.DEFAULT]；历史数据损坏时回退默认但**不覆盖**原值 */
    fun load(): AppSettings {
        val json = prefs.getString(KEY_SETTINGS, null) ?: return AppSettings.DEFAULT
        return AppSettings.fromJson(json) ?: run {
            Logger.w(TAG, "配置解析失败，本次回退默认值（原始数据未清除，下次保存才会重写）")
            AppSettings.DEFAULT
        }
    }

    /** 保存配置，自动盖章 savedAt */
    fun save(settings: AppSettings) {
        val stamped = settings.copy(savedAt = System.currentTimeMillis())
        prefs.edit().putString(KEY_SETTINGS, stamped.toJson()).apply()
        Logger.i(TAG, "配置已保存 savedAt=${stamped.savedAt}")
    }

    /** 丢弃已存配置、回到 [AppSettings.DEFAULT]；调用方需再 `save()` 才会重新写盘 */
    fun reset() {
        prefs.edit().remove(KEY_SETTINGS).apply()
        Logger.i(TAG, "配置已重置为默认")
    }

    /**
     * 局部改配置（读-改-写）：供浏览页首装选目录等处单独更新某个字段，
     * 不必把整张表单搬过来。[transform] 收到当前配置、返回改后的新配置。
     */
    fun update(transform: (AppSettings) -> AppSettings) {
        save(transform(load()))
    }

    /**
     * 校验已存的 SAF Tree URI 是否仍持有可持久化的读+写授权。
     *
     * SAF 授权会因「卸载重装 / 用户在系统设置里撤销访问」而失效，
     * 失效后 URI 字符串还在但读写会抛 SecurityException，必须在用之前查一次。
     * `persistedUriPermissions` 本身只返回持久化过的授权，故无需再判 flags。
     */
    fun hasDownloadDirAccess(treeUri: String?): Boolean {
        if (treeUri.isNullOrEmpty()) return false
        val target = Uri.parse(treeUri)
        return appContext.contentResolver.persistedUriPermissions.any {
            it.uri == target && it.isReadPermission && it.isWritePermission
        }
    }

    /**
     * 上次浏览的网盘目录（[AppSettings.rememberNetdiskPath] 的实际存放点）。
     *
     * 刻意**不放进 [AppSettings]**：这是会话状态而非用户显式配置，
     * 混在一起会让「重置为推荐默认」连带清掉浏览历史，语义不对。
     * 关闭记住路径时读到 null（调用方按根目录处理），不清除已存值，
     * 便于用户重新打开开关后恢复现场。
     */
    fun lastNetdiskPath(): String? =
        if (load().rememberNetdiskPath) prefs.getString(KEY_LAST_NETDISK_PATH, null) else null

    /**
     * 记录当前浏览目录。无条件存（包括 "/"），
     * “要不要用”完全由 [lastNetdiskPath] 按开关判定，这里不做筛选。
     */
    fun saveNetdiskPath(path: String) {
        prefs.edit().putString(KEY_LAST_NETDISK_PATH, path).apply()
    }

    /** 释放已失效的下载目录 URI（避免带着一个必然报错的 URI 进入下载链路） */
    fun releaseDownloadDirPermission(treeUri: String?) {
        if (treeUri.isNullOrEmpty()) return
        try {
            appContext.contentResolver.releasePersistableUriPermission(
                Uri.parse(treeUri),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (_: Exception) {
            // 本来就没有授权，释放失败无需处理
        }
    }
}
