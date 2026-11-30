package com.baidupcs.rust.data

import android.content.Context
import com.baidupcs.rust.download.DownloadRecord
import org.json.JSONObject

/**
 * 下载记录的磁盘持久化（`baidupcs_download_records`，单键 JSON 数组）。
 *
 * 生命周期（删除=同步，先删文件后删记录）：
 * - 下载进行中/终态：[upsert] 落当前快照；
 * - 用户删除：先即时删文件，**确认工件确已消失后** [hardDelete] 从磁盘移除记录；
 *   删不掉则保留记录供用户重试（不设后台 GC）。
 *
 * 读写策略（同步 commit、单条容错、非敏感数据）见 [JsonListStore]——那些理由只该写一遍。
 */
class DownloadRecordStore(context: Context) :
    JsonListStore<DownloadRecord>(context, PREFS_FILE) {

    override val logTag: String = "DownloadRecordStore"

    override fun encodeItem(item: DownloadRecord): JSONObject = item.toJson()

    override fun decodeItem(json: JSONObject): DownloadRecord? = DownloadRecord.fromJson(json)

    override fun idOf(item: DownloadRecord): String = item.id

    companion object {
        /** 不能带 `.xml` 后缀（getSharedPreferences 会自动补，否则落成 `xxx.xml.xml`）。 */
        const val PREFS_FILE = "baidupcs_download_records"
    }
}
