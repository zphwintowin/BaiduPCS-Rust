package com.baidupcs.rust.archive

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 备份存档的口令加密（AES-256-GCM + PBKDF2-HMAC-SHA256）。
 *
 * 加密对象是**数据分件**（订阅、名称映射、同步索引）打成的内层 zip，不含主密钥——见
 * [ArchiveZip] 的「口令只加密"数据"，不加密主密钥」：主密钥若被口令锁住，用户忘口令就等于
 * 自己加密过的文件永久报废，而它本来就存在用户自己的网盘里，保密性由网盘账号承担。
 * 逐字段脱敏不可行（脱敏后就没法恢复数据），所以数据整体加一层口令派生密钥。
 *
 * 文件格式（固定头，便于判断「这是不是密文」而不用先问口令）：
 * ```
 * "PCSARCH1" | version(1) | salt(16) | iv(12) | AES-GCM 密文(含 16 字节 tag)
 * ```
 * 口令本身**不写进存档**；丢失口令 = 这些元数据不可解，这是用户明确接受的代价。
 */
object ArchiveCrypto {

    private val MAGIC = "PCSARCH1".toByteArray(Charsets.US_ASCII)
    private const val VERSION: Byte = 1
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private const val CIPHER = "AES/GCM/NoPadding"
    private const val KDF = "PBKDF2WithHmacSHA256"

    /** 存档是加密的，但调用方没给口令。 */
    class PasswordRequired : Exception("这个存档设了口令，需要先在设置里填口令")

    /** 口令对不上（GCM tag 校验失败）。 */
    class PasswordMismatch : Exception("口令不对，解不开这个存档")

    /** 只认头部，不碰内容：判断要不要问口令。 */
    fun isEncrypted(bytes: ByteArray): Boolean {
        val header = MAGIC.size + 1
        if (bytes.size <= header + SALT_BYTES + IV_BYTES) return false
        if (bytes[header - 1] != VERSION) return false
        return MAGIC.indices.all { bytes[it] == MAGIC[it] }
    }

    fun encrypt(plain: ByteArray, password: String): ByteArray {
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(TAG_BITS, iv))
        val cipherText = cipher.doFinal(plain)
        val out = ByteArray(MAGIC.size + 1 + SALT_BYTES + IV_BYTES + cipherText.size)
        var pos = 0
        MAGIC.copyInto(out, pos); pos += MAGIC.size
        out[pos] = VERSION; pos += 1
        salt.copyInto(out, pos); pos += SALT_BYTES
        iv.copyInto(out, pos); pos += IV_BYTES
        cipherText.copyInto(out, pos)
        return out
    }

    fun decrypt(blob: ByteArray, password: String?): ByteArray {
        if (!isEncrypted(blob)) throw PasswordRequired()
        if (password.isNullOrEmpty()) throw PasswordRequired()
        val saltStart = MAGIC.size + 1
        val ivStart = saltStart + SALT_BYTES
        val bodyStart = ivStart + IV_BYTES
        val salt = blob.copyOfRange(saltStart, ivStart)
        val iv = blob.copyOfRange(ivStart, bodyStart)
        val body = blob.copyOfRange(bodyStart, blob.size)
        return try {
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(body)
        } catch (e: Exception) {
            throw PasswordMismatch()
        }
    }

    private fun deriveKey(password: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_BITS)
        val raw = SecretKeyFactory.getInstance(KDF).generateSecret(spec).encoded
        return SecretKeySpec(raw, "AES")
    }
}
