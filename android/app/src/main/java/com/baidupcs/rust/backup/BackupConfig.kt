package com.baidupcs.rust.backup

import org.json.JSONArray
import org.json.JSONObject

/**
 * 一条备份配置（"备份任务"的描述，不含运行时状态）。
 *
 * **建模取向（按确认）：源私有参数走通用 [params]（[JSONObject]）**——公共调度字段保持强类型，
 * 源特有字段（媒体的 mediaType/albumIds/sinceDateMillis、将来文件夹的 treeUri/patterns）全塞进
 * [params]，**加一种源不改本数据类、不改其 toJson/fromJson**，只由对应 [BackupSource] 自行解释 [params]。
 *
 * @param sourceKind 路由到哪个 [BackupSource]（= [BackupSource.kind]）
 * @param direction 路由到哪个 [BackupSink]（= [BackupSink.direction]）
 * @param ownerUid 归属账号 uid（0 = 运行时回退当前活跃账号，语义同上传记录）
 * @param targetDir 网盘目标目录（绝对路径，如 "/相册备份"）
 * @param groupBy [targetDir] 下的子目录结构，取值 [GROUP_NONE]/[GROUP_MIRROR]/[GROUP_DAY]/[GROUP_MONTH]/[GROUP_ALBUM]；
 *   旧配置只有布尔 `dateGrouped`，[fromJson] 会翻译成 [GROUP_DAY]/[GROUP_NONE]
 * @param wifiOnly 仅 WiFi 上传（周期路径交 WorkManager 网络约束，实时/开屏路径运行时判）
 * @param interval 周期档位，取值为 `AppSettings.INTERVAL_*`（[com.baidupcs.rust.data.AppSettings.INTERVAL_OFF] = 不做后台周期）
 * @param params 源私有参数（通用 JSON）
 */
data class BackupConfig(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val sourceKind: String,
    val direction: String,
    val ownerUid: Long,
    val targetDir: String,
    val groupBy: String,
    val wifiOnly: Boolean,
    val interval: String,
    val params: JSONObject,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("enabled", enabled)
        put("sourceKind", sourceKind)
        put("direction", direction)
        put("ownerUid", ownerUid)
        put("targetDir", targetDir)
        put("groupBy", groupBy)
        put("wifiOnly", wifiOnly)
        put("interval", interval)
        put("params", params)
    }

    companion object {
        /**
         * 相册备份的**固定单例配置 id**：相册是一个“备份功能”、只对应**一条**配置（不做多条），
         * 用稳定 id 让 UI 读写同一份、引擎/调度天然只跑一条。将来“文件夹备份”等新功能各用各的稳定 id。
         */
        const val ALBUM_ID = "album"

        // ---- 子目录结构（[groupBy]）----
        /** 平铺：`<targetDir>/文件名` */
        const val GROUP_NONE = "none"
        /** 还原本机目录：`<targetDir>/DCIM/Camera/文件名`（源侧的 `RELATIVE_PATH`）——**百度网盘 App 相册备份的
         *  实际形态**，真机核对过：`/来自：2206123SC/DCIM/Camera/IMG_xxx.jpg`，不分日期、不摊平相册 */
        const val GROUP_MIRROR = "mirror"
        /** 按拍摄日期：`<targetDir>/yyyy-MM-dd/文件名` */
        const val GROUP_DAY = "day"
        /** 按月：`<targetDir>/yyyy-MM/文件名` */
        const val GROUP_MONTH = "month"
        /** 按本机相册名：`<targetDir>/相册名/文件名`（早期版本百度 App 的形态，见 [BaiduAlbumDir]） */
        const val GROUP_ALBUM = "album"

        /** 全部子目录结构（UI 下拉的取值顺序与之一致）。 */
        val GROUP_KEYS = arrayOf(GROUP_NONE, GROUP_MIRROR, GROUP_DAY, GROUP_MONTH, GROUP_ALBUM)

        // ---- 媒体源（[MediaStoreSource]）在 params 里约定的键；命名与 kind 前缀一样收敛在此，避免两处漂移 ----
        /** "image" / "video" / "both" */
        const val P_MEDIA_TYPE = "mediaType"
        /** JSONArray of Long（BUCKET_ID）；空/缺 = 全部相册 */
        const val P_ALBUM_IDS = "albumIds"
        /** Long 毫秒；0/缺 = 不限起始时间 */
        const val P_SINCE_MILLIS = "sinceDateMillis"
        /**
         * Boolean；true = 不备份截图（`DCIM/Screenshots` 这类目录）。
         *
         * 对齐百度网盘 App 的「过滤截图」开关：截图是"用完即弃"的，绝大多数人不想让它占相册位置。
         * 判定放在源侧（[MediaStoreSource.scan]）而非拼路径时，这样 `scanned` 计数也是过滤后的真实值。
         */
        const val P_SKIP_SCREENSHOTS = "skipScreenshots"
        /** Boolean；true = 每次触发都完整扫描并同步；false = 媒体库增量变更 + 每日一次全量对齐。 */
        const val P_FULL_SYNC_EACH_RUN = "fullSyncEachRun"

        const val MEDIA_IMAGE = "image"
        const val MEDIA_VIDEO = "video"
        const val MEDIA_BOTH = "both"

        fun fromJson(o: JSONObject): BackupConfig = BackupConfig(
            id = o.optString("id"),
            name = o.optString("name"),
            enabled = o.optBoolean("enabled", true),
            sourceKind = o.optString("sourceKind", MediaStoreSource.kind),
            direction = o.optString("direction", UploadSink.direction),
            ownerUid = o.optLong("ownerUid"),
            targetDir = o.optString("targetDir").ifEmpty { "/相册备份" },
            groupBy = o.optString("groupBy").ifEmpty {
                if (o.optBoolean("dateGrouped", false)) GROUP_DAY else GROUP_NONE
            },
            wifiOnly = o.optBoolean("wifiOnly", true),
            interval = o.optString("interval").ifEmpty { com.baidupcs.rust.data.AppSettings.INTERVAL_1H },
            params = o.optJSONObject("params") ?: JSONObject(),
        )

        /** 读 params 里的相册桶 id 集合（空 = 全部）。 */
        fun albumIdsOf(params: JSONObject): List<Long> {
            val arr: JSONArray = params.optJSONArray(P_ALBUM_IDS) ?: return emptyList()
            val out = ArrayList<Long>(arr.length())
            for (i in 0 until arr.length()) out.add(arr.optLong(i))
            return out
        }
    }
}
