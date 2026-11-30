package com.baidupcs.rust.backup

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * v1 唯一备份源实现：本机相册（照片 + 视频），走系统 [MediaStore]。
 *
 * 负责相册源的扫描与变化观察：
 * - [scan]：按 `params`（[BackupConfig.P_MEDIA_TYPE]/[BackupConfig.P_ALBUM_IDS]/[BackupConfig.P_SINCE_MILLIS]）
 *   查 `MediaStore` 图/视频表，产出中性 [BackupItem]（`contentUri` 直接是可上传的 `content://…#<id>`，
 *   上传链经 `contentResolver.openInputStream` 通吃，无需 SAF persistable）；
 * - generation/时间游标增量查询与失败任务 URI 定点回查，供 [BackupEngine] 普通增量备份和失败补偿使用；
 * - [observe]（[Watchable]）：给「配置需要的」图/视频表挂 [ContentObserver]（按 `uri` 粗过滤），
 *   新图入库即回调，交引擎去抖后触发——**进程存活期**的实时增量，不挂常驻服务、不烧 dataSync 额度。
 *
 * 引擎 [BackupEngine] 只经 [BackupSource]/[Watchable] 抽象用它，改别的源不碰这里，加别的源也不碰引擎。
 */
object MediaStoreSource : BackupSource, Watchable {

    override val kind: String = "media"

    /** stableKey 前缀（含 kind，跨源隔离台账）。 */
    const val KEY_PREFIX = "media:"

    private val PROJECTION = arrayOf(
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.DATE_TAKEN,
        MediaStore.MediaColumns.DATE_MODIFIED,
        MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
        MediaStore.Images.Media.BUCKET_ID,
    )

    /**
     * `RELATIVE_PATH`（文件相对共享存储的目录，如 `DCIM/Camera/`）是 API 29 才有的列，
     * 老设备查它只会拿到 -1；因此按版本决定是否入投影，避免低版本把未知列塞进 query。
     */
    private fun projection(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            PROJECTION + MediaStore.MediaColumns.RELATIVE_PATH
        } else {
            PROJECTION
        }

    override fun permissions(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            buildList {
                add(android.Manifest.permission.READ_MEDIA_IMAGES)
                add(android.Manifest.permission.READ_MEDIA_VIDEO)
                if (Build.VERSION.SDK_INT >= 34) add("android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
            }
        } else {
            listOf(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    /** 高版本按媒体分项权限、低版本按存储权限——任一所需项缺失即视为未就绪。 */
    /** 只在照片和视频均完整授权时返回 true；Android 14 的“选择的照片”授权不满足备份要求。 */
    override fun isReady(context: Context): Boolean = if (Build.VERSION.SDK_INT >= 34) {
        context.checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(android.Manifest.permission.READ_MEDIA_VIDEO) == android.content.pm.PackageManager.PERMISSION_GRANTED
    } else permissions().all {
        context.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    override suspend fun scan(config: BackupConfig, context: Context): List<BackupItem> =
        withContext(Dispatchers.IO) {
            val params = config.params
            val mediaType = params.optString(BackupConfig.P_MEDIA_TYPE, BackupConfig.MEDIA_BOTH)
            val albumIds = BackupConfig.albumIdsOf(params)
            val sinceMillis = params.optLong(BackupConfig.P_SINCE_MILLIS, 0L)
            val skipScreenshots = params.optBoolean(BackupConfig.P_SKIP_SCREENSHOTS, false)
            val app = context.applicationContext
            val out = ArrayList<BackupItem>()
            if (mediaType != BackupConfig.MEDIA_VIDEO) {
                out += query(app, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Images.Media.BUCKET_ID, albumIds, sinceMillis)
            }
            if (mediaType != BackupConfig.MEDIA_IMAGE) {
                out += query(app, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.BUCKET_ID, albumIds, sinceMillis)
            }
            filterForBackup(out, skipScreenshots)
        }

    data class GenerationPoint(val version: String, val generation: Long)

    /** 当前各外部卷的媒体库版本和 generation；版本变化意味着旧游标失效，调用方必须全量扫描。 */
    fun generationSnapshot(context: Context): Map<String, GenerationPoint>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            MediaStore.getExternalVolumeNames(context.applicationContext).associateWith { volume ->
                GenerationPoint(
                    version = MediaStore.getVersion(context.applicationContext, volume),
                    generation = MediaStore.getGeneration(context.applicationContext, volume),
                )
            }
        }.getOrNull()
    }

    /** 只枚举上次游标之后新增或修改的媒体；删除由每日全量同步负责发现。 */
    suspend fun scanChangesSince(
        config: BackupConfig,
        context: Context,
        checkpoints: Map<String, GenerationPoint>,
    ): List<BackupItem> = withContext(Dispatchers.IO) {
        require(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) { "当前 Android 版本不支持媒体 generation 增量查询" }
        val params = config.params
        val mediaType = params.optString(BackupConfig.P_MEDIA_TYPE, BackupConfig.MEDIA_BOTH)
        val albumIds = BackupConfig.albumIdsOf(params)
        val sinceMillis = params.optLong(BackupConfig.P_SINCE_MILLIS, 0L)
        val out = ArrayList<BackupItem>()
        for ((volume, point) in checkpoints) {
            if (mediaType != BackupConfig.MEDIA_VIDEO) {
                out += query(
                    context.applicationContext,
                    MediaStore.Images.Media.getContentUri(volume),
                    MediaStore.Images.Media.BUCKET_ID,
                    albumIds,
                    sinceMillis,
                    generationAfter = point.generation,
                )
            }
            if (mediaType != BackupConfig.MEDIA_IMAGE) {
                out += query(
                    context.applicationContext,
                    MediaStore.Video.Media.getContentUri(volume),
                    MediaStore.Video.Media.BUCKET_ID,
                    albumIds,
                    sinceMillis,
                    generationAfter = point.generation,
                )
            }
        }
        filterForBackup(out, params.optBoolean(BackupConfig.P_SKIP_SCREENSHOTS, false))
    }

    /** API 26–29 fallback: DATE_MODIFIED has second precision, so reread a two-second overlap. */
    suspend fun scanChangesSinceMillis(config: BackupConfig, context: Context, sinceMillis: Long): List<BackupItem> =
        withContext(Dispatchers.IO) {
            val params = config.params
            val mediaType = params.optString(BackupConfig.P_MEDIA_TYPE, BackupConfig.MEDIA_BOTH)
            val albumIds = BackupConfig.albumIdsOf(params)
            val sinceDate = params.optLong(BackupConfig.P_SINCE_MILLIS, 0L)
            val modifiedAfterSeconds = (sinceMillis / 1000L - 2L).coerceAtLeast(0L)
            val out = ArrayList<BackupItem>()
            if (mediaType != BackupConfig.MEDIA_VIDEO) {
                out += query(
                    context.applicationContext,
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Images.Media.BUCKET_ID,
                    albumIds,
                    sinceDate,
                    modifiedAfterSeconds = modifiedAfterSeconds,
                )
            }
            if (mediaType != BackupConfig.MEDIA_IMAGE) {
                out += query(
                    context.applicationContext,
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Video.Media.BUCKET_ID,
                    albumIds,
                    sinceDate,
                    modifiedAfterSeconds = modifiedAfterSeconds,
                )
            }
            filterForBackup(out, params.optBoolean(BackupConfig.P_SKIP_SCREENSHOTS, false))
        }

    /** Re-read only the MediaStore rows referenced by retryable failed backup tasks. */
    suspend fun scanRetrySources(config: BackupConfig, context: Context, sourceUris: Collection<String>): List<BackupItem> =
        withContext(Dispatchers.IO) {
            val params = config.params
            val mediaType = params.optString(BackupConfig.P_MEDIA_TYPE, BackupConfig.MEDIA_BOTH)
            val albumIds = BackupConfig.albumIdsOf(params).toSet()
            val sinceMillis = params.optLong(BackupConfig.P_SINCE_MILLIS, 0L)
            val projection = projection()
            val out = LinkedHashMap<String, BackupItem>()
            for (raw in sourceUris.distinct()) {
                val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: continue
                if (uri.authority != "media" || uri.pathSegments.size < 3) continue
                val table = uri.pathSegments[1]
                val isVideo = table == "video"
                if (table != "images" && !isVideo) continue
                if ((isVideo && mediaType == BackupConfig.MEDIA_IMAGE) || (!isVideo && mediaType == BackupConfig.MEDIA_VIDEO)) continue
                val item = runCatching {
                    context.applicationContext.contentResolver.query(uri, projection, null, null, null)?.use { c ->
                        if (!c.moveToFirst()) return@use null
                        val id = c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                        val name = c.getString(c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)) ?: return@use null
                        val size = c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE))
                        val taken = c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_TAKEN))
                        val modified = c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED))
                        val bucketIdCol = c.getColumnIndex(MediaStore.Images.Media.BUCKET_ID)
                        val bucketId = if (bucketIdCol >= 0) c.getLong(bucketIdCol) else Long.MIN_VALUE
                        val bucketNameCol = c.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                        val relativeCol = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                        val relative = if (relativeCol >= 0) c.getString(relativeCol) else null
                        if (albumIds.isNotEmpty() && bucketId !in albumIds) return@use null
                        val dateTaken = taken.takeIf { it > 0L } ?: modified * 1000L
                        if (sinceMillis > 0L && dateTaken < sinceMillis) return@use null
                        val bucketName = if (bucketNameCol >= 0) c.getString(bucketNameCol) else null
                        BackupItem(
                            stableKey = KEY_PREFIX + "$id:$modified:$size",
                            contentUri = uri.toString(),
                            absolutePath = null,
                            displayName = name,
                            size = size,
                            dateTakenMillis = dateTaken,
                            groupName = bucketName?.takeIf { it.isNotBlank() },
                            relativePath = relative?.trim()?.trim('/')?.takeIf { it.isNotEmpty() },
                        )
                    }
                }.getOrNull() ?: continue
                out[item.stableKey] = item
            }
            filterForBackup(out.values.toList(), params.optBoolean(BackupConfig.P_SKIP_SCREENSHOTS, false))
        }

    fun sourceUriExists(context: Context, sourceUri: String): Boolean? = runCatching {
        val uri = Uri.parse(sourceUri)
        if (uri.authority != "media") return@runCatching null
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.moveToFirst() } == true
    }.getOrNull()

    fun scopeSignature(config: BackupConfig): String = buildString {
        append(config.params.optString(BackupConfig.P_MEDIA_TYPE, BackupConfig.MEDIA_BOTH))
        append('|').append(BackupConfig.albumIdsOf(config.params).sorted().joinToString(","))
        append('|').append(config.params.optLong(BackupConfig.P_SINCE_MILLIS, 0L))
        append('|').append(config.params.optBoolean(BackupConfig.P_SKIP_SCREENSHOTS, false))
    }

    private fun filterForBackup(items: List<BackupItem>, skipScreenshots: Boolean): List<BackupItem> =
        if (skipScreenshots) items.filterNot { isScreenshot(it) } else items

    /**
     * 截图判定：目录名/相册名里含 `Screenshot`（`DCIM/Screenshots`、厂商的「截屏」目录），
     * 或文件名以 `Screenshot_` 开头（个别 ROM 会把截图塞进 `DCIM/Camera`）。
     *
     * 只认这两条，不做「含 screen 就算」的宽匹配——`Pictures/ScreenRecord` 之类要照常备份。
     */
    private fun isScreenshot(item: BackupItem): Boolean {
        val inScreenshotDir = sequenceOf(item.relativePath, item.groupName)
            .filterNotNull()
            .any { p -> p.split('/').any { it.contains("screenshot", ignoreCase = true) } }
        if (inScreenshotDir) return true
        return item.displayName.startsWith("Screenshot_", ignoreCase = true)
    }

    /**
     * 枚举本机相册（按 `BUCKET_ID` 聚合出目录/相册：名称 + 项数），供 UI 的「选择备份哪些相册」。
     * [mediaType] 决定统计图 / 视频 / 两者（与 [scan] 同一过滤维度，所见即所备）。同名不同桶各自独立成项。
     * 需已授予媒体权限（[isReady]）；无权限返回空列表。
     */
    suspend fun listAlbums(context: Context, mediaType: String): List<Album> =
        withContext(Dispatchers.IO) {
            if (!isReady(context)) return@withContext emptyList()
            val app = context.applicationContext
            // bucketId -> [显示名, 计数]（LinkedHashMap 保序，末尾按名称排）
            val agg = HashMap<Long, Array<Any>>()
            fun collect(baseUri: android.net.Uri, bucketCol: String) {
                val proj = arrayOf(bucketCol, MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                app.contentResolver.query(baseUri, proj, null, null, null)?.use { c ->
                    val bi = c.getColumnIndex(bucketCol)
                    val bn = c.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                    if (bi < 0 || bn < 0) return@use
                    while (c.moveToNext()) {
                        val id = c.getLong(bi)
                        val name = c.getString(bn) ?: "未知相册"
                        val e = agg[id]
                        if (e == null) agg[id] = arrayOf(name, 1) else e[1] = (e[1] as Int) + 1
                    }
                }
            }
            if (mediaType != BackupConfig.MEDIA_VIDEO) {
                collect(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Images.Media.BUCKET_ID)
            }
            if (mediaType != BackupConfig.MEDIA_IMAGE) {
                collect(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.BUCKET_ID)
            }
            agg.map { (id, v) -> Album(id, v[0] as String, v[1] as Int) }
                .sortedWith(compareBy({ it.name }, { it.bucketId }))
        }

    /** 相册（桶）枚举项：桶 id（= [BackupConfig.P_ALBUM_IDS] 存的键）、显示名、含媒体项数。 */
    data class Album(val bucketId: Long, val name: String, val count: Int)

    /**
     * 查单表（图或视频）。[bucketColumn] 因图/视频表的 BUCKET_ID 常量分属不同 MediaStore 子类，作参传入。
     * 过滤：相册桶 `BUCKET_ID IN (...)`（[albumIds] 空=不限）+ 起始时间 `DATE_TAKEN >= ?`（[sinceMillis] 0=不限）。
     */
    private fun query(
        context: Context,
        baseUri: android.net.Uri,
        bucketColumn: String,
        albumIds: List<Long>,
        sinceMillis: Long,
        generationAfter: Long? = null,
        modifiedAfterSeconds: Long? = null,
    ): List<BackupItem> {
        val selection = StringBuilder()
        val args = ArrayList<String>()
        if (albumIds.isNotEmpty()) {
            selection.append(bucketColumn).append(" IN (")
            albumIds.forEachIndexed { i, _ ->
                if (i > 0) selection.append(',')
                selection.append('?')
            }
            selection.append(')')
            albumIds.forEach { args.add(it.toString()) }
        }
        if (sinceMillis > 0L) {
            if (selection.isNotEmpty()) selection.append(" AND ")
            selection.append("${MediaStore.MediaColumns.DATE_TAKEN} >= ?")
            args.add(sinceMillis.toString())
        }
        if (generationAfter != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (selection.isNotEmpty()) selection.append(" AND ")
            selection.append("${MediaStore.MediaColumns.GENERATION_MODIFIED} > ?")
            args.add(generationAfter.toString())
        }
        if (modifiedAfterSeconds != null) {
            if (selection.isNotEmpty()) selection.append(" AND ")
            selection.append("${MediaStore.MediaColumns.DATE_MODIFIED} >= ?")
            args.add(modifiedAfterSeconds.toString())
        }
        val out = ArrayList<BackupItem>()
        val cursor = context.contentResolver.query(
            baseUri, projection(),
            selection.toString().ifEmpty { null }, args.toTypedArray().ifEmpty { null },
            "${MediaStore.MediaColumns._ID} ASC",
        ) ?: throw IllegalStateException("MediaStore 查询失败，停止本轮备份")
        cursor.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val takenCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_TAKEN)
            val modifiedCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            // 相册名（桶显示名）：缺列的老设备返回 -1，此时 groupName 为 null、按相册分组回退平铺
            val bucketNameCol = c.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
            // 相对目录（DCIM/Camera/ 这类）：API 29 以下没有此列，同样按"缺列"处理
            val relativeCol = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val size = c.getLong(sizeCol)
                val dateModifiedSec = c.getLong(modifiedCol)
                val taken = c.getLong(takenCol)
                val name = c.getString(nameCol) ?: continue
                val bucketName = if (bucketNameCol >= 0) c.getString(bucketNameCol) else null
                val relative = if (relativeCol >= 0) c.getString(relativeCol) else null
                out += BackupItem(
                    stableKey = KEY_PREFIX + "$id:$dateModifiedSec:$size",
                    contentUri = android.content.ContentUris.withAppendedId(baseUri, id).toString(),
                    absolutePath = null,
                    displayName = name,
                    size = size,
                    dateTakenMillis = taken.takeIf { it > 0L } ?: (dateModifiedSec * 1000L),
                    groupName = bucketName?.takeIf { it.isNotBlank() },
                    relativePath = relative?.trim()?.trim('/')?.takeIf { it.isNotEmpty() },
                )
            }
        }
        return out
    }

    /**
     * 给「当前启用配置真正需要的表」逐张挂 [android.database.ContentObserver]（`notifyForDescendants=true`），
     * 变化时回调 [onChange]（多次触发交引擎去抖）。无权限时返回 `null`（引擎退化为仅周期兜底）。
     *
     * 两个细节：
     * - **按表分开注册**：只备图片的配置不去挂视频表（录屏/短视频频繁入库时不再被无谓唤醒）；
     * - **在 `onChange` 的 `uri` 上粗过滤**：只有落在本表下的通知才放行，`uri == null`
     *   （表级/形态未知的通知）保守放行，避免漏掉真变化。
     *
     * @return 一次性注销全部观察者；一张表都没挂成功时返回 `null`。
     */
    override fun observe(context: Context, onChange: () -> Unit): AutoCloseable? {
        if (!isReady(context)) return null
        val resolver = context.applicationContext.contentResolver
        val handler = Handler(Looper.getMainLooper())
        val closers = ArrayList<AutoCloseable>(2)
        for (table in neededTables(context)) {
            val uri = when (table) {
                TABLE_IMAGES -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                TABLE_VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                else -> continue
            }
            val observer = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    if (belongsTo(table, uri)) onChange()
                }
            }
            if (runCatching { resolver.registerContentObserver(uri, true, observer) }.isSuccess) {
                closers += AutoCloseable { runCatching { resolver.unregisterContentObserver(observer) } }
            }
        }
        if (closers.isEmpty()) return null
        return AutoCloseable { closers.forEach { runCatching { it.close() } } }
    }

    private const val TABLE_IMAGES = "images"
    private const val TABLE_VIDEO = "video"

    /**
     * 通知的 `uri` 是否属于 [table]（item uri 形如 `content://media/external/images/media/123`，
     * 第 2 段就是表名）。`uri == null` 或形态不认识时返回 `true`——宁可多扫一次，不可漏传。
     */
    private fun belongsTo(table: String, uri: Uri?): Boolean {
        if (uri == null) return true
        val seg = uri.pathSegments.getOrNull(1) ?: return true
        return seg == table
    }

    /**
     * 当前启用配置真正需要的表。没有启用配置或读取失败时返回两张表（宁可多挂，不漏）。
     * 这是"源"对"配置"的一处有意耦合：哪些表值得观察，本质上由用户选了照片还是视频决定。
     */
    private fun neededTables(context: Context): Set<String> {
        val mediaTypes = runCatching {
            BackupConfigStore(context).enabled()
                .map { it.params.optString(BackupConfig.P_MEDIA_TYPE, BackupConfig.MEDIA_BOTH) }
        }.getOrDefault(emptyList())
        if (mediaTypes.isEmpty()) return setOf(TABLE_IMAGES, TABLE_VIDEO)
        val out = HashSet<String>(2)
        for (mt in mediaTypes) {
            if (mt != BackupConfig.MEDIA_VIDEO) out += TABLE_IMAGES
            if (mt != BackupConfig.MEDIA_IMAGE) out += TABLE_VIDEO
        }
        return out.ifEmpty { setOf(TABLE_IMAGES, TABLE_VIDEO) }
    }
}
