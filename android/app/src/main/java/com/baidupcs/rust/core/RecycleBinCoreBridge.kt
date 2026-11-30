package com.baidupcs.rust.core

import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.recycle.RecycleCredentials
import com.baidupcs.rust.recycle.RecycleEntry
import com.baidupcs.rust.recycle.listRecycleBin
import com.baidupcs.rust.recycle.restoreRecycleBin
import com.baidupcs.rust.recycle.restoreRecycleBinMany
import com.baidupcs.rust.recycle.deleteRecycleBin
import com.baidupcs.rust.recycle.clearRecycleBin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Thin Android wrapper for the isolated recycle-bin UniFFI library. */
object RecycleBinCoreBridge {
    suspend fun list(cred: BaiduCredentials, start: Int, limit: Int): List<RecycleEntry> =
        withContext(Dispatchers.IO) {
            listRecycleBin(cred.toRecycleCredentials(), start, limit)
        }

    suspend fun restore(cred: BaiduCredentials, fsId: Long) = withContext(Dispatchers.IO) {
        restoreRecycleBin(cred.toRecycleCredentials(), fsId)
    }
    suspend fun restoreMany(cred: BaiduCredentials, ids: List<Long>) = withContext(Dispatchers.IO) { restoreRecycleBinMany(cred.toRecycleCredentials(), ids) }
    suspend fun delete(cred: BaiduCredentials, ids: List<Long>) = withContext(Dispatchers.IO) { deleteRecycleBin(cred.toRecycleCredentials(), ids) }
    suspend fun clear(cred: BaiduCredentials) = withContext(Dispatchers.IO) { clearRecycleBin(cred.toRecycleCredentials()) }

    private fun BaiduCredentials.toRecycleCredentials() = RecycleCredentials(
        uid = uid,
        bduss = bduss,
        ptoken = ptoken.orEmpty(),
        stoken = stoken.orEmpty(),
        baiduid = baiduid.orEmpty(),
        passid = passid.orEmpty(),
        panpsc = panpsc.orEmpty(),
        csrfToken = csrfToken.orEmpty(),
    )
}
