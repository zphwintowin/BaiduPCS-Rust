package com.baidupcs.rust.backup

/**
 * 备份的**中性待备份单元**——所有 [BackupSource] 产出、所有 [BackupSink] 消费的统一载体。
 *
 * 之所以要一层中性模型（开闭原则的落点之一）：核心引擎 [BackupEngine] 只认 [BackupItem] 的
 * `stableKey/contentUri/displayName/size/dateTakenMillis` 这几个通用字段，**不出现 MediaStore/
 * UploadRepository 字样**；将来加"文件夹备份/通讯录/下载方向"时，各自产出/消费同一 [BackupItem]，
 * 引擎一行不改。
 *
 * @param stableKey 增量去重唯一键，约定含源 kind 前缀（如 `"media:123:1730000000:20480"`），
 *                  跨源/跨实现不撞——这是 [BackupRecordStore] 台账的主键。
 * @param contentUri 上传源 `content://` URI（MediaStore 或 SAF）；不上传本地的实现可空。
 * @param absolutePath 真实文件绝对路径（少数能给真实路径的源用，如已授权目录）；一般靠 [contentUri]。
 * @param displayName 落到网盘的文件名（源侧原样，同名冲突交百度 rtype=1 自动改名）。
 * @param size 字节数，用于入队预填进度总量（0 时 STAGING 完成后由真实长度回填）。
 * @param dateTakenMillis 拍摄/创建时间（毫秒），决定 `dateGrouped` 时远端日期子目录；可空。
 * @param groupName 源侧的**分组名**（相册备份即本机相册名/桶名，如「相机」），决定
 *   [BackupConfig.GROUP_ALBUM] 时远端子目录；源无此概念时为 null（该模式下回退平铺）。
 * @param relativePath 源文件相对共享存储的目录（MediaStore 的 `RELATIVE_PATH`，如 `DCIM/Camera/`，
 *   已去掉首尾 `/`），决定 [BackupConfig.GROUP_MIRROR] 时远端目录——**这是百度网盘 App 相册备份的真实形态**
 *   （`/来自：<机型>/DCIM/Camera/xxx.jpg`，见 [BaiduAlbumDir]）。源无此概念时为 null（该模式下回退平铺）。
 */
data class BackupItem(
    val stableKey: String,
    val contentUri: String?,
    val absolutePath: String?,
    val displayName: String,
    val size: Long,
    val dateTakenMillis: Long?,
    val groupName: String? = null,
    val relativePath: String? = null,
)
