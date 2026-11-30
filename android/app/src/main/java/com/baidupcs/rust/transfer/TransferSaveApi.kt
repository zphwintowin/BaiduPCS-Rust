package com.baidupcs.rust.transfer

import com.baidupcs.rust.data.BaiduCredentials
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** One page returned by Baidu's private transfer-history endpoint. */
internal data class TransferSavePageData(
    val records: List<String>,
    val cursorId: String,
    val offset: String,
    val hasMore: Boolean,
)

/**
 * Read-only client for the official transfer-history list endpoint.
 * It uses the app's saved WebView cookie jar snapshot and the same cursor contract as the official app.
 */
internal object TransferSaveApi {

    suspend fun fetch(
        credentials: BaiduCredentials,
        cursorId: String,
        limit: Int,
        offset: String,
    ): TransferSavePageData = withContext(Dispatchers.IO) {
        val connection = (URL("https://pan.baidu.com/share/transferlist").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 20_000
            doOutput = true
            setRequestProperty("Accept", "application/json, text/plain, */*")
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            setRequestProperty("Cookie", credentials.rawCookie.ifBlank { "BDUSS=${credentials.bduss}" })
            setRequestProperty("User-Agent", credentials.userAgent.ifBlank { DEFAULT_USER_AGENT })
            setRequestProperty("Referer", "https://pan.baidu.com/disk/home")
        }
        try {
            val form = listOf(
                "cursor_id" to cursorId,
                "limit" to limit.coerceIn(1, 100).toString(),
                "offset" to offset,
            ).joinToString("&") { (key, value) ->
                "${encode(key)}=${encode(value)}"
            }
            connection.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) throw IllegalStateException("HTTP $status")

            val root = JSONObject(body)
            val errno = root.flexInt("errno")
            if (errno != 0) {
                val message = root.optString("show_msg").ifBlank { root.optString("errmsg") }
                throw IllegalStateException(message.ifBlank { "百度接口错误 $errno" })
            }
            val data = root.optJSONObject("data") ?: JSONObject()
            val list = data.optJSONArray("list")
            val records = buildList {
                if (list != null) for (index in 0 until list.length()) {
                    list.optJSONObject(index)?.let { add(it.toString()) }
                }
            }
            TransferSavePageData(
                records = records,
                cursorId = data.flexString("cursorId", "cursor_id"),
                offset = data.flexString("offset"),
                hasMore = data.flexBoolean("hasMore", "has_more"),
            )
        } finally {
            connection.disconnect()
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun JSONObject.flexInt(name: String): Int = when (val value = opt(name)) {
        is Number -> value.toInt()
        is String -> value.toIntOrNull() ?: 0
        null -> 0
        else -> 0
    }

    private fun JSONObject.flexString(vararg names: String): String {
        for (name in names) {
            val value = opt(name) ?: continue
            if (value == JSONObject.NULL) continue
            val text = value.toString()
            if (text.isNotBlank()) return text
        }
        return ""
    }

    private fun JSONObject.flexBoolean(vararg names: String): Boolean {
        for (name in names) {
            when (val value = opt(name)) {
                is Boolean -> return value
                is Number -> return value.toInt() != 0
                is String -> if (value.isNotBlank()) return value == "1" || value.equals("true", ignoreCase = true)
            }
        }
        return false
    }

    private const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/120.0.0.0 Mobile Safari/537.36"
}
