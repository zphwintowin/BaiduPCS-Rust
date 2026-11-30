# 路线图与已知缺口

## 已完成（Android 客户端）

- **网盘协议层**：登录（扫码/Cookie）、多账号、文件列表/搜索/分类、上传（含秒传、冲突处理）、下载（分片、断点续传、CDN 刷新）、转存、分享管理与订阅、创建分享。
- **传输**：前台服务承载上下行、进度通知、任务列表、失败重试、清理。
- **分享订阅**：间隔档、周期检查、更新通知、电池豁免入口。
- **分享同步**（客户端自建的 `share_sync` 替代）：落盘索引 `files/share_sync_index.json` + 双树勾选（索引 / 订阅现状）+ 暂存目录转存后定名 + 同名 `_1` 版本号或覆盖（走百度回收站）+ 可取消进度 + 索引纳入数据备份（见 [share-sync.md](share-sync.md)）。
- **数据备份口令**：设了口令后订阅/映射/索引用 AES-256-GCM（PBKDF2-HMAC-SHA256，120k 轮）；主密钥始终明文分件（保证密钥可复用），口令只存本机、不上传（见 [backup.md](backup.md)）。
- **相册自动备份**：与百度网盘官方 App 同目录同结构、远端同名去重、过滤截图、三层调度、失败可见、结果通知、冷启动补跑（见 [backup.md](backup.md)）。
- **客户端侧加密**：AES-256-GCM、文件名映射、密钥导入导出，与桌面版解密工具互通。
- **回收站**：「我的」页入口支持分页查看、单项与批量恢复、单项与批量永久删除及全部清除；恢复目标同名冲突由百度接口报错。
- **归档 / 离线下载**：打包解包、离线任务。
- **基建**：`BaseActivity` + `ui/Forms` + `ui/AppNotifications` + `BackgroundPower`、`PeriodicWork` + `SessionTicker`、`JsonListStore`。
- **日志与诊断**：`log/Logger` + `log/Redactor` + `log/CrashHandler` + `log/LogExport`；三个设置项（记录报错信息默认开 / 详细运行日志选开 / 导出日志），全链路写盘前脱敏（见 [logging.md](logging.md)）。
- **缓存与临时文件清理**：`settings/CacheCleaner` 六档多选（预览缓存、日志、上传暂存、断点续传数据、其他临时文件、下载的成品文件），默认勾选除成品外全部；有传输在进行时自动跳过续传数据与下载目录。
- **预览**：`ui/PreviewSupport` 扩展名白名单（白名单外点击直接说明"不支持预览"并指路「下载到本机」）；**加密文件一律不预览**（`.bin` 要整份下载+校验 tag 才能解，直接提示去下载，下载收尾会自动解密）；所有未加密视频一律 `files/StreamVideoActivity` **在线播放**——使用 Media3 ExoPlayer 播放百度 HLS 转码流，不落盘、不入缓存；其余类型仍走缓存整份 + 系统查看器；`files/PreviewCache` 上限 300MB、按文件 mtime 做**惰性 LRU** 淘汰（无内存索引，开文件与返回文件页时各扫一次）（见 [android.md](android.md)）。

## 已知缺口

| 缺口 | 影响 | 备注 |
|---|---|---|
| **`android/` 与 `core-android/` 未纳入 git** | 客户端代码没有版本历史，一次误删不可恢复 | 最高优先级：先 `git add` 建立基线 |
| 后端模块整体未移植：`share_sync`（14 个 rs）、`autobackup`（27 个 rs）、`persistence`（SQLite 任务持久化）、`cross_account`（跨账号复制/移动） | 客户端是"够用"的实现，行为与桌面版有差异 | `share_sync` 已用 `share/ShareSync*` 重做（索引 + 手动双树，不做自动保存）；其余仍缺，对应能力见 `docs/architecture.md` 的模块表 |
| 上传侧未直接移植后端的 `uploader/scan_manager`、`uploader/conflict*`、`uploader/scheduler` | Android 使用自己的文件选择、同名处理和任务仓库，行为不应直接等同于桌面端 | 秒传与分片调用核心（`uploadFileCore`） |
| 跨账号复制/移动 | Android 端没有 | 桌面版有（临时私密分享 + 转存 + 撤销） |
| 多账号切换 UI 简陋 | 只能在账号页切换激活账号 | 缺少"按任务指定账号" |
| `backup/BackupRegistry.kt` 仍是占位 | 只有相册一个备份源 | 文件夹/联系人备份只有注释 |
| **在线播放依赖转码流** | 转码未就绪、格式或账号条件不满足时可能无法取得可播地址 | 当前使用 Media3 播放百度 HLS；失败可重试或下载后观看 |
| `GROUP_MIRROR` 在 API < 29 退化 | 读不到 `RELATIVE_PATH`，回退平铺 | minSdk 26，未在低版本机验证 |
| 无首次引导流程 | 权限分散在各页面 | 相册权限已有引导弹窗，通知/电池豁免各自有按钮 |
| `files/FilesActivity.kt` 仍有 2602 行 | 浏览 / 预览 / 单条动作 / 传输 / 上传五块还在同一个类里 | 已抽出 `files/FilesSupport.kt`（96 行，纯函数）与 `files/DownloadPlanner.kt`（182 行，下载计划层）；后续建议按 上传 → 预览 → 动作 → 浏览 的顺序继续，每步一次构建 + 真机点对应入口 |

## 后台保活的边界（重要）

国内环境没有 GMS/FCM，**不存在"进程被杀后由服务器推醒"的通道**。当前方案是三条腿：

1. `ContentObserver`（进程存活期，最及时，进程死即失效）；
2. `SessionTicker` 15 分钟（进程存活期兜底）；
3. WorkManager 周期任务（进程死了也能跑，但系统下界 15 分钟，Doze 下可能推迟到数小时）。

再加上电池豁免（用户手动授权）能让 3 更可靠。想进一步保证及时性，只剩两条路，都有代价：

- **前台服务常驻**（`dataSync` 类型）：抗杀，但一直有通知栏图标，Android 14 起有类型与时长约束；
- **`AlarmManager.setExactAndAllowWhileIdle`**：需要 `SCHEDULE_EXACT_ALARM` / `USE_EXACT_ALARM`，
  Play 上架仅允许闹钟/日历类应用使用，属于"名不正言不顺"的权限。

两者当前都**不做**——为了多几分钟的及时性去要一个名不副实的权限/常驻通知，不划算。

## 可能的下一步（未排期）

1. 把 `android/` 纳入 git 并补 `.gitignore`（`build/`、`.gradle/`、`local.properties`、`*.so`? —— `.so` 要不要入库需决定）。
2. 相册备份支持"按文件夹备份"（后端有 `autobackup` 的目录监听语义可参考）。
3. `backup/BackupRegistry` 落地第二个源（如"下载目录自动上传网盘"）。
4. 桌面版与 Android 版的备份配置可导出/导入（两边目录约定已一致，理论上可共用一份）。
5. API 26–28 的 `mirror` 退化用 `DATA` 列反推相对路径来修。
6. 继续拆 `files/FilesActivity.kt`：先把「上传入口」整段（SAF 选文件 → 加密路由 → 网盘目录选择 → 同名冲突）搬到 `files/FileUpload.kt`，
   它最独立；预览与批量流和 `onActivityResult` / `observeDownloads` 耦合较深，放后面。
