package com.baidupcs.rust.archive

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 存档打包。
 *
 * 分件（都是各 store 的既有导出格式，解压后任一个 `.json` 都能单独导入别处）：
 * - [ENTRY_MANIFEST]：版本 + 生成时间 + 是否含主密钥 + 是否加密（供快速判读）；
 * - [ENTRY_SUBS]：分享订阅表；
 * - [ENTRY_MAPPING]：加密文件名映射；
 * - [ENTRY_SYNC_INDEX]：分享同步落盘索引（[com.baidupcs.rust.data.ShareSyncIndexStore] 导出格式）；
 * - [ENTRY_KEY]（可选）：主密钥 `encryption.json`（仅本机有密钥时写入）。
 *
 * ## 口令只加密"数据"，不加密主密钥
 *
 * 设了口令时，[ENTRY_SUBS]/[ENTRY_MAPPING]/[ENTRY_SYNC_INDEX] 打进内层 zip 后用 [ArchiveCrypto]
 * 加密成 [ENTRY_PAYLOAD]，外层仍是普通 zip：`manifest.json` + `encryption.json`（**明文**）+ `payload.enc`。
 *
 * 主密钥**刻意不参与口令加密**：它是解密"客户端加密上传的文件"的唯一钥匙，一旦被口令锁住，
 * 用户忘记口令就等于所有加密文件永久报废；而这份密钥本来就躺在用户自己的网盘里，保密性由网盘账号承担。
 * 换句话说：口令保护的是"同步/订阅/映射这些元数据"，不是"能不能再打开自己的文件"。
 *
 * 兼容：v2 的"整包加密"存档（密文里含主密钥）仍能解开——[unpack] 先看文件头 `PCSARCH1`。
 */
object ArchiveZip {

    /** 远端固定单存档文件名（覆盖式，保证不膨胀；两目标共用此名） */
    const val ARCHIVE_FILE_NAME = "baidupcs_archive.zip"

    const val ENTRY_MANIFEST = "manifest.json"
    const val ENTRY_SUBS = "subscriptions.json"
    const val ENTRY_MAPPING = "mapping.json"
    const val ENTRY_SYNC_INDEX = "sync_index.json"
    const val ENTRY_KEY = "encryption.json"

    /** 设了口令时，上面三个数据分件打成内层 zip 后的密文分件名 */
    const val ENTRY_PAYLOAD = "payload.enc"

    /** 存档结构版本（后续分件演进时据此做兼容）。3 = 口令只加密数据分件、主密钥明文。 */
    const val ARCHIVE_VERSION = 3

    /**
     * 一份存档的分件内容（均为对应 store 的导出文本）。[encryption] 为 null 表示本机无主密钥、不打包该分件。
     */
    data class Bundle(
        val subscriptions: String,
        val mapping: String,
        val encryption: String?,
        val syncIndex: String = "[]",
        val version: Int = ARCHIVE_VERSION,
        val createdAt: Long = System.currentTimeMillis(),
    )

    /**
     * 把 [Bundle] 打成存档并落到 App 私有 `cacheDir`（返回该文件，供上传后即时删除）。
     *
     * @param password 非空则把数据分件加密（主密钥仍明文）；null/空 = 全明文 zip（与旧版本存档兼容）
     *
     * 阻塞（磁盘写），调用方须在 IO 线程调。
     */
    fun pack(context: Context, bundle: Bundle, password: String? = null): File {
        val bytes = if (password.isNullOrEmpty()) {
            plainZip(bundle)
        } else {
            val payload = ArchiveCrypto.encrypt(dataZip(bundle), password)
            containerZip(bundle, payload)
        }
        val out = File(context.applicationContext.cacheDir, ARCHIVE_FILE_NAME)
        out.writeBytes(bytes)
        return out
    }

    /**
     * 解包为 [Bundle]（[password] 非空时先解密数据分件）。缺分件用空集合兜底；分件名不识别的忽略。
     *
     * 加密存档需要口令：没给抛 [ArchiveCrypto.PasswordRequired]，给错抛 [ArchiveCrypto.PasswordMismatch]。
     * 非法 zip 抛异常（调用方先以 [looksLikeArchive] 判定、失败即中止不覆盖）。阻塞，IO 线程调。
     */
    fun unpack(zipFile: File, password: String? = null): Bundle {
        var raw = zipFile.readBytes()
        // v2 旧格式：整个文件是密文
        if (ArchiveCrypto.isEncrypted(raw)) raw = ArchiveCrypto.decrypt(raw, password)

        val outer = readEntries(raw)
        val payload = outer[ENTRY_PAYLOAD]
        val data = if (payload != null) readEntries(ArchiveCrypto.decrypt(payload, password)) else outer

        var version = ARCHIVE_VERSION
        var createdAt = 0L
        outer[ENTRY_MANIFEST]?.let { manifest ->
            runCatching {
                val o = JSONObject(manifest.toString(Charsets.UTF_8))
                version = o.optInt("version", ARCHIVE_VERSION)
                createdAt = o.optLong("createdAt", 0L)
            }
        }

        return Bundle(
            subscriptions = textOf(data, ENTRY_SUBS) ?: "[]",
            mapping = textOf(data, ENTRY_MAPPING) ?: "{}",
            // 主密钥在外层（v3 明文），v2 与全明文存档则在内层
            encryption = textOf(outer, ENTRY_KEY) ?: textOf(data, ENTRY_KEY),
            syncIndex = textOf(data, ENTRY_SYNC_INDEX) ?: "[]",
            version = version,
            createdAt = createdAt,
        )
    }

    /**
     * 是不是本 App 的存档：加密包看文件头，其余看 zip 里有没有我们的分件名。
     * （避免把外来/损坏文件当空存档合并后回传覆盖）
     */
    fun looksLikeArchive(zipFile: File): Boolean = try {
        val raw = zipFile.readBytes()
        if (ArchiveCrypto.isEncrypted(raw)) {
            true
        } else {
            val names = readEntries(raw).keys
            names.any { it == ENTRY_SUBS || it == ENTRY_MAPPING || it == ENTRY_MANIFEST }
        }
    } catch (e: Exception) {
        false
    }

    /** 这个口令能不能解开该存档（给「恢复前先验一下」的场景用）。 */
    fun matchesPassword(file: File, password: String?): Boolean = try {
        unpack(file, password)
        true
    } catch (e: Exception) {
        false
    }

    private fun manifestOf(bundle: Bundle, encrypted: Boolean): String = JSONObject().apply {
        put("version", bundle.version)
        put("createdAt", bundle.createdAt)
        put("hasKey", bundle.encryption != null)
        put("hasSyncIndex", true)
        put("encrypted", encrypted)
        put("app", "BaiduPCS-Rust")
    }.toString()

    /** 全明文（无口令）：单个 zip 装下所有分件。 */
    private fun plainZip(bundle: Bundle): ByteArray {
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use { zos ->
            writeText(zos, ENTRY_MANIFEST, manifestOf(bundle, encrypted = false))
            writeText(zos, ENTRY_SUBS, bundle.subscriptions)
            writeText(zos, ENTRY_MAPPING, bundle.mapping)
            writeText(zos, ENTRY_SYNC_INDEX, bundle.syncIndex)
            bundle.encryption?.let { writeText(zos, ENTRY_KEY, it) }
        }
        return buffer.toByteArray()
    }

    /** 内层数据 zip（不含主密钥、不含 manifest——那两个留在外层）。 */
    private fun dataZip(bundle: Bundle): ByteArray {
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use { zos ->
            writeText(zos, ENTRY_SUBS, bundle.subscriptions)
            writeText(zos, ENTRY_MAPPING, bundle.mapping)
            writeText(zos, ENTRY_SYNC_INDEX, bundle.syncIndex)
        }
        return buffer.toByteArray()
    }

    /** 外层容器 zip：manifest（明文）+ 主密钥（明文）+ 数据密文。 */
    private fun containerZip(bundle: Bundle, payload: ByteArray): ByteArray {
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use { zos ->
            writeText(zos, ENTRY_MANIFEST, manifestOf(bundle, encrypted = true))
            bundle.encryption?.let { writeText(zos, ENTRY_KEY, it) }
            writeBytes(zos, ENTRY_PAYLOAD, payload)
        }
        return buffer.toByteArray()
    }

    private fun readEntries(bytes: ByteArray): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                out[entry.name] = zis.readBytes()
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return out
    }

    private fun textOf(entries: Map<String, ByteArray>, name: String): String? =
        entries[name]?.toString(Charsets.UTF_8)

    private fun writeText(zos: ZipOutputStream, name: String, text: String) =
        writeBytes(zos, name, text.toByteArray(Charsets.UTF_8))

    private fun writeBytes(zos: ZipOutputStream, name: String, bytes: ByteArray) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(bytes)
        zos.closeEntry()
    }
}
