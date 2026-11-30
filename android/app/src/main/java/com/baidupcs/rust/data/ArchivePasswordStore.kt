package com.baidupcs.rust.data

import android.content.Context

/**
 * 数据备份口令（用户自己记，设备丢失不负责找回）。
 *
 * 存法：口令本身进 [SecurePrefs]（Android Keystore 的 master key 加密），
 * 所以「换个设备/重装 App」就没了——这正是期望行为：新设备恢复旧存档时需要用**你记得的口令**手动填一次。
 *
 * 单独一个 prefs 文件，不和主密钥/凭证混：清口令时不会连带清掉能解密客户端文件的 master key。
 *
 * 口令形式受限（见 [validate]）：**6–20 位、只允许英文字母与数字**。
 * 理由不是安全（限定字符集反而削弱强度），而是可用性：这个口令唯一的使用场景是
 * "换新设备时凭记忆手动敲一遍"，一旦允许符号/空格/中文，用户极易在另一台设备上输错，
 * 而输错的代价是「存档永久打不开」。所以宁可让用户选长一点，也别让他卡在输入法上。
 */
class ArchivePasswordStore(context: Context) {

    companion object {
        const val PREFS_FILE = "baidupcs_archive_password"
        private const val KEY_PASSWORD = "backup_password"

        /** 口令最短位数。 */
        const val MIN_LENGTH = 6

        /** 口令最长位数（超过 20 位对手动输入不友好，收益也有限）。 */
        const val MAX_LENGTH = 20

        private val ALLOWED = Regex("^[A-Za-z0-9]+$")

        /**
         * 校验口令形式；合法返回 null，否则返回给用户看的错误文案。
         *
         * 界面与本类共用同一份规则，避免"输入框放行了、存的时候才炸"。
         */
        fun validate(password: String): String? = when {
            password.isEmpty() -> "口令不能为空"
            password.length < MIN_LENGTH -> "口令太短：至少 $MIN_LENGTH 位"
            password.length > MAX_LENGTH -> "口令太长：最多 $MAX_LENGTH 位"
            !ALLOWED.matches(password) -> "口令只能用英文字母和数字（不要用空格、符号或中文）"
            else -> null
        }
    }

    private val prefs = SecurePrefs.get(context, PREFS_FILE)

    /** 当前口令；没设过返回 null（= 备份不加密，明文 zip）。 */
    fun load(): String? = prefs?.getString(KEY_PASSWORD, null)?.takeIf { it.isNotEmpty() }

    fun hasPassword(): Boolean = load() != null

    /** 存口令；传空串等于清除。非法形式直接忽略（调用方应先 [validate]）。 */
    fun save(password: String) {
        val p = prefs ?: return
        if (password.isNotEmpty() && validate(password) != null) return
        p.edit().apply {
            if (password.isEmpty()) remove(KEY_PASSWORD) else putString(KEY_PASSWORD, password)
        }.commit()
    }

    fun clear() {
        prefs?.edit()?.remove(KEY_PASSWORD)?.commit()
    }
}
