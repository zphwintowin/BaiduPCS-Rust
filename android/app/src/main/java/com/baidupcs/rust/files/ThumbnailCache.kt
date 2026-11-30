package com.baidupcs.rust.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.baidupcs.rust.core.CoreBridge
import java.io.File
import java.security.MessageDigest

/** 按缩略图 URL 哈希落盘；百度 URL 本身有时效，重新拉列表会自然换成新 URL。 */
object ThumbnailCache {
    private const val DIR = "thumbnails"

    suspend fun load(context: Context, url: String, persist: Boolean): Bitmap? {
        val file = File(File(context.cacheDir, DIR), sha256(url) + ".img")
        if (persist && file.isFile) BitmapFactory.decodeFile(file.absolutePath)?.let { return it }

        val bytes = CoreBridge.fetchUrlBytesCore(url)
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        if (persist) runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.outputStream().use { it.write(bytes) }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
        return bitmap
    }

    fun directory(context: Context): File = File(context.cacheDir, DIR)

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
