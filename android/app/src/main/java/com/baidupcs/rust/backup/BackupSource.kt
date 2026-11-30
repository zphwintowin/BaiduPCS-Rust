package com.baidupcs.rust.backup

import android.content.Context

/**
 * 备份源抽象（开闭原则的核心缝）：把"备份什么、从哪儿扫"封装成一个可插拔实现。
 *
 * 引擎 [BackupEngine] 只通过本接口拿待备份项，绝不 `import` MediaStore 等具体源——加一种备份
 * （相册/文件夹/通讯录…）= 写一个 [BackupSource] 实现 + 在 [BackupSources] 注册一项，既有代码不动。
 *
 * v1 唯一实现：[MediaStoreSource]（`kind = "media"`）。
 */
interface BackupSource {
    /** 源类型标识，兼作 [BackupConfig.sourceKind] 路由键与 [BackupItem.stableKey] 的 kind 前缀（跨源隔离台账）。 */
    val kind: String

    /**
     * 本源运行所需的运行时危险权限（按当前系统版本给出，供 UI 申请）：
     * API 33+ 媒体源 = `READ_MEDIA_IMAGES/VIDEO`，低版本 = `READ_EXTERNAL_STORAGE`。
     */
    fun permissions(): List<String>

    /** 源是否已就绪（权限到位）；未就绪时引擎跳过本源、不报错（UI 侧提示去授权）。 */
    fun isReady(context: Context): Boolean

    /**
     * 按配置扫描出候选待备份项（不含云端去重判断）。默认实现可全量枚举；MediaStore 还由引擎调用
     * generation/时间游标接口做增量查询，并定点刷新待重试失败项。
     * 阻塞/IO 实现自行保证在 IO 线程被调用（[BackupEngine] 在后台运行备份编排）。
     */
    suspend fun scan(config: BackupConfig, context: Context): List<BackupItem>
}
