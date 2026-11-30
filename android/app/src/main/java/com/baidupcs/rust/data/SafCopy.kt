package com.baidupcs.rust.data

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File

/**
 * SAF 目录写入工具：把落在 App 私有目录里的成品文件，中转拷进用户授权的 SAF 目录。
 *
 * 为什么是「中转拷贝」而不是直接写目标目录：
 * - Rust 下载引擎用 `tokio::fs` 写**真实文件系统路径**，而 Android 分区存储（Scoped Storage）下，
 *   用户自选目录只能以 `content://…/tree/…` 的 Tree URI 形式授权给 App，引擎写不了 `content://`；
 * - 于是先下到 App 私有外部目录（引擎能写的地方），再由这里用 [android.content.ContentResolver]
 *   把成品拷进目标目录。这是谷歌官方推荐的合规姿势，**不申请 `MANAGE_EXTERNAL_STORAGE`**。
 *
 * 调用方须自行保证在 IO 线程执行（内部是全量流式拷贝）。
 */
object SafCopy {

    /** 通用 MIME：下载的文件类型五花八门，交给 DocumentsUI 按扩展名识别即可 */
    private const val MIME_GENERIC = "application/octet-stream"

    /**
     * 把 [src] 拷进 [treeUri] 指向的目录**根**，展示名为 [fileName]。
     *
     * 同名冲突由 `DocumentsContract.createDocument` 自动加 " (1)" 后缀，**不覆盖**已存在文件。
     * 需要落到嵌套子目录（文件夹递归下载保留层级）时走 [ensureTreeSubfolder] + [copyFileIntoDocument]。
     *
     * @return 新建文档的 Uri
     * @throws Exception 目录不可写 / 创建失败 / 授权已失效（SecurityException）时抛出，交调用方兜底提示
     */
    fun copyFileIntoTree(context: Context, treeUri: String, fileName: String, src: File): Uri {
        val tree = Uri.parse(treeUri)
        val rootDoc = DocumentsContract.buildDocumentUriUsingTree(
            tree,
            DocumentsContract.getTreeDocumentId(tree),
        )
        return copyFileIntoDocument(context, rootDoc, fileName, src)
    }

    /**
     * 把 [src] 拷进**任意父文档** [parentDocUri]（须是 tree 形式的文档 URI，如 [ensureTreeSubfolder] 的返回）下，
     * 展示名为 [fileName]。同名由 `createDocument` 自动加 " (1)"。[copyFileIntoTree] 是本方法对根目录的薄封装。
     */
    fun copyFileIntoDocument(context: Context, parentDocUri: Uri, fileName: String, src: File): Uri {
        val target = DocumentsContract.createDocument(
            context.contentResolver,
            parentDocUri,
            MIME_GENERIC,
            fileName,
        ) ?: throw IllegalStateException("无法在所选目录创建文件（该目录可能不允许写入）")
        context.contentResolver.openOutputStream(target)?.use { out ->
            src.inputStream().use { it.copyTo(out) }
        } ?: throw IllegalStateException("无法打开目标文件的写入流")
        return target
    }

    /**
     * 在 [treeUri] 目录下按 [relDir]（如 `sub/deep`，`/` 分隔）逐级**复用或创建**同名子目录，返回叶子目录的
     * tree 文档 URI（可直接喂 [copyFileIntoDocument]）。[relDir] 空时返回根文档 URI（退化为平铺）。
     *
     * 逐级先 `queryChild` 找同名目录复用（避免 `createDocument` 撞名生成 " (1)" 重复目录），找不到才新建。
     * 中途 provider 报错会向上抛，交调用方兜底（拷贝失败保留私有副本）。
     */
    fun ensureTreeSubfolder(context: Context, treeUri: String, relDir: String): Uri {
        val tree = Uri.parse(treeUri)
        var parentDoc = DocumentsContract.buildDocumentUriUsingTree(
            tree,
            DocumentsContract.getTreeDocumentId(tree),
        )
        for (seg in relDir.split('/').filter { it.isNotEmpty() }) {
            val existing = findChildDir(context, tree, parentDoc, seg)
            parentDoc = existing ?: createTreeDir(context, parentDoc, seg)
        }
        return parentDoc
    }

    /** 在 [parentDoc] 的直接子项里找名为 [name] 的子目录，返回其 tree 文档 URI；无则 null（查询失败也按 null 走新建）。 */
    private fun findChildDir(context: Context, tree: Uri, parentDoc: Uri, name: String): Uri? =
        runCatching {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                tree, DocumentsContract.getDocumentId(parentDoc),
            )
            context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                ),
                null, null, null,
            )?.use { c ->
                val idCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val mimeCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val nameCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                while (c.moveToNext()) {
                    val mime = if (mimeCol >= 0) c.getString(mimeCol) else null
                    val disp = if (nameCol >= 0) c.getString(nameCol) else null
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR && disp == name && idCol >= 0) {
                        return@use DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(idCol))
                    }
                }
                null
            }
        }.getOrNull()

    /** 在 [parentDoc] 下新建名为 [name] 的子目录，返回其 tree 文档 URI（取新建返回的 docId 重拼，保证可用于后续操作）。 */
    private fun createTreeDir(context: Context, parentDoc: Uri, name: String): Uri {
        val created = DocumentsContract.createDocument(
            context.contentResolver,
            parentDoc,
            DocumentsContract.Document.MIME_TYPE_DIR,
            name,
        ) ?: throw IllegalStateException("无法在所选目录创建子目录「$name」（该目录可能不允许写入）")
        val docId = DocumentsContract.getDocumentId(created)
        return DocumentsContract.buildDocumentUriUsingTree(created, docId)
    }

    /**
     * 上传前置中转：把 SAF 选中文件（[uri]，`content://…`）的全量内容拷进本地**真实路径** [dest]。
     *
     * 与 [copyFileIntoTree] 方向相反：那里是「私有成品 → 自选目录」，这里是「SAF 源 → 私有临时件」。
     * 存在即覆盖（重传/重拷都取最新内容）；父目录自动建。调用方须自行保证在 IO 线程执行（全量流式拷贝）。
     * @throws Exception 无读权限（SecurityException，如重启后授权被撤销）/ 打不开读流时抛出，交调用方兜底提示
     */
    fun copyUriIntoFile(context: Context, uri: String, dest: File) {
        dest.parentFile?.mkdirs()
        context.contentResolver.openInputStream(Uri.parse(uri))?.use { input ->
            dest.outputStream().use { input.copyTo(it) }
        } ?: throw IllegalStateException("无法打开所选文件的读取流")
    }

    /**
     * 查 SAF 文档（[uri]）的展示名与大小：入队时据此命名网盘目标、预填进度总量。
     *
     * 拿不到（provider 不返列）时返回 null 字段，调用方按空名/0 大小兜底（大小随后 STAGING 用真实文件长度回填）。
     */
    fun queryNameSize(context: Context, uri: String): Pair<String?, Long> {
        return runCatching {
            context.contentResolver.query(
                Uri.parse(uri),
                arrayOf(
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_SIZE,
                ),
                null, null, null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val name = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                        .takeIf { it >= 0 }?.let { if (c.isNull(it)) null else c.getString(it) }
                    val size = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                        .takeIf { it >= 0 }?.let { if (c.isNull(it)) 0L else c.getLong(it) } ?: 0L
                    name to size
                } else null
            }
        }.getOrNull() ?: (null to 0L)
    }

    /**
     * 把已建文档改名为 [newName]（中转覆盖时，删旧同名文档后用它把新文档抢回正名）。
     *
     * 部分 DocumentsProvider 不支持改名，返回 null（调用方保留现有名即可，不阻断——
     * 新文档已被新记录索引，不会游离）。仅在旧同档已被删除、名字空闲时才能改回同名。
     */
    fun renameDocument(context: Context, doc: Uri, newName: String): Uri? =
        runCatching { DocumentsContract.renameDocument(context.contentResolver, doc, newName) }.getOrNull()

    /**
     * Tree URI 的可读名：docId 形如 `primary:Download`，取冒号后的尾段；拿不到就退回 URI 串。
     *
     * 与设置页展示下载目录用的是同一套解析，收敛到此处避免两处漂移。
     */
    fun displayName(treeUri: String): String {
        val uri = Uri.parse(treeUri)
        val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        return docId?.substringAfterLast(':')?.takeIf { it.isNotEmpty() }
            ?: uri.lastPathSegment?.takeIf { it.isNotEmpty() }
            ?: treeUri
    }

    /**
     * 「所有文件访问」（`MANAGE_EXTERNAL_STORAGE`）是否已授予。
     *
     * 仅 Android 11（API 30）+ 有此概念；低版本恒返回 false（官方直写模式不可用）。
     * 这是官方下载方式能否生效的唯一判据，不凭设置里的开关字面值。
     */
    fun isAllFilesAccessGranted(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

    /**
     * 把 SAF Tree URI 映射为真实文件系统绝对路径（仅内部存储 `primary:` 可靠）。
     *
     * docId 形如 `primary:Download/foo` → `<外部存储根>/Download/foo`。
     * 非 `primary:`（SD 卡 / 其它 DocumentsProvider）无法映射，返回 null，调用方应回退到中转拷贝。
     * 仅在已持有「所有文件访问」权限时，拿这个路径去写才不会抛 SecurityException。
     */
    fun treeUriToAbsolutePath(treeUri: String): String? {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(treeUri)) }.getOrNull()
            ?: return null
        if (!docId.startsWith("primary:")) return null
        val relative = docId.removePrefix("primary:")
        val root = Environment.getExternalStorageDirectory().absolutePath
        return if (relative.isEmpty()) root else "$root/$relative"
    }
}
