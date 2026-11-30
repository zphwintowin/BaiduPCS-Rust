package com.baidupcs.rust.archive

import android.content.Context
import kotlin.coroutines.cancellation.CancellationException
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.data.AppSettings
import com.baidupcs.rust.data.ArchivePasswordStore
import com.baidupcs.rust.data.ArchiveSecretStore
import com.baidupcs.rust.data.ArchiveStore
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.data.SettingsStore
import com.baidupcs.rust.data.WebDavClient
import com.baidupcs.rust.log.Logger
import java.io.File
import java.io.OutputStream

/**
 * 存档备份/恢复的编排入口（§模块 B）：把「配置 → 后端 → 汇聚分件 → 打包 zip → 传输 → 回写」串起来，
 * 供 [com.baidupcs.rust.settings.ArchiveActivity]（手动）与 [com.baidupcs.rust.MainActivity]（活跃时自动同步 / 恢复提示）共用。
 *
 * 存档默认是明文 zip；用户设了「数据备份口令」后，订阅/映射/索引三个数据分件用 AES-256-GCM 加密
 * （见 [ArchiveZip]/[ArchiveCrypto]），**主密钥始终明文**以保证可复用；口令只存在本机、恢复时需要用户重新输入。
 * 同步为「下载→新者胜合并→回传」而非盲覆盖。
 * 全部方法**阻塞（网络 + 磁盘）**，调用方须在 IO 线程调；异常/失败以 [Outcome] 的 `ok=false + message` 返回，不抛。
 */
object ArchiveManager {

    private const val TAG = "ArchiveManager"

    /** 通用操作结果（备份/删除/测试/迁移） */
    data class Outcome(val ok: Boolean, val message: String)

    /** 一次恢复的结果 */
    data class RestoreOutcome(val ok: Boolean, val message: String, val report: ArchiveStore.RestoreReport?)

    /** 依据当前配置的存档目标解析后端；目标为 NONE 或缺必要参数返回 null。BAIDU 目标会先补 uid（阻塞网络）故为 suspend */
    suspend fun resolveBackend(context: Context, settings: AppSettings): ArchiveBackend? = when (settings.archiveTarget) {
        AppSettings.ARCHIVE_BAIDU -> {
            val store = CredentialsStore(context)
            val raw = store.load() ?: return null
            val cred = runCatching { CoreBridge.ensureUid(raw, store) }.getOrNull() ?: raw
            BaiduArchiveBackend(context, cred, settings.archiveBackupDirName)
        }
        AppSettings.ARCHIVE_WEBDAV -> {
            val url = settings.webdavUrl ?: return null
            val pass = ArchiveSecretStore(context).webdavPass()
            WebDavArchiveBackend(context, WebDavClient(url, settings.webdavUser, pass), settings.webdavRemotePath)
        }
        else -> null
    }

    /**
     * 从备份恢复（**仅拉取合并、不上传**）：下载 → 解包 → 分件合并回各 store（订阅新者胜/映射并集/同步索引并集/主密钥仅在本机无时采纳）。
     *
     * 存档没加密则无需口令；加密存档用本机存的「数据备份口令」解。云端无存档 / 非法包格式 / 口令错均返回 `ok=false`。
     */
    suspend fun restoreNow(context: Context): RestoreOutcome {
        val settings = SettingsStore(context).load()
        if (settings.archiveTarget == AppSettings.ARCHIVE_NONE) {
            return RestoreOutcome(false, "未选择备份目标", null)
        }
        val backend = resolveBackend(context, settings)
            ?: return RestoreOutcome(false, "备份目标未就绪（登录/参数缺失）", null)
        val password = ArchivePasswordStore(context).load()
        val local: File = try {
            backend.downloadToLocal()
        } catch (e: Exception) {
            Logger.e(TAG, "恢复：下载云端存档失败", e)
            return RestoreOutcome(false, "下载失败：${e.message ?: e.javaClass.simpleName}", null)
        }
        return try {
            if (!ArchiveZip.looksLikeArchive(local)) {
                Logger.w(TAG, "恢复：云端存档不是本 App 的备份包，已中止")
                RestoreOutcome(false, "云端存档不是本 App 的备份包（损坏或非本格式）", null)
            } else {
                val report = ArchiveStore(context).restoreBundle(ArchiveZip.unpack(local, password))
                RestoreOutcome(true, describeReport(report), report)
            }
        } catch (e: ArchiveCrypto.PasswordRequired) {
            Logger.w(TAG, "恢复：存档已加密，但本机没有备份口令")
            RestoreOutcome(false, "这个存档设了备份口令，请先在「系统设置 → 数据备份与恢复」里填口令再恢复", null)
        } catch (e: ArchiveCrypto.PasswordMismatch) {
            Logger.w(TAG, "恢复：备份口令不对")
            RestoreOutcome(false, "备份口令不对，解不开这个存档", null)
        } catch (e: Exception) {
            Logger.e(TAG, "恢复：解包失败", e)
            RestoreOutcome(false, "解包失败：${e.message?.take(80) ?: e.javaClass.simpleName}", null)
        } finally {
            runCatching { local.delete() }
        }
    }

    /** 删除当前目标远端存档（不改本地配置；上层「关闭」时才清配置） */
    suspend fun deleteRemote(context: Context): Outcome {
        val settings = SettingsStore(context).load()
        val backend = resolveBackend(context, settings) ?: return Outcome(false, "备份目标未就绪")
        return try {
            backend.deleteRemote()
            Outcome(true, "已删除${targetLabel(settings.archiveTarget)}上的存档")
        } catch (e: Exception) {
            Logger.e(TAG, "删除远端存档失败（目标=${targetLabel(settings.archiveTarget)}）", e)
            Outcome(false, "删除失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 探某目标连通/鉴权（供选 WebDAV 时「先测再切换」；[probe] 为待测后端） */
    suspend fun probe(backend: ArchiveBackend): Outcome = try {
        backend.test()
        Outcome(true, "连接成功")
    } catch (e: Exception) {
        Logger.e(TAG, "备份目标探测失败", e)
        Outcome(false, e.message ?: e.javaClass.simpleName)
    }

    /**
     * 全量同步（§模块 B；选目标 / 手动同步都走这里，**取代「盲覆盖上传」**）：
     * ensureRemote → 若远端已有存档则下载、解包并**新者胜 + 并集合并**进本机（首次在新设备上即等于「拉取恢复」）：
     *   · 云端存的是同名文件但**不是本 App 的备份包**（损坏/被他物占用）→ **中止、绝不上传**，以免覆盖那份数据；
     * 远端无存档 → 跳过合并（首次直传）。最后把合并后的本机数据打包为明文 zip 上传（覆盖固定单文件）。
     */
    suspend fun syncNow(context: Context): Outcome {
        val settings = SettingsStore(context).load()
        if (settings.archiveTarget == AppSettings.ARCHIVE_NONE) return Outcome(false, "未开启备份")
        val backend = resolveBackend(context, settings) ?: return Outcome(false, "备份目标不可用（账号/网盘连接信息缺失）")
        val password = ArchivePasswordStore(context).load()
        return try {
            backend.ensureRemote()
            var mergedFromRemote = false
            if (backend.exists()) {
                val local = backend.downloadToLocal()
                try {
                    if (!ArchiveZip.looksLikeArchive(local)) {
                        return Outcome(false, "云端已有同名文件，但不是本 App 的备份包（可能损坏或被占用）——已中止，未覆盖")
                    }
                    ArchiveStore(context).restoreBundle(ArchiveZip.unpack(local, password))
                    mergedFromRemote = true
                } finally {
                    runCatching { local.delete() }
                }
            }
            val zip = ArchiveZip.pack(context, ArchiveStore(context).buildBundle(), password)
            try {
                backend.upload(zip)
            } finally {
                runCatching { zip.delete() }
            }
            SettingsStore(context).update { it.copy(lastArchiveBackupAt = System.currentTimeMillis()) }
            Outcome(true, if (mergedFromRemote) "已同步（已与云端合并）" else "已同步（本机首次上传，云端无旧存档）")
        } catch (e: CancellationException) {
            throw e
        } catch (e: ArchiveCrypto.PasswordRequired) {
            Logger.w(TAG, "同步：云端存档已加密，但本机没有备份口令")
            Outcome(false, "云端存档设了备份口令，请先在「系统设置 → 数据备份与恢复」里填口令（否则无法合并，也不会上传以免覆盖）")
        } catch (e: ArchiveCrypto.PasswordMismatch) {
            Logger.w(TAG, "同步：备份口令不对")
            Outcome(false, "备份口令不对，解不开云端存档——已中止，未覆盖")
        } catch (e: Exception) {
            Logger.e(TAG, "同步备份失败（目标=${targetLabel(settings.archiveTarget)}）", e)
            Outcome(false, e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 原样导出远端存档 zip 到 [out]（供「下载备份文件」；不合并、不改本机）。[out] 由调用方（SAF）打开并负责关闭。
     */
    suspend fun copyRemoteArchiveTo(context: Context, out: OutputStream): Outcome {
        val settings = SettingsStore(context).load()
        val backend = resolveBackend(context, settings) ?: return Outcome(false, "备份目标未就绪")
        val local: File = try {
            backend.downloadToLocal()
        } catch (e: Exception) {
            Logger.e(TAG, "导出：下载云端存档失败", e)
            return Outcome(false, "下载失败：${e.message ?: e.javaClass.simpleName}")
        }
        return try {
            val copied = local.inputStream().use { it.copyTo(out) }
            Outcome(true, "已导出备份文件（$copied B）")
        } catch (e: Exception) {
            Logger.e(TAG, "导出：写入目标文件失败", e)
            Outcome(false, "写入失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { local.delete() }
        }
    }

    /**
     * 原样上传用户选定的本地存档文件 [sourceFile] 覆盖远端（供「上传备份文件」逃生通道；**不校验内容、不合并**）。
     */
    suspend fun uploadArchiveFrom(context: Context, sourceFile: File): Outcome {
        val settings = SettingsStore(context).load()
        if (settings.archiveTarget == AppSettings.ARCHIVE_NONE) return Outcome(false, "未选择备份目标")
        if (!sourceFile.exists() || sourceFile.length() <= 0L) return Outcome(false, "待上传文件不存在或为空")
        val backend = resolveBackend(context, settings) ?: return Outcome(false, "备份目标未就绪")
        return try {
            backend.ensureRemote()
            backend.upload(sourceFile)
            SettingsStore(context).update { it.copy(lastArchiveBackupAt = System.currentTimeMillis()) }
            Outcome(true, "已上传备份文件到${targetLabel(settings.archiveTarget)}")
        } catch (e: Exception) {
            Logger.e(TAG, "上传备份文件失败（${sourceFile.name}）", e)
            Outcome(false, "上传失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun targetLabel(target: String): String = when (target) {
        AppSettings.ARCHIVE_BAIDU -> "百度网盘"
        AppSettings.ARCHIVE_WEBDAV -> "WebDAV"
        else -> "（未配置）"
    }

    private fun describeReport(r: ArchiveStore.RestoreReport): String = buildString {
        append("同步完成：订阅新增 ${r.subsAdded} 条、更新 ${r.subsUpdated} 条、映射 ${r.mappings} 条")
        if (r.syncAdded > 0 || r.syncUpdated > 0) {
            append("、同步索引新增 ${r.syncAdded} 条/更新 ${r.syncUpdated} 条")
        }
        when {
            r.keyRestored -> append("；主密钥已从备份恢复")
            r.keySkipped -> append("；本机已有主密钥，未覆盖")
            !r.keyInArchive -> append("；该备份未含主密钥")
        }
    }
}
