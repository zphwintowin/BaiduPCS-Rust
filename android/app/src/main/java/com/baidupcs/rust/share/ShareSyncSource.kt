package com.baidupcs.rust.share

import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.ShareSubscription
import com.baidupcs.rust.log.Logger

/**
 * 订阅里的一个条目（文件或目录）。
 *
 * [relPath] 是**分享内相对路径**（不含首 `/`），例如 `Pictures/2024/a.jpg`。它是索引表的主键，
 * 也是同步到网盘时拼目标路径的唯一依据——不依赖列表顺序、不依赖下标对齐。
 */
data class ShareSyncNode(
    val relPath: String,
    val name: String,
    val isDir: Boolean,
    val fsId: Long,
    val size: Long,
) {
    /** 父目录的相对路径；根下条目为空串。 */
    val parentRelPath: String
        get() = if (relPath.contains('/')) relPath.substringBeforeLast('/') else ""

    /** 层级（根下为 0），UI 缩进用。 */
    val depth: Int
        get() = if (relPath.isEmpty()) 0 else relPath.count { it == '/' } + 1
}

/**
 * 把订阅内容拉成一棵**扁平化**的树（父一定排在子之前），供同步界面的下半棵树使用。
 *
 * 扁平化而不是真树：双树界面要展开/折叠，扁平列表 + “当前可见集合”比递归 View 便宜得多，
 * 且勾选状态、写盘索引、进度显示都以 relPath 为键，扁平结构天然对齐。
 *
 * 复用 [CoreBridge.sharePreviewCore]/`shareListRootCore`/`shareListDirCore`，与 [ShareUpdateChecker]
 * 的枚举方式一致（分页 + 深度/数量上限），区别是这里保留完整条目而不只留计数。
 */
object ShareSyncSource {

    /** 单页条数：与订阅检查保持一致，百度对 100 支持良好。 */
    const val PAGE_NUM = 100

    /** 一次最多列多少个条目，防止超大分享把界面拖死。 */
    const val MAX_NODES = 8000

    /** 最大目录深度，防止深目录套骗过数量上限。 */
    const val MAX_DEPTH = 10

    /** 最多发起多少次列目录请求（分页也算一次），防止打爆接口。 */
    const val MAX_LIST_CALLS = 400

    data class Tree(
        val nodes: List<ShareSyncNode>,
        val files: Int,
        val truncated: Boolean,
    )

    /**
     * 拉取整棵树。失败（提取码错、分享失效、网络）直接抛异常，由调用方提示。
     *
     * @param onProgress 已发现文件数的回调（在 IO 线程，刷 UI 需切主线程）
     */
    suspend fun fetch(
        cred: BaiduCredentials,
        sub: ShareSubscription,
        onProgress: (files: Int) -> Unit = {},
    ): Tree {
        val preview = CoreBridge.sharePreviewCore(cred, sub.url, sub.password)
        val ctx = preview.context

        val nodes = ArrayList<ShareSyncNode>()
        var files = 0
        var calls = 0
        var truncated = false

        /** 加一条，返回 false 表示已到上限、该目录不再展开。 */
        fun add(entry: com.baidupcs.rust.core.ShareEntry, parentRel: String): Boolean {
            if (nodes.size >= MAX_NODES) {
                truncated = true
                return false
            }
            val rel = if (parentRel.isEmpty()) entry.name else "$parentRel/${entry.name}"
            nodes.add(ShareSyncNode(rel, entry.name, entry.isDir, entry.fsId, entry.size))
            if (!entry.isDir) {
                files++
                onProgress(files)
            }
            return true
        }

        // (分享内绝对路径, 对应 relPath 前缀, 深度)。根用空串哨兵表示。
        val queue = ArrayDeque<Triple<String, String, Int>>()
        queue.add(Triple("", "", 0))

        // 根目录第一页已经由 preview 返回，分页从第 2 页接着要（否则会重复拉第一页）。
        var rootPage = if (preview.files.isEmpty()) 1 else 2
        var firstRootPage = preview.files
        while (queue.isNotEmpty()) {
            if (truncated || calls >= MAX_LIST_CALLS) {
                truncated = true
                break
            }
            val (dirPath, relPrefix, depth) = queue.removeFirst()
            var page = 1
            var consumedFirstPage = false
            while (true) {
                if (calls >= MAX_LIST_CALLS) {
                    truncated = true
                    break
                }
                val batch: List<com.baidupcs.rust.core.ShareEntry> = when {
                    dirPath.isEmpty() && !consumedFirstPage && firstRootPage.isNotEmpty() -> {
                        consumedFirstPage = true
                        firstRootPage
                    }
                    else -> {
                        calls++
                        if (dirPath.isEmpty()) {
                            CoreBridge.shareListRootCore(cred, ctx, rootPage, PAGE_NUM).also { if (it.isNotEmpty()) rootPage++ }
                        } else {
                            CoreBridge.shareListDirCore(cred, ctx, dirPath, page, PAGE_NUM).also { page++ }
                        }
                    }
                }
                if (batch.isEmpty()) break
                var addedAny = false
                for (entry in batch) {
                    if (!add(entry, relPrefix)) {
                        addedAny = false
                        break
                    }
                    addedAny = true
                    if (entry.isDir && depth < MAX_DEPTH) {
                        val childRel = if (relPrefix.isEmpty()) entry.name else "$relPrefix/${entry.name}"
                        queue.add(Triple(entry.path, childRel, depth + 1))
                    }
                }
                if (!addedAny && truncated) break
                if (batch.size < PAGE_NUM) break
            }
        }

        Logger.i(
            TAG,
            "订阅树拉取完成：${sub.name.take(40)} 共 ${nodes.size} 项（文件 $files）" +
                if (truncated) "，已截断" else "",
        )
        return Tree(nodes, files, truncated)
    }

    private const val TAG = "ShareSyncSource"
}
