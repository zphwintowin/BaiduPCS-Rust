package com.baidupcs.rust.files

import android.content.Context
import android.os.SystemClock
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.core.FileEntry
import com.baidupcs.rust.data.AppSettings
import com.baidupcs.rust.data.ArchiveVisibility
import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.SettingsStore
import com.baidupcs.rust.log.Logger
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Best-effort prefetch of the first page for categories in one directory. */
internal object CategoryPreloader {
    suspend fun preload(context: Context, cred: BaiduCredentials, dir: String, sortKey: String, sortAsc: Boolean, refresh: Boolean, includeAll: Boolean = true) = withContext(Dispatchers.IO) {
        val settings = SettingsStore(context).load()
        val byKey: Comparator<FileEntry> = when (sortKey) {
            AppSettings.SORT_SIZE -> compareBy { it.size }
            AppSettings.SORT_TIME -> compareBy { it.serverMtime }
            else -> compareBy { it.filename.lowercase(Locale.getDefault()) }
        }
        val comparator = compareByDescending<FileEntry> { it.isDir }.then(if (sortAsc) byKey else byKey.reversed())
        val batchStarted = SystemClock.elapsedRealtimeNanos()
        val categories = if (includeAll) listOf(null, "1", "2", "3", "4", "5", "6", "7") else listOf("1", "2", "3", "4", "5", "6", "7")
        for (category in categories) {
            if (FilesPageMemoryCache.invalidatedAfter(batchStarted)) break
            if (!refresh && FilesPageMemoryCache.find(cred.bduss, dir, sortKey, sortAsc, category) != null) continue
            val started = SystemClock.elapsedRealtimeNanos()
            try {
                val entries = if (category == null) CoreBridge.listFilesCore(cred, dir, 1, FilesActivity.PAGE_SIZE, sortKey, !sortAsc)
                    else CoreBridge.listByCategoryCore(cred, category, dir, 1, FilesActivity.PAGE_SIZE, sortKey, !sortAsc)
                if (FilesPageMemoryCache.invalidatedAfter(batchStarted)) break
                val visible = ArchiveVisibility.filterForDisplay(entries, settings).distinctBy { it.fsId }.sortedWith(comparator)
                FilesPageMemoryCache.save(FilesPageMemoryCache.Snapshot(
                    accountKey = cred.bduss, directory = dir, sortKey = sortKey, sortAsc = sortAsc,
                    category = category, items = visible, page = 1,
                    endReached = entries.size < FilesActivity.PAGE_SIZE,
                    fetchedAtElapsedMs = SystemClock.elapsedRealtime(), refreshRequestStartedAtNs = started,
                    firstVisiblePosition = 0, firstVisibleScrollOffset = 0,
                ))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w("CategoryPreloader", "分类预加载失败：${e.message?.take(120)}")
            }
        }
    }
}
