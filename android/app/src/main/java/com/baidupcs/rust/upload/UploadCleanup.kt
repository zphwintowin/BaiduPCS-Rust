package com.baidupcs.rust.upload

import android.content.Context
import java.io.File

/**
 * 上传记录**拥有的磁盘工件**的解析与即时删除：私有临时件 + 断点续传会话两份（对称 §5C，但方向相反）。
 *
 * 与下载删除语义的关键差异：
 * - 上传的「成品」在**网盘**上，本切片不提供删网盘文件（需后端 delete FFI，超范围），
 *   故 SUCCESS 记录**没有任何本地工件**——删记录仅移出记录，不动网盘；
 * - 上传的「半成品」是 STAGING 阶段拷进私有目录的临时件（[stagingFile]），引擎只读它、不产别的残料，
 *   传成功后 Service 当场删除它；FAILED/PAUSED/INTERRUPTED 时它可能残留，由用户「删除」即时清理；
 * - **断点续传会话**（[sessionFile]，`{resumeId}.upload.json`）是核心 FFI 在传中持续落盘的断点快照：
 *   成功/取消时核心自删、「删除」时这里兜底清（含 `.tmp` 中间态），失败/暂停/被杀则保留供「继续」。
 *   主键按任务 id 推导（[resumeIdFor]）：id 持久化在记录里，会话命名跨进程稳定，无需另存字段。
 *
 * **删除=同步、先删文件后删记录**：当场删临时件+会话，调用方据返回的「是否确认消失」才决定 `purgeNow`；
 * 删不掉则报错、保留记录让用户重试（无后台 GC）。
 */
object UploadCleanup {

    /** 会话主键：任务 id 可含 `/`、`#` 不能直接做文件名，取 MD5 前缀（仅命名用，非安全用途） */
    fun resumeIdFor(id: String): String =
        "up_" + java.security.MessageDigest.getInstance("MD5")
            .digest(id.toByteArray())
            .joinToString("") { "%02x".format(it) }

    /** 会话目录（私有 filesDir，跨重启存活）：与下载 WAL 目录同款约定 */
    fun sessionDir(context: Context): File =
        File(context.filesDir, "uploads_resume").apply { mkdirs() }

    /** 断点续传会话文件（核心 FFI 据它跨进程续传；删记录时必须一并清，不留游离） */
    fun sessionFile(context: Context, id: String): File =
        File(sessionDir(context), "${resumeIdFor(id)}.upload.json")

    /** 私有临时件（STAGING 阶段产物，始终是本 App 拥有、可安全删） */
    fun stagingFile(record: UploadRecord): File = File(record.stagingPath)

    /** 本记录是否有「可删的本地工件」：临时件或会话任一还在（SUCCESS 后都被删→无） */
    fun hasDeletableFinal(context: Context, record: UploadRecord): Boolean =
        stagingFile(record).exists() || sessionFile(context, record.id).exists()

    /** 尽力删私有临时件 + 会话（含 `.json.tmp` 中间态；幂等，不存在视作已达成）；返回是否全部确认消失 */
    fun deleteStaging(context: Context, record: UploadRecord): Boolean {
        val f = stagingFile(record)
        if (f.exists()) runCatching { f.delete() }
        val sess = sessionFile(context, record.id)
        if (sess.exists()) runCatching { sess.delete() }
        val tmp = File(sess.absolutePath + ".tmp")
        if (tmp.exists()) runCatching { tmp.delete() }
        return !stagingFile(record).exists() && !sessionFile(context, record.id).exists()
    }
}
