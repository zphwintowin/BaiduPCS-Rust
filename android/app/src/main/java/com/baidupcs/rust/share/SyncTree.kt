package com.baidupcs.rust.share

import com.baidupcs.rust.data.ShareSyncEntry

/**
 * 双树界面里的一行（屏幕可见的一行）：
 * 只包含「本身可见」的节点——父目录都展开时才出现，由 [SyncTree.rows] 负责过滤。
 */
data class SyncRow(
    val relPath: String,
    val name: String,
    val depth: Int,
    val isDir: Boolean,
    val size: Long,
    val hasChildren: Boolean,
    /** 目录的三态勾选状态；文件只有 NONE / ALL 两态。 */
    val state: CheckState,
    val expanded: Boolean,
)

/** 勾选状态：目录被部分勾选时显示 indeterminate。 */
enum class CheckState { NONE, SOME, ALL }

/**
 * 一棵可选树（上方旧索引 / 下方订阅内容共用）。
 *
 * 勾选状态**只存叶子**（文件）的 relPath 集合，目录的三态由子项推导：
 * 这样「选了一个目录下所有文件但没选目录」自然等于「目录显示为已选中」，
 * 不会出现目录勾了但子项没勾、或者子项全勾了目录还显示半选这种自相矛盾的状态。
 */
class SyncTree(private val nodes: List<SyncRow>) {

    /** 展开的目录集合；文件不会出现在这里。 */
    private val expanded = HashSet<String>()

    /** 被勾选的**文件** relPath 集合（唯一真相）。 */
    private val checked = LinkedHashSet<String>()

    /** relPath → 子孙文件 relPath，构建一次复用（O(条目数 × 深度)）。 */
    private val descendantsFiles: Map<String, List<String>> = run {
        val map = HashMap<String, MutableList<String>>()
        nodes.forEach { node ->
            if (node.isDir) return@forEach
            var dir = node.relPath.substringBeforeLast('/', "")
            while (dir.isNotEmpty()) {
                map.getOrPut(dir) { ArrayList() }.add(node.relPath)
                dir = dir.substringBeforeLast('/', "")
            }
        }
        map
    }

    val totalFiles: Int get() = nodes.count { !it.isDir }

    /** 当前可见行（所有祖先目录都展开时才出现）。 */
    fun rows(): List<SyncRow> {
        val out = ArrayList<SyncRow>(nodes.size)
        val collapsed = ArrayList<String>()
        nodes.forEach { node ->
            val hiddenByAncestor = collapsed.any { node.relPath.startsWith("$it/") }
            if (!hiddenByAncestor) {
                out.add(node.copy(state = stateOf(node), expanded = expanded.contains(node.relPath)))
            }
            if (node.isDir && (hiddenByAncestor || !expanded.contains(node.relPath))) {
                collapsed.add(node.relPath)
            }
        }
        return out
    }

    fun isExpanded(relPath: String): Boolean = expanded.contains(relPath)

    fun toggleExpanded(relPath: String): Boolean {
        val nowExpanded = if (!expanded.add(relPath)) {
            expanded.remove(relPath)
            false
        } else {
            true
        }
        return nowExpanded
    }

    fun expandAll() {
        nodes.forEach { if (it.isDir) expanded.add(it.relPath) }
    }

    fun collapseAll() {
        expanded.clear()
    }

    /** 勾选/取消一行：文件切换自身，目录切换其下全部文件。 */
    fun toggle(row: SyncRow) {
        if (row.isDir) {
            val files = descendantsFiles[row.relPath].orEmpty()
            val allChecked = files.isNotEmpty() && files.all { it in checked }
            if (allChecked) checked.removeAll(files.toSet()) else checked.addAll(files)
        } else {
            if (!checked.add(row.relPath)) checked.remove(row.relPath)
        }
    }

    /** 勾选状态：文件看自身，目录看子项（全选 ALL / 部分 SOME / 无 NONE）。 */
    fun stateOf(node: SyncRow): CheckState {
        if (!node.isDir) return if (node.relPath in checked) CheckState.ALL else CheckState.NONE
        val files = descendantsFiles[node.relPath].orEmpty()
        if (files.isEmpty()) return CheckState.NONE
        var hit = 0
        files.forEach { if (it in checked) hit++ }
        return when {
            hit == 0 -> CheckState.NONE
            hit == files.size -> CheckState.ALL
            else -> CheckState.SOME
        }
    }

    /** 勾选的文件行（同步/删除的实际输入）。 */
    fun checkedFiles(): List<SyncRow> = nodes.filter { !it.isDir && it.relPath in checked }

    fun checkedCount(): Int = checked.size

    fun clearChecked() = checked.clear()

    /** 只勾这一个（用于「全选」按钮的减一语义不需要，这里提供全选/清空）。 */
    fun checkAllFiles() {
        nodes.forEach { if (!it.isDir) checked.add(it.relPath) }
    }
}

/** 从订阅内容（已是扁平树）构建可选树。 */
fun buildSourceTree(nodes: List<ShareSyncNode>): SyncTree {
    val rows = nodes.map { node ->
        val hasChildren = if (!node.isDir) {
            false
        } else {
            val prefix = "${node.relPath}/"
            nodes.any { it.relPath.startsWith(prefix) }
        }
        SyncRow(
            relPath = node.relPath,
            name = node.name,
            depth = node.depth,
            isDir = node.isDir,
            size = node.size,
            hasChildren = hasChildren,
            state = CheckState.NONE,
            expanded = false,
        )
    }
    return SyncTree(rows)
}

/**
 * 从索引条目构建「旧同步文件」树。
 *
 * 索引里只记文件（我们只同步文件），中间的目录在索引里并不存在，所以按 relPath 前缀**合成**目录行：
 * 合成目录不可单独删除（[SyncRow] 上没有 remotePath），勾选它等于勾选它下面全部文件。
 */
fun buildIndexTree(entries: List<ShareSyncEntry>): SyncTree {
    val dirSet = LinkedHashSet<String>()
    entries.forEach { entry ->
        var path = entry.relPath
        while (true) {
            val parent = if (path.contains('/')) path.substringBeforeLast('/') else break
            if (parent.isEmpty()) break
            dirSet.add(parent)
            path = parent
        }
    }
    val rows = ArrayList<SyncRow>(entries.size + dirSet.size)
    (dirSet + entries.map { it.relPath }).sorted().forEach { rel ->
        rows.add(
            createIndexRow(
                rel = rel,
                dirs = dirSet,
                entries = entries,
            ),
        )
    }
    // 排序后按层级重排：父目录必须在子项之前（排序只保证字典序，这里再按 depth 稳定展开）。
    val byDepth = rows.sortedWith(compareBy({ it.relPath.count { c -> c == '/' } }, { it.relPath }))
    return SyncTree(byDepth)
}

private fun createIndexRow(rel: String, dirs: Set<String>, entries: List<ShareSyncEntry>): SyncRow {
    val isDir = rel in dirs
    val name = rel.substringAfterLast('/')
    val depth = rel.count { it == '/' }
    val prefix = "$rel/"
    return if (isDir) {
        SyncRow(
            relPath = rel,
            name = name,
            depth = depth,
            isDir = true,
            size = 0L,
            hasChildren = dirs.any { it.startsWith(prefix) } || entries.any { it.relPath.startsWith(prefix) },
            state = CheckState.NONE,
            expanded = false,
        )
    } else {
        val entry = entries.firstOrNull { it.relPath == rel }
        // pending/failed 的条目照样留在树上（索引只增不减），但要让人一眼看出「这条还没真正同步成功」，
        // 否则同步被取消后用户会以为文件已经在网盘上了。
        val nameSuffix = if (entry == null || entry.status == ShareSyncEntry.STATUS_DONE) "" else "（未完成）"
        SyncRow(
            relPath = rel,
            name = name + nameSuffix,
            depth = depth,
            isDir = false,
            size = entry?.size ?: 0L,
            hasChildren = false,
            state = CheckState.NONE,
            expanded = false,
        )
    }
}
