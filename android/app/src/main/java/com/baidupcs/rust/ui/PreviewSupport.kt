package com.baidupcs.rust.ui

import java.util.Locale

/**
 * 哪些文件**值得**交给系统查看器。
 *
 * 起因：早期「点一下就用系统查看器打开」对任何文件都生效，但 `.zip`/`.apk`/`.bin`/`.iso`/无扩展名
 * 这类文件系统里根本没有能渲染它们的查看器——用户点下去只会看到「没有应用可打开」的系统报错，
 * 或者更糟：被某个万能播放器/文件管理器接走，打开一片乱码。**不可读的格式应当在点击当下就说明白**，
 * 而不是先下 3GB 再失败。
 *
 * 判定只看扩展名（不看内容、不发请求）：
 * - 白名单内 → 允许预览（具体能不能渲染仍由系统里装了什么 App 决定，这不是本 App 能保证的）；
 * - 白名单外 → 明确告知"不支持预览"，并提示改用「下载到本机」。
 *
 * 与 [SystemViewer.mimeOf] 的关系：[SystemViewer] 负责"给系统什么 MIME"，这里负责"该不该给系统"。
 * 白名单刻意比 [SystemViewer] 里的 MIME 表更严：那里为了让系统总能挑到一个 App，最后会退成通配符，这里不会。
 */
object PreviewSupport {

    /** 该文件属于哪一类可预览内容；[UNSUPPORTED] 表示不该交给系统查看器 */
    enum class Kind {
        IMAGE,
        VIDEO,
        AUDIO,
        TEXT,
        PDF,
        OFFICE,
        UNSUPPORTED,
    }

    private val IMAGE = setOf("jpg", "jpeg", "png", "gif", "bmp", "webp", "heic", "heif", "avif")
    private val VIDEO = setOf("mp4", "mkv", "webm", "avi", "mov", "3gp", "m4v", "ts", "flv", "wmv", "mpg", "mpeg")
    private val AUDIO = setOf("mp3", "flac", "wav", "aac", "m4a", "ogg", "opus", "amr", "ape", "wma")
    private val TEXT = setOf(
        "txt", "log", "md", "markdown", "json", "csv", "xml", "html", "htm", "ini", "conf", "cfg",
        "yaml", "yml", "toml", "properties", "srt", "ass", "lrc", "vtt",
        "kt", "kts", "java", "py", "js", "mjs", "ts", "tsx", "jsx", "css", "scss", "sh", "bat", "ps1",
        "sql", "rs", "go", "c", "h", "cpp", "hpp", "gradle", "gitignore",
    )
    private val OFFICE = setOf("doc", "docx", "xls", "xlsx", "ppt", "pptx")

    /** 在线播放只对**视频**有意义（音频用系统查看器流式播放的收益小） */
    fun canStream(name: String): Boolean = kindOf(name) == Kind.VIDEO

    /** 列表缩略图仅用于明确识别为图片/视频扩展名的文件。 */
    fun hasThumbnail(name: String): Boolean = kindOf(name) == Kind.IMAGE || kindOf(name) == Kind.VIDEO

    fun kindOf(name: String): Kind {
        val ext = extensionOf(name)
        return when {
            ext.isEmpty() -> Kind.UNSUPPORTED
            ext in IMAGE -> Kind.IMAGE
            ext in VIDEO -> Kind.VIDEO
            ext in AUDIO -> Kind.AUDIO
            ext in TEXT -> Kind.TEXT
            ext == "pdf" -> Kind.PDF
            ext in OFFICE -> Kind.OFFICE
            else -> Kind.UNSUPPORTED
        }
    }

    fun isPreviewable(name: String): Boolean = kindOf(name) != Kind.UNSUPPORTED

    /** 不支持预览时给用户看的整句说明（压成 toast 也读得完：先说结论，再说出路） */
    fun unsupportedMessage(name: String): String {
        val ext = extensionOf(name)
        val what = if (ext.isEmpty()) "没有扩展名" else "「.$ext」"
        return "「$name」不支持预览：$what 不是能直接阅读的格式。\n要看内容请长按 →「下载到本机」。"
    }

    fun kindLabel(kind: Kind): String = when (kind) {
        Kind.IMAGE -> "图片"
        Kind.VIDEO -> "视频"
        Kind.AUDIO -> "音频"
        Kind.TEXT -> "文本"
        Kind.PDF -> "PDF"
        Kind.OFFICE -> "文档"
        Kind.UNSUPPORTED -> "不可预览类型"
    }

    private fun extensionOf(name: String): String =
        name.substringAfterLast('.', "").lowercase(Locale.US).trim()
}
