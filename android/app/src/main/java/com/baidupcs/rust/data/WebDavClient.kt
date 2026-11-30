package com.baidupcs.rust.data

import android.util.Base64
import com.baidupcs.rust.log.Logger
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * 极简 WebDAV 客户端（§模块 B4，[HttpURLConnection]，**仅 https**）。
 *
 * 只实现存档备份/恢复所需的最少动词：`PROPFIND`（判存在/列目录）、`MKCOL`（建目录）、
 * `PUT`（覆盖式上传）、`GET`（下载）、`DELETE`（删除），鉴权走 `Authorization: Basic`。
 * 不引第三方 WebDAV 库（保持零新增运行时依赖，见方案「唯一新增依赖 work-runtime」）。
 *
 * **https-only**：清单 `usesCleartextTraffic="false"`，LAN http 明确不支持（本 App 场景不放开明文）。
 * 全部方法是**阻塞网络调用**，调用方（[com.baidupcs.rust.archive.WebDavArchiveBackend]）须在 IO 线程包裹。
 *
 * Android 的 [HttpURLConnection] 只放行 GET/POST/PUT/DELETE/HEAD/OPTIONS/TRACE/CONNECT，`PROPFIND`/`MKCOL`
 * 会 [ProtocolException]，故 [forceMethod] 用反射回退写基类 `method` 字段（业界通行的 Android WebDAV 变通）。
 */
class WebDavClient(
    private val baseUrl: String,
    private val user: String?,
    private val pass: String?,
) {

    private val authHeader: String? = run {
        if (user.isNullOrEmpty() && pass.isNullOrEmpty()) null
        else {
            val raw = "${user ?: ""}:${pass ?: ""}".toByteArray(Charsets.UTF_8)
            "Basic " + Base64.encodeToString(raw, Base64.NO_WRAP)
        }
    }

    /** 探测连通性 + 鉴权：对根发 OPTIONS，401/403 视为鉴权失败并抛可读异常 */
    @Throws(IOException::class)
    fun test() {
        val conn = open("OPTIONS", joinPath(""))
        try {
            conn.connect()
            val code = conn.responseCode
            checkAuth(code, conn.responseMessage)
        } finally {
            conn.disconnect()
        }
    }

    /** `path` 是否存在（PROPFIND Depth:0：200/207 存在，404 不存在，4xx/5xx 其它按异常） */
    @Throws(IOException::class)
    fun exists(path: String): Boolean {
        val conn = open("PROPFIND", joinPath(path))
        conn.setRequestProperty("Depth", "0")
        conn.setRequestProperty("Content-Length", "0")
        return try {
            conn.connect()
            val code = conn.responseCode
            when {
                code == 207 || code == 200 -> true
                code == 404 -> false
                else -> { checkAuth(code, conn.responseMessage); false }
            }
        } finally {
            conn.disconnect()
        }
    }

    /** 建集合（目录）：已存在（2xx/405/409 父在但已建）视为成功；401/403 抛出 */
    @Throws(IOException::class)
    fun mkcol(path: String) {
        val conn = open("MKCOL", joinPath(path))
        conn.setRequestProperty("Content-Length", "0")
        try {
            conn.connect()
            val code = conn.responseCode
            checkAuth(code, conn.responseMessage)
            // 201 建好 / 405 已存在 / 其它 2xx 都算 ok；4xx 非 405 视为失败
            if (code >= 400 && code != 405) throw IOException("建目录失败 HTTP $code ${conn.responseMessage}")
        } finally {
            conn.disconnect()
        }
    }

    /** 覆盖式上传本地文件到 `path` */
    @Throws(IOException::class)
    fun put(path: String, file: File) {
        val conn = open("PUT", joinPath(path))
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(file.length())
        conn.setRequestProperty("Content-Type", "application/octet-stream")
        try {
            conn.outputStream.use { out -> file.inputStream().use { it.copyTo(out) } }
            conn.connect()
            val code = conn.responseCode
            checkAuth(code, conn.responseMessage)
            if (code >= 400) throw IOException("上传失败 HTTP $code ${conn.responseMessage}")
        } finally {
            conn.disconnect()
        }
    }

    /** 下载 `path` 到本地 [target]（覆盖写） */
    @Throws(IOException::class)
    fun get(path: String, target: File) {
        val conn = open("GET", joinPath(path))
        try {
            conn.connect()
            val code = conn.responseCode
            checkAuth(code, conn.responseMessage)
            if (code == 404) throw IOException("远端存档不存在（HTTP 404）")
            if (code >= 400) throw IOException("下载失败 HTTP $code ${conn.responseMessage}")
            conn.inputStream.use { input -> target.outputStream().use { input.copyTo(it) } }
        } finally {
            conn.disconnect()
        }
    }

    /** 删除 `path`（文件/集合均可；404 视为已不存在、成功） */
    @Throws(IOException::class)
    fun delete(path: String) {
        val conn = open("DELETE", joinPath(path))
        conn.setRequestProperty("Content-Length", "0")
        try {
            conn.connect()
            val code = conn.responseCode
            if (code == 404 || code == 204 || code == 200) return
            checkAuth(code, conn.responseMessage)
            if (code >= 400) throw IOException("删除失败 HTTP $code ${conn.responseMessage}")
        } finally {
            conn.disconnect()
        }
    }

    // ---------------------------------------------------------------- 内部

    /** baseUrl 与绝对 [path]（leading '/'）拼成完整 URL；path 为空则回 baseUrl 根 */
    private fun joinPath(path: String): String {
        val base = baseUrl.trimEnd('/')
        if (path.isEmpty() || path == "/") return "$base/"
        val normalized = if (path.startsWith("/")) path else "/$path"
        return base + normalized
    }

    private fun open(method: String, url: String): HttpsURLConnection {
        val u = URL(url)
        if (!u.protocol.equals("https", ignoreCase = true)) {
            throw IOException("WebDAV 仅支持 https（当前为 ${u.protocol}）")
        }
        val conn = u.openConnection() as HttpsURLConnection
        forceMethod(conn, method)
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 20_000
        conn.readTimeout = 30_000
        conn.useCaches = false
        authHeader?.let { conn.setRequestProperty("Authorization", it) }
        conn.setRequestProperty("Accept", "*/*")
        return conn
    }

    /** 标准动词直接 setRequestMethod；PROPFIND/MKCOL 反射回退写基类 `method` 字段 */
    private fun forceMethod(conn: HttpURLConnection, method: String) {
        try {
            conn.requestMethod = method
        } catch (e: ProtocolException) {
            try {
                val field = HttpURLConnection::class.java.getDeclaredField("method")
                field.isAccessible = true
                field.set(conn, method)
            } catch (reflectiveError: Exception) {
                Logger.e("WebDavClient", "反射设置 HTTP 方法失败（$method）", reflectiveError)
                throw IOException("当前系统不支持 WebDAV 方法 $method：${e.message}", reflectiveError)
            }
        }
    }

    /** 401/403 统一转成「鉴权失败」可读异常（其余码由调用方各自判定） */
    private fun checkAuth(code: Int, message: String?) {
        if (code == 401 || code == 403) {
            // 只记状态码与主机，不记用户名/口令/完整路径
            Logger.w("WebDavClient", "鉴权被拒：HTTP $code（主机 ${runCatching { URL(baseUrl).host }.getOrDefault("<未知>")}）")
            throw IOException("WebDAV 鉴权失败（HTTP $code）：用户名/口令不正确${message?.let { "：$it" } ?: ""}")
        }
    }
}
