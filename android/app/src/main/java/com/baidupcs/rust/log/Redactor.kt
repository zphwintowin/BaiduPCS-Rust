package com.baidupcs.rust.log

import java.security.MessageDigest

/**
 * 落盘前的脱敏层：日志一旦导出就会离开本机，所以在**写文件之前**统一处理，
 * 而不是在导出时补——这样磁盘上永远不存在明文凭证。
 *
 * 规则（两档开关都生效，没有"详细档就少脱敏"这回事）：
 * - 凭证/令牌/密码/签名/Cookie 的值、超长 base64 串、AES 密钥 hex、手机号、邮箱；
 * - 设备上的绝对路径前缀（应用私有目录、共享存储）；
 * - 设备目录名 `来自：<机型>` → `来自：<device>`；
 * - **文件名的真实部分换成短指纹**（`IMG_2025.jpg` → `<file-3f2a9c.jpg>`）：同一个文件在不同日志行里
 *   得到同一个指纹，因此仍能看出「是哪一条在失败」，但真实文件名不落盘。
 *
 * 这里刻意不用"猜"的启发式（例如把所有 32 位 hex 都打码），因为那会把 MD5 指纹这类
 * 排查必需的字段也抹掉，反而让日志失去价值；能确定是秘密的才抹。
 */
internal object Redactor {

    private const val MASK = "***"

    /**
     * `key=value` / `key: value` / `"key":"value"` 三种形态一起覆盖。
     *
     * 百度接口里签名类参数叫 `sign`、Cookie 里的登录态叫 `BDUSS`/`STOKEN`，
     * 它们既可能出现在查询串里，也可能出现在异常消息里，所以只按"键名 → 值"处理。
     */
    private val KEY_VALUE = Regex(
        "(?i)\\b(bduss|stoken|ptoken|bdstoken|access_token|refresh_token|token|" +
            "authorization|auth|cookie|password|passwd|pwd|secret|sign|signature|" +
            "devuid|api_key|apikey|client_secret|" +
            // 转码流/网盘接口里的文件与切片标识：不是密码，但都是"跟着这个号走"的账号内标识，
            // 严格脱敏下同样不落盘（排查改用 `源指纹=` 前 8 位 + 片号）
            "etag|slice_md5|pmk|fid|fsid|fidlist|nd_?token|sekey|bduss_)" +
            "\"?\\s*[=:]\\s*" +
            "(\"[^\"]*\"|'[^']*'|[^\\s,;&}\\]\"']+)",
    )

    /**
     * 43+ 位的 base64/hex 长串：BDUSS（约 192 字符）、AES 密钥（base64 44 字符）都在此区间。
     *
     * 前后排除集里必须带 `.`：否则 `.../com.baidupcs.rust/files/Download/<32位hex>.jpg` 这种
     * 路径段会被整段当成密钥吞掉（真实踩过，日志里只剩 `<secret>.jpg`，既没脱敏到文件名，
     * 又把可读的目录结构一起抹了）。
     */
    private val LONG_SECRET = Regex("(?<![A-Za-z0-9_+/=.\\-])([A-Za-z0-9_+/=-]{43,}={0,2})(?![A-Za-z0-9_+/=.\\-])")

    /** 64 位 hex：AES-256 密钥的十六进制形态。 */
    private val HEX_KEY = Regex("\\b([0-9a-fA-F]{64})\\b")

    /**
     * 手机号：**必须带标签**才打码（`phone=13800001111`、`手机号: 138…`）。
     *
     * 早先是不带标签的裸 11 位数字正则，结果把 `Content-Range: bytes 0-17179869184/17179869184`
     * 里的文件大小、`len=17179869184` 之类全抹成 `<phone>`（真实踩过：边下边播排查时
     * 连"服务器给了多大"都读不出来）。日志里裸手机号几乎没有，不值得为它牺牲可诊断性。
     */
    private val PHONE = Regex("(?i)(phone|tel|mobile|手机号|手机|电话)\\s*[:=]?\\s*(1[3-9]\\d{9})")

    private val EMAIL = Regex("[A-Za-z0-9._%+-]+@([A-Za-z0-9.-]+\\.[A-Za-z]{2,})")

    /** 应用私有目录与共享存储前缀：抹掉设备上的绝对路径，保留相对结构。 */
    private val APP_DIR = Regex("/data/(?:user/0|data)/[A-Za-z0-9_.]+")
    private val SDCARD_DIR = Regex("/storage/emulated/\\d+")

    /** 备份类目录名里的机型（`来自：2206123SC`）是设备指纹。 */
    private val DEVICE_DIR = Regex("来自：[^/\\s]+")

    /**
     * 路径里作为「文件名」用的长 hex 段（转码分片目录 `<文件md5>_1081_1_ts`、下载会话 hash）。
     *
     * 只匹配**紧跟 `/` 的 16–64 位 hex**，因此不会碰 `源指纹=2ac2890f`（8 位）或
     * `Content-Range: bytes 0-17179869184/…` 这类数字；它们要么是我们自己的指纹，要么是排查必需的量。
     */
    private val PATH_HEX = Regex("(?<=/)[0-9a-fA-F]{16,64}(?=[_/?\\s]|$)")

    /**
     * 完整 URL：**保留 scheme + host**（排障要看是哪个 CDN 节点/机房），
     * 后面的路径与查询串整段替换成 `/<url>`。
     *
     * 为什么整段抹：转码分片 URL 的 query 里有 `sign`/`slice_md5`/`pmk`/`fsid`，
     * 逐个打码容易漏（百度随时加参数），而"是哪个节点"才是排查真正需要的。
     */
    private val URL_TAIL = Regex("(https?://[^/\\s\"'）)，。、；]+)(?:/[^\\s\"'）)，。、；]*)?")

    /**
     * 只命中「用户数据文件」的扩展名。
     *
     * 刻意**不含** `kt`/`java`/`rs`：崩溃栈里的 `Foo.kt:123` 是源码文件名，不是用户数据，
     * 而误伤它会把 `at CoreBridge.listFilesCore(Foo.kt:48)` 连同方法名一起吞掉——早期版本踩过，
     * 日志因此变得没法读，属于典型的"脱敏过度把可诊断性一起抹了"。
     */
    private val FILE_NAME = Regex(
        // 前界只排除「词字符」与「点」：**不能排除 `/`**，否则 `/a/b/IMG_1.jpg` 这种带路径的文件名
        // 永远匹配不上（真实踩过：日志里整条路径明文落盘，等于没脱敏）。
        "(?<![\\w.])([\\w\\u4e00-\\u9fa5][\\w\\u4e00-\\u9fa5 .()（）\\[\\]-]{0,79})\\.(" +
            "jpe?g|png|gif|webp|heic|heif|bmp|dng|raw|mp4|mov|3gp|mkv|avi|ts|" +
            "mp3|flac|wav|m4a|aac|ogg|pdf|docx?|xlsx?|pptx?|txt|csv|" +
            "zip|rar|7z|tar|gz|apk)\\b",
        RegexOption.IGNORE_CASE,
    )

    fun sanitize(text: String): String {
        if (text.isEmpty()) return text
        // URL 先整段收口：留着 host（判节点用），路径与 query 全部不落盘
        var out = URL_TAIL.replace(text) { m -> "${m.groupValues[1]}/<url>" }
        out = KEY_VALUE.replace(out) { m -> "${m.groupValues[1]}=$MASK" }
        out = LONG_SECRET.replace(out, "<secret>")
        out = HEX_KEY.replace(out, "<key>")
        out = PATH_HEX.replace(out, "<id>")
        out = PHONE.replace(out) { m -> "${m.groupValues[1]}=<phone>" }
        out = EMAIL.replace(out) { m -> "***@${m.groupValues[1]}" }
        out = APP_DIR.replace(out, "<app>")
        out = SDCARD_DIR.replace(out, "<sdcard>")
        out = DEVICE_DIR.replace(out, "来自：<device>")
        out = FILE_NAME.replace(out) { m ->
            "<file-${shortHash(m.groupValues[1])}.${m.groupValues[2].lowercase()}>"
        }
        return out
    }

    /** 名字 → 6 位十六进制指纹：同一个文件在日志里永远是同一个标记，可跨行对照。 */
    private fun shortHash(name: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(name.toByteArray(Charsets.UTF_8))
        return digest.take(3).joinToString("") { "%02x".format(it) }
    }
}
