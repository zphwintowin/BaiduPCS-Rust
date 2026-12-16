# Android 客户端

编译目标：`compileSdk` 37、`targetSdk` 36，`minSdk` 26，`applicationId` `com.baidupcs.rust`。

## 包结构与职责

| 包 | 职责 | 代表文件 |
|---|---|---|
| `core/` | Rust 绑定。`CoreBridge` 是主核心唯一入口；回收站操作通过独立的轻量 UniFFI 库 `core-recycle-android`，避免耦合主核心其余模块 | `core/CoreBridge.kt`、`core/RecycleBinCoreBridge.kt` |
| `ui/` | 公共 UI 层：`PcsMiuixTheme`、统一 Miuix 提示入口、`UnifiedTabScaffold`、`PullRefreshComposeView`、Miuix 双 Tab 底栏与首页快捷操作、`BaseActivity`、通知/省电/格式化/系统查看器 | `ui/PcsMiuixTheme.kt`、`ui/UnifiedTabScaffold.kt`、`ui/HomeQuickActions.kt` |
| `data/` | 本地存储与平台封装：凭证、设置、各类记录、SAF 复制、WebDAV、加密密钥 | `data/SettingsStore.kt`、`data/JsonListStore.kt` |
| `work/` | 与业务无关的后台设施：周期任务模板 `PeriodicWork`、进程内定时器 `SessionTicker` | `work/SessionTicker.kt` |
| `files/` | 网盘文件管理（浏览、操作、传输、上传）；Tab 页面快照与后台目录刷新 | `files/FilesActivity.kt`、`files/NetdiskRefreshWork.kt` |
| `download/` `upload/` | 传输仓库 + 前台服务 + 列表页 | `upload/UploadRepository.kt` |
| `share/` `transfer/` | 分享订阅、分享转存、独立传输中心 | `share/ShareCheckWorker.kt`、`transfer/TransferCenterActivity.kt` |
| `backup/` | 相册自动备份（详见 [backup.md](backup.md)） | `backup/BackupEngine.kt` |
| `archive/` `clouddl/` | 归档打包、离线下载 | `archive/ArchiveManager.kt` |
| `login/` `account/` | 扫码/Cookie 登录、多账号管理 | `login/LoginActivity.kt` |
| `settings/` | 系统设置、加密设置、归档设置 | `settings/SettingsActivity.kt` |

## 页面清单

所有页面继承 `ui/BaseActivity`（统一边距、状态栏图标、返回分发、`pageScope`、`toast` 分级、小按钮）。
除启动页 `MainActivity`（`exported=true` + LAUNCHER）外，其余 Activity 都是 `exported=false`，只从 App 内跳转。

**首帧别做的事（实测教训）**：`EncryptedSharedPreferences.create()` 冷启动首次约 **85ms**（Keystore 解主密钥 + 逐条解密），
所以加密偏好统一走 `data/SecurePrefs` 的进程内缓存、并在 `PcsApp` 里用后台线程预热；页面 `onCreate` 里也不要
同步做「读盘恢复记录 / 扫缓存目录」（`hydrate`、`PreviewCache.evict` 一律丢 IO 协程）。
改前 FilesActivity 首帧主线程被占了约 210ms（凭证 84ms + 上传记录 hydrate 103ms），改后约 40ms。

| 页面 | 用途 | 入口 |
|---|---|---|
| `MainActivity` | 「我的」页：账号与容量状态、按用途分组的入口（账号 / 网盘与传输 / 分享 / 备份 / 系统）；顶部不显示「我的」标题、BDUSS 和目录浏览提示；云端存档恢复提示也使用 Miuix Compose | 底栏用户图标 |
| `account/AccountActivity` | 多账号管理；已迁移到公共 Miuix 主题、卡片、按钮与对话框 | 「我的」→「账号管理」 |
| `files/FilesActivity` | 网盘浏览、面包屑、排序、搜索、缩略图、预览、单文件与文件夹下载、上传、重命名/删除/移动/复制/分享。文件行、面包屑、状态、加载更多页脚、操作按钮及常用选择/确认/输入弹窗已用 Miuix Compose；文件列表和网盘目录选择器均使用 LazyColumn。`FilesSupport`、`DownloadPlanner`、`PreviewCache`、`ThumbnailCache` 是拆出的业务辅助层 | 默认首页文件 Tab |
| `files/RecycleBinActivity` | 文件列表卡片与图片/视频缩略图；左滑恢复、长按进入多选、批量恢复/永久删除与清空回收站 | 「我的」→「回收站」 |
| `files/StreamVideoActivity` | Miuix 标题、播放状态、播放按钮及失败确认；视频 SurfaceView 和 SeekBar 仍使用 Android 播放控件。在线播放使用 Media3 ExoPlayer 和百度 HLS 转码流 | 网盘文件页点视频（未加密） |
| `download/DownloadListActivity` | Miuix 惰性列表与卡片；取消任务、整组删除和删除记录确认均使用 Miuix 弹窗，并支持勾选是否删除本地成品 | 传输中心「下载」页管理入口、下载通知 |
| `upload/UploadListActivity` | Miuix 惰性列表与卡片，任务操作及取消上传二次确认均使用 Miuix | 传输中心「上传」页管理入口 |
| `clouddl/CloudDlActivity` | Miuix 输入框、卡片、操作按钮与统一确认弹窗，保留离线下载轮询 | 传输中心「云添加」管理入口 |
| `share/ShareManageActivity` | 固定表头提示“长按分享项复制链接”（16sp，左对齐、两字缩进，无分割线）；按回收站样式排列缩略图、标题/次级路径、右侧有效期；次级路径显示为蓝色下划线链接，并完整呈现“我的网盘/”或“我的网盘/我的资源”链路；媒体项显示图片/视频缩略图；通过分享记录 fs_id 查询当前路径并在目录列表内定位，缓存未命中时保留当前列表直到新目录首屏就绪；目标不在缓存页时继续翻页；返回回到分享管理；长按复制完整分享口令，左滑以文字按钮取消分享；「我的」页渲染后后台预取第一页，滚动到底自动续页 | 「我的」→「分享管理」 |
| `settings/EncryptionActivity` | Miuix 卡片、按钮与统一确认弹窗，保留密钥及映射导入导出 | 「我的」→「加密」 |
| `settings/ArchiveActivity` | Miuix 卡片、目标选择、操作按钮、确认弹窗和 WebDAV/网盘配置输入弹窗；密码字段保持遮罩 | 「我的」→「备份与恢复」 |
| `login/LoginActivity` | Miuix 登录方式切换、扫码状态与退出确认；网页登录继续由 Android WebView 承载，保留 Cookie 轮询和扫码登录流程 | 首次启动 / 添加账号 |
| `share/ShareSubscriptionActivity` | Miuix 订阅列表与检查间隔下拉选择、订阅编辑与删除确认；保留后台检查和电池优化授权 | 「我的」→「分享订阅」 |
| `backup/BackupActivity` | Miuix 开关、备份选项、状态卡片、省电授权入口、相册选择弹窗和相册权限说明；保留配置与备份编排 | 「我的」→「自动备份设置」 |
| `share/ShareSyncActivity` | Miuix 双树列表、三态勾选、目标输入、确认与可取消进度弹窗；保留同步索引和操作编排 | 订阅行「同步…」 |
| `transfer/ShareTransferController` | 分享链接表单、列表分页、目标目录选择及转存 | 首页快捷菜单「转存」浮层 |
| `transfer/TransferCenterActivity` | 独立四页签（下载/上传/转存/云添加）；下载与上传先显示本 App 台账，转存走百度 `/share/transferlist` 游标分页，云添加复用现有云端任务查询。原下载/上传管理页保留，后续再评估合并 | 首页“+”菜单「传输中心」 |
| `settings/SettingsActivity` | Miuix Compose 系统设置表单、缓存分类清理与授权确认弹窗；SAF 目录选择和系统授权仍调用 Android 系统界面，清理实现在 `settings/CacheCleaner.kt` | 「我的」→「系统设置」 |

## 传输任务与管理

### 独立传输中心

- 入口先作为独立页面上线，四个 Tab 为下载、上传、转存、云添加；现有下载/上传管理页和发起流程保持原样。
- 百度官方 App 的下载与上传标签读其自身注册的 `ContentProvider` 任务表，不是可供其他 App 调用的云端列表 API。因此新中心的下载/上传 Tab 先读本 App 的 `DownloadRepository` / `UploadRepository`；它不会读取百度官方 App 的私有任务记录。
- 转存标签调用官方 App 静态实现确认的 `POST /share/transferlist`，按 `cursor_id`、`limit`、`offset` 请求，以 `cursorId`、`hasMore`、`offset` 续页。列表 API 由 `transfer/TransferSaveApi.kt` 读取已保存的登录 Cookie；列表项保留原始 JSON，并从常见文件名、目标路径和时间字段提取展示内容。
- 云添加标签复用已有 `CoreBridge.cloudDlListCore`；「管理 / 添加」仍进入原有 `CloudDlActivity`。待独立页行为稳定后，再评估把原管理页迁入或删除重复入口。
- 四个页签通过 `ui/UnifiedTabScaffold` 共用页签导航和淡入淡出；Activity 使用 `ui/PullRefreshComposeView` 承载 Compose 页面与 AndroidX `SwipeRefreshLayout` 下拉刷新。页面切换统一使用 `ui/PageFadeTransition` 的 200ms 时长，目录内容替换与页签切换共用同一时间规格。

## 网盘首页、分类与交互

### Miuix 页面迁移

- `ui/PcsMiuixTheme` 是统一 Compose 主题入口；新页面和已迁移页面不得直接各自选择 Miuix theme。Android 播放 SurfaceView、SeekBar、SAF 与系统授权页继续使用对应平台接口。
- `Theme.BaiduPCS` 是旧 View 迁移期间的兼容层：Android 原生按钮、输入框、系统对话框用 `miuix_colors.xml` 中与 Miuix light scheme 对齐的色板和圆角样式，避免未迁移页继续沿用系统默认蓝色/默认按钮外观。迁移完成后可删除兼容层。
- 网盘主浏览与网盘目录选择器的操作弹窗、目录列表已迁移到 Miuix Compose。视频播放器保留 Android SurfaceView / SeekBar 作为系统播放控件；页面壳层使用 Miuix Compose。

### 列表缩略图与缓存

- 百度 `/api/list` 与 `xpan/multimedia?method=categorylist` 的文件项可带 `thumbs.url1/url2/url3`。Rust `FileItem` 取 `url1`（小图，缺失时回退 url2/url3），经 Android `FileEntry.thumbnailUrl` 传到 Kotlin；列表行只有扩展名命中 `PreviewSupport` 的图片/视频白名单且有缩略图 URL、并成功解码时才替换默认文字图标为缩略图，其他文件及目录始终显示默认图标。列表缩略图尺寸为 36dp。
- `files/MediaThumbnail` 是文件行共用的 Compose 预览组件，集中处理 URL 图片加载、IO 切换、图片裁切及占位图；网盘文件列表、分享管理和回收站都调用它，页面各自只判断缩略图 URL 是否适用于该条目并提供默认图标。这样列表保持同样的 36dp 预览尺寸和加载/回退表现。
- 分享管理先通过分享记录的 `fs_id` 批量调用 `filemetas` 并请求 `thumb=1`，将缩略图 URL 随 `ShareSummary` 传给行组件。**真机抓取（2026-12-10）发现该 `filemetas` 请求返回 `errno=9019: need verify`。**已添加回退：元信息请求失败、没有返回目标文件，或目标文件没有缩略图 URL 时，使用分享记录的 `typicalPath` 调用按路径元信息查询；该查询实际复用正常的 `xpan/file?method=list&web=1` 父目录列表，并按完整路径精确匹配 `fs_id`，回填路径和 `thumbs.url1/url2/url3`。真机验证中两个父目录请求均成功，55 个列表项中 4 个带非空缩略图 URL，两个分享记录的 `fs_id` 均匹配到带缩略图 URL 的条目。回收站优先读回收站响应内的 `thumbs`，仅对 `category` 为视频/图片且缺少缩略图的文件按 `fs_id` 分批查询媒体元信息；接口查不到可用 URL 时保留默认图标。其他类别及目录不会触发补充元信息请求。
- `files/ThumbnailCache` 以缩略图 URL 的 SHA-256 命名文件，避免把签名 URL 原文写入文件名；百度 URL 含过期签名，每次列表刷新取得新 URL。`MediaThumbnail` 通过 `CoreBridge.fetchUrlBytesCore` 在 IO 协程读取缓存/网络数据并解码，行复用或 URL 变化会取消旧加载并重置预览状态。
- 设置的 `cacheThumbnails` 默认 `true`。开启时命中并写入 `cacheDir/thumbnails/`；关闭时仍获取显示图片，但不读写持久缓存，每次列表重新加载都会重新请求。设置页「清理缓存」增加独立的「图片和视频缩略图」类别，可统计并手动删除。

### 网盘 Tab 切换与目录刷新

- 首页顶部提供一行可横向滚动的分类按钮。排序、新建目录、上传、转存和离线下载从“+”快捷菜单发起，传输记录从同一菜单进入传输中心管理。「我的」页不再提供下载列表和传输中心入口。正常目录列表不显示文件夹或文件数量；加载、操作失败等状态仍在需要时显示。

- 首页与「我的」仍是两个 Activity；路由可能销毁文件页 Activity 后再创建。`FilesPageMemoryCache` 按账号、目录、排序和分类保存**所有已访问目录的进程内快照**，包含已加载分页与滚动位置；最近最少使用（LRU）淘汰，最多 80 个快照条目（不同排序/分类视为不同条目）、合计 20,000 个文件项。单个快照超过 20,000 项时不缓存。缓存不落盘、不保留版本，应用进程退出后自然清空。
- 快照有效期为 24 小时。再次进入有效缓存目录时立即恢复列表和滚动位置，不重复请求；过期条目在访问时淘汰并从云端重取。冷启动会请求上次打开的当前目录；不会递归扫描整个网盘做预缓存。每个目录至少需要一次目录清单请求，每页最多 200 项，递归预热还会随目录数量和分页数累加请求与流量，因此只缓存用户实际访问过的目录。
- 显式下拉刷新会清空所有目录快照后重取当前目录。新建目录成功、删除、移动/复制等文件页写操作，以及上传成功、分享转存成功、后台分享同步写入会清空快照；转存浮层关闭时若发现缓存已失效，会刷新当前文件页。账号变化因缓存键包含账号标识而不会命中其他账号数据。若目录请求与失效事件并发，较早开始的请求不会把失效后的快照重新写回。滚动位置按账号、目录、排序和分类的完整键保存，搜索结果不会覆盖目录滚动位置。
- 本进程无法即时感知其他设备上的网盘变更；可下拉刷新，或等待目录快照过期后重取。云添加任务由云端异步完成，提交任务本身不能确定文件何时落盘，也不能保证立即刷新后的目录已包含成品。
- 刷新期间保留当前行并显示下拉转圈，第一页成功后整体替换；失败时保留旧列表并显示原因。进入未缓存子目录时保留当前页面，待目标目录第一页返回后再同时切换面包屑与列表；若目标目录命中缓存则立即恢复快照。
- `MainActivity` 在启动预热期间即后台校验账号，并将结果写入保留的「我的」页；页面切到后台时不中断校验。账号摘要按账号在进程内复用 2 小时，校验失败结果只复用 30 秒。未返回前只显示本地已登录状态，不显示校验中的临时文案。
- `PcsApp` 通过 Activity 生命周期判断整个应用是否退到后台：前台时取消 `netdisk_background_refresh`；整个应用停止后排入唯一 WorkManager 单次任务，延迟 2 小时并要求联网。再次进入前台会取消旧任务；以后再次退后台重新计时。Worker 更新上次浏览目录的「全部」及各分类第一页快照，不清除其他目录快照；若旧 Activity 仍存活，回前台可应用对应的较新快照。刷新失败记日志，不循环重试，下一次后台周期再尝试。进程重启会丢弃内存快照；若重新打开 App，会取消旧延迟任务，之后重新退后台时从头计时。
- WorkManager 的延迟受 Android 联网与省电调度影响，达到 2 小时后任务才具备运行资格，实际执行可能更晚。下拉刷新、写操作、上传成功、账号变化等即时触发不受这个 2 小时周期限制。

### 底部导航与 Miuix

- 底栏由 `ui/BottomNavigation` 提供网盘文件和「我的」两个纯图标 Tab，使用 Miuix 图标和 Compose 自定义悬浮容器，点击区域为 48dp；首次启动时在不可见窗口依次组合「我的」、回收站和分享管理页面并预取回收站/分享管理第一页，再显示网盘页；底栏与「我的」页两个入口通过 `REORDER_TO_FRONT` 切换并保留已创建的 Activity 和 Compose 页面，避免首次打开时临时创建整页。
- 网盘首页首次无缓存时显示全屏启动遮罩，等待目录第一页成功或失败后淡出；最多显示 10 秒，超时后放行页面，避免网络异常时一直遮挡。登录凭证缺失或命中目录缓存时不显示遮罩。
- 系统返回按页面层级处理：网盘首页在非根目录逐级返回父目录，根目录退出整个应用任务；「我的」页返回时回到原网盘页。底栏切换通过重排已保留页面完成，网盘页恢复前台时恢复收起态搜索栏。
- 网盘页底部使用居中的悬浮圆角胶囊，包含首页、搜索、我的；页面内容预留 64dp，底栏不再铺满整行。悬浮条在首页和「我的」页保持相同宽度，不随搜索栏显隐收窄；搜索收起时约占屏幕宽度 30%，文字居中显示“搜索”；展开时约占 85%。切换“我的”时只有搜索胶囊缩小淡出，「我的」页不显示搜索。切回首页时，只恢复收起态胶囊，不自动展开输入框或弹出键盘。展开的搜索框单独按 Compose `WindowInsets.ime` 的实时 inset 移到键盘上方，底部悬浮条保持不动；输入法收起后搜索框回到悬浮条。输入框设置 Search IME action 和无障碍描述。
- `FilesActivity` 通过 `ui/HomeQuickActions` 在首页叠加圆形“+”悬浮入口；锚定在屏幕右侧约 5%、底部约 20% 的位置。展开菜单从加号向上排列为「传输中心 / 扫一扫 / 离线下载 / 转存 / 上传 / 新建目录 / 排序」，调用既有业务入口；点选后收起，空闲 20 秒后自动收起。菜单只在网盘首页 Activity 创建，其他 Activity 不创建该入口。覆盖层只给加号和各菜单按钮设置点击处理，透明空白区域不拦截底下列表、底栏等页面操作。
- 「扫一扫」由 `files/QrScanActivity.kt` 使用 CameraX 和本地 ZXing 识别，进入时申请相机权限，不依赖 Google Play 服务。识别百度网盘分享链接后填入分享转存浮层；HTTP/HTTPS、磁力及 ed2k 链接填入离线下载浮层，由用户确认后继续。百度扫码登录确认端暂未接入，扫描百度 Passport 登录码会提示暂不支持；现有由其他设备扫描本 App 登录码的流程不变。扫码识别及权限交互尚待真机验证。
- 排序作为快捷菜单的下级浮层，从一级菜单左侧向下展开，按一级菜单实际宽度留出间距，避免按钮相互遮挡；提供名称、大小、时间各自的升序与降序，并标记当前排序。选择后关闭下级并应用排序；系统返回或点“+”先关闭下级，再次操作关闭主菜单。空闲超时先收起下级，再收起主菜单；展开或操作排序选项会重置计时。
- 首页当前文件列表滚过至少 5 项后，在右上方约 20% 高度显示一体式返回顶部控件；点击箭头平滑滚回当前列表开头，点击“×”隐藏按钮。隐藏后继续向下滚过 5 项会重新显示，回到顶部也会重置隐藏状态；其他页面不显示。
- 快捷菜单中的「离线下载」和「转存」使用与新建目录相同的 Miuix `WindowDialog`，高度随内容变化并限制列表区域；由首页直接承载，并复用云添加与分享转存的控制器。转存完成后关闭浮层并回到文件页；离线下载任务管理仍可从传输中心打开。
- 首页离线下载浮层只提供保存路径、链接输入和提交按钮，不加载或轮询任务列表；提交成功后关闭浮层，失败时保留输入并显示原因。任务列表的刷新、清空记录等管理操作仍在独立的 `clouddl/CloudDlActivity` 中。新建目录、转存和离线下载弹窗不为无内容的摘要预留空间，并采用较紧凑的内边距。
- 新建目录、转存和离线下载弹窗底部外边距为 72dp，使浮层在手机上适当上移；各自的「确定」「预览分享」「开始离线下载」按钮居中。新建目录不显示取消按钮，转存浮层不显示清空按钮和初始说明；转存进行中及失败等状态仍会显示。弹窗可通过系统返回或点击外部关闭。
- 输入法弹出时，三个浮层使用窗口的 IME inset 调整位置，底部保留约 12dp 间距；输入法收起时恢复原位置。转存浮层额外跟踪分享链接和提取码的焦点：输入框之间切换时保持已上移的位置，两个输入框都失焦后跟随键盘下降；导航栏 inset 由浮层单独避让。键盘显示时，浮层窗口优先处理系统返回，清除焦点并请求隐藏键盘；键盘收起后返回可关闭浮层。实际手势和动画行为依赖设备及输入法，应在真机回归确认。
- 首页搜索胶囊仅在搜索自身展开时跟随 IME 上移；其他浮层的输入框唤起输入法时，收起的搜索胶囊保持在底栏。
- Tab 转场使用 200ms 纯淡入淡出，不做横移。搜索框宽、高、透明度和页面转场使用相同的 200ms 时长；离开网盘页时先提交搜索框收缩帧再启动页面淡出，回到网盘页时搜索框从零宽度随页面淡入。
- Miuix 控件通过 Compose 插件与 `ComposeView` 接入；文件列表和网盘目录选择器使用 `LazyColumn`、稳定的 `fsId` 键和 Compose 点击手势。
- `BaseActivity` 继承 `ComponentActivity` 并统一启用 edge-to-edge。每个 Activity 根视图由独立的 `SystemBarInsetsHost`（稳定的 `FrameLayout`）接收状态栏、刘海、导航栏与手势条 inset；不把监听器装在页面自己的 `ComposeView` 上，避免 Compose 安装窗口监听时覆盖避让逻辑。搜索栏继续单独读取 IME inset，系统栏余量由公共容器处理；页面根布局不再额外重复添加状态栏顶部 padding。

### 分类切换与缩略图行复用

- 分类栏依次显示「全部、视频、音频、图片、文档、应用、其他、种子」，使用单行横向滚动；「全部」列当前目录，其余分类递归查询当前目录及子目录。点击按钮可切换分类，列表区域使用 `HorizontalPager` 左右跟手平移，回滑可取消切换，松手后由分页吸附到目标页；位置吸附阈值设为页面宽度的 10%，快速滑动还受分页组件的速度判定影响。搜索和多选状态下禁用列表区域的横向翻页。
- 切换过程中的相邻页优先显示该分类已缓存的快照，未命中时显示加载提示；分页停稳后恢复快照或发起分类查询。目录切换保留当前分类，进入全盘搜索时重置为「全部」。
- 分页器预先组合当前页左右各一个相邻分类；后台快照完成后通过缓存版本通知页面更新。相邻分类使用惰性列表，只提前组合首屏附近的行及其缩略图，不一次性渲染整页；其他分类进入相邻范围后再准备。
- 目录第一页加载成功或恢复缓存后，`CategoryPreloader` 在后台串行预加载当前目录尚未缓存的各分类第一页；下拉刷新或目录内容变更使缓存失效后重新预加载。后台两小时任务重新获取各分类第一页，不预取后续页。预加载按账号、目录及排序保存快照，较早请求和失效前批次不能覆盖更新后的结果；单项失败记日志，实际进入该分类时仍可正常请求。
- 文件页的 `DirectionalSwipeRefreshLayout` 在手势超过系统触摸阈值后比较横向和纵向位移：横向优先的手势不由下拉刷新拦截，纵向手势继续交给列表滚动和下拉刷新。手势冲突与系统边缘返回的配合仍需结合设备和实际滑动角度回归。
- 列表行使用 Miuix 卡片，emoji 图标和缩略图由 Compose 按行状态切换。缩略图请求带文件 ID 与 URL 作为绑定键；行复用于其他条目后，过期请求不会覆盖新行状态。
- 文件列表、分类列表、搜索列表共用页面状态；请求经 `FilesActivity.pageRequestMutex` 串行执行，等待锁后再次校验 `requestSeq`，过期的模式请求不再发给百度接口。目录/分类/搜索切换会取消旧 Job，旧结果仍由序号检查丢弃。
- 历史排障记录（2206123SC / Android 17，2026-11-02）：旧版 `FileAdapter.getView` 曾因缩略图复用时把 `ImageView` 强转成 `TextView` 而触发 `ClassCastException`。当前文件行已迁为 Compose。
- 普通目录请求失败时，Rust 核心日志记录 HTTP 状态、`errno`、`errmsg`，错误也带 HTTP 状态供页面显示。**不写入响应体**，因为成功列表响应含私人文件名与路径。
- 验证：`:app:installDebug --offline` 构建成功并覆盖安装到 2206123SC（保留 app 数据）；真机视频→全部后仍停留文件页，显示根目录 23 个文件夹，未见新增崩溃。

### 回收站列表交互

- 普通模式左滑条目露出恢复操作，松手后平滑吸附；文件名超长单行截断。长按进入多选，右侧显示小型选择框、底部一体式浮栏提供带文字说明的永久删除/恢复/全选图标。多选时禁止条目左滑和下拉刷新，返回退出多选；从右侧较大的选择区域向下拖动可连续选择当前可见条目，列表左侧保留滚动手势。普通模式的下拉刷新仅在列表滚回顶部时触发，刷新时保留旧列表并显示转圈，成功后替换第一页，失败时保留旧列表；若已有加载任务而重复触发刷新，则立即关闭下拉控件先行显示的转圈。顶部不显示全部清除按钮。
- 回收站第一页按账号保存在进程内 3 分钟，页面重建时先恢复快照，避免列表反复显示加载文案；冷启动预热完成后复用该页，主动下拉仍会重新核对云端。
- 条目只有在横向位移达到系统触摸阈值的两倍且明显大于纵向位移时才接管左滑，纵向滚动优先；横向手势直接消费事件，不切换整张列表的滚动开关。多选区域使用固定触控高度，避免 intrinsic 测量；进入多选不会撑大行间距。多选浮栏的宽高、底部位置和图标尺寸与首页底栏一致，保留操作文字。
- 回收站列表将 `server_mtime` 和 `leftTime` 分别作为删除时间、剩余天数传到 Android；字段缺失时显示未知。图片/视频从回收站条目或按 `fs_id` 查询的媒体元信息取得缩略图 URL，并交给公共 `MediaThumbnail`；失效或缺失 URL 时使用文件类型图标。用户提供的 29 条响应样本中，两字段与约 120 天保留期相符；字段语义及单位仍需更多样本和真机核对。缩略图在已连接设备上尚未真机验收。

## 预览（哪些能看、怎么看）

点一个文件时先过两道门（`FilesActivity.openInSystemViewer`）：

1. **加密文件一律不预览**：远端是 AES-GCM 密文（`.bin`），不整份下载 + 校验 tag 就解不开，
   「边下边播」无从谈起；缓存后解密再把明文留在缓存里也不合适。所以直接一句 toast：
   「「a.mp4」是加密文件，不支持在线预览。请长按 →「下载到本机」，下载完成后会自动解密还原成原文件。」
   （下载收尾的自动解密见 `download/DownloadService` 的「加密还原」段）。
2. `ui/PreviewSupport` 的**扩展名白名单**（图片 / 视频 / 音频 / 文本 / PDF / Office），
   白名单外（`.zip`、`.apk`、`.bin`、`.iso`、无扩展名…）**不下载、不启动查看器**，只用一句 toast 说清：
   「「xxx.zip」不支持预览：「.zip」不是能直接阅读的格式。要看内容请长按 →「下载到本机」。」
   判定只看扩展名、不看内容、不发请求。

过了这两道门后分三条路：

1. **视频**（`PreviewSupport.canStream` 恒真）→ **不查缓存、也不写缓存**：
   走 `StreamVideoActivity` **在线播放**（见下节「在线播放」），每次预览都重新取播放列表；
2. **其余类型且缓存命中** → `PreviewCache.lookup()` 只读查一次（不淘汰、不清残料）→ 直接 `SystemViewer` 打开；
3. **其余类型未命中** → `PreviewCache.prepare` + 下载任务缓存整份，完成后 `SystemViewer` 打开。

播放失败（转码未就绪、封装/编码不支持、签名过期）会弹一次说明并给出「下载到本机」的出路，不静默黑屏。

### 在线播放

- `files/StreamVideoActivity` 通过 `CoreBridge.getStreamingPlaylistCore` 获取百度 HLS 播放列表，交给 Media3 `ExoPlayer` 和 `HlsMediaSource` 播放；每次打开重新获取列表，分片不由应用写入磁盘。
- 竖屏使用内嵌播放器；横屏提供播放控制、进度、锁定、播放列表、画面适应和倍速等操作。播放列表取当前目录的视频；支持双击播放/暂停和长按倍速。
- 进度按路径由 `PlaybackPositionStore` 保存，播放中定期保存；播完或续播位置靠近结尾时清除。网络类错误可重新获取列表并从当前位置重试，达到限制后显示失败原因。
- 旧的 `MediaPlayer` 分片读取方案已移除；下方原文件直链限制仅作历史排障参考。

### 原文件直链的两个硬约束（历史记录，仅供排查下载问题）

- **`Range` 的结束位置不能超过 4MB**（`403 error_code=31326 hitcode:104`，与 Cookie/UA/Referer/IP/带宽都无关）。
- **必须按块缓存，不能"读哪连哪"**：`MediaPlayer` 解 moov 在尾部的 mp4 时会在文件尾与 mdat 间反复横跳、
  每次只读 2KB，每读一次重连要付 ~280ms TCP+TLS。

### 预览缓存策略

`files/PreviewCache`，上限 `MAX_BYTES = 300MB`、最长保留 `MAX_AGE_MS = 7 天`。

- **惰性淘汰**：没有后台清理任务、没有监控，只在两个时机扫一遍——①准备打开新文件（`prepare`）时；
  ②从查看器返回文件页（`FilesActivity.onResume → PreviewCache.evict`）时。
- **LRU 依据是缓存文件自己的 mtime**（命中时 `markUsed` 刷新），**不维护内存哈希表**：条目只有几十个，
  每次重新读目录元数据比维护一张要同步、要加锁、进程重启就失效的表便宜，也不会出现表与磁盘不一致。
- 一次扫描里按序处理：**视频条目一律删** → 过期条目/只有半成品的空壳 → 仍超 300MB 就按 mtime 从旧到新删到回落为止。
  正在准备的目录用 `keepDir` 保护，不会被自己删掉。
- 用户在「系统设置 → 缓存与临时文件」里可以手动清（`settings/CacheCleaner` 的「预览缓存」档）。

## 平台能力与运维

### 后台触发模型（三条，外加手动）

1. **相册变更观察**：`backup/MediaStoreSource.observe()` 注册 `ContentObserver`（图/视频两张表，
   `notifyForDescendants=true`，按 `uri.pathSegments[1]` 粗过滤掉无关表的变更）。这是 **MediaProvider →
   本进程的本地 Binder 回调**，不走网络、与 GMS 无关；**进程被杀即失效**——它只在 App 存活期有用。
2. **会话定时器**：`work/SessionTicker` + `backup/BackupSessionTimer` / `share/ShareSessionTimer`，
   仅当配置的间隔档为「关闭」时启动，每 15 分钟一拍，同样随进程死亡而停。
3. **WorkManager 周期任务**：`backup/BackupScheduler`、`share/ShareSubscriptionScheduler`，
   唯一周期任务 + `UPDATE` 策略（改间隔不会堆积重复任务）。系统下界 15 分钟，Doze 下可能被推迟到数小时。
4. **手动**：页面上的「立即备份」「立即检查」直接跑引擎；**冷启动补跑**在 `MainActivity` 里按
   `BackupEngine.shouldRunOnBoot()` 判定（有启用配置 + 有权限 + 距上次运行 ≥15 分钟），避免每次亮屏都拉网盘目录。

> 这三条不是冗余：观察器负责"及时"，定时器负责"存活期兜底"，WorkManager 负责"进程死了也还能跑"。
> 国内没有 FCM，任何"服务器推醒死进程"的方案都不成立；要更强的保活只能上前台服务（见 [roadmap.md](roadmap.md)）。

### 权限模型

原则：**用户发起动作时才申请**，不在启动时弹一串系统框。

| 权限 | 申请时机 | 组件 |
|---|---|---|
| `CAMERA` | 点击首页“+”中的「扫一扫」时 | `files/QrScanActivity.kt` 的运行时权限请求 |
| `READ_MEDIA_IMAGES/VIDEO`（33+）或 `READ_EXTERNAL_STORAGE` | 进备份页时的引导弹窗（唯一引导）、点「选择相册」「立即备份」 | `MediaStoreSource.permissions()` |
| `POST_NOTIFICATIONS`（33+） | 保存配置（启用时）、立即备份、下载/上传发起时 | `ui/BackgroundPower.ensureNotificationPermission`（统一 requestCode 9101） |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | 用户在备份或分享订阅页点 Miuix「去授权」 | `ui/BackgroundPower.requestIgnoreBatteryOptimizations` |

约定：
- requestCode **9xxx 段留给共享组件**，1xxx–2xxx 留给页面私有（如备份页的 `REQ_MEDIA = 2301`）。
- 系统授权弹窗**不返回 result**（电池豁免、跳设置页），状态只能在 `onResume` 回读——两页都这么做了。
- 判断"能不能发通知"一律用 `BackgroundPower.canPost()`（权限 + 用户是否关了渠道），不要各自 `checkSelfPermission`：
  历史上两种写法并存，导致"备份能弹、分享不弹"。
- 不要连着发两个 `requestPermissions`：第二个会覆盖第一个的回调。需要串行时用一个 `pending` lambda 排队
  （`BackupActivity.onRequestPermissionsResult` 里就是这么处理的）。

### 通知渠道

集中在 `ui/AppNotifications.kt`，四个渠道：`baidupcs_upload`（上传进度）、`baidupcs_download`（下载进度）、
`baidupcs_share_update`（分享更新）、`baidupcs_backup`（备份结果）。渠道一旦建过，系统不允许改重要性/角标，
所以 `ensureChannel` 只在不存在时创建，不覆盖用户的设置。

### 真机调试（本仓库作者的本机套路）

> 这些命令都只在开发机上验证过，遇到路径/权限差异自行调整。

Windows 本机的定向 Android 构建/安装使用 [scripts/android-build.ps1](../scripts/android-build.ps1)，说明见 [build.md](build.md#windows-本机快速构建与安装)。它只执行 `:app:assembleDebug` 或 `:app:installDebug`，使用仓库 `.gradle-local` 缓存并带 `--offline`。

```powershell
$adb = 'D:\ruanjian\Android\Sdk\platform-tools\adb.exe'   # PATH 里可能没有 adb
& $adb devices -l
& $adb install -r android\app\build\outputs\apk\debug\app-debug.apk
```

读界面上有什么（比截图可靠；本机 `logcat -d` 恒为空，排障要看落盘日志，见 [logging.md](logging.md)）：

```powershell
& $adb shell input keyevent KEYCODE_WAKEUP
& $adb shell wm dismiss-keyguard
& $adb shell rm -f /sdcard/ui.xml            # 不清会读到上一次的层级
& $adb shell uiautomator dump /sdcard/ui.xml
$c = (& $adb shell cat /sdcard/ui.xml) -join "`n"
[regex]::Matches($c,'text="([^"]+)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"') |
    ForEach-Object { "{0} @ {1},{2}" -f $_.Groups[1].Value, $_.Groups[2].Value, $_.Groups[3].Value }
```

- 屏幕熄着时 `screencap` 是全黑、`uiautomator dump` 抓到的是通知栏层级——先唤醒。
- 点按钮用 `input tap X Y`，坐标取上一步的 bounds 中心。
- 读 App 私有文件：`& $adb shell "run-as com.baidupcs.rust cat files/backup_configs.json"`。
- 改 App 私有文件（避免中文/引号被 PowerShell 吃掉）：本地 base64 → `run-as ... sh -c 'echo <b64> | base64 -d > <path>'`，
  改完 `am force-stop` 让进程重新读配置。
- 想绕开 UI 直接触发页面：`am start -n com.baidupcs.rust/.backup.BackupActivity`。
- 读落盘日志：`& $adb shell "run-as com.baidupcs.rust cat files/logs/app.log"`（详见 [logging.md](logging.md)）。

### 已知环境坑

- **`logcat -d` 恒为空**（含 root）。所以「失败可见」必须做进 UI（状态行/通知，见 [backup.md](backup.md)），
  而「事后复盘」靠 `log/Logger` 落盘（见 [logging.md](logging.md)）。
- **PC 侧网络可能被代理挡住**（`web_fetch`/`curl` 报 `fetch failed` 或 `Failed to connect ... over proxy`），
  这不代表设备没网：设备侧 `curl https://pan.baidu.com/` 通常正常。
- 默认 Gradle Wrapper 会在用户 Gradle 目录创建发行版锁文件；Windows 本机优先用 `scripts/android-build.ps1`，它直接调用已解压的 Gradle 并把 Gradle 缓存留在仓库 `.gradle-local`（该目录已加入 `.gitignore`）。
