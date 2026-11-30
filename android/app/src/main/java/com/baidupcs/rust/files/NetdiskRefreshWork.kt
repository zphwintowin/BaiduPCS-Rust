package com.baidupcs.rust.files

import android.content.Context
import android.os.SystemClock
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.data.SettingsStore
import com.baidupcs.rust.log.Logger
import java.util.concurrent.TimeUnit

/** Best-effort cloud-list refresh after the app has stayed in the background for two hours. */
class NetdiskRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val cred = CredentialsStore(applicationContext).load() ?: return Result.success()
        val settings = SettingsStore(applicationContext).load()
        val directory = SettingsStore(applicationContext).lastNetdiskPath() ?: "/"
        val sortKey = settings.netdiskSortKey
        val sortAsc = settings.netdiskSortAsc
        val requestStartedAtNs = SystemClock.elapsedRealtimeNanos()
        return try {
            val entries = CoreBridge.listFilesCore(cred, directory, 1, FilesActivity.PAGE_SIZE, sortKey, !sortAsc)
            FilesPageMemoryCache.save(
                FilesPageMemoryCache.Snapshot(
                    accountKey = cred.bduss,
                    directory = directory,
                    sortKey = sortKey,
                    sortAsc = sortAsc,
                    category = null,
                    items = entries,
                    page = 1,
                    endReached = entries.size < FilesActivity.PAGE_SIZE,
                    fetchedAtElapsedMs = SystemClock.elapsedRealtime(),
                    refreshRequestStartedAtNs = requestStartedAtNs,
                    firstVisiblePosition = 0,
                    firstVisibleScrollOffset = 0,
                ),
            )
            CategoryPreloader.preload(applicationContext, cred, directory, sortKey, sortAsc, refresh = true, includeAll = false)
            Logger.i(TAG, "后台目录刷新完成：$directory，${entries.size} 项")
            Result.success()
        } catch (e: Exception) {
            Logger.w(TAG, "后台目录刷新失败：${e.message?.take(120)}")
            Result.success() // Best effort: try again on the next two-hour background interval.
        }
    }

    companion object {
        private const val TAG = "NetdiskRefreshWorker"
        const val UNIQUE_WORK_NAME = "netdisk_background_refresh"
        const val DELAY_MS = 2 * 60 * 60_000L
    }
}

/** Starts a fresh two-hour delay on background entry; foregrounding cancels/resets it. */
object NetdiskRefreshScheduler {
    fun schedule(context: Context) {
        val request = OneTimeWorkRequest.Builder(NetdiskRefreshWorker::class.java)
            .setInitialDelay(NetdiskRefreshWorker.DELAY_MS, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            NetdiskRefreshWorker.UNIQUE_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(NetdiskRefreshWorker.UNIQUE_WORK_NAME)
    }
}
