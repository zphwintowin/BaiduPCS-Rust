package com.baidupcs.rust.backup

/**
 * 备份源/方向的**注册表**——开闭原则里"扩展只需在此加一行、不动引擎"的落点。
 *
 * 引擎 [BackupEngine] 通过 [BackupSources.of] / [BackupSinks.of] 按字符串键取实现，不认识任何具体类。
 * 加一种源 = 写一个 [BackupSource] 实现 + 在 [BackupSources] 的 map 里注册；加方向同理，其余零改动。
 */

/** 未注册的 kind/direction 统一抛此异常，由 [BackupEngine] 捕获后跳过该配置、不影响其余。 */
class BackupRouteException(message: String) : IllegalArgumentException(message)

object BackupSources {
    private val registry: Map<String, BackupSource> = mapOf(
        MediaStoreSource.kind to MediaStoreSource,
        // 将来：FolderSource.kind to FolderSource, ContactsSource.kind to ContactsSource ...
    )

    fun of(kind: String): BackupSource =
        registry[kind] ?: throw BackupRouteException("未注册的备份源类型: $kind")

    fun isRegistered(kind: String): Boolean = registry.containsKey(kind)
}

object BackupSinks {
    private val registry: Map<String, BackupSink> = mapOf(
        UploadSink.direction to UploadSink,
        // 将来：DownloadSink.direction to DownloadSink ...
    )

    fun of(direction: String): BackupSink =
        registry[direction] ?: throw BackupRouteException("未注册的备份方向: $direction")
}
