package com.baidupcs.rust.files

import android.os.SystemClock
import com.baidupcs.rust.core.FileEntry
import java.util.LinkedHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Process-only snapshot for the netdisk tab. A process restart naturally forces a fresh cloud read. */
internal object FilesPageMemoryCache {
    const val REFRESH_INTERVAL_MS = 24 * 60 * 60_000L
    private const val MAX_CACHED_DIRECTORIES = 80
    private const val MAX_CACHED_ITEMS = 20_000

    private data class Key(
        val accountKey: String,
        val directory: String,
        val sortKey: String,
        val sortAsc: Boolean,
        val category: String?,
    )

    data class Snapshot(
        val accountKey: String,
        val directory: String,
        val sortKey: String,
        val sortAsc: Boolean,
        val category: String?,
        val items: List<FileEntry>,
        val page: Int,
        val endReached: Boolean,
        val fetchedAtElapsedMs: Long,
        val refreshRequestStartedAtNs: Long,
        val firstVisiblePosition: Int,
        val firstVisibleScrollOffset: Int,
    )

    /** LRU of visited directory pages; metadata stays process-local and is discarded at process death. */
    private val snapshots = LinkedHashMap<Key, Snapshot>(16, 0.75f, true)
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()

    @Volatile
    private var invalidatedAtElapsedNs: Long = 0L

    fun invalidatedAfter(requestStartedAtNs: Long): Boolean = invalidatedAtElapsedNs > requestStartedAtNs

    @Synchronized
    fun find(accountKey: String, directory: String, sortKey: String, sortAsc: Boolean, category: String?): Snapshot? {
        val key = Key(accountKey, directory, sortKey, sortAsc, category)
        val cached = snapshots[key] ?: return null
        if (SystemClock.elapsedRealtime() - cached.fetchedAtElapsedMs >= REFRESH_INTERVAL_MS) {
            snapshots.remove(key)
            return null
        }
        return cached
    }

    @Synchronized
    fun save(value: Snapshot) {
        // 较早开始、晚于删除/上传完成才返回的请求不能覆盖新状态。
        if (value.refreshRequestStartedAtNs < invalidatedAtElapsedNs || value.items.size > MAX_CACHED_ITEMS) return
        val key = keyOf(value)
        val previous = snapshots[key]
        if (previous != null && previous.refreshRequestStartedAtNs > value.refreshRequestStartedAtNs) return
        snapshots[key] = value
        trimToBudget()
        changes.value++
    }

    @Synchronized
    fun updateScroll(accountKey: String, directory: String, sortKey: String, sortAsc: Boolean, category: String?, firstVisiblePosition: Int, firstVisibleScrollOffset: Int) {
        val key = Key(accountKey, directory, sortKey, sortAsc, category)
        val cached = snapshots[key] ?: return
        snapshots[key] = cached.copy(
            firstVisiblePosition = firstVisiblePosition,
            firstVisibleScrollOffset = firstVisibleScrollOffset,
        )
    }

    @Synchronized
    fun invalidate() {
        snapshots.clear()
        invalidatedAtElapsedNs = SystemClock.elapsedRealtimeNanos()
        changes.value++
    }

    @Synchronized
    private fun trimToBudget() {
        var itemCount = snapshots.values.sumOf { it.items.size }
        val iterator = snapshots.entries.iterator()
        while (iterator.hasNext() && (snapshots.size > MAX_CACHED_DIRECTORIES || itemCount > MAX_CACHED_ITEMS)) {
            itemCount -= iterator.next().value.items.size
            iterator.remove()
        }
    }

    private fun keyOf(snapshot: Snapshot) = Key(
        snapshot.accountKey, snapshot.directory, snapshot.sortKey, snapshot.sortAsc, snapshot.category,
    )
}
