package com.baidupcs.rust.data

import android.util.Base64
import java.io.File
import java.util.UUID

/**
 * 加密文件命名（纯名称启发式，零依赖、不碰 FFI）：与后端 `EncryptionService` 的同名方法逐字节对齐。
 *
 * 后端规则：加密**文件**名 = `UUIDv4.bin`，加密**目录**名 = 纯 `UUIDv4`。判定即「剥掉 `.bin` 后能否解析为 UUID」。
 * Java [UUID.randomUUID] 生成的是 v4、`toString()` 为小写带连字符，与 Rust `uuid::Uuid::new_v4()` 完全同形，
 * 故手机生成的 `UUID.bin` 与后端生成的可互相识别、命名空间一致——这是「格式与原版兼容」在命名层的体现。
 *
 * 为什么是 `.bin` 不是曾经用过的 `.dat`：`.dat` 在 VCD（Video CD）时代是 MPEG-1 视频流的惯用容器名，
 * 百度网盘 `categorylist` 分类据此把 `.dat` 归到「视频」chip，导致加密上传的照片/文档出现在「视频」而不是
 * 「其他」下。`.bin` 不属于百度已知任何媒体/文档类型，实测确认会被兜底归到「其他」（真机走加密上传 →
 * 全盘分类浏览 → 「其他」chip 命中）。这纯粹是命名层约定，
 * 与加密算法无关（加解密只看文件头 magic 字节，不看后缀）；历史用旧后缀上传的文件不兼容，需要手动删除重传。
 */
object EncryptionNaming {

    /** 加密文件扩展名，与后端 `ENCRYPTED_FILE_EXTENSION` 同值 */
    const val ENCRYPTED_EXT = ".bin"

    /** 生成一个加密文件名：`<UUIDv4>.bin`（与后端 `generate_encrypted_filename` 同规则） */
    fun newEncryptedFileName(): String = UUID.randomUUID().toString() + ENCRYPTED_EXT

    /** 文件名是否为加密文件（`UUID.bin`）：剥扩展名后能解析为 UUID 即认定 */
    fun isEncryptedFileName(name: String): Boolean =
        name.endsWith(ENCRYPTED_EXT) && parseUuid(name.removeSuffix(ENCRYPTED_EXT)) != null

    /** 目录名是否为加密目录（纯 UUID） */
    fun isEncryptedFolderName(name: String): Boolean = parseUuid(name) != null

    /** 宽松解析 UUID（仅接受标准 8-4-4-4-12 十六进制形式），非法返回 null */
    private fun parseUuid(stem: String): UUID? = try {
        if (stem.length == 36) UUID.fromString(stem) else null
    } catch (_: IllegalArgumentException) {
        null
    }

    /**
     * 从加密文件头读出 master_nonce 的 Base64（供映射记录 nonce 字段，纯信息、解密不依赖）。
     *
     * 头布局（与后端 file_parser 一致，共 31 字节）：magic[6] + algo[1] + master_nonce[12] +
     * original_size[8 LE] + total_chunks[4 LE]。master_nonce 在偏移 7..19。文件不足 19 字节返回空串。
     */
    fun masterNonceBase64(datFile: File): String {
        return try {
            val head = ByteArray(19)
            datFile.inputStream().use { it.read(head) }
            Base64.encodeToString(head.copyOfRange(7, 19), Base64.NO_WRAP)
        } catch (_: Exception) {
            ""
        }
    }

    /** 文件头 magic，与后端 `MAGIC_V1` 逐字节一致：本项目加密格式的字节级独有指纹 */
    private val MAGIC = byteArrayOf(0xA3.toByte(), 0x7F.toByte(), 0x2C.toByte(), 0x91.toByte(), 0xE4.toByte(), 0x5B.toByte())

    /**
     * 加密文件头校验结果：直观确认「是不是本项目加密的」以及用的是哪种算法。
     *
     * 类型名/方法名里的 `Dat` 是历史后缀 `.dat` 留下的命名残留，与当前实际使用的 `.bin` 后缀无关，
     * 仅指「读文件头」这件事本身，不代表文件名一定长这样。
     */
    sealed class DatHeaderStatus {
        /** magic 匹配、算法 = AES-256-GCM，可解密 */
        object AesOk : DatHeaderStatus()

        /** magic 匹配、算法 = ChaCha20-Poly1305，可解密（后端按头部 algo 字节分派算法） */
        object ChaCha : DatHeaderStatus()

        /** magic 不匹配 / 算法字节未知 → 不是本项目加密格式（或已损坏） */
        object NotOurFormat : DatHeaderStatus()

        /** 文件过小 / 头不足 7 字节，读不出 magic */
        object TooShort : DatHeaderStatus()
    }

    /**
     * 读本地加密文件前 7 字节（magic[6] + algo[1]）判定加密格式——纯本地读文件头、不碰远端、不碰 FFI。
     * 名称启发式（[isEncryptedFileName]）只能判「长得像」，本函数给出「是不是本项目格式」的**决定性证据**：
     * magic 是本项目独有指纹，algo 字节 0=AES-256-GCM、1=ChaCha20-Poly1305（与后端 `EncryptionAlgorithm as u8` 对齐）。
     */
    fun checkDatHeader(datFile: File): DatHeaderStatus {
        val head = ByteArray(7)
        val read = try {
            datFile.inputStream().use { it.read(head) }
        } catch (_: Exception) {
            -1
        }
        if (read < 7) return DatHeaderStatus.TooShort
        for (i in MAGIC.indices) if (head[i] != MAGIC[i]) return DatHeaderStatus.NotOurFormat
        return when (head[6].toInt()) {
            0 -> DatHeaderStatus.AesOk
            1 -> DatHeaderStatus.ChaCha
            else -> DatHeaderStatus.NotOurFormat
        }
    }
}
