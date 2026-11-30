package com.baidupcs.rust.data

import android.content.Context
import com.baidupcs.rust.upload.UploadRecord
import org.json.JSONObject

/**
 * 上传记录的磁盘持久化（`baidupcs_upload_records`，单键 JSON 数组）。
 *
 * 生命周期（删除=同步，先删私有临时件后删记录）：
 * - 上传进行中/终态：[upsert] 落当前快照；
 * - 用户删除：先即时删临时件，**确认工件确已消失后** [hardDelete] 从磁盘移除记录；
 *   删不掉则保留记录供用户重试（不设后台 GC）。
 *
 * 读写策略（同步 commit、单条容错、非敏感数据）见 [JsonListStore]。
 */
class UploadRecordStore(context: Context) :
    JsonListStore<UploadRecord>(context, PREFS_FILE) {

    override val logTag: String = "UploadRecordStore"

    override fun encodeItem(item: UploadRecord): JSONObject = item.toJson()

    override fun decodeItem(json: JSONObject): UploadRecord? = UploadRecord.fromJson(json)

    override fun idOf(item: UploadRecord): String = item.id

    companion object {
        /** 不能带 `.xml` 后缀（getSharedPreferences 会自动补，否则落成 `xxx.xml.xml`）。 */
        const val PREFS_FILE = "baidupcs_upload_records"
    }
}
