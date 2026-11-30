# Android 业务链路与代码导航

本文从用户操作进入代码，列出主要模块的调用方向；细节以各主题文档为准。代码路径相对于仓库根目录，Android Kotlin 根目录为 `android/app/src/main/java/com/baidupcs/rust/`。

## 启动、账号与页面

1. `MainActivity.kt` 是启动入口：普通启动进入 `files/FilesActivity.kt`，选择底栏「我的」后显示账号与设置入口。
2. `ui/BottomNavigation.kt` 组织首页、搜索和「我的」导航；`ui/BaseActivity.kt` 和 `ui/SystemBarInsetsHost.kt` 处理系统返回及系统栏避让。
3. `login/LoginActivity.kt` 与 `account/AccountActivity.kt` 负责登录和账号管理；`data/CredentialsStore.kt`、`data/SecurePrefs.kt` 保存凭证。业务经 `core/CoreBridge.kt` 调用 `core-android/` 的 Rust 绑定；回收站另走 `core/RecycleBinCoreBridge.kt` 与 `core-recycle-android/`。

页面结构、菜单、权限和输入法行为见 [Android 页面与平台](android.md)。不同入口的调度装配应以代码为准：`PcsApp.kt` 管应用生命周期与目录后台刷新；`MainActivity.kt` 的「我的」页装配分享订阅及备份调度，不能仅凭页面名称推断启动时机。

## 网盘浏览、搜索与预览

`files/FilesActivity.kt` → `core/CoreBridge.kt` → Rust 网盘接口。目录、分类、排序与搜索共享列表状态；`files/FilesPageMemoryCache.kt` 管进程内目录快照，`files/CategoryPreloader.kt` 预取分类第一页，`files/NetdiskRefreshWork.kt` 负责后台刷新。`ui/HomeQuickActions.kt` 提供首页操作入口。

点击文件时，`ui/PreviewSupport.kt` 判断类型；普通文件经 `files/PreviewCache.kt`、下载链路和 `ui/SystemViewer.kt` 打开，视频进入 `files/StreamVideoActivity.kt` 的 Media3/HLS 播放器。回收站入口位于「我的」页，经 `files/RecycleBinActivity.kt` 和独立回收站核心处理恢复及清理。具体缓存、手势和播放器行为见 [Android 页面与平台](android.md#网盘-tab-切换与目录刷新)。

## 传输与云端任务

- **上传**：首页快捷菜单 → 系统文件选择器和目标目录选择 → `upload/UploadRepository.kt` → `upload/UploadService.kt` → `core/CoreBridge.kt` / Rust 上传核心；记录由 `data/UploadRecordStore.kt` 保存。
- **下载**：网盘文件操作或转存后的可选下载 → `files/DownloadPlanner.kt` / `download/DownloadRepository.kt` → `download/DownloadService.kt` → Rust 下载核心；`data/DownloadRecordStore.kt` 保存记录，`data/SafCopy.kt` 处理相关本地目录访问。
- **传输中心**：首页“+” → `transfer/TransferCenterActivity.kt`，按下载、上传、转存、云添加展示记录；下载和上传的管理入口继续进入各自列表页。转存列表接口由 `transfer/TransferSaveApi.kt` 负责。
- **离线下载**：首页快捷浮层或传输中心管理页 → `clouddl/CloudDlActivity.kt` 内的 `CloudDlController` → `CoreBridge` 的云下载接口。浮层负责提交；任务列表和清理在管理页。
- **扫码下载**：首页“+” → `files/QrScanActivity.kt` 本地识别二维码 → 百度分享链接填入转存浮层，或下载链接填入离线下载浮层；均由用户确认后执行。扫码确认电脑端百度登录尚未接入。

上传、下载由应用任务仓库和前台服务管理；云添加任务由百度云端执行。不要将两种任务列表当作同一个数据源。

## 分享与同步

首页“+” → `transfer/ShareTransferController`（定义在 `transfer/ShareTransferActivity.kt`）→ 分享预览、目录浏览、目标选择 → `CoreBridge` 转存；成功后目录缓存失效。分享订阅和手动同步由 `share/` 负责，索引经 `data/ShareSyncIndexStore.kt` 保存，执行链路和覆盖策略见 [分享同步](share-sync.md)。

## 备份与恢复

- **相册备份**：「我的」→ `backup/BackupActivity.kt` / `BackupForm.kt` → `BackupEngine.kt` → `MediaStoreSource.kt`、映射及游标存储 → `UploadSink.kt` / 上传链路；周期任务、会话计时和媒体观察者分别由对应调度组件触发。扫描、删除、失败处理和风险见 [相册自动备份](backup.md)。
- **应用数据存档**：`settings/ArchiveActivity.kt` → `archive/ArchiveManager.kt`，使用 `archive/` 的后端、压缩和加密组件及 `data/` 的相关存储；这与相册媒体同步是两条不同的业务链路。存档口令与恢复见 [备份文档](backup.md#十数据备份存档与口令加密)。

## 平台支撑与排障

`data/` 承载设置、加密存储、映射及记录；`work/` 承载后台任务基础设施；`ui/` 承载主题、弹窗、导航、通知和权限引导；`log/` 负责日志、脱敏和导出。构建见 [构建](build.md)，故障排查见 [日志与诊断](logging.md)，当前限制和待办见 [路线图](roadmap.md)，历史移植过程见 [移植实录](porting-log.md)。
