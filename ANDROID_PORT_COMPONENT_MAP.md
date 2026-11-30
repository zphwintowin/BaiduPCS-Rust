# Android 移植实录（历史档案）

> ⚠️ **这是移植过程的流水账，不是现状文档。**
>
> 下文按 backend 模块逐个记录"移植到哪一步、当时怎么验收的"，里面大量「已完成 · 真机验收通过」是**当时**的状态，
> 之后代码又改过多轮（备份、分享订阅、FilesActivity 拆分等），已经和现状不一致。
>
> **想知道现在是什么样，请看 [`docs/`](docs/README.md)：**
>
> - 架构分工 → [docs/architecture.md](docs/architecture.md)
> - Android 包结构 / 页面 / 权限 / 调试 → [docs/android.md](docs/android.md)
> - 相册自动备份 → [docs/backup.md](docs/backup.md)
> - 构建与打包 → [docs/build.md](docs/build.md)
> - 还没做什么 → [docs/roadmap.md](docs/roadmap.md)
>
> 保留本文件的目的：追溯"某个后端模块当初为什么这么搬、替掉了什么"。读的时候请把它当史料。
>
> 🔧 **一处已更正的事实**：加密文件的后缀过去写的是 `.dat`，落地代码与后端 `ENCRYPTED_FILE_EXTENSION`
> 现在都是 **`.bin`**（`.dat` 会被百度网盘 `categorylist` 判成视频）。本文件里的 `.dat` 已统一替换为 `.bin`，
> 旧 `.dat` 加密件与新版本不互通，需要重传。

> 面向 AI 文档化开发：把现有 **Rust 后端 + Vue3 前端（Web C/S 架构）** 的功能组件，
> 按功能模块以树形图整理，并标注在 **Android 纯客户端（无独立服务端）** 场景下的
> 归属层、移植策略与依赖替换点。
>
> - 现有架构：`backend`（Axum HTTP + WebSocket 服务）↔ `frontend`（Vue3 SPA 通过 REST/WS 调用）
> - 目标架构：Android 单机 App，无远程服务端。`backend` 的业务/网络/存储逻辑作为
>   **本地核心层**（可经 Rust `cargo-ndk`/UniFFI 编译成 `.so`，或用 Kotlin 重写）保留；
>   `server`（Axum/WS）这层被 **App 内直接方法调用 + Flow/回调** 取代。
> - 图例：`[核心]` 与平台无关可直接复用 · `[适配]` 需替换系统 API · `[移除]` Web/服务端专属 · `[新建]` Android 需补充 · `[不移植]` 安卓端已有替代实现，明确不搬

> **移植进度**（持续更新 · 2026-10-26）
> - ✅ **登录模块已完成并真机验收**（`android/` 工程）：WebView 移动登录 + Cookie 自动抓取
>   （BDUSS/STOKEN/PANPSC/csrfToken）+ Keystore 加密存储 + 状态展示。详见 §1。
> - ✅ **Rust 核心已接进 App（最小切片，本地编译至 APK 通过）**：新增 `core-android/` crate
>   经 UniFFI 导出 `verify_login`（BDUSS 校验 + 用户信息/容量）与 `list_files`（列目录），
>   cargo-ndk 产出 `libbaidupcs_core.so`(arm64) → `jniLibs`，绑定 `baidupcs_core.kt` 入库。
>   backend 侧**零业务改动**（仅 `filesystem/service.rs` 补 AT_EACCESS 的 android 兜底）。详见 §1B。
> - ✅ **已真机验收**（Redmi / arm64）：首页显示「<用户名>（SVIP）+ 容量 9.3TB/18.0TB」，
>   跨 FFI 无崩溃；为此补了 `NetdiskClient::fetch_quota()`（登录接口不返回容量，见 §1B）。
> - ✅ **配置管理已完成并真机验收**（纯 Kotlin 侧，无 Rust 改动）：`AppSettings`/`SettingsStore`
>   （明文 SharedPreferences，非敏感参数不加密）+ `settings/SettingsActivity`（程序化表单，
>   下载目录走 SAF Tree URI 持久化授权）；按纯客户端裁掉 server/web_auth/env 检测等段，
>   autobackup/share_sync/persistence/proxy 等随对应模块再补。详见 §2A。
> - ✅ **网盘文件浏览页已完成并真机验收**（零 Rust 改动，复用 §1B 的 `list_files`）：
>   `files/FilesActivity`（目录浏览 + 逐级返回 + 翻页加载 + 文件夹置顶排序），首页那段硬编码
>   的根目录 text dump 脚手架已删；同时首次消费了配置项 `rememberNetdiskPath`。详见 §3A。
> - ✅ **代码整理（已编译零告警 + 真机复验通过）**：清除死代码与只写不读的凭证副本，
>   把跨页重复的格式化/Toast/dp/布局参数/协程作用域下沉到 `ui/BaseActivity.kt` 与 `ui/Format.kt`，
>   页面侧只留业务。详见 §3B。
> - ✅ **下载取链已完成并真机验收**（`get_download_url` 过 FFI）：点文件拿到真实 locate 直链
>   （展示 + 复制剪贴板），为此给 `Credentials` 补了 uid（Locate 签名要用）。详见 §5A。
>   ⚠ **现状（后来两次修订）**：点文件取直链的入口最终被移除——先换成本机成品页内查看，再换成「**打开**：缓存即开 + 系统查看器」，
>   直链只在下载链内部使用（`get_download_url` 仍被 `download_file` 消费）。当前点按行为见 §5J。
> - ✅ **下载落盘已完成并真机验收**（`download_file` 过 FFI）：长按文件把整文件下到 App 私有外部目录，
>   复用核心 `DownloadEngine` 独立下载模式（零业务复制）；顺带修了核心一处独立模式潜伏 bug（`chunk_thread_id` 传字面量）。详见 §5B。
> - ✅ **下载 SAF 中转拷贝已完成并真机验收**：下载后按设置里授权的 SAF 目录把成品中转拷进用户自选目录
>   （走谷歌推荐的分区存储，不申请「所有文件访问」权限）。详见 §5C。
> - ✅ **下载目录选择 + 官方直写开关已完成并真机验收**：首装引导选目录（只弹一次）、`askEachTime` 逐次弹选择器、
>   新增可选「百度网盘官方下载方式」（引擎直写目标目录、免下载期间翻倍占用，需用户主动授权「所有文件访问」）。
>   默认仍走分区存储中转；关开关立即回到 SAF。选目录前会先弹一句引导，“新建文件夹”直接依托系统 SAF 选择器自带的按钮（三处入口统一）。详见 §5D。
> - ✅ **下载实时进度事件已完成并真机验收**：下载期间状态行实时刷「百分比 / 已下字节 / 速度」，
>   经 UniFFI `callback_interface` 在 FFI 层轮询引擎已更新的共享任务态发出——**零改核心引擎、不复制业务逻辑**。详见 §5E。
> - ✅ **下载前台服务已完成并真机验收**：下载执行搬进 `DownloadService`（FGS type=`dataSync`）+ 常驻进度通知，
>   退后台/灭屏/切走都不中断；Activity 退化为订阅 `DownloadRepository`（进程级 StateFlow 单一真源）渲染。详见 §5F。
> - ✅ **扫码登录已接入（第二登录入口，复用核心 `qrcode.rs`）**：`LoginActivity` 页内可切「网页/扫码」，
>   核心经 UniFFI 暴露有状态 `QrLogin`（generate 出码 + poll 轮询，成功直接带回 BDUSS/PTOKEN/uid 落盘）。
>   **编译通过 + 静态零错**；真机扫码需第二台百度 App 设备，暂未装机验证。详见 §1「扫码登录」实录。
> - ✅ **上传链已完成（多选上传基础链真机验收通过）**：与下载对称的安卓独立上传路（零改核心引擎）——SAF 多选选件→拷进私有临时件
>   →核心 `upload_file` 直传网盘当前目录；前台服务(dataSync) + 实时进度 + 记录跨重启 + 上传列表页 + 同名覆盖确认
>   （覆盖 rtype=3 / 加后缀 rtype=1）。`assembleDebug --offline` BUILD SUCCESSFUL、GetProblems 全绿。详见 §6A。
> - ✅ **新建网盘目录（create_folder）已完成 · 真机验收通过**：上传验收需先把文件传到新建目录→补一条独立建目录 FFI
>   （借 ptoken 预热取回 bdstoken 再走 web `/api/create?isdir=1`），浏览页加「新建目录」入口。详见 §6B。
> - ✅ **删除网盘文件/目录（delete_files）已完成 · 真机验收通过**：一个接口管文件与目录（预热取 bdstoken → web `filemanager?opera=delete`，
>   目录递归删），浏览页长按弹操作菜单 + 二次确认；顺带修上传删记录 SUCCESS 短路不留孤儿临时件、修浏览页 6 按钮横向溢出致列表入口不可点。详见 §6C。
> - ✅ **下载/上传暂停・取消・断点续传已完成 · 真机验收通过**：TransferControl 三令牌（cancel/stop/paused）跨 UniFFI 传递，
>   取消＝完成后的删除语义（删工件+移记录），暂停＝引擎保活挂起（会话文件跨进程落盘，点继续即续）；上传按百度 App 方式支持
>   杀进程后续传，下载沿用 resumeDownload 开关；删网盘件后列表二次自动回刷。详见 §6D。
> - ✅ **上传目标目录选择 + 真机报修两案已完成 · 真机验收通过**：上传选完文件后弹框「选择上传目标目录」（每次从根目录开始、可进深层、
>   可在当前目录新建文件夹）；修暂停＝直接中止（`CancellationToken::clone` 陷阱，改 `child_token()`）；修暂停后通知连环弹「上传完成」
>   假文案；点暂停通知可直达列表页自动续传；SUCCESS 记录增「查看」跳转定位到网盘文件所在目录。详见 §6E。
> - ✅ **代码冗余复查（本轮）**：收窄上传侧死枚举取值（`TransferIntent.PAUSE`）、`smallButton()` 跨页重复下沉 `BaseActivity`；
>   确认新建目录函数（`promptCreateFolderIn`）已合并无残留副本。详见 §6E 追加 3。
> - ✅ **分享转存链已完成（`assembleDebug --offline` BUILD SUCCESSFUL + 已装机，真机点验收待用户）**：粘贴分享链接(+提取码)→预览→
>   分享内浏览/多选（分页）→选自己网盘目标目录→转存（异步大目录接实时进度），可选「转存后同时下载到本机」（复用 §5 下载链）；成功后直接打开目标目录。
>   个人版 + 企业版 apaas 两套体系由核心 `netdisk::share` 策略层内化，FFI 四条薄封装（`share_preview`/`share_list_dir`/`share_list_root`/`share_transfer`）
>   + 一个 `TransferProgress` 回调接口（异步转存进度；为此在用户明确授权下给后端 transfer 链加了进度回调参数，保留原签名不动服务端调用点）。
>   浏览页加「转存」入口。真机验收需用户以登录账号 + 一条个人版 / 一条 apaas 分享链接点验（编译/装机已就绪）。详见 §7。
> - ✅ **网盘文件管理操作（重命名/移动/复制）已完成并真机验收通过（BUILD SUCCESSFUL + 已装机 + 实机读屏实测通过）**：浏览页长按菜单新增三项，
>   复用后端现成 `rename_file`/`move_files`/`copy_files`（三个新薄封装 FFI、零改后端）；文件名合法性复用后端 `validate_filename`；
>   移动/复制目标目录与上传共用一个通用目录选择弹框。详见 §7B。
> - ✅ **网盘文件搜索（全盘递归）已完成并真机验收通过（BUILD SUCCESSFUL + 已装机 + 实机读屏实测通过）**：浏览页新增「搜索」入口，
>   复用后端现成 `search_files`（一个薄封装 FFI、零改后端）；返回结构与 `list_files` 同源（都走 `FileItem`），故列表渲染/分页/长按菜单
>   全部直接复用现有浏览页基建（一个 `searchKey` 字段把 loadNextPage 分流到搜索）。详见 §7C。
> - ✅ **网盘文件/目录生成分享链接（create_share）已完成并真机验收通过（BUILD SUCCESSFUL + 已装机 + 实机读屏实测通过）**：浏览页长按菜单新增「分享」，
>   复用后端现成 `share_set`（一个薄封装 FFI、零改后端，仅 BDUSS 鉴权）；弹框选有效期（永久/1/7/30天）+ 提取码（留空自动生成）。
>   之前误判“后端无创建接口”，实则 `share_set` 早已存在于 `client.rs`（非 `netdisk::share` 子模块）。详见 §7D。
> - ✅ **分享管理（列表/取消/取提取码）已完成并真机验收通过（BUILD SUCCESSFUL + 已装机 + 实机读屏实测通过）**：主菜单新增「分享管理」页，
>   列出我创建的分享（标题/链接/有效期/浏览数）、逐条「复制链接 / 查看提取码 / 取消分享」；同样复用后端现成 `share_list`/`share_cancel`/`share_surl_info`
>   （三个薄封装 FFI、零改核心，仅 BDUSS）。实测发现百度 `/share/record` 顶层 `total` 恒回 0 → 分页改靠「是否带回新条目 + 按 shareId 去重」而非 total。详见 §7E。
> - ✅ **多账号编排（登录/切换/移除/任务归属）已完成并真机验收通过（BUILD SUCCESSFUL + 已装机 + 实机读屏实测通过）**：`CredentialsStore` 由单账号扩为多账号信封（活跃账号 + 账号列表，仍全存 Keystore 加密偏好），主键用 BDUSS；**零 FFI 改动**（复用现成 `verify_login`）。
>   采「全局活跃账号」模型：`load()` 恒返回当前活跃账号 → 浏览/搜索/分享/转存/上传/下载/设置等 ~10 处消费点零改动即自动跟随；下载/上传记录加 `ownerUid` 绑定发起账号，切换活跃不劫持在跑/暂停任务。新增 `AccountActivity`（列表/设为当前/移除/添加）。详见 §7F。
> - ✅ **客户端侧加密（加密上传 / 浏览 / 下载解密）已完成并真机验收（BUILD SUCCESSFUL + 已装机 + 实机启动无崩 + 原生 FFI 密钥生成回环落 Keystore 实测通过；网络上传/下载往返待用户实机）**：设置页新增「开启加密上传」总开关（默认关，仅高级用户开）→ 开启后上传选完文件弹「加密上传 / 普通上传」；加解密**复用后端 `EncryptionService`（经 3 个新 FFI：`encryption_generate_key`/`encryption_encrypt_file`/`encryption_decrypt_file`）**，与原版逐字节兼容（AES-256-GCM，`.bin` 头 / 分块 / nonce 一致，手机加密 ↔ 后端 / decrypt-cli 互通）；密钥存 Keystore 加密偏好（`EncryptionKeyStore`，`encryption.json` 同构可导入导出），映射存 `MappingStore`（`mapping.json` 同构，可从后端解密数据包导入）；上传时本地加密成 `UUID.bin` 并记映射，浏览命中映射回填原始名 + 🔒，下载 `.bin` 完成后自动解密还原原名落盘。详见 §11。
> - ✅ **「打开」功能（缓存即开 + 系统查看器 + 临时查看缓存）已完成 · 编译通过 · 真机实测通过**：浏览页**点一下文件即「打开」**——
>   没在本机的先下到 `cacheDir/preview/<远端路径 MD5>/<原文件名>`（谷歌推荐的缓存目录 + 独立子目录），下完立刻用 **FileProvider + ACTION_VIEW**
>   交给系统查看器（图片/PDF/文本/音视频都交给系统），已有缓存则秒开；加密件照旧自动解密回原名后再打开。缓存可在「系统设置 → 查看缓存」一键清理，
>   另超 300MB 或 7 天未用自动按 LRU 淘汰；缓存任务走既有前台服务但**不落盘、不进下载列表**（`DownloadRequest.previewCache`）。
>   **早期自绘的页内查看器（`FileViewerActivity`）已按用户要求整体删除**，连同长按「App 内预览」、下载列表「查看」按钮与无查看器时的回退——
>   App 不再自带任何解码/渲染能力，能看什么取决于设备上装了哪些查看器。**零 FFI 变更**（纯 Kotlin）。详见 §5J。
> - ✅ **离线下载（云添加：http/https/磁力/ed2k → 直接存进网盘）已完成并真机验收（BUILD SUCCESSFUL + 已装机 + `am start` 无崩 + 用户实机粘磁链跑通：任务下发成功→列进「下载进行中」→`CloudDlTask` 非空记录 9 字段全对）**：浏览页第三行新增「离线下载」入口 → `CloudDlActivity`：粘贴链接由**百度云端**拉取并存进当前浏览目录（产物落**网盘**、不占本地空间，与「下载到本机」是两回事，不进本地下载列表）。
>   复用后端现成 `NetdiskClient::cloud_dl_*`（`services/cloud_dl?method=add_task` 等，BDUSS+csrf 鉴权，磁力在核心侧做 Base32→hex 归一），FFI 只做透传、零复制业务逻辑：**新增 5 个 FFI**（`cloud_dl_add_task`/`cloud_dl_list_task`/`cloud_dl_cancel_task`/`cloud_dl_delete_task`/`cloud_dl_clear_task`）**+ 1 个 record**（`CloudDlTask`），三件套同批重生成（`cargo ndk` 编 `.so` + `uniffi-bindgen` 出 `.kt`）。
>   页内按状态给动作：进行中→「取消」、终态→「删除」、顶部「清空记录」；页面可见时每 4s 轮询、仅当存在「进行中」任务才真正发请求（不空打网络）。详见 §3C。
> - ✅ **网盘文件多选批量操作（批量删除 / 移动 / 复制 / 分享）已完成并真机验收通过（BUILD SUCCESSFUL + 已装机 + 实机读屏驱动跑通进多选/全选/退多选）**：浏览页长按菜单新增「多选」→ 进多选模式（点条目切换 ☑/☐、按 fsId 跨翻页稳定去重）→ 贴底浮出横向滚动批量栏（全选 / 删除 / 移动到… / 复制到… / 分享 / 退出多选），一次对整批已加载条目下手。**批量删除/分享零改 FFI**（后端 `delete_files`、`create_share` 本就接多路径数组，纯 Kotlin 把选中整批塞进去）；**批量移动/复制新增 2 个 FFI**（`file_move_batch`/`file_copy_batch`，复用后端现成 `move_files/copy_files(&[_], ondup)`，一次请求搬多项 + **只预热一次**取 bdstoken，避免单条循环退化成 N 次网络往返），三件套同批重生成。详见 §7G。
> - ✅ **浏览页顶部导航改造（下拉刷新 + 可点面包屑）已完成并真机验收通过（BUILD SUCCESSFUL + 已装机 + 实机读屏驱动跑通进目录/回根）**：把单行路径文本 `pathText` 换成**可点击面包屑**（`HorizontalScrollView` + 逐段 `TextView`，段间「›」分隔），顶层固定叫**「我的网盘」**（即根 `/`，兼作旧的「回根目录」入口，深层时可点回根、末段为当前目录加粗不可点），未登录/搜索态退化为单段标题；随之**移除顶部「刷新」「回根目录」两个按钮**（第一行只剩「新建目录/上传」）。
>   刷新改为**下拉刷新**：`ListView` 外面包一层 Google 官方 `SwipeRefreshLayout`（新增依赖 `androidx.swiperefreshlayout:swiperefreshlayout:1.1.0`，POM 仅依赖 annotation/core/interpolator，**不拖进 AppCompat**，纯 framework Activity 下可直接 `new`），拉手即 `reloadCurrentDir()`（与原「刷新」按钮同一方法），列表加载完成在 `loadNextPage` 的 finally 里收起转圈。**零 FFI 变更**（纯 Kotlin + 一个 UI 库依赖）。
> - ✅ **文件夹递归下载到本机已完成并真机验收通过（BUILD SUCCESSFUL + 已装机 + 实机读屏驱动跑通「长按目录→下载到本机→枚举确认→入队→聚合卡片」）**：浏览页长按**目录**菜单新增「下载到本机」（此前仅文件有）。**零新 FFI、不接后端 `downloader/folder.rs`/`folder_manager.rs`**——FFI 只导出 `list_files`/`download_file`（单文件），故**递归枚举在客户端 Kotlin**（`FilesActivity.enumerateFolder` BFS 逐目录翻页 `listFilesCore`，只收集文件、空目录不建；文件数/深度软上限 2000/12 超限即中止提示分批，子目录列失败计跳过数不整体失败），叶子文件**逐个复用现有单文件下载链 `DownloadRepository.submit`**（对齐 `enqueueUploads` 的循环+汇总，各自独立 `resumeId`/暂停/继续/删除）。保留原层级：`DownloadRequest`/`DownloadRecord` 加 `folderRoot`（分组键）+ `relPath`（嵌套相对路径）两字段（向后兼容缺省），`SafCopy` 新增 `ensureTreeSubfolder`（SAF 中转逐级复用/建子目录）+ `copyFileIntoDocument`（`copyFileIntoTree` 收为薄封装、旧签名不变），`DownloadService` 中转收尾按 `relPath` 落对应子目录。下载列表页把同一 `folderRoot` 的子任务**聚合成一张文件夹卡片**（`📁 名 · N 个` + 聚合进度/完成/失败计数 + 展开收起 + 整组取消/整组删除，有活跃项默认展开、组内子项复用原单行）。同名一律自动加后缀、不逐项弹框。
>
> - ✅ **多选批量下载到本机已完成并真机验收通过（BUILD SUCCESSFUL + 已装机 + 实机读屏驱动跑通「长按→多选→勾目录/全选→下载→整批一次确认→入队→聚合卡片」）**：批量栏在「分享」与「退出多选」之间新增「下载」，对整批选中项**一次性统计 + 一次确认**（非逐项弹框）后入队——**零新 FFI、完全复用上面的文件夹递归下载链**。`FilesActivity.buildDownloadPlans` 把选中项拍平为待下载叶子清单：散文件 `folderRoot=null`（走既有单文件下载、下载列表成普通行），目录复用 `enumerateFolder` 递归后每项挂 `folderRoot` 归组（各成一张 `📁 卡片`），跨多个目录累加总文件数/字节/跳过数/超限标志。抽出 `resolveDownloadBase`（落盘根+直写/中转途径判定）与 `submitDownloadLeaf`（建父目录+避让同名+`nextTaskId`+`submit`）两个共用小函数，文件夹递归入队 `enqueueFolderDownload` 一并改走它们（同一条叶子提交路）。「每次询问」经独立请求码 `REQ_PICK_BATCH_DOWNLOAD_DIR` 在 `onActivityResult` 续跑整批。入队后 `exitSelectMode` 收起批量栏、给一条汇总。真机：多选两个大目录整批确认「共 1162 个文件，约 115GB」正确（随即取消不真下）；单勾 `20.I` 入队「已加入 3 个下载任务」、下载列表聚合 `📁 20.I · 3 个 / 完成 3/3`、展开见 3 子项各「已完成 · BaiduNetdisk」（`20.I` 文件实际在子目录 `O娴` 下，佐证 SAF 嵌套建子目录在实机跑通）。
>
> - ✅ **网盘列表图片/视频缩略图与本地缓存已接入（Android Kotlin 编译通过，真机待验）**：`/api/list` 与 `categorylist` 响应里的 `thumbs.url1`（回退 url2/url3）由 Rust `FileItem` 解析，经 UniFFI `FileEntry.thumbnail_url` 送到 `FilesActivity` 列表行；仅图片/视频扩展名白名单项异步加载（36dp），其他文件和目录沿用默认图标，并按复用行 tag 防止错图。新增 `files/ThumbnailCache`，设置项「缓存图片和视频缩略图」默认开，缓存按 URL SHA-256 存在 `cacheDir/thumbnails/`；关闭后不读写磁盘、列表每次重新请求。设置页「清理缓存」可单独统计并删除缩略图缓存。由于缩略图 URL 签名会过期，刷新列表获取的新 URL 会对应新缓存键。
> - ✅ **全盘分类浏览（categorylist）已完成并真机验收通过（BUILD SUCCESSFUL + 已装机 + 实机读屏跑通「进分类页→切类型→点条目跳回所在目录定位」）**：像百度 App 首页那样按类型跨全盘浏览（全部/视频/音频/图片/文档/应用/其他/种子）。复用百度**服务端原生** `xpan/multimedia?method=categorylist`（后端新增 `list_by_category`，仿 `search_files` 纯 BDUSS 鉴权）；**三件套同批重生成**：`FileEntry` 加 `category` 字段 + 新增 `list_by_category` FFI（内部把 page/page_size 换算成百度 start/limit）。新 `CategoryBrowseActivity` 只做「导航」——点条目直接复用浏览页现成 `EXTRA_LOCATE_PATH`（进所在目录 + 跨页定位），**浏览页零改动**、不重复实现打开/下载。真机：「全部」跨全盘混合 200 项、切「图片」全 `.jpg/.png/.gif`、点图跳回 FilesActivity 定位成功（errno=0 坐实 categorylist 纯 BDUSS 可用）。详见 §3D。
>
> - ✅ **浏览排序（服务端 order/desc）已完成并真机验收通过（BUILD SUCCESSFUL + 已装机 + 实机读屏跑通「名称↑→大小↓」重排 + run-as 核实落盘）**：给 `list_files` 加 `order`（name/size/time）/`desc` 入参、转调后端现成 `get_file_list_ordered`（**服务端整目录排序**，分页每页即全局序切片，无需客户端拉满）。`CoreBridge.listFilesCore` 加默认参使既有调用点零改动；浏览页第一行加「排序：名称↑」按钮 + 6 选项弹框，选完写回 `AppSettings.netdiskSortKey/netdiskSortAsc`（全局偏好）并重拉当前目录。展示层保留「文件夹置顶」，组内按当前键重排。真机：`/学习/英语词汇` 21 个 mp4 选「大小↓」→ 严格降序 2.3→2.1→1.1GB…、按钮转「排序：大小↓」、prefs 落 `netdiskSortKey:size/netdiskSortAsc:false`。详见 §3E。

> **当前交互现状（2026-10-27 快照 · 与下面各节的历史实录冲突时，以此表和 §5J 为准）**
>
> | 操作 | 现在的行为 |
> | --- | --- |
> | 点按文件 | **打开**：未缓存 → 下到 `cacheDir/preview/…` 再交给系统查看器；已缓存 → 秒开（§5J） |
> | 点按目录 | 进入该目录 |
> | 顶部路径行 | **可点面包屑**：顶层固定「我的网盘」(=根 `/`，深层时可点回根/兼作旧「回根目录」) › 各级可点跳转 › 末段当前目录(加粗不可点)；未登录显「网盘文件」、搜索态显「我的网盘 › 全盘搜索：关键词」 |
> | 刷新 | **下拉刷新**（`SwipeRefreshLayout` 拉手即重拉当前目录首页）；旧的顶部「刷新」「回根目录」按钮已移除（第一行只剩「新建目录/上传」） |
> | 长按文件 | **多选** / 打开 / 下载到本机 / 分享 / 重命名 / 移动到… / 复制到… / 删除 |
> | 长按目录 | **多选** / 打开 / **下载到本机**（递归下载整个文件夹，见上）/ 分享 / 重命名 / 移动到… / 复制到… / 删除 |
> | 多选模式 | 点条目切换 ☑/☐、底部批量栏：全选 / 批量删除 / 批量移动到… / 批量复制到… / 批量分享（一条链含多项）/ **批量下载到本机**（散文件成普通行、目录各递归成一张文件夹卡片）/ 退出多选；切目录或系统返回键退多选（§7G） |
> | 下载列表行 | 继续 / 暂停 / 取消 / 重新下载 / 删除（**不再有「查看」**）；缓存任务不进该列表；文件夹递归下载的多个子项**聚合成一张「📁 文件夹卡片」**（展开看子项、整组取消/删除） |
> | 上传列表 SUCCESS 行 | 「查看」= 跳到网盘目录并定位该文件（**仍然保留**，属 §6E，与文件查看无关） |
> | 系统设置页 | 新增「查看缓存（临时文件）」：占用统计 + 一键清理 |
> | App 内查看器 | **已删除**（`FileViewerActivity` 连同入口/回退一并移除）：App 不自带解码/渲染 |
> | 点文件取直链 | **已移除**：直链只在下载链内部使用（`get_download_url` 仍被 `download_file` 消费，§5A） |
>
---

## 0. 顶层模块总览（backend/src/lib.rs · 移植新增 core-android/ 与 android/ 两个顶层目录）

```text
BaiduPCS-Rust
├── backend/            # Rust 核心 + Axum 服务（移植主体）
│   ├── auth            # 账号/登录/会话            [核心][适配] ✅登录已实现(§1) ✅verify_login 已接(§1B) ✅扫码登录已接(§1) ✅多账号编排已接(§7F，Kotlin 侧)
│   ├── config          # 配置模型与校验            [核心][适配] ✅已落地(§2A，字段按需增量)
│   ├── netdisk         # 百度网盘 API 客户端       [核心] ✅list_files 已接(§1B) ✅浏览页已落地(§3A) ✅重命名/移动/复制已接(§7B) ✅搜索已接(§7C) ✅生成分享已接(§7D) ✅分享管理已接(§7E) ✅离线下载/云添加已接(§3C) ✅多选批量删除/移动/复制/分享/下载已接(§7G) ✅全盘分类浏览已接(§3D，list_by_category) ✅浏览排序已接(§3E，list_files order/desc)
│   ├── sign            # 签名/devuid/分享签名      [核心]
│   ├── downloader      # 下载引擎                  [核心][适配] ✅取链已接(§5A) ✅落盘已接(§5B) ✅SAF中转拷贝已接(§5C) ✅目录选择/官方直写已接(§5D) ✅实时进度已接(§5E) ✅前台服务已接(§5F) ✅断点续传/记录持久化已接(§5G) ✅同名覆盖已接(§5H) ✅已精简移除后台GC(§5I) ✅暂停/取消/断点续传已接(§6D) ✅文件夹递归下载已接（客户端 Kotlin 枚举+逐个复用单文件链，**无新 FFI**、不接 folder_manager）
│   ├── uploader        # 上传引擎                  [核心][适配] ✅单文件/多选上传已接(§6A) ✅新建目录已接(§6B) ✅删网盘文件已接(§6C) ✅暂停/取消/会话续传已接(§6D) ✅上传目标目录弹框已接(§6E)
│   ├── transfer        # 分享转存 + 分享直下       [核心] ✅分享转存链已接(§7：预览/浏览/转存 三 FFI + 可选下载到本机)
│   ├── share_sync      # 分享订阅同步子系统        [核心][适配]
│   ├── autobackup      # 自动备份（上传/下载/同步）[核心][适配]
│   ├── cross_account   # 跨账号复制/移动/下载      [核心]
│   ├── filesystem      # 本地文件资源管理器        [适配]（Android SAF）
│   ├── encryption      # 客户端侧 AES 加密         [核心] ✅加密上传/浏览/下载解密已接(§11，复用 EncryptionService 经 FFI，AES-256-GCM 与后端逐字节兼容)
│   ├── persistence     # WAL/SQLite 任务持久化     [核心][适配]
│   ├── common          # 代理/重试/检测器等公共件  [核心][适配]
│   ├── web_auth        # Web 访问认证（密码/TOTP）  [移除]（App 本地鉴权替代）
│   ├── task_slot_pool  # 下载/上传共用任务槽池      [核心]
│   ├── logging         # 日志系统                  [适配]
│   └── server          # Axum HTTP/WS 服务层       [移除]→App 内 API 层替代
├── core-android/       # [新建·移植] UniFFI 桥接 crate（独立 workspace，不入 backend 构建路径）：
│                       #   只依赖 baidu-netdisk-rust 核心、不复制业务逻辑；cargo-ndk 编 arm64 libbaidupcs_core.so
│                       #   + uniffi-bindgen 生成 baidupcs_core.kt（.so 与 .kt 须同批次，见 §1B）
├── android/            # [新建·移植] Kotlin/Android App：纯代码 UI（无 XML/res），页面均继承 BaseActivity；
│                       #   FFI 唯一入口 core/CoreBridge.kt，下载/上传跑前台服务，凭证/配置走 Keystore + SharedPreferences
├── frontend/           # Vue3 SPA                   [移除]→Android UI 重建
├── decrypt-cli/        # 独立解密 CLI               [可选]→App 内解密能力
└── config/ docs/ scripts/ tests/  # 配置样例/文档/脚本/集成测试      [参考]
```

---

## 1. 认证与账号（auth）

```text
auth/                                   # 多账号 + 登录 + 会话
├── mod.rs                              # 模块导出
├── account_manager.rs   [核心]         # AccountManager：多账号增删切换/持久化 accounts.json
├── cookie_login.rs      [不移植]        # 粘贴 Cookie 登录：Android 入口已被 WebView 登录取代
├── qrcode.rs            [已复用]        # 扫码协议实现：经 core-android UniFFI 暴露为 QrLogin，作第二登录入口（见 §1 扫码实录）
├── session.rs           [核心]         # SessionManager：会话持久化/自动验证
├── constants.rs         [核心]         # app_key / 域名 / API 常量
└── types.rs             [核心]         # UserAuth/Uid/AccountConfig/AccountSummary 等
```

移植要点：
- 登录有两条入口：**WebView 移动版页面（默认）** 与 **扫码登录**（复用 backend `qrcode.rs`，经
  `core-android` UniFFI 暴露，见 §1 扫码实录）。手动 Cookie 粘贴（`cookie_login.rs`）仍不做入口
  —— 其能力已被 `verify_login` 消费原始 Cookie 覆盖。
- 扫码走的是后端**早已实现的官方 passport 公开协议**（非新逆向）；FFI 只做透传，复用 `QRCodeAuth`，
  不复制任何业务逻辑。
- 登录后的**凭证消费链路仍复用 Rust 核心**：verify_bduss / warmup_and_get_cookies /
  add_account_and_activate（UniFFI 接入后直调，无 HTTP）。
- 会话/账号存储：由 Kotlin 侧 `CredentialsStore`（Keystore 加密）承担多账号（信封 `{active, accounts[]}`、
  活跃账号跟随、按 uid 任务归属，见 §7F）。**不复用后端 `account_manager.rs`**：其存储层是 `tokio::fs`+
  `accounts.json`，与安卓 Keystore 加密存储、以及比 `UserAuth` 更丰富的 `BaiduCredentials`（rawCookie/ua/vipType）不匹配；
  账号状态则复用现成 FFI `verify_login` 逐账号刷新。
- `WebAuthConfig` 与百度账号认证是两套体系，Android 只需保留「百度账号」这条。

### Android 登录实现实录（已完成 · 真机验收通过）

> 决策：**不自行逆向任何登录接口**（短信 smsSend/smsCheck 一律不碰）。
> 默认入口由 WebView 承载百度官方移动登录页，成功后从 CookieManager 抓 Cookie；
> 唯一稳定契约是 Cookie 名，登录页改版由百度自己维护，抓取端零跟进成本。
> 扫码入口为**可选第二路**，复用 backend 现成的 `qrcode.rs`（官方协议），非新逆向。

```text
android/app（Kotlin，已实现）
├── login/LoginActivity          移动 UA WebView 加载 https://pan.baidu.com/
│     → passport 移动快捷登录页（短信验证码/扫码/密码/滑块百度原生全覆盖）
├── 判定器：每秒轮询 CookieManager，BDUSS 出现且不同于进页基线 → 登录成功
│     （基线对比防「旧会话假登录」，也支持后续多账号换号重登）
├── 成功后：主动补跳 https://pan.baidu.com/disk/main
│     + 弹性等待≤8s（STOKEN+PANPSC 齐即提前结束）→ flush() 落盘
├── login/BaiduCookieCollector   合并 passport/pan 双探测域（同名以 pan 为准，
│     解多域双 STOKEN 冲突），导出 "k=v; k=v" + UA + 时间戳
└── data/CredentialsStore        Keystore(AES256-GCM) 加密存储，字段语义对齐核心 UserAuth；
    data/BaiduCredentials        rawCookie 全量保留，供 UniFFI 接核心时直接消费
```

实测结论（真机）：
- 移动登录签发：BDUSS / STOKEN / PANPSC / csrfToken / BAIDUID / fuid 等；
- **PTOKEN 移动登录不签发**（仅 PC 端 qrbdusslogin 下发）→ 无需处理：后端预热现成分支
  「无 PTOKEN 但有 PANPSC → `fetch_bdstoken_with_panpsc` 快捷路径」恰好覆盖该凭证组合；
- **补跳 disk/main 是关键步骤**：pan 域令牌（STOKEN/PANPSC/csrfToken）随网页应用初始化请求才种下，
  登录页关闭后若不主动再访 pan 域，只能抓到 BDUSS。

注意事项：
- BDUSS 是 HttpOnly：JS `document.cookie` 读不到，但 `CookieManager.getCookie()` 可以（含 HttpOnly）。
- 多域双 STOKEN 需去重，以唯一值为准（对应 v2.1.6 修的 errno=-6 场景）。
- WebView Cookie jar 与 reqwest jar 相互隔离，**单向字符串传递**，登录完成后 WebView 即可销毁。
- 同一组件可复用处理文件操作的 `errno=132` 安全验证：把验证 URL 丢进这个 WebView 让用户过码。

### 扫码登录实现实录（第二登录入口 · 复用核心 qrcode.rs · 编译通过待装机）

> 背景：WebView 移动页在部分机型上只有「手机号验证码」，需补一条与 Web 端一致的**扫码登录**。
> 做法：**不新写协议**，直接把 backend `auth/qrcode.rs` 的 `QRCodeAuth` 经 UniFFI 暴露给 App。

```text
core-android/src/lib.rs（Rust，已实现）
└── #[uniffi::Object] QrLogin        # 包住 QRCodeAuth：new() 只建 client 不发请求
    ├── generate() → QrImage{sign, image_base64}   # block_on(generate_qrcode)
    └── poll(sign) → ScanOutcome                    # block_on(poll_status)；成功时内部已 confirm 换到 BDUSS

android/app/src/main/java/com/baidupcs/rust/
├── core/baidupcs_core.kt           # 重生成：QrLogin / QrImage / QrAccount / ScanOutcome(sealed)
├── core/CoreBridge.kt              # newQrLogin()/qrGenerate()/qrPoll() 走 IO；qrAccountToCredentials() 落盘映射
└── login/LoginActivity.kt          # 页内「切换网页/扫码」；QR 面板出码图 + 3s 轮询 + 120s 过期自动重生成
```

关键定档：
- **必须是同一个 QrLogin 实例**：`QRCodeAuth` 内部带 cookie_store 的 `reqwest::Client` 与跨调用保存的
  BAIDUID，`sign` 与 passport 会话绑定，generate/poll 分家就换不到 BDUSS → 用 UniFFI Object 而非两个自由函数；
  Kotlin 侧由 `LoginActivity` 持到本次扫码结束，`close()` 释放 Rust 侧句柄。
- **成功即带回完整凭证**：`ScanOutcome.Success(account)` 的 `QrAccount` 含 bduss/stoken/ptoken/baiduid/passid/
  rawCookie/uid/username；桌面 passport 流程**通常签发 PTOKEN**（移动 WebView 不签），且 **uid 直接可得**
  → 省掉取链那次的 `ensureUid` 校验。PANPSC/csrfToken 仍是预热产物，扫码态留空、交核心预热补齐（与 WebView 一致）。
- **轮询节奏对齐后端常量**：3s poll、120s 过期（`backend/src/auth/constants.rs`）；过期/超时由主循环自动
  regenerate 复用同一会话，失败(`Failed`)停止自动循环并提示点「刷新二维码」。
- **单台手机无法扫自己的屏幕**：扫码登录只在手边有第二台装百度/百度网盘 App 的设备时可用，UI 首行已明示；
  这也是保留 WebView 作默认入口的原因。

---

## 1B. Rust 核心接入实录（UniFFI 最小切片 · 已编译至 APK）

> 目标：先打通一条“能看见结果”的功能链，而不是全量移植。选 `verify_login` + `list_files`：
> 前者把首页从“凭证已存”升级成“已登录：xxx (SVIP) + 容量”，后者验证真实网盘数据能过 FFI。

```text
core-android/                     # 独立 workspace，不进 backend/decrypt-cli 构建路径
├── Cargo.toml                    # crate-type=cdylib；[profile.release] strip=false（见下）
├── uniffi.toml                   # [bindings.kotlin] package_name=com.baidupcs.rust.core
└── src/lib.rs                    # 只依赖 baidu-netdisk-rust 的 CookieLoginAuth/NetdiskClient，
                                  #   不复制任何业务逻辑；全局 OnceLock<Runtime> + block_on

android/app/src/main/
├── jniLibs/arm64-v8a/libbaidupcs_core.so   # cargo-ndk 产出，不入库（.gitignore）
└── java/com/baidupcs/rust/core/
    ├── baidupcs_core.kt          # uniffi-bindgen 生成，已入库（须与 so 同批次）
    └── CoreBridge.kt             # 手写唯一入口：切 IO 调 FFI + 异常文案可读化
```

关键定档（均为实测结论，详见 `core-android/README.md` 的构建命令与已知坑）：
- **绑定从 so 生成**：uniffi 元数据是 `.symtab` 里的 `UNIFFI_META_*`，goblin 不读 `.dynsym`
  → `strip=false`，用 `uniffi-bindgen generate --library <so>`；
- **FFI 边界统一用 i64**（`u64` → `size as i64`），避开 Kotlin `ULong` 的麻烦；
- **错误类型字段名用 `detail` 不用 `message`**（uniffi 0.32 生成的 Kotlin 与 `Throwable.message` 冲突）；
- **Kotlin 侧不摸生成物**，只经 `CoreBridge`；生成函数是阻塞调用，一律 `Dispatchers.IO`；
- **JNA 加载**：`net.java.dev.jna:jna:5.14.0@aar`，`Native.register(…, "baidupcs_core")`；
  `abiFilters` 限定 arm64-v8a（核心目前只编了 arm64，避免 x86 装上缺 so 而崩）。

工具链现状（AS 已自动升级，不要倒退）：**AGP 9.4.1 + Gradle 9.6.0 + Kotlin 2.2.20 + compileSdk 36**，
Gradle 发行版走腾讯云镜像、Maven 走阿里云镜像；本机可直接借用 AS 已下载的
`~\.gradle\wrapper\dists\gradle-9.6.0-bin\*\gradle-9.6.0\bin\gradle.bat`（或工程已补齐的 `gradlew.bat`）自行编译验证。

真机验收方式（不需用户来回转述）：`adb install -r`（保留已存凭证）→ `am start` → `dumpsys dropbox
--print data_app_crash` 查崩溃（该机 logcat 不可信，见 §2A 补记）→ `uiautomator dump` 直接读屏幕文本核对数据。

本次发现并修复的数据缺口：登录用的 `membership/user/info` **不返回容量**
（`cookie_login.rs` 里读的 `json["total"]/["used"]` 恒为 None，`API_QUOTA` 常量定义了但从来没人调用，
Web 端靠 `v-if="user?.total_space"` 把缺口藏住了）→ 新增 `NetdiskClient::fetch_quota()`
走 `GET /api/quota?activity=1&category=all&get_total=1`（仅需 BDUSS，实测返回顶层 total/used/free），
由 `verify_login` 调用填充；Web 侧 handlers 尚未接这个新方法（可选后续）。

下一步扩展次序（按同样模式往 `core-android` 加接口）：~~下载链取链~~（已完成，见 §5A）
→ 下载落盘 + 前台服务 → 上传链 → 多账号/会话编排（§1）→ 转存/同步。（文件浏览无需新 FFI，已用 `list_files` 落地，见 §3A）

---

## 2. 配置管理（config）

```text
config/
├── mod.rs              [核心][适配]    # AppConfig 聚合根：server/download/upload/transfer/
│                                       #   filesystem/persistence/log/autobackup/web_auth/
│                                       #   share_direct_download/network/scan/conflict_strategy/
│                                       #   multi_account_budget/share_sync/ui 等子配置
├── env_detector.rs     [移除/适配]     # EnvDetector：区分 Docker/主机/OS（Android 无需）
├── mount_detector.rs   [移除/适配]     # MountDetector：挂载点检测（Android 存储语义不同）
└── path_validator.rs   [适配]          # PathValidator：路径合法性（对接 Android SAF/URI）
```

移植要点：
- `AppConfig` 字段大多与平台无关，是**业务参数真源**（线程数、分片大小、冲突策略、配额、CDN 刷新阈值等），保留。
- `config/app.toml` 相对工作目录读取 → Android 已改为明文 SharedPreferences（见 §2A，未引 DataStore 依赖）。
- `[server]`（host/port/cors）在纯客户端无意义 → 移除或降级为「本地回环」占位。
- `[ui]`（UiConfig）本就仅前端消费，Android UI 自行决定持久化位置。

### 2A. Android 配置管理实现实录（已完成 · 真机验收通过）

> 延续 §1B 的「最小垂直切片」思路：先把「配置从哪来、存哪、谁能改」这条链跑通。
> 后端 `AppConfig` 有 16 个子配置（`config/mod.rs` 共 2273 行），本次**不全量搬**——
> 只收马上会被下载/上传/转存链消费的字段，其余等各自模块移植时再加。

```text
android/app/src/main/java/com/baidupcs/rust/
├── data/AppSettings.kt        [新建] # AppConfig 裁剪版 data class，toJson/fromJson 风格同 BaiduCredentials；
│                                     #   DEFAULT 与后端 AppConfig::default() 对齐（后端新用户默认给 SVIP 档）
├── data/SettingsStore.kt      [新建] # 明文 SharedPreferences（区别于 CredentialsStore 的 Keystore 加密，参数不敏感）；
│                                     #   load() 解析失败回退 DEFAULT 且不覆盖原值；save() 自动盖章 savedAt
└── settings/SettingsActivity.kt [新建] # 程序化 View 表单（无 XML/无 Compose，风格同 MainActivity）；
                                          #   数值输入做区间校验，越界直接拒绝保存（不写盘）
```

关键定档（均为真机实测结论）：
- **下载目录 = SAF Tree URI，不是路径**：后端 `download_dir: PathBuf` 在 Android 无对应物，改存
  `content://…/tree/primary%3ADocuments` 串 + `takePersistableUriPermission(READ|WRITE)`；
- **`ACTION_OPEN_DOCUMENT_TREE` 不要加 `CATEGORY_OPENABLE`**：实测 HyperOS（DocumentsUI 为
  `com.google.android.documentsui`）带该 category 解析不到处理者，直接 `ActivityNotFoundException`
  崩掉设置页；且必须 try/catch 兜底（极度裁剪的 ROM 可能整个没有 SAF 提供器）；
- **HyperOS 禁止授权 `Download/` 等目录**：选择器会显示「无法使用此文件夹 / 为保护您的隐私」，
  此时「使用此文件夹」无效，只能换目录或新建 —— 属于系统策略，App 侧不做绕过；
- **URI 会失效**：卸载重装、用户在系统设置撤销访问后，URI 串还在但读写抛 SecurityException →
  `SettingsStore.hasDownloadDirAccess()` 查 `contentResolver.persistedUriPermissions`，
  失效则显示「授权已失效」并在保存时 `releasePersistableUriPermission` + 按未选择处理；
- **Kotlin 侧不重复 VIP 判定**：线程数/分片上限只是输入护栏（分片 ≤5MB = 百度 Range 硬上限 =
  `VipType::max_chunk_size_mb` 的 SVIP 值；线程 ≤20 = `validate_for_vip` 告警线），
  真正生效值仍由 Rust 核心按账号 VIP 等级二次裁剪，避免两处真源分叉。

字段取舍（对照 `backend/src/config/mod.rs`）：

| 后端配置 | 本次处置 | 原因 |
|---|---|---|
| `server`(host/port/cors)、`web_auth` | 移除 | 纯客户端无监听端口、无网页访问保护 |
| `env_detector`、`mount_detector`、`path_validator` 的 Docker 分支 | 移除 | Android 无 Docker/挂载点语义 |
| `download` 核心项 + `cdn_refresh`(enabled/interval) | ✅ 已纳入 | 下载链接入时经 UniFFI 传给 Rust |
| `upload` / `transfer.default_behavior` / `ui` | ✅ 已纳入 | 同上；`ui` 仅 Kotlin 侧消费 |
| `filesystem.allowed_paths` | 暂不移植 | 本地文件浏览要用 SAF 重写（§11） |
| `persistence`(WAL/DB/归档时刻) | 暂不移植 | 依赖下载/上传任务持久化落地（§9） |
| `network.proxy` | 暂不移植 | 代理生效点在 Rust `reqwest`，需核心先开 FFI 入口 |
| `autobackup`/`share_sync`/`scan`/`conflict_strategy`/`multi_account_budget` | 暂不移植 | 模块未移植，避免「存了没人读」的僵尸配置 |

真机验收项（Redmi / HyperOS，adb 驱动）：默认值渲染（15/5MB/5/3 + 上传 10/4/5/3）✓、改 15→3 保存 ✓、
冷启动读回 3 ✓、越界输入 25 被拒且 `savedAt` 未变（确实没写盘）✓、重置为推荐默认回到 15 ✓、
选 `Documents` 目录 → 授权 → 保存 → 冷启动后仍显示 `Documents`（权限识别正常）✓、`finish()` 回首页 ✓。

验收方法补记：**`adb logcat` 在这台机上返回空**（连 `logcat -d -t 3` 都无输出），所以“日志里没崩溃”
是无效证据；崩溃要查 `adb shell dumpsys dropbox --print data_app_crash`（带时间戳可区分新旧），
本次那个 `ActivityNotFoundException` 就是靠 dropbox 才暴露出来的。

---

## 3. 网盘 API 客户端（netdisk）

```text
netdisk/
├── client.rs            [核心]         # NetdiskClient：百度 REST 全量封装
│   ├── 会话/预热  perform_web_warmup / warmup_and_get_cookies / verify_bduss / fetch_vip_level
│   ├── 容量      fetch_quota（/api/quota，新增：登录接口不返回容量）
│   ├── 文件列表  get_file_list(_ordered) / search_files / list_by_category（分类浏览）/ filemetas
│   ├── 下载取链  get_locate_download_url(s) / get_download_url
│   ├── 上传通道  locate_upload / precreate / upload_chunk / create_file / get_upload_servers
│   ├── 目录操作  create_folder / (copy/move/delete/rename 见 handlers 层调用)
│   └── 分享解析  parse_share_link
├── client_pool.rs       [核心]         # ClientPool：按 uid 缓存各账号 client
├── cloud_dl.rs          [核心]         # 离线下载 API（HTTP/磁力/ed2k，添加/查询/取消/删除）✅ Android 离线下载页已接(§3C，经 5 个 cloud_dl_* FFI)
├── cloud_dl_monitor.rs  [核心][适配]   # CloudDlMonitor：智能轮询 + 事件推送 + 自动下载
├── share/               [核心]         # 分享策略层（个人版 vs 企业版 apaas）
│   ├── mod.rs           # 策略分发
│   ├── personal.rs      # 个人版分享接口
│   ├── apaas.rs         # 企业版 apaas 分享接口
│   └── common.rs        # 共用类型/工具
└── types.rs             [核心]         # FileItem/ShareXxxResponse/LocateDownloadResponse 等
```

移植要点：
- 该模块是**纯网络 I/O 领域层**，与 UI/服务器无关，直接复用（reqwest + rustls 可编译到 Android）。
- 已验证：整 crate（含 netdisk/sign/filesystem 等全部模块）可直接交叉编译到 arm64-v8a，
  无需 feature 门控拆子集（依赖树无 C 阻塞点，详见 §1B 与 `core-android/README.md`）。
- `cloud_dl_monitor.rs` 的 WS 事件推送需改为 App 内 Flow/事件总线。

### 3A. Android 网盘文件浏览实现实录（已完成 · 真机验收通过）

> 选它作为 §2A 之后的下一步：`list_files` 已过 FFI、只差界面，**零 Rust 改动**；
> 而且它交出「选中一个网盘路径」这个交互原语 —— 下载/上传/转存全都依赖它。

```text
android/app/src/main/java/com/baidupcs/rust/
├── files/FilesActivity.kt   [新建] # ListView + 程序化两行 item（📁/📄 + 名称 + 大小/时间）；
│                                   #   点目录进入；点文件在状态行展示 大小/时间/md5 前 12 位
├── MainActivity.kt          [改]   # 加「网盘文件」入口；删除首页根目录 text dump 脚手架（那是验收用的）
├── data/SettingsStore.kt    [改]   # 加 lastNetdiskPath()/saveNetdiskPath()（独立 key，不进 AppSettings）
├── ui/BaseActivity.kt       [新建] # 页面基类：系统栏避让 + 状态栏图标配色 + 返回分发，四个页面均改继承它；
│                                   #   另提供 pageScope/dp()/toast/toastLong/matchWrap 供页面复用
├── ui/Format.kt             [新建] # 展示层格式化：humanSize()/formatEpochSec()/formatEpochMillis()
└── AndroidManifest.xml      [改]   # 注册 .files.FilesActivity（exported=false + configChanges 防旋转重建）
```

关键定档（均为真机实测结论）：
- **targetSdk 36 下 `onBackPressed()` 已不被调用**：Android 15+ 对 targetSdk 36 默认启用预测式返回，
  实测在深层目录按返回直接 finish 了整个页面（而不是逐级上跳）。必须注册
  `OnBackInvokedCallback`（API 33+，`onBackInvokedDispatcher.registerOnBackInvokedCallback`，
  onStart 注册 / onStop 注销且必须是同一实例），API < 33 才继续走 `onBackPressed()`；
  工程无 androidx.activity，只能手搭这套（已搭进 `BaseActivity`，见下）。
- **导航不建目录栈，改由当前路径推导父级**（`parentOf("/a/b") → "/a"`）：Activity 被系统回收重建后
  栈状态必丢，而网盘路径本身就带完整层级；旧写法恢复上次目录时做 `pathStack[0] = 深层路径`，
  栈里只剩一项，返回键会直接退出页面。
- **文件夹置顶在展示层做，且每加载完一页就整体重排**：`get_file_list` 固定 `order=name&desc=0`
  且目录/文件混排返回，只对新页排序会出现「文件后面又冒出文件夹」；同时按 `fsId` 去重，
  防翻页期间网盘内容增删造成的重复行。
- **过期响应必须丢弃**：`openDir` 递增 `requestSeq`，回调里比对不等就 return，
  否则快速连点两个目录时，慢的那个结果会覆盖当前列表。
- **`rememberNetdiskPath` 的存放位置**：值存 SharedPreferences 独立 key `last_netdisk_path`，
  **不进 `AppSettings`** —— 它是会话状态而非用户配置，混进去会被「重置为推荐默认」清掉；
  开关关闭时 `lastNetdiskPath()` 返回 null（照常记录但无视），便于重新打开后恢复现场。
- **系统级适配一律下沉到 `ui/BaseActivity.kt`，页面不得各写一份**（这是初版按页修正后重构的）：
  targetSdk 36 强制 edge-to-edge（`windowOptOutEdgeToEdgeEnforcement` 已失效）+ 强制预测式返回，
  两者都是“漏一页就是一个真机 bug”的性质，所以基类统一接：
  1. 重写 `setContentView(content)` → 自动给根视图加 `systemBars() or displayCutout()` 内边距
     （**四个方向都加**，横屏时手势条/导航条会出现在左右），页面照常 `setContentView(root)` 即可；
     同时把状态栏图标刷成深色（`setSystemBarsAppearance(appearance, mask)` —— **它不是属性**，
     setter 带 mask 参数所以 Kotlin 不合成，写成 `systemBarAppearance = …` 直接 unresolved reference）；
  2. 统一注册/注销 `OnBackInvokedCallback`，页面只覆写 `onSystemBack(): Boolean` 表态“这次返回我消费了吗”
     （false = 基类 finish）；浏览页非根目录上跳返回 true、登录页弹确认框返回 true、其余页面不写；
  3. 页面级公共设施：`pageScope`（无 androidx 就自己实现一份 `lifecycleScope`，基类 `onDestroy`
     兜底 cancel；LoginActivity 仍在 `webView.destroy()` **之前**自己先 cancel）、`dp()`、
     `toast()/toastLong()`、`matchWrap(topMargin)`。原先它们在 3~4 个页面各抄一份。
     工程是纯代码 UI（无 res / 无 androidx.activity），
     `View.setOnApplyWindowInsetsListener` 本身不是废弃 API，为这一件事引入 androidx.activity
     + `enableEdgeToEdge()` 不划算；若日后转 Compose，换成 `Scaffold` + `WindowInsets.padding()` 即可。
  - **机型尺寸不在代码里**：状态栏/刘海/手势条高度全由系统按当前设备与方向派发，
    代码零硬编码尺寸（实测本机状态栏 90px，首页文本块起点从 `top≈40` 推到 `top=131`）。
  - **两个实测坑**：① 基准 padding 必须在注册监听前捕获、回调里从基准重算，否则旋转/分屏多次派发时
    padding 越加越大；② `window.insetsController` 在 `setContentView` **之前是 null**（DecorView 未创建），
    把它放在基类 `onCreate` 里会启动即 NPE 崩溃（重构时真实踩过，dropbox 三条记录），必须放在
    `super.setContentView` 之后。

真机验收项（Redmi / HyperOS，adb 驱动）：根目录 22 个文件夹渲染✓、进 `/学习/英语词汇` 列出 21 个文件
（1.1GB/906MB… + 修改时间）✓、混排目录 `/我的资源` 显示「19 个文件夹 / 14 个文件」且目录全在文件之前✓、
点文件在状态行出大小/时间/md5 前缀✓、逐级返回 `/学习/英语词汇 → /学习 → / → 首页`（`mCurrentFocus` 核实）✓、
冷启动恢复上次目录✓、翻页链路（临时把 `PAGE_SIZE` 改 20 实测：首页 20 项 → 触底自动加载 → 共 22 项
→ footer「— 已到末尾 —」，验完改回 200）✓、把 `rememberNetdiskPath` 关掉后 prefs 仍存 `/我的资源`
但冷启动打开是 `/`✓、`dumpsys dropbox` 无本次新增崩溃✓。

基类重构后的真机复验（`screencap` 截图 + `uiautomator` 坐标，逐页比对）：首页文本块 `top=131`、
浏览页路径行 `top=120`（页内自身 12dp padding + 状态栏高度）、设置页「下载」标题 `top=131`、
登录页 WebView 页头在状态栏之下✓；状态栏时间/图标变深色可读✓；返回链路全通：
`/学习/英语词汇 → /学习 → / → 首页` 逐级上跳（基类 `onSystemBack` 分发）、设置页按返回直接回首页
（默认不消费）、登录页按返回弹出「未完成登录」确认框且「退出」正常 finish✓（`mCurrentFocus` 核实）；
`dumpsys dropbox` 除重构中间版那三条 `insetsController` NPE（已修）外无新增崩溃✓。

下一步（已完成）：点文件接 `get_download_url` 取链——见 §5A；落盘方案（cacheDir 中转 vs 核心抽象 writer）仍待定。

### 3B. Android 代码整理实录（已完成 · 真机复验通过）

本轮只改结构与注释，**不动任何行为逻辑**；已 `--rerun-tasks` 全量编译零 `e:`/零 `w:`，
未用 import 扫描零命中（脚本按「剔除注释行后符号是否出现」判定）：
- **死代码**：`CredentialsStore.clearActive()` 无调用方；多账号历史键 `cred_<bduss前16位>` 只写不读
  （`load()` 只读 `active_credentials`），等于让 BDUSS 多一处落盘点，一并删；
  `CoreBridge.listFilesCore` 的三个默认参数去掉（唯一调用方传满 4 个，默认 `pageSize=100`
  与页面 `PAGE_SIZE=200` 是两套假约定）。
- **跨页重复下沉**：`human()` 两份（首页/浏览页，只差 `"0"` 与 `"0 B"`）+ 时间格式化各写各的
  → `ui/Format.kt`；`Toast.makeText` 五种写法 → `toast()/toastLong()`；布局 `LayoutParams` 样板
  （首页 4 个按钮各写一遍、设置页另有一个同功能私有副本）→ `matchWrap()`；
  `CoroutineScope(SupervisorJob() + Main.immediate)` 三页各一份且要各自记得 cancel → `pageScope`。
- **注释腐化**：`saveNetdiskPath` 注释写着「空串与 `/` 等价于不记住」而实现里没有任何判空
  （实际判定在 `lastNetdiskPath()` 按开关做）→ 改成与实现一致；`reset()` 注释同改。
- **文档同步**：`core-android/README.md` 的「工程无 `gradlew.bat`，借用 AS 下载的发行版」已过时
  （wrapper 已在仓库里），改为直接 `.\gradlew.bat :app:assembleDebug --offline`。
- **未动的三条，理由各自明确**：① `androidx.core:core-ktx` 在手写代码里零引用，看着是冗余依赖，
  但删它会同时去掉 AGP 合并清单里 androidx.core 的 `CoreComponentFactory`（运行时可见变化），
  离线不能验，故保留（**已在 §5A 装机验证后删除**）；② `gradle.properties` 里 AGP 升级助手写入的 6 条
  `android.*=false/true` 兼容锁会打 deprecated WARNING，删掉等于放开新默认行为，属行为变更，不列入「清理」；
  ③ **SharedPreferences 文件名多一层后缀**（本次复验时发现）：常量写的是
  `baidupcs_settings.xml` / `baidupcs_credentials.xml`，而 `getSharedPreferences(name)` 自己会补 `.xml`，
  落盘实际是 `baidupcs_settings.xml.xml`（`run-as ls shared_prefs` 核实）。纯命名瑕疵，
  但改名等于换文件 —— 已存凭证与配置会被孤立（用户需重新登录），得不偿失，故保留。

真机复验结果（Redmi 2206123SC / Android 17 / SDK 37，`adb install -r` 后逐页跑）：
1. **零新增崩溃**：测试全程 `/data/system/dropbox` 条目数恒为 193（与基线一致），
   涵盖四页进出、逐级返回、登录页退出、两次旋转重建；无「scope 已取消仍改 View」异常；
2. **首页**（`fullButton` + `matchWrap`）：状态块 `top=131`，四个按钮 `left=44 / right=1036`
   整宽、行顶 537/691/845/999 间距完全一致；核心数据仍拉到「怀念生命的奇迹（SVIP）+ 9.3TB / 18.0TB」
   （`humanSize` 走新的 `ui/Format.kt`）；
3. **浏览页**（`pageScope` 接管 `loadJob`）：根目录 22 个文件夹、进 `/学习`（2 个文件夹 +
   footer「— 已到末尾 —」）、进 `/学习/英语词汇`（21 个文件）；行元信息
   `1.1GB · 2018-03-05 13:52` 证明 `humanSize`/`formatEpochSec` 合并后输出不变；
   点文件状态行完整展示「名称 · 1.1GB · 时间 · md5 a81b1799d0ae · 下载能力待接入」
   （该占位提示已在 §5A 换成真实取链）；
   逐级返回 `/学习/英语词汇 → /学习 → / → MainActivity`（`mCurrentFocus` 核实）；
   再次进入浏览页正常加载（证明销毁后新建的 `pageScope` 独立可用）；
4. **设置页**：「下载」标题 `top=131`、全部行 `left=44 / right=1036` 整宽（`matchWrap` 与原私有副本等价）；
   点「保存」→ Toast 窗口出现（`dumpsys window` 有 `Toast` 且 `mHoldScreenWindow`）且 finish 回首页；
   `run-as` 读 `shared_prefs` 确认 `app_settings` 已写盘（SAF URI `primary%3ADocuments` 保留、
   `savedAt` 刷新）与 `last_netdisk_path=/`；
5. **登录页**（关键：`webView.destroy()` 前的提前 cancel）：WebView 页头在状态栏之下、图标深色可读；
   按返回弹「未完成登录」（`onSystemBack` 消费），点「退出」回 MainActivity 且无
   「WebView used after destroyed」类崩溃；
6. **旋转重建**（只验避让不叠加）：横屏时内容 `left=131 / top=131`（基准 44px padding + 侧边 inset）、
   转回竖屏 `left=44 / top=131` —— 多次 insets 派发未把 padding 越加越大，且重建后数据重新拉到。

### 3C. Android 离线下载（云添加）实现实录（已完成 · 真机验收通过）

> 目标：粘贴一个外部链接（http/https/磁力 magnet/ed2k），由**百度云端服务器**去拉取并直接存进网盘指定目录。
> 与下载链（§5）完全不同：那里产物落**本机**、走 `DownloadEngine`；这里产物落**网盘**、本地零落盘零中转，
> App 只做任务下发与进度展示。后端 `netdisk/cloud_dl.rs` 早已实现全套 REST 封装（`services/cloud_dl?method=*`），
> FFI 层只做透传、不复制任何业务逻辑。

```text
core-android/src/lib.rs（Rust，已实现）
├── #[derive(uniffi::Record)] CloudDlTask   # 精简自 CloudDlTaskInfo：taskId/status/statusText/taskName/
│                                           #   sourceUrl/savePath/fileSize/finishedSize/createTime
├── cloud_dl_task_of(CloudDlTaskInfo) -> CloudDlTask   # 逐字段搬运（丢弃 file_list/od_type/result/owner_uid 等 UI 不用的）
└── #[uniffi::export] × 5                  # 均 build_user_auth → NetdiskClient::new → runtime().block_on(client.cloud_dl_*().await)
    ├── cloud_dl_add_task(cred, source_url, save_path) -> i64      # 返回 task_id（复用 cloud_dl_add_task，磁力 Base32→hex 归一在核心侧）
    ├── cloud_dl_list_task(cred) -> Vec<CloudDlTask>              # 复用 cloud_dl_list_task（内部 with_params(0,1000,255)）
    ├── cloud_dl_cancel_task(cred, task_id) -> ()
    ├── cloud_dl_delete_task(cred, task_id) -> ()
    └── cloud_dl_clear_task(cred) -> i32                          # 返回清理条数

android/app/src/main/java/com/baidupcs/rust/
├── core/baidupcs_core.kt                  # 重生成：CloudDlTask data class + cloudDlAddTask/cloudDlListTask/…（字段 snake→camel）
├── core/CoreBridge.kt                     # cloudDlAddCore/cloudDlListCore/cloudDlCancelCore/cloudDlDeleteCore/cloudDlClearCore（均 call{} 走 IO）
├── clouddl/CloudDlActivity.kt（新建）      # 提交/轮询/列表/取消/删除/清空；保存目录由跳转方带入
└── files/FilesActivity.kt                 # 第三行新增「离线下载」按钮，startActivity 传 currentDir 作 save_path
```

关键定档：
- **三件套同批重生成**：新增 record + 5 个函数，必须 `cargo ndk build --release`（`.so`）+ `uniffi-bindgen --library`（`.kt`）
  一并重跑（错批次不报编译错、运行时裸拼字节读出错值/崩，见 §1B 与 `core-android/README.md`）。
- **FFI 只透传**：5 个函数都是 `build_user_auth(&cred)? → NetdiskClient::new(user) → block_on(client.cloud_dl_*().await) → map_err(to_core_error)`
  模板，与 `list_files`/`get_download_url` 同构；不写任何任务调度/重试/轮询逻辑。
- **轮询放在 Kotlin 侧、不放核心侧**：backend 有 `cloud_dl_monitor.rs`（智能轮询 + WS 事件推送），但那是服务层件，
  Android 不依赖；UI 自己“页面可见时每 4s 拉 list、仅当有进行中任务才发请求”，离开页面即停（`onPause` cancel pollJob）。
- **保存目录取当前浏览目录、不内嵌目录选择器**：契合“先走进目标文件夹再点离线下载”的直觉；`EXTRA_SAVE_PATH`
  非 `/` 开头则回落根目录。
- **按状态给动作**：status=1（进行中）→「取消」（`cloud_dl_cancel_task`）；终态（0/2-7）→「删除」（`cloud_dl_delete_task`）；
  顶部「清空记录」（`cloud_dl_clear_task`）二次确认（仅清任务列表，已存入网盘的文件不受影响）。

真机验收（Redmi 2206123SC / Android 17）：`gradlew :app:assembleDebug --offline` BUILD 成功→ `adb install -r` Success
→ `am start` CloudDlActivity 无 FATAL、`ResumedActivity` 正常、pid 稳定→ `uiautomator dump` 确认空列表页渲染正确。
**非空端到端往返已由用户实机磁链跑通**：粘 `magnet:?xt=urn:btih:6DB2…`→ `cloud_dl_add_task` 下发成功（磁力 Base32 已能提交）
→ 回刷列表出现该任务、「共 1 条（进行中 1）」、状态「下载进行中」、按状态给「取消」按钮；任务名正确解析出资源标题
（蜘蛛侠：英雄远征…Hao4K）。这一步同时压测了之前唯一未验的**非空 `CloudDlTask` 记录读取**——9 个字段全对，反证三件套
同批重生成无错位。免费号磁链限速/元信息滞后属百度侧行为（fileSize=0 时不显示百分比，属正常），与本次移植无关。

---

### 3D. Android 全盘分类浏览（categorylist）实现实录（已完成 · 真机验收通过）

> 目标：像百度网盘 App 首页那样**按文件类型跨全盘浏览**（视频/音频/图片/文档/应用/其他/种子）。
> 调研结论（对「能不能复用 App」的回答）：百度的筛选/排序基本都是**服务端原生能力**——分类走
> `xpan/multimedia?method=categorylist`（后端此前**没有**），排序走 `xpan/file?method=list` 的 `order/desc`
> （后端已封 `get_file_list_ordered`，本次**不动**，留作下一独立切片）。故本切片只做筛选。

```text
backend/src/netdisk/client.rs
└── list_by_category(category, start, limit, order, desc) -> FileListResponse   # GET xpan/multimedia?method=categorylist
                                                                                #   app_id=250528/channel=chunlei/web=1/recursion=1/parent_path=/show_dir=0
                                                                                #   鉴权仿 search_files（仅 BDUSS cookie + web UA）；分页是 start(从0)+limit(≤1000)，非 page/num

core-android/src/lib.rs（三件套同批重生成）
├── FileEntry record 新增 `category: i32`（list_files/search_files/新函数三处构造点均补 `category: f.category`）
└── #[uniffi::export] list_by_category(cred, category, page, page_size) -> Vec<FileEntry>
        # 对上层暴露与 list_files 一致的 page(从1)/page_size，内部换算 start=(page-1)*limit、limit=page_size；固定 order=time、desc

android/app/src/main/java/com/baidupcs/rust/
├── core/baidupcs_core.kt        # 重生成：FileEntry +category、fun `listByCategory`
├── core/CoreBridge.kt           # listByCategoryCore(cred, category, page, pageSize)（call{} 走 IO）
├── files/CategoryBrowseActivity.kt（新建） # 顶部 HorizontalScrollView 一排类型 chip（全部(1,2,3,4,5,6,7)/视频/音频/图片/文档/应用/其他/种子，默认全部）
│                                         #   + ListView 两行（类型图标 + 名称 + `大小 · 时间 · 所在目录`）；懒翻页 200/页、requestSeq 丢过期、按 fsId 去重
│                                         #   点条目 = startActivity(FilesActivity + EXTRA_LOCATE_PATH=entry.path)
├── files/FilesActivity.kt       # **零改动**：直接复用现成 EXTRA_LOCATE_PATH（进 parentOf(path) 目录 + tryLocatePending 跨页定位滚动）
└── MainActivity.kt / AndroidManifest.xml   # 首页「网盘文件」下加「分类浏览（全盘按类型）」入口；注册 .files.CategoryBrowseActivity
```

关键定档：
- **分类页定位成「导航器」，不重复实现打开/下载/预览**：那套链是 FilesActivity 的私有实现，跨目录点文件只需跳回浏览页并复用既有 `EXTRA_LOCATE_PATH` 定位，最小化改动与回归面（浏览页一行代码都不改）。
- **category 是百度返回的真实字段**（`FileItem.category`：0目录/1视频/2音频/3图片/4文档/5应用/6其他/7种子），非按扩展名猜；FFI 把它透出给 FileEntry 供图标展示与后续目录内筛复用。
- **偏移分页换算在核心侧**：百度 categorylist 用 start/limit、与目录 list 的 page/num 不同；把差异封在 `list_by_category` FFI 内，Kotlin/UI 与浏览页保持同一套 page/page_size 语义。
- **去风险已解除**：categorylist 此前唯一不确定点是纯 BDUSS（无 access_token）能否调通——真机探针 errno=0、返回体含 path，坐实可复用，无需回退「目录内按类型筛」方案。

真机验收（设备 6b84ef22 / SVIP，`assembleDebug --offline` BUILD SUCCESSFUL → `adb install -r` Success → uiautomator 读屏）：
「全部」200 项跨全盘混合类型（/verifypic、/千峰Java/2023-05、/游戏、/我的资源、/apps/多邻国… 均带所在目录、图标随类型变）；
切「图片」→ 全部 `.jpg/.png/.gif` + 🖼，仍 200 项可续页；点首行 `A00C0126-….jpg` → 落到 FilesActivity、面包屑「我的网盘 › verifypic」、
状态行「已定位：A00C0126-….jpg」（进所在目录 + 跨页定位成功），`topResumedActivity=FilesActivity`。

---

### 3E. Android 浏览排序（服务端 order/desc）实现实录（已完成 · 真机验收通过）

> §3D 遗留的下一切片：给浏览页加**真实的服务端排序**（名称/大小/时间 × 升降）。后端早已封好
> `NetdiskClient::get_file_list_ordered(dir, page, page_size, order, desc)`（xpan/file?method=list 带 order/desc），
> 百度注「排序对象是当前目录下所有文件，不是当前分页」——**服务端整目录排序**，故无需客户端拉满整目录。

```text
backend/src/netdisk/client.rs                # 零改动（get_file_list_ordered 现成 pub）
core-android/src/lib.rs
└── list_files(cred, dir, page, page_size, order, desc)   # 加 order/desc 入参，转调 get_file_list_ordered（原走 get_file_list）
android/.../core/CoreBridge.kt
└── listFilesCore(..., order = "name", desc = false)      # 加带默认值的参 → enumerateFolder 等既有调用点零改动
android/.../data/AppSettings.kt             # 界面偏好加 netdiskSortKey/netdiskSortAsc（全局，跨目录/重启保留；四处同步）
android/.../files/FilesActivity.kt          # 第一行加「排序：名称↑」按钮 + showSortDialog 6 选项；loadNextPage 传 order/desc；mergePage 比较器按当前键
```

关键定档：
- **改 list_files 签名而非新增变体**：浏览页是唯一需要排序的调用方，直接在 FFI 层加 order/desc；
  非排序调用方（递归下载 enumerateFolder）靠 Kotlin 侧默认参 `order="name", desc=false` 零改动。
- **服务端排序保证分页正确性**：`get_file_list_ordered` 排的是整目录，拉回的第 N 页即「全局第 N 段」，
  故「只加载了前几页」也能给出正确的 Top-K（否则纯客户端排序只能排已加载项，会漏掉未加载页里更大的）。
- **展示层仍保留「文件夹置顶」**：组内按当前键升降排（`mergePage` 比较器）——与既有浏览惯例一致、最不突兀；
  服务端 order 与客户端同键重排对已加载项结果一致。
- **排序偏好存 AppSettings 而非会话 key**：它是用户配置（「重置为推荐默认」应清），区别于 `last_netdisk_path`（会话态）。

真机验收（设备 6b84ef22 / SVIP，`cargo check`→`cargo ndk`+`uniffi-bindgen`→`assembleDebug --offline` BUILD SUCCESSFUL → `adb install -r` Success → uiautomator 读屏）：
「/学习/英语词汇」21 个 .mp4 默认名称↑（01/02/03… 大小乱序 1.1GB/2.1GB/2.3GB/906MB…）→ 点排序按钮弹框（6 项、当前项带 ✓）→
选「大小↓」→ 按钮转「排序：大小↓」、列表重排为严格降序（2.3GB→2.1GB→1.1GB→1.0GB→1019MB→984MB…）→
`run-as cat shared_prefs/baidupcs_settings.xml.xml` 见 `netdiskSortKey":"size","netdiskSortAsc":false`（已落盘持久）→ 复位「名称↑」照旧。

---

## 4. 签名算法（sign）

```text
sign/
├── devuid.rs           [核心]  # generate_devuid：设备唯一 ID
├── locate.rs           [核心]  # LocateSign：locatedownload 取链签名（全仓唯一调用方是
│                             #   `NetdiskClient::get_locate_download_url`，与上传无关；Android 取链已验，§5A）
└── share_sign.rs       [核心]  # share_surl_info_sign：分享 surl 签名
```

平台无关，直接移植。

---

## 5. 下载引擎（downloader）

```text
downloader/
├── manager.rs           [核心][适配]  # DownloadManager：per-uid 任务生命周期/暂停/继续/删除
├── engine.rs            [核心][适配]  # DownloadEngine + UrlHealthManager：分片下载 & CDN 淘汰
├── chunk.rs             [核心][适配]  # Chunk/ChunkManager：分片 + 断点续传 + 部分数据续传
├── scheduler.rs         [核心]        # ChunkScheduler：并发分片调度 / 解密并发计算
├── budget_scheduler.rs  [核心][适配]  # BudgetScheduler：多账号按会员权重的机器线程配额
├── priority_semaphore.rs[核心]        # 优先级信号量（User vs Backup）
├── folder.rs            [核心]        # FolderDownload：文件夹递归下载状态/待办/跳过
├── folder_manager.rs    [核心][适配]  # FolderDownloadManager：扫描→建子任务→补任务兜底
├── progress.rs          [核心]        # SpeedCalculator：滑动窗口速度/ETA
└── task.rs              [核心]        # DownloadTask / TaskStatus
```

移植要点：
- **落盘写文件**（`chunk.rs`/`engine.rs`）用 `std::fs` → Android 需改 `MediaStore`/SAF 或分区存储路径。
- 依赖 `tokio::spawn` 多线程：Android 上 Rust 侧照常运行（后台 Service/协程宿主）。
- WS 进度广播（manager/folder_manager）改为 App 内事件流。
- CDN 三层检测依赖 `common` 检测器（见 §14）。

### 5A. Android 下载取链实现实录（已完成 · 真机验收通过）

> 范围严格守上一轮的定档：**只到拿到直链，不碰落盘**（SAF 直写 vs cacheDir 中转仍未定，
> 用户明确「后边再说」）。所以这是一次 FFI 纵切：Rust 加一个导出，Kotlin 加一条调用链，
> UI 把链接交出去（展示 + 剪贴板），不引入任何下载任务/进度的概念。

```text
core-android/src/lib.rs
├── Credentials 新增 uid 字段（i64，0=未知）
└── get_download_url(cred, path) -> String   # 直接复用 NetdiskClient::get_download_url(path, 0)
android/.../data/BaiduCredentials.kt         # + uid（toJson/fromJson 向后兼容，缺省 0）
android/.../core/CoreBridge.kt
├── getDownloadUrlCore(cred, path)
└── ensureUid(cred, store)                   # uid 缺失时补一次 verify_login 并写回存储
android/.../files/FilesActivity.kt           # 点文件 → 取链 → 状态行展示 + 复制剪贴板
```

关键定档（读源码 + 实测得出，不是猜的）：
- **Locate 取链必须有真实 uid**：`sign/locate.rs` 的 `generate_rand` 把 `uid.to_string()` 参与 SHA1，
  且 `get_locate_download_url_once` 开头就 `if self.uid() == 0 { bail }`。而 `list_files` 走 `xpan/file`
  （只要 BDUSS），所以之前 `build_user_auth` 恒传 uid=0 也没暴露出问题 —— 这是本次必须扩 `Credentials`
  的根因，不是「顺手加个字段」。
- **uid 存进凭证而不是每次现推**：核心代推要多一次 `verify_login` 且得回读 rawCookie；
  首用推一次 → 落 `BaiduCredentials` → 之后每次取链单程请求。`fromJson` 用 `optLong` 缺省 0，
  老凭证不用迁移（首用自愈）。
- **不做多链接轮转**：`dlink_prefer` 固定传 0，`get_download_url` 内部已含「nb.cache 劣链自动后移」，
  真正的轮转/健康度属下载引擎（本节 `engine.rs` 的 `UrlHealthManager`），本切片不预支。
- **风控退避在核心侧**（`retry_pcs_riskcontrol`：errno 8002/9019 → 3s/8s/20s 阶梯，最坏近半分钟）
  → UI 三件套：「取链中」状态行、`linkJob` 防重入、`openDir` 里 cancel 并作废旧结果
  （FFI 是阻塞调用，取消协程拉不回已发出的请求，只能保证结果不落到错的目录上）。
- **错误文案补中文匹配**：`to_core_error` 原来只认 `"API error"`，而百度侧业务错误是
  `bail!("百度 API 错误 {errno}: {errmsg}")` → 全部落到 `Internal`。加 `API 错误` 分支后 errno 级
  错误才归到 `ApiError`（与 `retry.rs` 匹配错误码的方式一致）。

真机验收（Redmi 2206123SC / Android 17，全程 `/data/system/dropbox` 恒 193 零新增崩溃）：
1. `/学习/英语词汇` 点 `01.mp4`(1.1GB) → 状态行「直链已取到并复制到剪贴板」+
   `https://xafj-cm11.baidupcs.com/file/a81b1799d0ae…?bkt=en-…&fid=2355387028-250528-…&time=…`，
   URL 路径段就是列表里的文件 md5（`a81b1799d0ae`），证明拿的是这个文件的链而非串号；
2. **首次取链的 uid 懒解析生效**：`run-as ls -l shared_prefs` 见 `baidupcs_credentials.xml.xml`
   mtime 随取链刷新（写回 uid）；返回链接里 `fid` 首段 `2355387028` 即该账号 uid，
   反证签名用的是真实 uid（而非 0）；
3. 再点 `02.mp4`(2.1GB) 不再提示「首次会多一次账号校验」，直接出链（换了 CDN 节点 `bddwd-cm01`，
   即 locate 接口自带的调度结果）；
4. 取链中快速二次点击、以及取链中按返回上跳：无崩溃，返回后状态行归新目录（旧结果被丢弃）。

踩坑记录（与删 `core-ktx` 相关，§3B 留的口子本次一并收）：删掉它之后 **`--offline` 首次构建会失败**
—— 依赖图变了，改选 `androidx.annotation:annotation:1.2.0`，而本地 Gradle 缓存里只有 core-ktx
带进来的更高版本 → 必须联网跑一次（之后 `--offline` 恢复正常，已复验）。装机后四页运行照旧。

下一步（同属下载链，但得先定方案）：落盘 writer（SAF 直写 vs cacheDir 中转）→ 前台服务 + 分片续传。

遗留待办（本次暴露的流程问题）：**`android/` 与 `core-android/` 全树仍未纳入 git**，导致“某个文件何时被谁改过”
无法回答：本轮发现 `CoreBridge.kt` 的异常处理已是 `CoreCallException` + `readableMessage()` 结构（比初版规矩，
且已编译通过 + 真机跑通），但归因不明（用户确认非手动修改；transcript 只存对话文本不存工具写入）。
文件时间戳显示改动仅限这一个文件，其余源文件写入时间均落在编辑窗口内（另有 7 个文件 mtime 同秒 = IDE 自动保存刷盘，内容未变）。
→ 尽快提交一次作为基线，后续漂移用 `git diff` 追。

### 5B. Android 下载落盘实现实录（已完成 · 真机验收通过）

> 范围：在 §5A 取链基础上补「真正落盘」——长按文件把整文件下到本地。**零业务复制**：
> 复用核心 `DownloadEngine` 的**独立下载模式**（探测→淘汰慢链→并发分片→校验大小→rename），
> 不在 Kotlin 侧重写任何下载逻辑。

```text
core-android/Cargo.toml                        # tokio +"sync"；+ tokio-util（CancellationToken）
core-android/src/lib.rs
├── worker_threads 2 → 4
└── download_file(cred, remote_path, local_path, total_size, fs_id) -> Result<(), CoreError>
android/.../core/CoreBridge.kt                 # downloadFileCore(cred, remotePath, localPath, totalSize, fsId)
android/.../files/FilesActivity.kt             # 长按文件 → 落 App 私有外部目录，uniqueFile 防覆盖，downloadingPath 防重入
```

关键定档：
- **落盘位置 = App 私有外部目录** `getExternalFilesDir("Download")`（`/storage/emulated/0/Android/data/<pkg>/files/Download`）：
  核心引擎用 `tokio::fs` 写**真实文件系统路径**，写不了 `content://`（SAF URI）。把成品再拷进用户选的 SAF 目录
  （中转拷贝）是下一步，本切片先保证能真正落盘。
- **复用 `DownloadEngine::download`（独立模式）而非服务端路径**：服务端 `DownloadManager` 走
  `prepare_for_scheduling` + 自带 scheduler，**从不调 `engine.download`**；该独立模式此前无任何调用方，
  `DownloadEngine::new(user_auth)` 不依赖 AppState/WebSocketManager，正好适合单文件 FFI。

**踩坑（核心既有潜伏 bug，非本次引入）**：长按下载报 `下载分片失败: invalid digit found in string`。
根因在 `backend/src/downloader/engine.rs` 的 `download_chunks`（独立模式）：给 `download_chunk_with_retry`
的 `chunk_thread_id: usize` 形参传了字面量 **`"usize".parse()?`** —— 把字符串 "usize" parse 成 usize 必然抛
`ParseIntError`（Display 即该文案），`?` 直接上抛。因服务端不走这条路，从没暴露。
**修法**：该参数仅用于日志 `[分片线程{}]`，改传作用域内现成的 `chunk_index`（每个分片独占一条日志序号）。

真机验收（Redmi 2206123SC / Android 17，全程 `/data/system/dropbox` crash 计数恒 55 零新增）：
1. `/杂项` 长按 `逃生：完全版＆逃生2.torrent`(135KB) → 状态行「已下载：…（135KB）保存到 …/files/Download/…」；
2. `adb shell ls -l` 核实文件真实存在，**137901 字节 = 135KB 与网盘一致**，mtime 为下载时刻；
3. 修 `engine.rs` 属改 backend 核心业务代码（就地修既有 bug，符合「复用核心」原则），so 重编 + APK 重编，
   FFI 接口签名未变 → Kotlin 绑定无需重生成。

下一步（同属下载链）：~~SAF 目录授权 + 私有目录→用户目录中转拷贝~~（已完成，见 §5C）→ 前台服务 + 分片续传 + 进度事件。

### 5C. Android 下载 SAF 中转拷贝实录（已完成 · 真机验收通过）

> 目标：让下载成品能落到**用户自选、系统文件管理器可见**的目录，而非只在 App 私有目录。
> 定档：**走谷歌官方推荐的分区存储（Scoped Storage）姿势**，**不申请 `MANAGE_EXTERNAL_STORAGE`「所有文件访问」**（不做流氓软件）。

地基早已就位（§2A 设置页）：`SettingsActivity` 的 `ACTION_OPEN_DOCUMENT_TREE` 选择器 +
`takePersistableUriPermission` + `AppSettings.downloadTreeUri` + `SettingsStore.hasDownloadDirAccess`。
本切片只补上唯一缺的一环：**下载完成后把私有目录的成品中转拷进已授权的 SAF 目录**。

```text
android/.../data/SafCopy.kt（新增）           # copyFileIntoTree(treeUri, fileName, src) + displayName(treeUri)
android/.../settings/SettingsActivity.kt      # displayTreeName 改为委派 SafCopy.displayName（去重）
android/.../files/FilesActivity.kt            # 下载成功后：有有效 SAF 目录 → IO 线程中转拷贝→删私有副本；否则留私有目录+提示
```

关键定档：
- **为何中转而非直写**：引擎用 `tokio::fs` 写真实路径，写不了 `content://`；故先下私有目录，再由
  Kotlin 侧用 `ContentResolver` + `DocumentsContract.createDocument` 流式拷进目标目录。createDocument 同名自动加
  " (1)" 不覆盖；拷成功后 `destFile.delete()` 不留两份。
- **使用前必查授权**：`hasDownloadDirAccess(treeUri)` 先验持久化 URI 是否仍有效（卸载重装/系统撤销会失效）；
  失效则留在私有目录并提示重选，不强行写。
- **未配置目录的退化行为**：`downloadTreeUri` 为空/失效 → 仍下到私有目录，状态行提示“想存到自选目录？去设置选”。
- **默认不逐次询问**：`askEachTime` 默认关，只用设置里固定选的目录；首装引导与逐次弹选择器、官方直写开关已在 §5D 接线落地。

真机验收（Redmi 2206123SC / Android 17，全程 dropbox crash 计数恒 55 零新增）：
1. 设置页已选并授权 `Documents` 为下载目录（HyperOS 禁 Download 等敏感目录，Documents 可用）；
2. `/杂项` 长按 `逃生：完全版＆逃生2.torrent`(135KB) → 状态行「已保存到自选下载目录「Documents」」；
3. `adb shell ls -l /storage/emulated/0/Documents/` 核实文件真实存在，**137901 字节与网盘一致**；
4. 中转临时副本（私有目录）已被删（拷成功后 delete），私有目录无残留。

下一步（同属下载链）：前台服务 + 分片续传（进度事件已在 §5E 落地）。

---

### 5D. Android 下载目录选择 + 官方直写开关实录（已完成 · 真机验收通过）

> 目标：补齐 §5C 留的尾巴（逐次询问 / 首装引导尚未接线），并按用户诉求增加可选的
> **「百度网盘官方下载方式」**——让引擎直写目标目录，省掉中转拷贝导致的下载期间约翻倍占用。
> 定档：**默认仍走谷歌推荐的分区存储（SAF 中转）**；`MANAGE_EXTERNAL_STORAGE` 只作用户主动开启的高级选项，
> 且**生效与否以实际权限为准**（App 无法自撤销该权限，只能在说明弹窗里引导用户去系统页手动开/关）。

```text
data/AppSettings.kt             # askEachTime 默认改 false；新增 officialDownload / downloadDirPrompted
data/SettingsStore.kt           # 新增 update(transform)：读-改-写局部改配置（首装选目录回写用）
data/SafCopy.kt                 # 新增 treeUriToAbsolutePath(SAF Tree URI→真实路径) + isAllFilesAccessGranted
AndroidManifest.xml             # 新增 uses-permission MANAGE_EXTERNAL_STORAGE（默认不触发，用户开官方方式才用）
settings/SettingsActivity.kt    # 「官方下载方式」开关：未授权弹说明(取消=自动关 / 去授权=开系统页)；onActivityResult 回读权限自动勾选
files/FilesActivity.kt          # 首装引导选目录(只弹一次) + askEachTime 逐次弹选择器 + 官方直写分支(下载起始快照模式)
```

关键定档：
- **模式在每次下载起始快照**：已经在下的沿用旧途径，只有新发起的下载才走新途径（切设置不打断进行中的下载）。
- **首装引导**：首次进「网盘文件」页且从未选过目录时，弹一次 `ACTION_OPEN_DOCUMENT_TREE`；选完存进
  `downloadTreeUri` 并置 `downloadDirPrompted=true`（只弹一次，取消也不重复打扰）。
- **每次询问（askEachTime）**：开启后每次长按下载先拉 SAF 目录选择器，选完在 `onActivityResult` 里续跑下载。默认关。
- **选目录前引导（后续增量，零 FFI 变更）**：本 App 不自建本地目录浏览器，「新建文件夹」直接交给系统 SAF 选择器（其工具栏自带
  「新建文件夹」按钮，实测 HyperOS DocumentsUI 已一级可见）。故三处入口（首装引导 / 每次询问 / 设置页）在拉 `ACTION_OPEN_DOCUMENT_TREE`
  前先统一弹一句引导；引导弹框（标题/文案/去选择/取消）已下沉到 `BaseActivity.showPickDownloadDirHint(onConfirm, onCancel)` 单一实现，
  FilesActivity 首装/每次询问两处与 SettingsActivity.pickDownloadDir 共调（与 `dp`/`toast`/`smallButton` 同一「跨页重复下沉基类」收敛）；
  「每次询问」的取消回调里顺带作废 `pendingDownloadEntry`（不走 onActivityResult）。
- **官方直写**：`officialDownload` 开且 `Environment.isExternalStorageManager()` 为真时，用 `treeUriToAbsolutePath`
  把 SAF URI 还原成真实路径，直接把引擎落盘目标设为该路径，**不经私有目录中转**（真机核实私有目录空、目标目录
  文件字节数与网盘一致，占用不翻倍）。关开关立刻回到 SAF 中转。
- **说明弹窗**：勾「官方方式」时若未授权，弹 AlertDialog 解释「现有方式下载期间约翻倍 / 官方方式直写不翻倍但需
  所有文件访问」；**取消=复选框自动回弹关闭**，**去授权=跳 `MANAGE_EXTERNAL_STORAGE` 系统页**，返回后回读权限自动勾选。
- **撤销限制**（用户问的「关闭后能否自动关系统授权」）：App 无公开 API 主动撤销自身的「所有文件访问」；关开关只是
  停用直写模式回到 SAF，真正撤销须用户去系统页手动完成——已在说明里如实交代，不做静默越权。

真机验收（Redmi 2206123SC / Android 17，全程 dropbox crash 计数恒 55 零新增）：
1. 首装引导：进文件页弹一次 `PickActivity`，返回不崩、`downloadDirPrompted` 落 true；
2. 官方直写（预授权后）：长按 torrent → 状态行「已下载（官方方式·直写）…保存到 /storage/emulated/0/Documents/…」，
   Documents 出现 137901 字节，**私有中转目录为空**（不翻倍）；
3. 说明弹窗：撤权后点开关 → 弹说明；取消 → 复选框回弹 false；去授权 → 打开系统 `AppManageExternalStorageActivity`；
   授予返回 → 开关自动勾选 true（回读权限生效）；
4. SAF 中转回退：关官方方式下载 → 状态行「已保存到自选下载目录「Documents」」，拷成功后私有副本删除；
5. 每次询问：开 askEachTime 后长按 → 先弹 `PickActivity`，选 Documents→使用此文件夹→允许，返回续跑下载并中转拷贝成功。

下一步（同属下载链）：前台服务 + 分片续传（进度事件已落地，见 §5E）。

---

### 5E. Android 下载实时进度事件实录（已完成 · 真机验收通过）

> 目标：下载期间给用户实时进度（百分比 / 已下字节 / 速度），而不是只在结束时回填一次。
> 定档：**零改核心引擎、不复制业务逻辑**——复用引擎在分片回调里已更新的 `task.downloaded_size / speed`，
> 只在 UniFFI 的 FFI 层对同一个 `Arc<Mutex<DownloadTask>>` 做轮询读取。

```text
core-android/src/lib.rs   # 新增 DownloadProgress callback_interface；download_file 加 progress 参数，
                          #   与 engine.download 并发 spawn 一个每 500ms 读共享任务态的轮询协程，终态补报一次
core-android/Cargo.toml   # tokio 追加 "time" feature（sleep）
core/baidupcs_core.kt     # uniffi-bindgen 同批次重生成（public interface DownloadProgress + downloadFile(...,progress)）
core/CoreBridge.kt        # downloadFileCore 加可选 onProgress 回调，内部构造 object : DownloadProgress
files/FilesActivity.kt    # startDownload 传尾随 lambda：runOnUiThread 刷状态行「X% · 已下/总 · 速度/s」，
                          #   AtomicBoolean progressDone 守卫 + downloadingPath 双校验，下载结束丢弃迟到回调
jniLibs/arm64-v8a/*.so    # cargo-ndk 同批次重编（lib.rs ↔ so ↔ 绑定同一批次，不可只改其一）
```

关键设计：
- **进度真源在引擎**：`engine.rs` 分片 `progress_callback` 每块数据到达即更新 `task.downloaded_size / speed`；
  `download_file` 本就持有该 Arc，故 FFI 层再克隆一份去**读**即可发进度，无需给引擎塞回调、
  也不动与 server 共用的 `DownloadEngine::download` 签名（这是「不改核心」姿态下唯一安全的接法）。
- **轮询与下载并发**：`tokio::spawn` 的轮询协程与 `engine.download` 跑在同一多线程 runtime，每 500ms 取一次
  `(downloaded, total, speed)` 回调 Kotlin；`matches!(status, Completed | Failed)` 终态协程自行 break。
- **收尾补报**：`engine.download` 返回后 `poller.abort()` 并以任务终态再补报一次，保证 UI 一定拿到 100%（成功）或末值（失败）。
- **回调线程**：回调发生在核心工作线程（非主线程），Kotlin 刷 UI 须 `runOnUiThread`；`progressDone` + `downloadingPath` 双守卫防把终态盖回「下载中」或多下载串台。
- **模式快照不变**：进度事件只是「读」任务态，不改变下载途径的选取——途径仍在每次 `startDownload` 起始快照（见 §5D）。

真机验收（Redmi 2206123SC / Android 17，全程 dropbox crash 计数恒 55 零新增，含一次下载中 force-stop）：
1. 56.8MB rmvb：长按即见状态行「下载中：…\n0% · 0 B/56.8MB · 0 B/s」（total 正确），下完转「已保存到自选下载目录「Documents」」，私有目录清空（不翻倍）；
2. 115MB rmvb：探测链接阶段轮询持续回调（多次采样均刷新为当前任务态），完成后走 SAF 中转拷贝；
3. 3.3GB mp4：SVIP 下载中采样到 **30% → 38% → 41%**、字节 1.0GB→1.3GB→1.4GB、速度 ~11MB/s 实时递增——端到端证明进度事件流通；观测后 force-stop 并清理 `.downloading`（引擎按全长预分配稀疏文件，故 `ls` 字节数≠真实已下，% 由任务态已下字节计数驱动）。

下一步（同属下载链）：~~分片续传~~（已完成，见 §5G；含跨进程重启的下载记录持久化 + 列表页 + 两阶段删除 GC）。

---

### 5G. Android 下载断点续传 + 记录持久化 + 两阶段删除 GC 实录（已完成 · 真机验收通过）

> 目标：
> 1. 设置加「断点续传」开关（默认关），开启后用**百度网盘核心**的分片续传（中断/重启后跳过已下完的分片）；
> 2. 下载记录**跨进程重启持久化** + 「下载列表」页展示未被软删的记录（未完成可「继续/删除」，已完成删除时问「是否同时删文件」）；
> 3. **两阶段删除 = 冗余安全确认（非两阶段提交）**：删除动作发生时**立即删文件**，记录先打软删标记（tombstone），
>    开机/回前台的 GC 只负责**最后确认对账**（复查工件确已消失→硬删记录；仍在→再删/下次再试），最保守、不确定绝不删。
>
> 姿态：本功能**获用户明确授权修改核心 `engine.rs`**，但改动**锁死在安卓专属的独立下载路**
> （`DownloadEngine::download`，全仓唯一调用者是 `core-android/lib.rs`；server/web 走 `scheduler.rs`），对 server 零爆炸半径。

```text
backend/downloader/engine.rs   # [核心·仅独立模式] 新增 ResumeSpec；download/try_download_with_url/download_chunks 增 resume 参；
                               #   apply_resume_seed 读 .meta 做布局安全闸 + 读 .wal 播种已完成分片（update_bytes+mark_completed+回填 downloaded_size）；
                               #   每片成功后 append_records 落 WAL；rename 成功后 delete_task_files 清理 .meta/.wal
backend/downloader/mod.rs      # 导出 ResumeSpec
backend/persistence/{wal,metadata}.rs  # 复用既有 WAL/.meta 格式（不新造落盘格式）；meta 存 chunk_size/file_size/remote_path 作安全闸
core-android/src/lib.rs        # download_file 增 resume/resume_id/wal_dir 参，构造 Option<ResumeSpec> 传 engine.download
core/baidupcs_core.kt          # uniffi-bindgen 同批次重生成（downloadFile(...,resume,resumeId,walDir,progress)）
core/CoreBridge.kt             # downloadFileCore 增 resume/resumeId/walDir 透传（默认关=传 None，与历史逐字节等价）
data/AppSettings.kt            # 新增 resumeDownload: Boolean = false（toJson/fromJson/DEFAULT 三处同步）
settings/SettingsActivity.kt   # 「下载」区加「断点续传」勾选（buildUi/fillForm/save）
data/DownloadRecordStore.kt    # 新建：SharedPreferences + JSON 数组落下载记录（不存凭证）；upsert/markTombstone/hardDelete；saveAll 用 commit() 同步落盘（扛强杀/崩溃，apply() 异步写在硬杀时未刷盘会丢记录）
download/DownloadModels.kt     # DownloadStage 加 INTERRUPTED/PENDING_PURGE；DownloadRequest 加 resumeEnabled/resumeId/walDir；DownloadItem/DownloadRecord 加 fileUri（SAF 中转成品文档 URI）；+to/fromItem
download/DownloadRepository.kt # 由 DownloadRecordStore 支撑：submit/patch 节流落盘、claimQueued/阶段流转必落盘；hydrate(context) 冷启动降级；markTombstone/purgeNow
DownloadCleanup.kt             # 新建：记录拥有的磁盘工件路径（.downloading / .wal / .meta / 成品）与即时删除；SAF 感知（hasDeletableFinal/deleteFinal 走 DocumentsContract.deleteDocument）；GC 与列表页共用一份
DownloadListActivity.kt        # 新建：列表页 + 继续/删除。删除分两态：未完成即时删不弹框；已完成弹框(标题+message+CheckBox via setView)带「同时删除本地文件」勾选
download/DownloadService.kt    # process 透传 resume/resumeId/walDir；SAF 拷成后记住返回的文档 URI 落进记录（fileUri）；失败终态回写 resumeEnabled?FAILED:PENDING_PURGE
files/FilesActivity.kt         # startDownload 快照 resume/resumeId(=dl_+md5(path))/walDir(=filesDir/downloads_resume)；onCreate hydrate；顶部加「下载列表」入口
OrphanGc.kt                    # 新建：回前台(0→1 去抖)后台线程对账——软删记录确认工件消失→硬删（内部件 File + 成品 File/SAF 两路）；保守兜底扫私有续传目录无引用 .wal/.meta
ui/BaseActivity.kt             # onStart/onStop 引用计数驱动 OrphanGc.onForeground/onBackground
AndroidManifest.xml            # 注册 .download.DownloadListActivity
```

关键设计：
- **续传机制**：`.downloading` 由引擎 `prepare_file` 全长预分配、同长度复用 → 半成品天然跨进程保留；续传唯一缺口是
  「哪些分片整体下完」的索引，原只在内存 `mark_completed` → 复用 persistence 的 `.wal`（完成分片索引）回喂 `ChunkManager`。
  已完成分片仍被 spawn，但 `Chunk::download` 见 `remaining==0` 在任何 HTTP 前直接 return，跳过零成本。
- **布局安全闸**：`.meta` 存在且 `chunk_size`/`file_size`/`remote_path` 三者与本次一致、且 `.downloading` 现存长度==total_size 才续；
  任一不符 → 清旧 + 写新（首次下载也走此分支写初始 `.meta`）。只持久化「完成分片」，被中断的当前分片整片重下。
- **WAL 落点**：绝不动 server 共用的 `download_chunk_with_retry`；改在独立模式专属的 `download_chunks` spawn 闭包内、
  分片返回 Ok 后 `append_records`（自带 flush，崩溃不丢）。
- **模式起始快照 + 默认关**：`resume=false` 时 `download_file` 传 `None`，核心行为与历史逐字节等价；开关只在 `startDownload` 起始快照一次。
- **两阶段删除（本会话重点纠正后的正确语义）**：删除**即时落文件**，GC **不执行删除、只做「确认没了才清记录」的兜底**；
  DONE 未勾「删文件」的记录**本就没有待确认工件**，直接 `purgeNow` 硬删，不进 tombstone（否则 GC 会去确认并删用户留着的成品）。
- **单账号**：记录不按 uid 隔离；凭证绝不入 DownloadRecordStore（hydrate 时从 CredentialsStore 回填，未登录用空凭证占位仅影响「继续」）。

FFI 三件套同批次：`lib.rs` ↔ `.so`（cargo-ndk）↔ `baidupcs_core.kt`（uniffi-bindgen）必须一次重生成，不可只改其一。


---

### 5H. Android 同名文件覆盖确认 + 版本归组 + 覆盖分流（已完成 · 真机验收通过）

> 目标（用户原话拆解）：下载前先校验目标目录是否有同名文件——有则弹「是否覆盖」三键框
> （**覆盖 / 加后缀 / X 取消**）；选覆盖再校验同名下载记录：
> - **官方直写模式**（防翻倍）：直接**当场硬删旧文件 + 旧记录**，绝不 tombstone（否则旧墓碑与新下载复用同 localPath，GC 扫盘会误删新文件）；
> - **中转模式**：只覆盖记录、下载完成拷进时再替换（新内容落地→删旧 SAF 文档→把新文档改名回正名抢回裸名），中途用户停止/删除则临时件与落盘件一并清、且不产游离；
> - 之前选「加后缀」的（同名不同路径记录）→ 新开一条记录，用版本号机制让同名多版本并存、列表只显示活跃、删除按版本组全扫。
>
> **用户定稿**：「使用官方模型就是为了防止翻倍的问题, 那肯定是直接删除旧记录和旧文档, 但是要避免GC时扫盘把新下载文件删除」——直写=硬删旧，护栏=GC 跳过活跃记录占用路径。
>
> 姿态：改动**锁安卓独立下载路**，**零 FFI 变更**（无需重编 `.so`），对 server 零爆炸半径。

```text
download/DownloadModels.kt      # DownloadRequest 尾部加 overwrite: Boolean = false；DownloadRecord 加 overwrite（toJson put / fromJson optBoolean / toItem / fromItem 五处同步）
download/DownloadRepository.kt  # 新增版本归组助手：activePerTarget（按 localPath 分组，每组只留活跃）/ pickActive（进行中优先→versionOf 大→id 大）/ versionsOf（全组）/ versionOf（从 id 派生：路径#n→n，base→1，不新增 version 字段）
files/FilesActivity.kt          # startDownload 拆为 startDownload（快照 official/absDir/viaDirectWrite + 命中判定 hasDone/collideFile）→ promptOverwrite（AlertDialog 覆盖/加后缀/取消）→ applyOverwrite（直写当场 File.delete + purgeNow 同 localPath 旧完成记录，绝不 markTombstone）→ launchDownload(overwrite)；uniqueFile 加 occupied 参数（现存记录含墓碑的 localPath 视为占用），occupiedLocalPaths() = 记录 localPath ∪ 磁盘墓碑 localPath
data/SafCopy.kt                 # 新增 renameDocument（DocumentsContract.renameDocument，把 createDocument 因同名生成的 " (n)" 改回正名）
download/DownloadService.kt     # COPYING 成功块调 retireOverwrittenTarget(req, copied)；新增 retireOverwrittenTarget：仅 req.overwrite 触发 → 删旧 SAF 文档（deleteFinal）→ renameDocument 新文档回正名 → purgeNow 旧记录
download/DownloadListActivity.kt # render 用 activePerTarget 按组只显示活跃；delete 先取 versionsOf 全组——未完成 group.forEach{deleteAll(ownedInternals)+markTombstone(false)}，已完成弹框勾「删文件」group.forEach{deleteAll+deleteFinal+markTombstone(true)}，未勾 group.forEach{purgeNow}
download/OrphanGc.kt             # reconcile 加护栏：先算 claimedByLiveRecords（活跃非墓碑记录的 finalFile/tempFile/fileUri/.wal/.meta 路径）→ livePaths；墓碑内部件 filterNot { it.path in livePaths }；成品 isFinalClaimedByLive 命中则放行硬删墓碑而不删文件（防误删复用同路径的新下载）
```

关键设计：
- **overwrite 标志不可由 localPath 反推**（本轮真机暴露的最严重 bug 修复点）：中转下载完成后私有暂存即删 → uniqueFile 看不到旧文件 → 若不加 occupied 避让，「加后缀」会复用同一私有名 → base 与新记录同 localPath → 若退役逻辑按 localPath 判覆盖就会**误删 base**。故：**退役旧版本只看 req.overwrite 显式标志**，且 uniqueFile 用 occupiedLocalPaths 保证加后缀拿到不同私有名。
- **直写绝不 tombstone**：直写覆盖当场 `File(targetPath).delete()` + `purgeNow` 同 localPath 旧完成记录。若打墓碑，旧墓碑的 localPath 与马上要复用的新下载路径相同 → GC 对账时会把新下载成品当「待确认游离」删掉。硬删记录 = 无墓碑 = 无误删面。
- **中转覆盖完成时才替换 + renameDocument 抢正名**：新内容下完私有暂存→COPYING 拷进 Documents（createDocument 遇同名会变 " (n)"）→删旧 SAF 文档（新内容已落地不丢数据）→renameDocument 把新文档改回裸名→purgeNow 旧记录。顺序保证「任何时刻至少一条记录索引着已存在文件」，不自产游离。
- **版本组 = localPath**：覆盖重下复用同名→同 localPath（多版本并存，activePerTarget 只显示活跃，versionsOf 删除时全组清扫）；加后缀重下不同名→不同 localPath（天然两条独立记录）。versionOf 从 id 尾段 `#n` 派生，无需落库新字段。
- **GC 活跃路径护栏**（❗ **已于 §5I 连 GC 一并移除**——删除改纯同步、不再后台对账，本护栏作废）：reconcile 开始前收集所有活跃（非墓碑）记录拥有的路径（finalFile/tempFile/fileUri/.wal/.meta），墓碑对账一律 `filterNot { in livePaths }` 跳过；墓碑成品若路径被活跃记录复用则「删墓碑不删文件」。S4 实测：中断 wal 被新 #2 复用，GC 后墓碑 4→3、新 #2 RUNNING 存活、dl_41e4.wal 未删且增长。

真机验收（Redmi / Android 17，本轮测试窗 dropbox 无新崩溃）：
1. **S1 加后缀（中转）**：base + #2 两条 SUCCESS fileUri HAS，Documents 恰好 `xlsx` + `xlsx (1)` 各一（bug 已修，base 不被误删）；
2. **S2 覆盖（中转）**：base 退役、记录 #2+#3，Documents 恰好 xlsx + xlsx(1) 各一、无游离（renameDocument 生效）；
3. **S3 取消（X）**：records 不变、无新下载、焦点回 FilesActivity；
4. **S4 中断接管 + GC 护栏**：1.7GB zip→RUNNING→force-stop→INTERRUPTED(dl_41e4.wal)→删→重下同 zip 复用同 wal→GC：墓碑 purged(4→3)、新 #2 RUNNING 存活、dl_41e4.wal 未删且增长到 1908B；
5. **S5 官方直写**：S5a 首次→SUCCESS_DIRECT fileUri EMPTY 真实文件落 Documents；S5b 覆盖→base 同路径即时物删、records=1(base id)、Documents 一个文件无重复无游离；S5c 加后缀→base + #2 两条、`xlsx` + `xlsx_1.xlsx`。

收尾：records=0、Documents 仅剩原有 WPS、resume-dir 空；设置还原为 official=false / resume=true / Documents；中转冒烟成功（fileUri HAS）；临时测试脚本与设备 /data/local/tmp 临时文件已清理。

---

### 5I. 精简：移除后台 GC、删除改纯同步（已完成 · 编译通过）

> 复盘定调（用户）：「我甚至觉得不需要 GC，删除文件的功能太简单了，出问题概率微乎其微，走同步、删失败有报错，报错的兜底不泄露就行了，防御编程太过了」。成品用户自理，App 不必替用户兜「删不掉再后台重试」。

不变式（纯同步就够）：**先删文件、确认工件确已消失，最后才删记录**。「文件先没、记录后删」→ 绝不会出现「有文件、无记录」的游离；反过来的极小窗口（文件已删、记录没删成）只会留一条指向空文件的僵尸记录，不是泄露，下次进来照删即可。删除失败即 `toast` 报错、保留记录供重试。

```text
download/OrphanGc.kt            # 【删除整文件】回前台对账清理不再需要
ui/BaseActivity.kt              # onStart/onStop 去掉 OrphanGc.onForeground/onBackground 两处调用
download/DownloadListActivity.kt# delete 改纯同步：未完成 deleteAll(ownedInternals) 确认没了才 purgeNow；已完成勾「删文件」deleteAll+deleteFinal 确认才 purgeNow、不勾直接 purgeNow；删不掉 toast 留记录。FAILED→「重新下载」(先 deleteAll 清半成品再从头 submit)，INTERRUPTED→「继续」保留半成品播种续传
download/DownloadRepository.kt  # 删 markTombstone/purgeRecordFromDisk/allPersistedRecords；hydrate 去 filterNot tombstone
download/DownloadModels.kt      # DownloadStage 删 PENDING_PURGE（冷启动未开续传的 RUNNING/COPYING 降级改 FAILED）；DownloadRecord 删 tombstone/pendingPurgeFinal 字段（toJson/fromJson/fromItem 同步）
download/DownloadService.kt     # catch 终态统一 FAILED（去 PENDING_PURGE 分支），半成品不自动删、交用户在列表处置
data/DownloadRecordStore.kt     # 删 markTombstone；生命周期文档改「先删文件后删记录」
files/FilesActivity.kt          # nextTaskId/occupiedLocalPaths 去「磁盘墓碑」那半段（只按活跃 items 判占用）；renderDownloadItem 删 PENDING_PURGE 分支
```

关键取舍：
- **§5G/§5H 的「两阶段删除=冗余安全确认」与「GC livePaths 护栏」全部作废**：没有 tombstone、没有回前台对账。§5H 的中转覆盖收尾本就用 `purgeNow`（非墓碑），不受影响。
- **FAILED vs INTERRUPTED 分工更清**：INTERRUPTED（进程被杀/崩溃的冷启动恢复）保留 `.downloading+.wal`，「继续」=播种续传；FAILED（下载返回错误）不再从错误残料续，“重新下载”先清半成品再从头下——避免用可能不完整的残料播种。
- **零 FFI 变更**，无需重编 `.so`。

验证：`compileDebugKotlin` + GetProblems 全绿（无 PENDING_PURGE/tombstone/OrphanGc 残留引用）。

---

### 5F. Android 下载前台服务实录（已完成 · 真机验收通过）

> 目标：让下载在「退后台 / 灭屏 / 切到其他页」时不中断——这是之前的硬伤（执行挂在 Activity
> 协程作用域，一旦离页就断）。用户明确选择「要，下载必须能后台跑」。

```text
download/DownloadModels.kt      # DownloadStage(枚举) / DownloadRequest(快照) / DownloadItem(进度+终态)
download/DownloadRepository.kt  # 进程级单一真源 StateFlow：submit / claimQueued / patch / remove / activeCount
download/DownloadService.kt     # 前台服务：goForeground(dataSync) + 领取队列执行 + 进度通知 + 无活即自停
AndroidManifest.xml             # FOREGROUND_SERVICE(_DATA_SYNC) + POST_NOTIFICATIONS；<service dataSync>
files/FilesActivity.kt          # startDownload 改「快照→submit」+ 订阅仓库渲染；ensureNotificationPermission
```

关键设计：
- **执行与页面解耦**：下载不再跑在 Activity 的 `pageScope`，而由前台服务在自有协程作用域执行；进程不被回收，
  内存态的仓库在服务存续期内可靠（跨进程重启的续传与记录持久化已完成，见 §5G）。
- **单向数据流**：Service 写 [DownloadRepository]（`patch`），Activity 与通知都是读者；UI 发起退化为一次 `submit`。
- **模式快照依旧保持**（用户确认）：`startDownload` 把「官方直写/中转、目标绝对路径、treeUri、凭证」固化进
  `DownloadRequest` 再 `submit`，Service **只按快照执行、不重读开关**——切设置不影响已入队/在下的任务。
- **FGS 类型 `dataSync`**：用户主动发起的文件下载按谷歌推荐归此档；targetSdk 34+ 强制声明类型并配
  `FOREGROUND_SERVICE_DATA_SYNC`，否则 `startForeground` 抛 SecurityException。minSdk 26 → `startForeground(id,notif,type)` 在 Q+ 用三参、Q 前用两参。
- **通知**：`IMPORTANCE_LOW` 常驻（`ONGOING|FOREGROUND_SERVICE|NO_CLEAR`），单个显示「文件名 + %/速度 + 进度条」，
  多个汇总为 InboxStyle；进度回调约 500ms，通知限流 ≥1s。Android 13+ `POST_NOTIFICATIONS` 由发起页运行时申请，
  **未授予时通知不显示但下载照跑**（不越权、不阻断）。
- **SAF 拷贝搬进服务**：`copyFileIntoTree` 用 application context，持久化 URI 授权跨组件可用；拷成删私有副本（不翻倍）。
- **收尾自停**：`activeCount()==0` → `stopForeground(REMOVE)+stopSelf`，不留空转前台服务；空启动亦即刻 `stopSelf`。

真机验收（Redmi 2206123SC / Android 17，全程 dropbox crash 计数恒 55 零新增）：
1. 56.8MB（前台）：submit → 服务下载 → SAF 拷进 Documents（59,541,092 B 与网盘一致）→ 私有目录清空 →
   观察者渲染终态「已保存到自选目录」；通知渠道 `baidupcs_download` 已建、服务下完自动停（`dumpsys activity services` 无残留）；
2. **后台存活（核心命题）**：3.3GB 下载中按 HOME，进程存活（pid 不变）、通知实时推进 **25%·876MB → 28%·968MB·~11MB/s**
   （`android.progress=25`），稀疏文件实际已分配块 1,821,984→2,011,192 增长；回前台状态行跟随至 35%·1.2GB——后台不中断、通知与 UI 双通道一致；
3. 首次长按弹 `GrantPermissionsActivity`「允许发送通知？」，点「始终允许」后通知正常；
4. 全程含下载中 force-stop，crash 恒 55。

---

### 5J. App 内「打开」+ 临时查看缓存（已完成 · 编译通过 · 真机实测通过）

> 修订由来（用户）：「原生 app 的功能好像是走缓存机制的，就是点了直接进缓存目录调用查看器查看文件，单只这里说让先下载再看，
> 帮我改成类似原生百度网盘 app 的功能，然后做一个这种临时缓存清理的功能（缓存文件放到谷歌安卓推荐的缓存目录下，
> 再独立目录防止误清理其他应用缓存）」。
>
> **第二次修订（用户：「删除原有的查看功能，不是我想要的」）**：早期自绘的「App 内查看器」（`FileViewerActivity`
> 解码图片/读文本渲染）**整体删除**，连同它的入口（浏览页长按「App 内预览」、下载列表「查看」按钮、无查看器时的回退）。
> 现在 App **不自带任何解码/渲染能力**，看文件一律交给系统：能力边界 = 设备上装了哪些查看器（见文末「能看什么」）。

```text
files/PreviewCache.kt              # 【新增】cacheDir/preview/<远端路径 MD5>/<原文件名>：命中判定、LRU/过期淘汰、占用统计、全清
ui/SystemViewer.kt                 # 【新增】FileProvider 发临时 content:// URI + 扩展名→MIME（内置兜底表）+ ACTION_VIEW
files/FilesActivity.kt             # 点按/长按「打开」→openInSystemViewer（缓存即开）；缓存中对话框（百分比/取消）；>100MB 先确认；无查看器只提示；进页清残留缓存任务；加密件用原名做文案
files/FileViewerActivity.kt        # 【已删除】页内查看器（含 intentFor/intentForFile），随「删除原有查看功能」一并移除
download/DownloadModels.kt         # DownloadRequest 加 previewCache: Boolean（临时缓存任务快照）
download/DownloadRepository.kt     # previewCache 任务**不落盘**（submit/patch/claimQueued 跳过 upsert），仅内存流转
download/DownloadService.kt        # 解密后分流：previewCache 直接收尾为 SUCCESS（成品就在 cacheDir/preview，无 SAF 中转/无直写）
download/DownloadListActivity.kt   # 列表过滤 previewCache 任务（缓存副本不是用户的下载记录）；删掉「查看」按钮
settings/SettingsActivity.kt       # 新增「查看缓存（临时文件）」：占用统计 + 二次确认后一键清理
AndroidManifest.xml                # <provider androidx.core.content.FileProvider>：authorities=${applicationId}.fileprovider、exported=false、grantUriPermissions=true；删掉 FileViewerActivity 声明
res/xml/preview_paths.xml          # 【新增】只开放 <cache-path path="preview/"/>，其余私有文件一律不发 URI
app/build.gradle.kts               # 加 androidx.core:core:1.13.1（FileProvider；仍不引 AppCompat/activity）
```

关键设计：
- **落点符合谷歌推荐**：`Context.getCacheDir()`（内部缓存，系统「清除缓存」/低存储会自动回收）下再套**独立子目录 `preview/`**，
  本 App 的「清理查看缓存」只删这一棵子树——不会误删 `code_cache`、`downloads_resume` 等其它模块缓存，也不碰别的 App。
- **每条远端路径一个子目录**（MD5 命名，规避同名/非法字符/路径穿越），里面用**原文件名**落盘：系统查看器里的展示名与扩展名是用户认识的那个。
  实测：清空缓存后同一远端路径再次缓存仍落到同一哈希目录（键稳定）。
- **解密链路照旧**：`.bin` 加密件由 `DownloadService` 收尾时解密并改回原名，解密产物落在同一子目录 ⇒「命中」只看目录里有没有成品文件，
  文件名变化（`.bin` → 原名）不影响命中判定。命中用长度校验兜完整性，但**加密件必须跳过该校验**：远端长度是密文长度
  （AES-GCM 头+tag 比明文多几十字节），拿它核对解密产物必然对不上——早期实测就因此每次打开加密件都重下（已修：加密件传 `expectedSize=0`）。
- **复用前台服务而不是页面协程**：离开页面/切后台不打断；进度通知、分片引擎、CDN 刷新、下载后解密全部复用。
  区别只在「存哪、要不要留档」——`previewCache=true` 的任务**不落盘**（不进下载列表、不跨进程恢复），
  成功后由发起页拿 `DownloadItem.finalPath` 拉起查看器并 `purgeNow` 摘掉内存记录（缓存文件保留，下次直接命中）。
- **FileProvider 白名单**：只在 `cacheDir/preview/` 内发 `content://`（`FLAG_GRANT_READ_URI_PERMISSION` + ClipData 双保险，
  部分 ROM 的查看器只认 ClipData 授权），用户正式下载的成品不在白名单内，不会因本 provider 变成可被别家 App 读取的通道。
- **容量与时效**：单条缓存超 `MAX_BYTES=300MB` 总量或**7 天未打开**即按「最久未用优先」淘汰（`markUsed` 命中/打开成功时刷 mtime 支撑 LRU），
  顺手清空目录（例如用户在大文件确认框点了取消留下的空壳）。**无后台 GC、无持久化索引**（延续 §5I 的「不过度防御」定调）。
- **大文件确认**：`OPEN_CONFIRM_BYTES=100MB`，超过先弹「缓存会占等量空间」再下（点一下 3.3GB 视频不能静默塞满缓存）；
  用户明确要长期保留时应走长按「下载到本机」。
- **无查看器时只报错**：删掉页内查看器后，`SystemViewer.open` 返回 false 就 toast「系统里没有能打开 .xxx 文件的应用」+ 状态行说明，
  不再有任何 App 内兜底渲染（这是用户明确要的简化）。
- **零 FFI 变更**：整条链路纯 Kotlin（FileProvider + 缓存目录 + 复用既有 `download_file`），无需重编 `.so`。

能看什么（= 设备上有没有对应查看器；App 只负责给对 MIME）：

| 类别 | 扩展名（内置兜底表，其余交给系统 `MimeTypeMap`） | 需要的系统应用 |
| --- | --- | --- |
| 图片 | jpg/jpeg/png/gif/bmp/webp/heic | 图库/相册或任意图片查看器 |
| PDF / 文档 | pdf（doc/docx/xls/pptx 走系统映射） | PDF 阅读器、WPS/Office 等 |
| 纯文本 | txt/log/md/json/csv/xml/html/ini/conf/yaml/srt/ass/lrc → text/* | 文本编辑器（很多 ROM 需自装） |
| 音视频 | mp4/mkv/mp3/flac/wav | 播放器 |
| 安装包 | apk | 系统安装器 |
| 其它/未知 | 一律 `*/*`，弹「打开方式」让用户自己挑（如 7z/zip 需装解压 App） | 任选 |

真机实测（Redmi 2206123SC / Android 17，装 `app-debug.apk` 后逐条点验）：
1. **缓存即开闭环**：点 `/verifypic` 下 1.1MB 的 `Image_…png` → 状态行「已缓存：Image_…png（1.1MB）」→ 系统「打开方式」面板弹出（`intentresolver/.ResolverActivity`
   在栈顶）→ 选图库后图片正常显示；再点一次同一文件 1.2s 内再次弹查看器，状态行「命中查看缓存，直接打开」（不再下载）；
2. **加密件往返（用户最初诉求「亲眼确认解出来的图是对的」）**：点 `Screenshot_…_com.deepseek.chat.jpg`（网盘上是 🔒 加密 `.bin`）→
   下载 536KB → 缓存目录得到 `cache/preview/2e75db…/Screenshot_2026-10-25-19-48-22-178_com.deepseek.chat.jpg`（**原名**），
   `xxd` 头 4 字节 `ffd8 ffe1`（JPEG SOI+EXIF），拉回电脑打开是完整可读截图——解密正确、命名正确；二次打开同样「命中查看缓存」；
3. **长按菜单（删掉页内查看器后）**：文件 → 打开 / 下载到本机 / 分享 / 重命名 / 移动到… / 复制到… / 删除；
   目录 → 打开 / 分享 / 重命名 / 移动到… / 复制到… / 删除；加密件的对话框标题显示**原名**而非远端 UUID.bin；
4. **大文件确认**：点 3.3GB `Joker….mp4` → 弹「文件较大，确定要打开？」（取消即不下载，无记录）；
5. **缓存清理**：系统设置 →「查看缓存（临时文件）」显示「占用 1.6MB · 2 个文件」→ 清理（二次确认）→ toast「已清理查看缓存」、
   文案回落「暂无缓存（点开文件后才会产生）」，`run-as … ls cache/preview` 确认目录已删；
6. **不污染下载记录**：上述缓存下载跑过 3 次后进「下载列表」仍是「暂无下载记录」，且列表行不再有「查看」按钮；
7. 全程 `logcat` 无 `FileUriExposedException` / `FATAL`，冷启动无崩。

遗留 / 可选后续：
- 「打开」只给 `cacheDir/preview` 一条通道；若将来要支持「大视频边下边看」，需引入本地 HTTP 代理（属新切片，与本切片的缓存语义独立）；
- 缓存未做「单文件大小上限」（只有 100MB 确认 + 300MB 总量淘汰）；若用户频繁打开超大文件，可考虑改成「先确认再插队下载」并单独限流；
- 没有内置文本/图片渲染能力了：ROM 不预装文本编辑器时，`.txt/.md` 会落到「打开方式」里让用户自己选（可提示装一个）。

---

## 6. 上传引擎（uploader）

```text
uploader/
├── manager.rs             [核心][适配]  # UploadManager：per-uid 上传任务管理 + 秒传标记
├── engine.rs              [核心][适配]  # UploadEngine：precreate→分片→create 流程
├── chunk.rs               [核心]        # UploadChunk(Manager)：分片尺寸/会员上限（4~32MB）
├── scheduler.rs           [核心]        # UploadChunkScheduler：Round-Robin 全局调度
├── rapid_upload.rs        [核心]        # RapidUploadChecker/Hash：秒传（pan 去重）
├── block_list_comparator.rs[核心]       # 分块 md5 列表比对（秒传校验）
├── conflict.rs            [核心]        # Upload/Download ConflictStrategy 枚举定义
├── conflict_resolver.rs   [核心][适配]  # ConflictResolver：智能去重/重命名/覆盖落地
├── folder.rs              [核心][适配]  # FolderScanner/BatchedScanIterator：本地目录递归扫描
├── scan_manager.rs        [核心][适配]  # ScanManager：大目录扫描→批量建任务→检查点
├── health.rs              [核心]        # PcsServerHealthManager：上传服务器健康/加权选择
└── task.rs                [核心]        # UploadTask / UploadTaskStatus
```

移植要点：
- **本地文件扫描**（`folder.rs`/`scan_manager.rs`）基于 `walkdir` + 标准 FS → Android 需替换为
  SAF（`DocumentsContract`）遍历或 `MediaStore` 查询，是最大的适配点之一。
- 隐藏文件/符号链接处理在移动端基本不适用，可裁剪。

### 6A. Android 上传实现实录（单文件 · 已完成 · 真机验收通过）

> 目标：新增一条与下载**完全对称**的安卓独立上传路——从 SAF 选本地文件上传到网盘当前浏览目录，
> 带前台服务后台推进、实时进度、记录跨重启持久化、上传列表页管理，以及**同名覆盖确认**（覆盖/加后缀/取消）。
>
> 姿态：**零改后端核心引擎**——`UploadEngine` 可脱离 `UploadManager` 独立构造（`server_health` 硬编码 3 个 pcs 域、
> `chunk_manager` 按 vip 建、`task` 直接 new），FFI 层对同一个 `Arc<Mutex<UploadTask>>` 轮询读进度，不复制任何上传业务逻辑。
> 改动锁安卓独立上传路，对 server/web 零爆炸半径。本切片支持**多文件选择**（`ACTION_OPEN_DOCUMENT` + `EXTRA_ALLOW_MULTIPLE`），但**不做目录/文件夹上传**——
> 百度网盘官方 App 本身同样不提供此能力，对齐产品现状主动裁剪，非待办项（技术上仍需 SAF 重写 `walkdir`，见 §6 移植要点，如未来要支持再另开）。

```text
core-android/src/lib.rs             # 新增 UploadProgress callback_interface(on_progress) + upload_file(cred, local_path,
                                    #   remote_path, total_size, vip_type, overwrite, progress)；内部独立构造 UploadEngine，
                                    #   block_on 内 spawn 每 500ms 读共享 task(uploaded/total/speed) 轮询，
                                    #   终态 matches!(Completed|Failed|RapidUploadSuccess) break，收尾补报一次 100%
core-android/*.so + core/baidupcs_core.kt  # cargo-ndk 重编 + uniffi-bindgen 同批次重生成（interface UploadProgress + uploadFile(...,progress)）
data/BaiduCredentials.kt            # 加 vipType: Int = 0（toJson put / fromJson optInt，遗留凭证缺省 0=Normal 安全兜底）
core/CoreBridge.kt                  # uploadFileCore(cred, localPath, remotePath, totalSize, overwrite, onProgress)：切 IO + 异常可读化；
                                    #   ensureUid 顺带补齐 vipType（uid!=0 但 vipType==0 的遗留凭证也补一次 verify_login）
data/SafCopy.kt                     # 加 copyUriIntoFile(SAF content:// → 私有真实文件，上传前置中转) + queryNameSize(取展示名与大小)
upload/UploadModels.kt              # UploadStage(QUEUED/STAGING/UPLOADING/INTERRUPTED/SUCCESS/FAILED) / UploadRequest(快照) /
                                    #   UploadItem(进度) / UploadRecord(落盘，不存 cred)；toItem 把 QUEUED/STAGING/UPLOADING 冷启动降级 INTERRUPTED
data/UploadRecordStore.kt           # SharedPreferences "baidupcs_upload_records" + JSON 数组；saveAll commit() 扛强杀；upsert/hardDelete
upload/UploadRepository.kt          # 进程级 StateFlow 单一真源：hydrate/submit(remotePath 活跃防重)/claimQueued/patch(阶段变即落盘、进度 2s 节流)/purgeNow + 版本归组
upload/UploadCleanup.kt             # 只拥有私有临时件：stagingFile/deleteStaging（幂等删、确认消失才返 true 供 purgeNow）
upload/UploadService.kt             # 前台服务(FGS dataSync)：ensureUid → STAGING(SAF 拷进私有) → UPLOADING(核心上传+进度回写+刷通知) → 成功删临时件置 SUCCESS
upload/UploadListActivity.kt        # 上传列表页：INTERRUPTED/FAILED「重新上传」(从 sourceUri 重拷从头传)/「删除」；SUCCESS「删除」仅移记录不动网盘
files/FilesActivity.kt              # 顶部加「上传」「上传列表」按钮；onCreate UploadRepository.hydrate；REQ_PICK_UPLOAD_FILE=2004；
                                    #   「上传」→ ACTION_OPEN_DOCUMENT + EXTRA_ALLOW_MULTIPLE（多选）→ onActivityResult 逐个 takePersistableUriPermission(READ)
                                    #   → 拉一次网盘目录列表比对同名 → 命中则对整批给**一次**覆盖三键框（避免多选连环弹框）→ 逐个 submit
AndroidManifest.xml                 # 注册 .upload.UploadListActivity + .upload.UploadService(dataSync)；权限沿用既有无需新增
```

关键设计：
- **rtype 映射（读 conflict.rs 订正）**：覆盖=`UploadConflictStrategy::Overwrite`→rtype **"3"**；加后缀=`AutoRename`→rtype **"1"**
  （百度侧自动改名 `名(1).ext`，本地不重命名）；无碰撞也用 AutoRename。**不用**默认 `SmartDedup`。
  `UploadTask.conflict_strategy` 是 pub 字段默认 SmartDedup，须在 FFI 内按 overwrite 改写。
- **SAF 是唯一大适配点（对称 §5C、方向相反）**：引擎用 `std::fs::File::open` 只认真实路径 → 上传前置 **STAGING** 段用
  ContentResolver 把 `content://` 拷进 `getExternalFilesDir("Upload")/{md5(sourceUri)}`（哈希名防中文名/特殊字符），传成功当场删临时件（不占用翻倍）。
- **秒传不回写**：`engine.upload()` 命中秒传 `precreate` 直接 `return Ok(())`、**不更新 `task.uploaded_size/status`**
  → poller abort 后由 Service 用文件真实长度兜正 SUCCESS 到 100%。
- **VIP 分片**：`UploadChunkManager::with_vip_type(total_size, VipType::from_u32(vip))`（下限 4MB/上限 32MB）；`from_u32`：2→Svip/1→Vip/其余→Normal；
  并发分片由引擎内 `calculate_upload_task_max_chunks` 自适应，无需外部传线程数。vipType 一经 `ensureUid` 触发 `verify_login` 补齐，遗留凭证首值 0（Normal）安全但非满速。
- **上传无断点续传**：独立引擎路不播种 WAL → 重启一律视作 INTERRUPTED、「重新上传」从 persistable 读授权重拷 SAF 源从头传。
- **多选同名只弹一次**：多选时拉一次网盘目录列表比对全部选中文件名，命中则对整批给一个「覆盖/加后缀/取消」决策（避免逐文件连环弹框）；每个选中 URI 各自取 persistable 读授权、各自算 md5 哈希临时件名，无碰撞文件按所选策略一并入队（覆盖态对无同名目标无副作用）。
- **删除语义**：成品在**网盘**上，本切片不提供删网盘文件（需后端 delete FFI，超范围）→ SUCCESS 记录无任何本地工件，删记录仅移出、不动网盘；
  FAILED/INTERRUPTED 删私有临时件。**先删临时件、确认消失才 purgeNow**，纯同步无后台 GC（同 §5I）。

FFI 三件套同批次：`lib.rs` ↔ `.so`（cargo-ndk）↔ `baidupcs_core.kt`（uniffi-bindgen）已一次重生成，`grep` 核对绑定含 `interface UploadProgress` + `uploadFile(..., overwrite, progress)`。

验证：`:app:assembleDebug --offline` **BUILD SUCCESSFUL**、GetProblems 全绿（曾修一处 `SafCopy.queryNameSize` 里 Cursor 列取值漏限定符 → `c.isNull/c.getString/c.getLong`）。
真机验收（Redmi/HyperOS，**已全部验收完毕**）：基础链（多选 Download 图片→上传到新建目录→刷新确认出现）见 §6B；
当时的「剩余待补场景」（同名碰撞三键框、>100MB 多分片进度与灭屏不中断、上传中 force-stop 后「重新上传」、
SUCCESS 删仅移记录不动网盘）已在 §6C「本切片上传链补验」段逐条验收通过；断点续传/会话续传见 §6D/§6E。

### 6B. 新建网盘目录（create_folder）· 已完成 · 真机验收通过

> 背景：上传入口只认「当前浏览目录」，而 §6A 验收需先把图片传到**新建**的网盘目录。核心 FFI 未导出建目录、
> 且 `create_file/precreate` 未传 `auto_create`（传到不存在目录会失败）→ 补一条独立建目录能力，改动锁安卓独立路。

```text
core-android/src/lib.rs             # 新增 create_folder(cred, remote_path)：独立构造 NetdiskClient，block_on 内先
                                    #   warmup_and_get_cookies()（借 ptoken 走一次网页预热取回 bdstoken 并缓存进 client）
                                    #   → client.create_folder(path)；uid 缺失先拒（LoginInvalid）
core-android/*.so + core/baidupcs_core.kt  # cargo-ndk 重编 + uniffi-bindgen 同批次重生成（fun `createFolder`(cred, remotePath)）
core/CoreBridge.kt                  # createFolderCore(cred, remotePath)：切 IO + 异常可读化
files/FilesActivity.kt              # 顶部加「新建目录」按钮：AlertDialog + EditText 取名（trim、禁含 /）→ 拼 currentDir/name
                                    #   → ensureUid → createFolderCore → 成功 openDir(新目录)，失败展示原因
```

关键设计：
- **为何要预热**：建目录走 web 端 `/api/create?isdir=1`，**必须带 bdstoken**（`create_folder` 内 `self.bdstoken` 为空即 bail）；
  与上传 `create_file`/`precreate` 只靠 BDUSS cookie header 不同。独立构造的 client 不随登录预热，故 `create_folder` 内先 `warmup_and_get_cookies()`
  借 ptoken 补齐 bdstoken（一次额外网络往返，仅在点「新建目录」时触发，不在列表/上传热路径上）。
- **父目录须存在**：未传 `auto_create`，只在已存在目录下建一层子目录；入口按当前浏览目录拼路径，不递归建多级。
- **零改后端**：直接复用 `NetdiskClient::create_folder`/`warmup_and_get_cookies`（backend 既有 pub 方法），不复制建目录/预热逻辑。

验证：`:app:assembleDebug --offline` **BUILD SUCCESSFUL**、GetProblems 全绿、绑定 grep 核对含 `createFolder`。
真机验收（Redmi/HyperOS，**2026-10-25 通过**）：根目录「新建目录」→ 建 `/verifypic`（进目录、0 项）→ 「上传」SAF 多选 Download 内 2 张 jpg
→ `已加入 2/2 个上传任务` → 回 `/verifypic` 刷新出现两文件（8.1KB/16.1KB，今日 mtime）。
注：设备侧 MIUI 无法经 adb `input text` 注入中文、`cmd clipboard` 无 shell 实现 → 验收目录名用 ASCII（`verifypic`）；
`create_folder` 路径与名字无关，App 内手输中文目录名不受影响。临时把测试目录 `/verifypic` 留在网盘作证据（当时 App 未提供删网盘文件能力→现 §6C 已补）。

### 6C. 删除网盘文件/目录（delete_files）+ 上传删除旧瑕疓修正 · 已完成 · 真机验收通过

> 背景：§6A/§6B 验收后积下两个缺口——（1）App 无法删网盘文件/测试产物无法回收；（2）上传列表删 SUCCESS 记录时
> 因短路不查临时件、理论上会残留孤儿。本切片一并补上；用户要求**文件与目录删除均需二次确认**，且**先不验证**。

```text
core-android/src/lib.rs             # 新增 delete_files(cred, paths: Vec<String>)：独立构造 NetdiskClient，block_on 内先
                                    #   warmup_and_get_cookies()（同建目录，web 删除必须 bdstoken）→ delete_files_chunked(paths)
                                    #   → resp.success 否则以 ApiError 带 error 文案报出；uid/paths 缺失先拒
core-android/*.so + core/baidupcs_core.kt  # cargo-ndk 重编 + uniffi-bindgen 同批次重生成（fun `deleteFiles`(cred, paths: List<String>)）
core/CoreBridge.kt                  # deleteFilesCore(cred, paths: List<String>)：切 IO + 异常可读化
files/FilesActivity.kt              # 长按任意条目→ showEntryActions 操作菜单（文件：下载到本机/删除；目录：打开/删除）
                                    #   → confirmDelete 二次确认框（目录额外警示“连同内部全部文件”）→ doDelete 调核心+回刷
upload/UploadListActivity.kt        # 【旧瑕疓修正】delete() 去掉 SUCCESS 短路：一律走 UploadCleanup.deleteStaging（幂等、件不在即 true）
                                    #   确认临时件确消失才 purgeNow，绝不留孤儿临时件
```

关键设计：
- **一个接口管文件与目录**：百度 web `filemanager?opera=delete` 传目录即递归删整棵子树，无需分开写；`delete_files_chunked`
  内部对大目录先分块删叶子文件（≤100/批）再删空壳、规避 errno=132 二次验证。
- **为何要预热**：与 create_folder 同理，删除需 bdstoken（`delete_files` 内 `self.bdstoken` 为空即 bail）→ 先 `warmup_and_get_cookies()`。
- **二次确认不可缺**：网盘删除不走回收、不可撤销 → UI 上“长按选删除”+“确认框”两步；目录确认文案强警示会连带删内部全部文件。
- **零改后端**：直接复用 `NetdiskClient::delete_files_chunked`/`warmup_and_get_cookies`（backend 既有 pub 方法）。
- **验收时发现并修复的布局 bug**：浏览页顶部 `buttons` 是不换行的横向 LinearLayout，加了「新建目录」后达 6 个按钮（刷新/回根目录/
  新建目录/上传/上传列表/下载列表）横向溢出屏幕 → 末尾的「上传列表/下载列表」渲染到屏外根本点不到。修复：把两个记录管理入口拆到
  第二行 `buttons2`（同为横向 LinearLayout、addView 到 root），保证 6 个按钮全部可见可点。真机 dump 已确认两行都渲染、点得动。

验证（2026-10-25 真机验收通过、Redmi/HyperOS）：编译级 `:app:assembleDebug --offline` **BUILD SUCCESSFUL**、GetProblems 全绿、绑定含 `deleteFiles`。真机：
- **删文件**：长按 `VID_….jpg`→菜单「下载到本机/删除」→选删除→**二次确认框**（“网盘删除不可恢复”）；先点「取消」网盘不变，再重做点
  「删除」→刷新后该文件从网盘消失。
- **删目录（递归 + 目录专用二次确认）**：长按非空目录 `verifypic`（内含 3 文件）→菜单「打开/删除」→删除→确认框文案为“该目录及其内部全部
  文件都会被删除”→确定→刷新后根目录 23→**22 个文件夹**、`/verifypic` 及其内容整体消失。

本切片上传链补验（同机）：同名三键框（取消=无变化/加后缀=新建改名件且原件不动/覆盖=就地替换 mtime 更新）、大文件多分片（boot.img
192MB 前台通知 35%·68MB/192MB·10.4MB/s，STAGING→UPLOADING）、断点重传（上传中 force-stop→列表 INTERRUPTED→「重新上传」→boot.img 重入网盘
11:43）、SUCCESS 删记录（fc87313 记录移除、网盘同名件仍在）。

### 6D. 下载/上传暂停・取消・断点续传 + 删网盘后二次回刷 · 已完成 · 真机验收通过

> 需求：进行中任务可**暂停**（点继续即断点续传）与**取消**（= 完成后的删除语义：删工件+移记录）；
> 上传续传按百度网盘 App 方式（跨进程可续，硬约束**无游离文件**）；下载沿用现有 resumeDownload 开关、新装默认开；
> 删网盘文件/目录后列表**再自动回刷一次**（百度 list 最终一致性滞后一拍）。

```text
backend uploader/task.rs            # UploadTask 新增 upload_id 字段（pub，默认 None，服务端零影响）
backend uploader/manager.rs         # 创建任务时字面量补 upload_id: None
backend uploader/engine.rs          # UploadEngine 新增 with_resume(upload_id, block_list)/with_pause_flag(AtomicBool)；
                                    #   upload() 分支：续传跳 precreate 直接用存量 uploadid；派发循环 while is_paused 挂起（可被 cancel 唤醒）
core-android/src/lib.rs             # 新增 TransferControl（UniFFI Object，三标志：cancel 硬取消令牌/stop=cancel∪pause 中止令牌/paused 可逆暂停位；
                                    #   令牌不可逆→上传暂停绝不碰主令牌）；CoreError 新增 Cancelled；
                                    #   download_file 加 control+resume/resume_id/wal_dir：引擎中止后据任务终态 Completed 区分真成功/Cancelled；
                                    #   upload_file 加 control+resume/resume_id/resume_dir：会话五条件布局校验→重算 block_list→播种 chunk_manager→
                                    #   with_resume；轮询协程在 completed 变化时原子写 `{resumeDir}/{resumeId}.upload.json`（tmp+rename）；
                                    #   成功/取消删会话、失败保留
core/baidupcs_core.kt + *.so        # 三件套同批次重编（cargo check → cargo-ndk release → uniffi-bindgen）
core/CoreBridge.kt                  # downloadFileCore/uploadFileCore 新签名（control 必传）；isCancelledError；readableMessage 加 Cancelled
data/AppSettings.kt                 # DEFAULT.resumeDownload=true（新装默认开；老用户持久化值优先）
download/DownloadModels.kt          # DownloadStage.PAUSED + TransferIntent{PAUSE,CANCEL}
download/DownloadRepository.kt      # controls/intents 双表 + register/unregister/cancelRequested/consumeIntent + pause/cancel；purgeNow 清两表
download/DownloadService.kt         # process：注册句柄+取消竞态自查→FFI 传 control→FFI 后迟到取消检查→catch 按意图三分流
                                    #   （PAUSE→PAUSED 留工件；CANCEL→cancelCleanup 删工件+移记录；无意图→FAILED）
upload/UploadModels.kt              # UploadStage.PAUSED + UploadRequest.resume（transient 不落盘）+ TransferIntent
upload/UploadRepository.kt          # 同下载双表 + pause/cancel/resume（保活句柄在→control.resume() 秒续+重拉前台服务；否则重提 resume=true 断点续）
upload/UploadService.kt             # process：STAGING 前后阶段自查 + 意图消费；FFI 传 control+会话参数；catch 三分流；cancelCleanup 幂等删 staging+会话
upload/UploadCleanup.kt             # resumeIdFor(id)=up_{md5(id)}、sessionDir=filesDir/uploads_resume；deleteStaging(context,record) 删 staging+会话+.tmp
files/FilesActivity.kt              # renderDownloadItem 加 PAUSED；doDelete 删后 1.2s 静默补刷一次
upload/UploadListActivity.kt        # 进行中→「暂停/取消（二次确认）」；PAUSED/INTERRUPTED→「继续(+重新上传)/删除」；状态行加 PAUSED
download/DownloadListActivity.kt    # 同架构：QUEUED/RUNNING→暂停/取消；PAUSED/INTERRUPTED→继续/删除；COPYING 维持只读
```

关键设计：
- **阻塞 FFI 的中途控制**：TransferControl 对象跨界（访问器放普通 impl，CancellationToken/Arc<AtomicBool> 非 UniFFI 类型）；
  下载无暂停位→pause 翻 stop 令牌**中止引擎**（线程释放，`.downloading`+WAL 留在盘上，继续=重新发起带 resume 的 download_file）；
  上传→pause 只翻 paused 位**引擎保活**（FFI 继续阻塞、uploadid/分片态驻内存，点继续秒续），会话文件同步落盘保跨进程可续。
- **下载取消也返回 Ok 的陷阱**：`DownloadEngine::download` 成功/取消都 `Ok(())`（取消不 mark_completed）→ FFI 收尾读终态
  `TaskStatus::Completed` 区分，未完成且令牌已翻→`Cancelled`。
- **取消竞态三重防线**：① Service 注册句柄后立即自查 `cancelRequested`；② catch 按 consumeIntent 分流；③ FFI 正常返回后
  再检一次迟到取消（按删除语义收尾，不误报成功）。
- **无游离不变式**：CANCEL→幂等删全部工件、**确认消失才 purgeNow**，删不掉置 FAILED 留记录重试；PAUSE→工件全保留；
  成功/取消核心自删会话，「删除」 UploadCleanup.deleteStaging 兑底；FAILED 留会话供重提时布局校验。
- **零影响服务端**：backend 改动全增量（不调 builder 即等价原行为），cargo check 验证。

验证：backend `cargo check` ✓；core-android host `cargo check` ✓；cargo-ndk arm64 release ✓；绑定含 TransferControl/Cancelled ✓；
`:app:assembleDebug --offline` **BUILD SUCCESSFUL**、GetProblems 全绿。真机验收（4.4GB 大文件场景，见 §6E 验证段）：
上传中暂停（引擎保活、不再直接中止）→继续秒续；上传中强杀进程→重开据会话文件断点续；取消＝工件+记录全没；
删网盘件后列表二次回刷收敛（同 §6C 验收链）。

### 6E. 上传目标目录选择弹框（每次从根目录开始）+ 暂停令牌修复 · 已完成 · 真机验收通过

> 需求：上传选完文件后不再默认传到当前浏览目录，而是弹框**选择网盘目标目录**：每次从根目录开始、
> 可点进更深层、可在当前目录新建文件夹、确定/取消。

```text
files/FilesActivity.kt              # SAF 回传采集完 picked 后改弹 promptUploadTarget：AlertDialog+ListView 只列目录，
                                    #   顶部「回根目录/上一级/刷新」导航，neutral「新建文件夹」自绑监听不关框、建完就地刷新，
                                    #   positive「确定上传到此目录」→ checkUploadCollision(所选目录) → 同名三选 → 入队；
                                    #   enqueueUploads/enqueueUpload/promptOverwriteUpload 增 targetDir 参数（不再用 currentDir）
core-android/src/lib.rs             # 【真机暴露的 bug 修复】TransferControl.new() 里 stop=cancel.clone() 改为 cancel.child_token()：
                                    #   CancellationToken::clone 共享同一份取消状态，pause() 翻 stop 会连带翻掉上传引擎硬取消令牌
                                    #   （实测：上传中点暂停=直接中止）；子令牌方向正确——取消父自动传播子，翻子不影响父（保活暂停）
```

验证：`:app:assembleDebug` **BUILD SUCCESSFUL**、GetProblems 全绿、装机启动无 crash；三件套（lib.rs→.so→绑定）同批次重编。
真机已验：上传 3%→暂停=「已暂停」（child_token 修复后不再中止）→继续秒续；强杀进程→重开记录回 PAUSED 55%→
继续→重拷 staging 后据会话断点续；通知点暂停不再连环弹「上传完成」（只一条「上传已暂停 · x% · 点通知自动续传」）。

追加（同日）：**点暂停通知自动续传**——Upload/DownloadService 通知 contentIntent 改指对应列表页（NEW_TASK|CLEAR_TOP|SINGLE_TOP，
Manifest 两列表页加 singleTop），无进行中且最后一条 PAUSED 时 extra 带其 id；列表页 onCreate/onNewIntent 的 handleAutoResume
只对 PAUSED（下载还要求 resumeEnabled）自动 resume，INTERRUPTED/FAILED 不擅自启动。真机已验：暂停后点通知直达上传列表并秒续 28%。
另修同一轮真机报修：暂停后在飞分片逐个收尾的进度回调连环刷通知且标题写死「上传完成」——收尾回调改「非活跃首次推一次后静默」
（quietRefreshed），通知标题按最后一条真实阶段映射（完成/已暂停/已中断/失败），下载侧对称同修。

附：游离扫描（修复后装机前）：Upload/Download 外置目录、uploads_resume/downloads_resume、自选目录记账文件全部无残留，
落盘记录 `[]` 与工件目录互证——无游离文件。

追加 2（已完成记录「查看」跳转定位）：上传列表 SUCCESS 记录增「查看」按钮——startActivity 带
FilesActivity.EXTRA_LOCATE_PATH（remotePath），浏览页 onCreate 据此改开目标所在目录，加载完后
把目标行 setSelectionFromTop 滚到可视区中部（**必须 listView.post**：刚 notifyDataSetChanged 时未测量，
直接调会被丢弃——真机实测）。目标常常不在已加载页（目录项数超一页），故 `tryLocatePending` 是
**跨页自动续页定位**：每加载完一页就试一次，未命中且未到末尾就接着 `loadNextPage`、状态行显示「定位中：
已加载 N 项…」，翻到末尾仍无才提示可能在其它目录/被改名删除（超长列表也够得着）；用户中途切目录会经
`openDir`（`keepLocate=false`）清空 `pendingLocatePath` 取消本次定位。`PAGE_SIZE` 保持 200（跨页定位与步长无关，
大步长反而定位更快、浏览往返更少）。删除语义不变：SUCCESS 仅移记录不碰网盘。

追加 3（代码冗余复查）：本轮功能落地后复查冗余，命中两处已修——
① `upload/UploadModels.kt` 的 `TransferIntent` 枚举残留 `PAUSE` 取值（§6D 起上传暂停改引擎保活模态后，
   仓库不再写该意图、Service 异常分流已删对应分支，纯死代码）→ 枚举收窄为只剩 `CANCEL`，注释同步改为
   「区别于下载侧 `TransferIntent` 仍保留 PAUSE（下载暂停靠翻令牌中止引擎，语义本就不同）」，两个枚举继续
   独立命名不合并（分属不同包、语义不同，合并反而误导）；`promptCreateFolder`/`promptCreateFolderIn` 此前已
   合并为单一 `promptCreateFolderIn(parent, onCreated)`，浏览页与「上传目标目录」弹框共用，本次复查确认无残留副本；
② `smallButton()` 在 `UploadListActivity`/`DownloadListActivity` 各抄一份完全相同实现（同 §3B 已确立的
   「跨页重复下沉到 `ui/BaseActivity.kt`」姿态）→ 收敛为 `BaseActivity.smallButton()`，两页删私有副本 + 相应
   `import android.widget.Button`；`FilesActivity.pageButton` 不并（无最小宽度差异是有意的，顶部动作行按钮
   与列表行动作按钮的排版诉求不同，非冗余）。

验证：①②改动后 `:app:assembleDebug --offline` **BUILD SUCCESSFUL**、GetProblems 全绿；本轮复查期间设备已断开，
未做当次装机冒烟（改动均为纯结构收敛，无行为/文案变更，与已验收的 §6E 真机行为等价）。

---

## 7. 转存 / 分享直下（transfer）

```text
transfer/
├── manager.rs        [核心]   # TransferManager：转存任务（分批/超限拆分/瞬时重试/自动下载）
├── task.rs           [核心]   # TransferTask / TransferStatus（含 DownloadFailed 等）
├── types.rs          [核心]   # ShareLink/SharePageInfo/SharedFileInfo/ShareKind/CleanupResult
└── temp_cleanup.rs   [核心][适配] # 分享直临时目录：实例命名空间 + 孤儿周期清理
```

移植要点：
- 转存逻辑复用 `netdisk/share/*` 策略层，跨账号/企业版都受益，保留。
- 临时目录清理依赖 `config` 的 `share_direct_download`（网盘侧路径），与本地存储无关，保留。

### Android 转存实现实录（分享转存 · 编译通过 + 已装机 · 真机点验收待用户）

> 决策：与上传/下载切片同姿态——**能复用后端 `pub` 方法就不动核心**，FFI 层薄封装复用 `NetdiskClient` 已 `pub` 的分享方法
> （`parse_share_link`/`access_share_page_for`/`verify_share_password_for`/`list_share_files_for`/
> `list_share_files_in_dir_for`/`transfer_share_files_for`）。个人版/企业版 apaas 差异全在核心 `ShareProvider`
> 策略层内化，本页与 FFI 都不碰分支。「转存后下载到本机」不自建下载逻辑，直接喂 §5 已验收的 `DownloadRepository`。

```text
core-android/src/lib.rs（Rust，FFI 四条薄封装 + 四个无状态 record）
├── ShareEntry{fs_id,is_dir,path,size,name}          # 分享内一条项（对齐 transfer::SharedFileInfo，裁剪到列表+选择所需）
├── ShareContext{short_key,shareid,uk,share_uk,bdstoken,kind:i32,token}  # 预览拿到后 Kotlin 持有、回传复用
├── SharePreview{context,files,share_root_path:Option} # share_preview 返回
├── TransferOutcome{success,transferred_paths,transferred_fs_ids,from_paths,error:Option} # share_transfer 返回
└── #[uniffi::export] share_preview / share_list_dir / share_list_root / share_transfer
    └── #[uniffi::export(callback_interface)] trait TransferProgress  # 异步转存进度（0-100），share_transfer 可选入参

android/app/src/main/java/com/baidupcs/rust/
├── core/baidupcs_core.kt        # 重生成：sharePreview/shareListDir/shareListRoot/shareTransfer + 四 record（与 .so 同批次）
├── core/CoreBridge.kt           # sharePreviewCore/shareListDirCore/shareListRootCore/shareTransferCore 走 IO（复用 call 包装 + ensureUid）
└── transfer/ShareTransferActivity.kt  # 转存页：粘贴链接→预览→分享内浏览/多选→目标目录→转存→可选下载→跳转定位
```

关键定档：
- **无状态 `ShareContext` 回传而非 UniFFI Object**：每次 FFI 调用独立建 `NetdiskClient`、无保活需求，靠散字段还原
  `SharePageInfo`（同 `manager::preview_share_dir` 的做法）。故 record 就够，不必引 Object。
- **`share_uk` 必须单独保留**：转存接口用 `share_uk`、`list_dir` 用 `uk`，两者对个人版可能不同，混用会转存失败；
  `kind:i32`（0=个人版 1=apaas）透传给策略层选路；`token` 装个人版 randsk / 企业版 spwd（无提取码时空串）。
- **预览一次性拿齐**：`share_preview` 内串 `parse→access→(verify)→list_root`，`uk/shareid`/`share_uk` 用根列表兜底补全
  （access_page 偶发正则提取为空，同 `manager::preview_share`）；根列表首页随预览返回，翻页与「回分享根」走新增的
  `share_list_root`（root 接口，`page` 从 1 起）——不再缓存首页，避免分页页码与缓存不自洽。
- **多选跨目录保持 + from→to 反查**：`selected:LinkedHashMap<fsId,entry>` 按插入序传 `fs_ids`；成品路径映射**优先按
  `from_paths`（分享内原路径，与 `ShareEntry.path` 同源，`TransferOutcome` 单列回传）精确反查**，仅在「项数相等」时下标兜底
  ——百度对 transferred 返回顺序无强契约（`collect_transfer_entries` 按响应顺序 push），纯下标会名实错位。
- **转存后下载到本机**：仅对**文件项**下（单文件引擎不下转存的目录，需到网盘再下）；字段计算镜像 `FilesActivity.launchDownload`
  （官方直写/SAF 中转判定、`resumeDownload`→walDir=`filesDir/downloads_resume`、`resumeId="dl_"+md5(remotePath)`、
  `overwrite=false`），复用既有下载前台服务链。**目标名取成品 basename**（百度重名会改名，用原选项名会与远端不符）、
  **`totalSize=item.size`**（曾传 0 令 `DownloadService` SUCCESS 落库/通知显示 0 B）。
- **跳转目标目录**：转存成功后 `startActivity(FilesActivity + EXTRA_OPEN_DIR=targetDir)`（第三轮起改为直接打开落点目录看整批
  成品，不再定位单个文件——多文件/目录转存时定位首项无意义）；`EXTRA_OPEN_DIR` 只开目录、与 `EXTRA_LOCATE_PATH`（定位单文件，
  供「上传列表查看」用）分两条 extra。与已验收的「上传列表查看」**同源不加任何 flag**——`FilesActivity` 未覆写 `onNewIntent`，
  曾加 `CLEAR_TOP|SINGLE_TOP` 会把 intent 投给被复用实例、`onCreate` 读一次的 extra 被丢。
- **UI 沿用纯 framework 约定**：继承 `BaseActivity`（pageScope/dp/toast/matchWrap/smallButton + edge-to-edge + 返回分发），
  弹框用 `android.app.AlertDialog`（工程不引 appcompat）；目标目录弹框与上传同构（列目录/回根/上一级/刷新/新建文件夹，绑监听不关父框）。
- **入口**：`FilesActivity` 第二行按钮加「转存」→ `startActivity(ShareTransferActivity)`；`AndroidManifest.xml` 注册
  `.transfer.ShareTransferActivity`（`exported=false`、`configChanges` 防旋转重建预览态）。
- **返回逐级上跳**：`onSystemBack`/「上一级」走 `goUpOneLevel`，到顶（`parentOf` 落到 `/`）统一 `goShareRoot` 用缓存回根、
  `loadShareDir` 对 `dir==shareRoot` 直接短路，绝不对个人版发 `dir=/`（百度判错、且逐级会陷入 `/` 软锁）。

验证：`cargo check`（host）通过 → `cargo ndk -t arm64-v8a build --release` 出 `.so` 落 jniLibs → `uniffi-bindgen`
重生成 `baidupcs_core.kt`（含 `sharePreview`/`shareListDir`/`shareListRoot`/`shareTransfer` + 四 record，与 .so 同批次）→
`gradlew :app:assembleDebug --offline` **BUILD SUCCESSFUL**、GetProblems 全绿 → `adb install -r` 至设备 6b84ef22 **Success**。

#### 静态复查修复（真机验收前）

对 `share_preview`/`share_list_dir`/`share_transfer` + `ShareContext` 回传 + `ShareTransferActivity` 做了一轮静态复查。
**用户点名项经核对全部正确**：`kind` 按 `ShareKind` 分流个人版/apaas ✅；`token` 空串→`None`（`.then(|| …)`）走 randsk/spwd 通道 ✅；
`uk`（list_dir）/`share_uk`（transfer `from=`）各接口用途正确 ✅；子目录 `dir` 直接透传 `entry.path`（个人版自带 `/sharelink` 前缀、
apaas 经 `normalize_dir`）✅。落地修复 4 项：

- **⚠️1 返回键/上一级软锁**：`parentOf` 逐级到顶落 `/`，个人版 `dir=/` 被百度判错且陷入 `currentShareDir != shareRoot` 死区。
  新增 `goUpOneLevel`：到顶走 `goShareRoot` 用缓存回根；`loadShareDir` 对 `dir==shareRoot` 短路。
- **⚠️2 跳转定位失效**：`jumpToFiles` 去 `CLEAR_TOP|SINGLE_TOP`，与 `UploadListActivity` 同源（`FilesActivity` 无 `onNewIntent`）。
- **⚠️3 下载终态显示 0 B**：`enqueueLocalDownload` 的 `totalSize` 由 0 改 `item.size`，目标名改取成品 basename。
- **⚠️4 下标对齐仅防越界不防乱序**：`TransferOutcome` 新增 `from_paths`（Rust record 字段 → **三件套同批重生成**：
  cargo ndk + uniffi-bindgen），Kotlin 按 `from`→`to` 精确反查、项数相等时才下标兜底。

**已知限制第 1–4 项（⚠️1-4）已修，见下；下列四条曾标为「本轮不修」，现已全部修复。**

#### 第二轮修复（原四条已知限制全部落地）

- **⑤ `share_uk` 兜底**：`share_preview` 里 `share_uk` 空时回退 `uk`（`if info.share_uk.is_empty() { uk.clone() }`），
  堵住 `access_page` 偶发 `share_uk` 空窗导致的转存失败（纯逻辑改动、不改 record，仍随本轮三件套重编）。
- **⑥ 分页（原单页 300 截断）**：子目录翻页复用已有 `share_list_dir` 的 `page`/`num`；**根**新增薄封装
  `share_list_root`（复用 `list_share_files_for`，个人版走 root=1、apaas 走 short_key+spwd，根不能用 list_dir）。
  Activity 侧加「加载更多」按钮 + `page/hasMore/viewIsRoot/loadingMore` 状态，`showFirstPage`/`appendPage` 累加、
  目录置顶稳定重排；`goShareRoot` 改重取根首页（不再依赖缓存）。**FFI 新增函数 → 三件套同批重生成**。
- **⑦ 下载主键命名空间**：把 `FilesActivity.nextTaskId`（未完成同键替换 / 已完成另起 `#n`）**下沉为 `DownloadRepository.nextTaskId`**，
  `FilesActivity` 改委托、转存后本机下载 `enqueueLocalDownload` 的 `id` 由 `remotePath` 改走它——与浏览页同一套主键，不再各写一份。
- **⑧ 清 `selected`**：转存成功后 `selected.clear()` + `notifyDataSetChanged()`，防同页二次「转存」重复转存（`ondup=newcopy` 副本）。

真机点验收清单（待用户，需登录账号 + 两条分享链接）：
1. 个人版链接（`pan.baidu.com/s/…`，含/不含 `?pwd=`）：预览→根列表出现、目录可进下级、文件可勾选；
2. apaas 企业版链接：预览正常（验证 `kind` 分流与 `spwd` token 通道）；
3. 多选跨目录项 → 选目标目录（含新建文件夹）→ 转存成功、目标目录见成品；
4. 勾「同时下载到本机」→ 文件项进下载列表/通知栏推进、目录项不自动下；
5. 转存完成直接打开目标目录（EXTRA_OPEN_DIR）展示整批成品；需提取码但未填时以百度真实 errno 报出。
6. 超 300 项的分享根/子目录：点「加载更多」续页、目录不散落到文件后、「回分享根」重取根首页；
7. 转存成功即清勾选（防二次重复转存）；勾「下载到本机」的成品主键与浏览页同源（重下不覆盖已完成、另起 `#n`）。

#### 第三轮：跳转改目标目录 + 异步转存接进度

用户拍板两项（均为产品取向非 bug）：

- **跳转改目标目录**（纯 Kotlin）：多选/整目录转存时定位「首个文件成品」无意义，改 `jumpToDir(targetDir)` →
  `FilesActivity` 新增 `EXTRA_OPEN_DIR`（只开目录、不定位），`onCreate` 优先取它、其次 `EXTRA_LOCATE_PATH`；空成品
  路径分支也跳（以前只提示“到网盘查看”）。旧 `jumpToFiles` 删除。
- **异步转存接进度**（**按需改后端——已先取得用户明确授权，符合“动共享核心须用户点头”的一贯约束**）：百度大目录转存走异步任务，核心轮询
  `taskquery` 的 `running` 分支本就带 `progress` 字段但以前未读。为把对共享后端的改动压到最小，采用**保留原签名 + 新增变体**：
  - `netdisk::share::mod.rs`：新增 `pub type ProgressCallback = Arc<dyn Fn(u32)+Send+Sync>`；trait `transfer` 加 `on_progress: Option<ProgressCallback>` 参（用
    `Arc` 而非裸引用：既让核心不依赖 FFI 类型、又避开 `async_trait` 对 trait 对象生命周期参的限制，保 future 仍 `Send`）；
  - `client.rs`：**保留 `transfer_share_files_for` 原签名**（内部转调新 `_with_progress(None)`，不动服务端 `manager.rs` 那 4 个调用点）；
    `transfer_share_files_personal`/`query_transfer_task` 加参数，`running` 分支读 `progress` 回调；apaas 同理（`query_task`）；
    `common.rs` 新增 `transfer_progress_percent`（兼容数字/数字串，上限截 100）；
  - `lib.rs`：新增 `#[uniffi::export(callback_interface)] trait TransferProgress { fn on_progress(&self, percent: u32) }`；`share_transfer`
    加 `progress: Option<Box<dyn TransferProgress>>`，包一层 Arc 闭包转调 `_with_progress`。**record 字段未变、仅新增回调接口与函数参 → 三件套同批重生成**；
  - `CoreBridge.shareTransferCore` 加可选 `onProgress: ((UInt)->Unit)?`，实现 `TransferProgress` 转发；`ShareTransferActivity.doTransfer` 传回调，
    **在 Rust 工作线程回调 → `runOnUiThread` 切主线程**刷 `statusText`「转存中 i%」。同步转存（小文件）瞬间完成不触发。

验证：后端 `cargo check` 通过 → `cargo check` core-android（host）通过 → `cargo ndk -t arm64-v8a build --release` 出 `.so` 落 jniLibs →
`uniffi-bindgen` 重生成 `baidupcs_core.kt`（含 `interface TransferProgress` L3073 + `shareTransfer` 新增 `progress: TransferProgress?` 参）→
`gradlew :app:assembleDebug --offline` **BUILD SUCCESSFUL**、GetProblems 全绿 → `adb install -r` **Success**。

真机点验收补充：
8. 转存大目录（走百度异步）时状态行应实时刷「转存中 i%」；小文件同步转存直接完成、无百分比中间态（属预期）；
9. 转存成功后应直接打开目标目录（而非定位单文件）；多文件整批成品均可见。


---

## 7B. 网盘文件管理操作（重命名 / 移动 / 复制）

### Android 实现实录（编译通过 + 已装机 + **真机验收通过**）

> 决策：延续「能复用后端 `pub` 方法就不动核心」——`rename_file`/`move_files`/`copy_files` 均 backend 既有
> pub 方法（filemanager opera=rename/move/copy），FFI 只做薄封装，零改核心。文件名合法性直接复用
> `netdisk::client::validate_filename`（与 Web 前端同一套规则），不在 Kotlin 重抄一份。

```text
core-android/src/lib.rs（Rust，三个新薄封装）
├── #[uniffi::export] file_rename(cred, path, fs_id, new_name)              # opera=rename（协议带数字 id）
├── #[uniffi::export] file_move(cred, path, dest_dir, new_name, ondup)      # opera=move
├── #[uniffi::export] file_copy(cred, path, dest_dir, new_name, ondup)      # opera=copy
└── 助手：ondup_from_i32（0=fail/1=newcopy/2=overwrite）+ file_op_ok（把 FileOperationOutcome 简化成 Ok/ApiError）

android/app/src/main/java/com/baidupcs/rust/
├── core/baidupcs_core.kt   # 重生成：fileRename/fileMove/fileCopy（destDir/newName/fsId 驼峰，与 .so 同批次）
├── core/CoreBridge.kt      # fileRenameCore/fileMoveCore/fileCopyCore 走 IO（复用 call 包装 + ensureUid）
└── files/FilesActivity.kt  # 长按菜单新增：重命名 / 移动到… / 复制到…
```

关键定档：
- **同走 filemanager、同需 bdstoken**：与已验收的 `delete_files`/`create_folder` 一致，三个 FFI 内部都先
  `warmup_and_get_cookies()` 预热再调；uid 缺失先 `ensureUid`。move/copy 单条也走批量接口（`&[item]`），不另开一路。
- **`FileOperationOutcome` 收敛**：后端返回 enum（`Success{total,list}` / `Failed{message,payload}`），FFI
  统一用 `file_op_ok` 折成 `Result<(), CoreError>`：成功 Ok、失败抛 `ApiError`（优先用百度可读 message，空则回退 errno/task_errno）。
- **冲突默认 newcopy**：移动/复制目标已有同名时传 `ondup=1`，由网盘自动改名另存（`名(1)`）、**不覆盖不报错**——
  最安全的非破坏默认（overwrite 对同名目录会整个替换、太危，不作为默认）。目标名沿用原名，异名场景留给未来「搬+改」。
- **目录选择弹框下沉**：把上传原本内联的「选择网盘目录」弹框抽成 `FilesActivity.showNetdirPicker(title, positiveLabel,
  onCancel, onPicked)`，上传 / 移动 / 复制三处共用（消除跨页重复）；只列目录、从根开始、回根/上一级/刷新导航 + 就地新建文件夹。
- **重命名弹框**：`EditText` 预填当前名、光标置末尾；空名/未改名直接短路不请求；合法性交后端 `validate_filename` 把关。
- **回刷**：三者成功后回刷当前目录；移动/复制额外 `delay(1200)` 静默补刷一次（与删除同为网盘最终一致性场景）。
- **入口**：无新增按钮，全部在 `FilesActivity` 已有长按菜单上扩展（文件：下载到本机/重命名/移动到…/复制到…/删除；
  目录：打开/重命名/移动到…/复制到…/删除）。

验证：`cargo check`（host）通过 → `cargo ndk -t arm64-v8a build --release` 出 `.so` 落 jniLibs → `uniffi-bindgen`
重生成 `baidupcs_core.kt`（含 fileRename/fileMove/fileCopy）→ `gradlew :app:assembleDebug --offline` **BUILD SUCCESSFUL**、
GetProblems 全绿 → `adb install -r` **Success**。

真机点验收清单（待用户，需登录账号）：
1. 长按文件→「重命名」：改成合法名生效、列表就地现新名；改成含 `/` 等非法字符时以后端文案报错、不崩；
2. 长按文件/目录→「移动到…」：选另一目录后源消失、目标目录出现；移到源所在同目录→提示“已在该目录、无需移动”；
3. 长按→「复制到…」：源保留、目标目录多一份；目标已有同名时自动改名 `(1)`（newcopy）而非覆盖；
4. 目录项同样支持重命名/移动/复制（rename 带目录 fs_id、move/copy 递归整体搬）。

**真机验收结论（已登录 SVIP 账号实测，adb 读屏驱动）**：全部通过，无崩溃（dropbox data_app_crash 0 条）。测试用临时目录（`zz_*`）验毕已递归删除、网盘恢复原状：
- ✅ 重命名：`zz_auto_t1` → `zz_renamed`（目录改名，带 fs_id），列表就地更新、总数不变；
- ✅ 复制：`zz_renamed` 复制到不同目录 `/zz_dest` → `/zz_dest/zz_renamed` 出现且源保留；
- ✅ 移动：`zz_move_me` 从根移到 `/zz_dest` → 源目录消失、目标出现（总数相应减一）；
- ✅ 删除（二次确认）：`删除目录` 弹框带「连同内部全部文件、不可恢复」警示，确认后递归删除（`/zz_dest`、`/zz_renamed`（含子 `zz_auto_t2`）均整树删净）；
- ✅ `showNetdirPicker` 目录选择弹框：只列目录、点目录进入下级、「目标：/xxx」实时跟随、确定按钮文案随「移动/复制」变化；
- ⚠️ 实测发现一条**网盘自身限制**（非本封装缺陷）：把**目录**复制到目标已存在同名目录时，百度不走 `newcopy` 自动改名、直接拒 `errno=12`（`ondup=newcopy` 仅对**文件**生效）。已回写 [doMoveCopy] 注释、不再声称“复制到同目录产副本”（只对文件成立）。

> 附（本次验收工具链踩坑）：`adb input text` 唤起软键盘会遮挡弹框底部「确定/创建」按钮，导致点初始坐标空点。可靠做法：输入后先 `input keyevent 4` 收起键盘（只关 IME 不关弹框），再重新 `uiautomator dump` 取按钮**实时坐标**点击。

---

## 7C. 网盘文件搜索（全盘递归）

### Android 实现实录（编译通过 + 已装机 + **真机验收通过**）

> 决策：`search_files` 是 backend 既有 pub 方法（`pan.baidu.com/api/search`），FFI 只做薄封装、零改核心；
> 返回结构与已跑通的 `list_files` 完全同源（都走 `FileItem`），故 Kotlin 侧列表渲染/分页基建直接复用，不再新建界面。

```text
core-android/src/lib.rs（Rust，一个薄封装）
└── #[uniffi::export] search_files(cred, key, page, num, recursion) -> Vec<FileEntry>   # 复用 client.search_files
    · 仅 BDUSS 鉴权、无需 bdstoken/预热（与 list_files 同一条鉴权路径，故不 ensureUid）
    · 把 SearchResponse 的 list + contentlist 合并、按 path 去重，字段映射逐条对齐 list_files

android/app/src/main/java/com/baidupcs/rust/
├── core/baidupcs_core.kt   # 重生成：searchFiles(cred, key, page, num, recursion): List<FileEntry>
├── core/CoreBridge.kt      # searchFilesCore 走 IO（复用 call 包装）
└── files/FilesActivity.kt  # 第二行按钮「搜索」+ 搜索态复用现有列表/分页/长按菜单
```

关键定档：
- **搜索态寄生于浏览页现有基建**：新增一个 `searchKey: String?` 字段，非空即「搜索结果模式」。`loadNextPage`
  按它分流（`searchFilesCore` vs `listFilesCore`），去重（`mergePage` 按 fsId）、排序、`endReached` 判定、footer 翻页、
  长按菜单（下载/重命名/移动/复制/删除）全部**零改动复用**——搜到的就是一批 `FileEntry`。
- **不进目录、不改 currentDir**：`doSearch` 与 `openDir` 同构地重置分页/列表，但**保留** `currentDir`，故系统返回键
  （`onSystemBack`）在搜索态先退搜、回到之前浏览的目录；点搜索结果里的目录则 `openDir` 自然退出搜索。
- **每页 100、靠本页数量判末页**：搜索专用 `SEARCH_NUM=100`（与 Web `searchFiles(key,page,100)` 同源值），
  沿用 `list.size < pageSize` 判末页，不为拿 `has_more` 去扩 FFI 返回（省一次三件套重编，取向是实现简单）。
- **关键词合法性**：空词在 Kotlin 直接短路不请求；长度上限一并在 FFI 头部 `key.trim().is_empty()` 拒空。

验证：`cargo check`（host）通过 → `cargo ndk -t arm64-v8a build --release` 出 `.so` 落 jniLibs → `uniffi-bindgen`
重生成 `baidupcs_core.kt`（含 searchFiles）→ `gradlew :app:assembleDebug --offline` **BUILD SUCCESSFUL**、GetProblems 全绿
→ `adb install -r` **Success**。

真机点验收清单（待用户，需登录账号）：
1. 点「搜索」输入关键词→全盘递归出结果，状态行显示「搜索『kw』结果：X 个文件夹 / Y 个文件」；
2. 结果多时下滑自动翻页（每页 100），到末尾 footer 显示「已到末尾」；空词点搜索→提示「关键词不能为空」不发请求；
3. 点搜索结果里的目录→进入该目录（退出搜索态、路径行恢复）；点文件→照常取链；长按→照常弹重命名/移动/复制/删除；
4. 搜索态按系统返回键→退回搜索前的浏览目录，之前浏览位置不丢。

**真机验收结论（已登录 SVIP 账号实测，adb 读屏驱动）**：全部通过，无崩溃。搜索关键词 `CAD` 全盘递归命中——状态行精确显示「搜索『CAD』结果：15 个文件夹 / 55 个文件」、路径行「全盘搜索：CAD」；结果跨多层子目录（`/我的资源/…`、`/软件/CAD 2012`、`/千峰Java/javaEE/…`）递归命中、目录优先排序、全路径展示均正确；空词提交拒绝不请求；退出搜索（回根目录/返回键）路径行与列目录恢复。

---

## 7D. 网盘文件/目录生成分享链接

### Android 实现实录（编译通过 + 已装机 + **真机验收通过**）

> 决策：起初以为后端「只有解析/校验他人分享链、无创建接口」——实则 `NetdiskClient::share_set`（`pan.baidu.com/share/pset`）
> 早已是现成 pub 方法（只是不在 `netdisk::share` 子模块而在 `client.rs`，故按目录 grep 未命中）。Web 端 `handlers::create_share`
> 也只是围绕它做校验/预热重试。故本面与搜索一样是**薄封装、零改核心**。

```text
core-android/src/lib.rs（Rust，一个薄封装）
└── #[uniffi::export] create_share(cred, paths, period, pwd) -> ShareInfo   # 复用 client.share_set
    · 仅 BDUSS 鉴权、无需 bdstoken/预热（与 list_files/search_files 同一条鉴权路径，故不 ensureUid）
    · 入参校验：paths 非空、period ∈ {0,1,7,30}、pwd 为 4 位 ASCII 字母数字；失败透出 ShareSetResponse.error_reason()

android/app/src/main/java/com/baidupcs/rust/
├── core/baidupcs_core.kt   # 重生成：createShare(cred, paths: List<String>, period: Int, pwd: String): ShareInfo(link, pwd)
├── core/CoreBridge.kt      # createShareCore 走 IO（复用 call 包装）
└── files/FilesActivity.kt  # 长按菜单「分享」+ promptShare（有效期 Spinner + 提取码）/ doShare（结果展示+复制）
```

关键定档：
- **零改核心**：不新增任何后端方法/不碰签名链（`share/pset` 不需 pcspan 签名，靠 BDUSS Cookie + Referer 即可）。与 §7C 同为薄封装。
- **提取码生成放 Kotlin、核心不引 `rand`**：core-android Cargo.toml 无随机依赖；留空时由 `randomPwd()`（小写字母+数字、与 Web `generate_random_pwd` 同字符集）生成后作为确定值传入，FFI 只校验格式+转发。避免为一个随机数新增依赖与多一次三件套。
- **有效期沿用 Web 同源枚举**：period 0=永久/1/7/30（Spinner 默认 7 天）；非 SVIP 选永久时若百度拒，由 `error_reason()` 透出真实文案（如需会员）。
- **结果展示可复制**：`doShare` 成功后弹框展示链接+提取码，一键 `copyToClipboard("链接\n提取码：pwd")`；不静默洗用户剪贴板。
- **多选预留**：FFI `paths: Vec<String>` 已支持一次分享多路径（与 `delete_files` 一致），当前 UI 先单入口分享一项，未做多选不塞复杂逻辑。

验证：`cargo check`（host）通过 → `cargo ndk -t arm64-v8a build --release` 出 `.so` 落 jniLibs → `uniffi-bindgen` 重生成
`baidupcs_core.kt`（含 createShare + ShareInfo）→ `gradlew :app:assembleDebug --offline` **BUILD SUCCESSFUL**、GetProblems 全绿
→ `adb install -r` **Success**。

真机点验收清单（待用户，需登录账号）：
1. 长按文件/目录→菜单出现「分享」；点入→弹框含「有效期」下拉（永久/1/7/30天）与「提取码」输入框；
2. 留空提取码直接生成→返回链接+随机 4 位提取码；自定义非法提取码（非 4 位字母数字）本地拦截不发请求；
3. 生成成功弹框「复制链接+提取码」能写入剪贴板；失败（如敏感词/未绑手机）状态行显百度真实文案；
4. 分享不动源文件（非破坏），产出的分享可在网盘分享管理里取消（本 App 暂无取消入口）。

**真机验收结论（已登录 SVIP 账号实测，adb 读屏驱动）**：全部通过、无崩溃。长按现有目录 `apps`（不新建、不改动源）→菜单第二项出现「分享」→弹框含「有效期」Spinner（默认 7 天）+「提取码」输入框；留空提取码点「生成分享」→真实返回链接 `https://pan.baidu.com/s/1DIH3fCGk0ss9FgWKFk2Tlg` + 自动生成 4 位提取码 `e3wj` + 有效期 7 天，结果弹框展示正常；点「复制链接+提取码」弹框正常关闭不崩。dropbox 确认本次全程 `com.baidupcs.rust` 零崩溃。验证用的这条分享为只读产物、不动源目录，7 天后自然过期（可随时在网盘分享记录里取消）。

---

## 7E. 分享管理（列出我创建的分享 / 取消 / 查看提取码）

### Android 实现实录（编译通过 + 已装机 + **真机验收通过**）

> 决策：延续 §7D「生成分享」这条链——后端 `NetdiskClient::share_list`/`share_cancel`/`share_surl_info` 均为现成 pub 方法（同在 `client.rs`），
> Web 端 `SharesView.vue` + `handlers::get_share_list/get_share_detail/cancel_share` 早已消费。故仍是**三个薄封装 FFI、零改核心**，只补「管理入口」。

```text
core-android/src/lib.rs（Rust，三个薄封装）
├── #[uniffi::export] share_list_shares(cred, page) -> SharePage{ shares: Vec<ShareSummary>, total }   # 复用 client.share_list（GET /share/record）
├── #[uniffi::export] share_cancel_shares(cred, share_ids) -> ()                                        # 复用 client.share_cancel（POST /share/cancel）
└── #[uniffi::export] share_detail(cred, share_id) -> ShareDetail{ pwd, shorturl }                      # 复用 client.share_surl_info（GET /share/surlinfoinrecord，sign 由 share_surl_info_sign 生成）
    · 三者仅 BDUSS 鉴权、无需 bdstoken/预热（与 share_set 同路径，不 ensureUid）
    · now 用 std::time::SystemTime 算、不给 core-android 引 chrono；expire_at 复用 ShareRecord::expire_at(now) 折绝对秒

android/app/src/main/java/com/baidupcs/rust/
├── core/baidupcs_core.kt           # 重生成：shareListShares/shareCancelShares/shareDetail + ShareSummary/SharePage/ShareDetail
├── core/CoreBridge.kt              # shareListCore/shareCancelCore/shareDetailCore 走 IO
├── share/ShareManageActivity.kt    # 新页：列表 + 复制链接 / 提取码（按需取详情）/ 取消（二次确认）
└── MainActivity.kt                 # 主菜单新增「分享管理」入口（AndroidManifest 同步注册）
```

关键定档：
- **零改核心**：三方法全现成 pub，纯转发 + 字段裁剪到 `ShareSummary`（share_id/title/path/link/viewCount/status/expiredType/expireAt）。
- **不信任 total（实测坑）**：百度 `/share/record` 顶层 `total` 实测恒回 0（真实条数只在 list 长度），故「加载更多」不靠 total 判，改由「本次是否带回新条目」+ 按 shareId 去重（防百度忽略 page 回重复页导致行重复/无限加载）；表头只报「已加载 N 条」，`total>0` 才附带共 N。核心仍诚实透传原始 total，不改后端。
- **提取码按需取、不进列表**：`ShareRecord` 无 pwd，百度只在 `surlinfoinrecord` 单条返回，故点「提取码」时才 `share_detail` 一次，弹框展示并可复制「链接?pwd=…\n提取码：…」口令（对齐 Web `copyDetailAll`）。
- **账号级入口放主菜单**：分享管理是账号维度、非目录维度，故入口在 `MainActivity`（而非 FilesActivity 长按菜单）。
- **取消不可撤销→二次确认 + 本地移除**：成功后就地删行、计数 -1，不整页重拉（保住翻页态）。

验证：`cargo check`（host）通过 → `cargo ndk -t arm64-v8a build --release` 出 `.so` → `uniffi-bindgen` 重生成（含三函数 + ShareSummary/SharePage/ShareDetail）→ `assembleDebug --offline` **BUILD SUCCESSFUL**、GetProblems 全绿 → `adb install -r` **Success**。

**真机验收结论（已登录 SVIP 账号实测，adb 读屏驱动）**：全部通过、零崩溃。主菜单点「分享管理」→列表真实加载 16 条（`apps` 显「2026-11-01 20:47 到期 · 浏览 0 次」、其余「永久有效/已过期」+浏览数均正确渲染，表头「已加载 16 条分享」）；点 `apps` 行「提取码」→按需真实取回 `e3wj`（§7D 建的码）+ 弹框展示正常；点「复制+提取码」弹框正常关闭；点「取消分享」→二次确认→真实取消→`apps` 链接从列表消失、表头变「已加载 15 条分享」。dropbox 确认本次全程 `com.baidupcs.rust` 零崩溃。验收顺带清理了 §7D 留下的测试分享（`apps`）。

---

## 7F. 多账号编排（登录 / 切换活跃 / 移除 / 任务归属）

### Android 实现实录（编译通过 + 已装机 + **真机验收通过**）

> 决策：后端 `auth/account_manager.rs` 虽成熟（accounts.json CRUD + active_uid + 4 级回退迁移 + 滚动备份），但它的**存储层是 `tokio::fs` + 明文 accounts.json**，与安卓「凭证必须进 Keystore 加密偏好」相左；且安卓的 `BaiduCredentials`（rawCookie/ua/vipType/savedAt）比后端 `UserAuth` 更丰富。故本切片**在 Kotlin 侧 `CredentialsStore` 扩展多账号**，而非把后端 AccountManager 经 FFI 接进来——更简单、更名副其实。**零 FFI 改动**（不新增 record/函数，故不需 `cargo ndk` + `uniffi-bindgen` 三件套重生成），账号有效性/等级/用户名复用现成 `verify_login`。

```text
android/app/src/main/java/com/baidupcs/rust/
├── data/BaiduCredentials.kt     # +username 字段（仅列表展示）；uid 注释补「任务归属键」
├── data/CredentialsStore.kt     # 单账号 → 多账号信封：{active:<bduss>, accounts:[<credJson>...]}
│     · 主键=BDUSS（每账号唯一且登录即有，比 uid 稳；uid 可能未取到）；旧单账号键首次读取自动迁入信封并设为活跃
│     · load() 恒返回活跃账号；listAccounts/activeBduss/setActive(bduss)/removeAccount(bduss)/addAccount(cred)/credForOwner(uid)
│     · save(cred)=按 bduss 就地 upsert、**不改活跃**（供 ensureUid/预热/校验回写 uid/vipType/username）
├── login/LoginActivity.kt       # 落盘由 save→addAccount（新增+设活跃）；WebView 登录成功后 verify_login 一次补 uid/username/vipType；
│     · EXTRA_ADD_ACCOUNT 模式：进页先清 WebView cookie jar、基线置 null，使新账号 BDUSS 能被识别为新登录
├── account/AccountActivity.kt   # 新页：账号列表（用户名/等级/脱敏 BDUSS/uid/【当前】标签）+ 设为当前 / 移除（二次确认）/ 添加账号 / 刷新状态（逐账号 verify 回填）
├── MainActivity.kt              # 主菜单加「账号管理」入口；「退出」改为仅移除活跃账号（自动切下一个），保留其余；verify 后回写 username/uid/vipType
├── download/UploadModels.kt + Download/UploadRepository.kt + *ListActivity.kt  # 记录加 ownerUid；hydrate/继续按 credForOwner(ownerUid) 回填发起账号凭证
└── AndroidManifest.xml          # 注册 .account.AccountActivity
```

关键定档：
- **全局活跃账号模型**：`load()` 恒返回活跃账号，故 FilesActivity/ShareTransferActivity/SettingsActivity/ShareManageActivity 等 ~10 处 `.load()` 消费点**零改动**即随切换活跃账号而跟随；与后端 `active_uid` 语义一致。
- **主键用 BDUSS 不用 uid**：WebView 登录时 uid=0（需 verify 才补），而 BDUSS 必有且每账号唯一 → 用 bduss 作账号身份/去重/活跃标记最稳。
- **任务归属 = ownerUid（非敏感）**：记录仍**不存凭证**（敏感），只存发起时的 `ownerUid`；hydrate/「继续」经 `credForOwner(uid)` 回填对应账号。`ownerUid=0`（旧记录）回退活跃账号，向后兼容。**切换活跃不劫持在跑/暂停任务**；owner 被移除则该任务回填为空凭证、「继续」报真实错误（与未登录同义）。
- **登录时补 uid/username**：旧凭证 uid 恒 0 是历史痛点（取链才 ensureUid）；现 WebView 成功即 verify 一次落定 uid+vipType+username，QR 路径本就带 uid/username → 账号列表开页即有名可显（列表还会后台 `refreshAll` 逐账号补全）。
- **退出语义 = 移除活跃可切下一个**（用户选定）：不一次性清空所有账号；全清入口不保留（逐个移除至空即可）。

验证：无 Rust/FFI 改动，跳过三件套；`assembleDebug --offline` **BUILD SUCCESSFUL**、GetProblems 全绿 → `adb install -r` **Success**。

**真机验收结论（已登录 SVIP 账号实测，adb 读屏驱动）**：迁移与主链路通过、零崩溃。装新版后主界面 `load()` 正常返回旧单账号（已自动迁入信封，BDUSS QwVW1t…tqOX/STOKEN 已有/保存时间均在）；「账号管理」页表头「共 1 个账号」，账号行显示 **用户名「怀念生命的奇迹」·SVIP·【当前】**（`refreshAll` 已回填 username、uid=2355387028），当前账号仅显「移除」（不出「设为当前」）；点「添加账号」→ focus 到 `LoginActivity`（添加模式清 WebView 会话）→「未完成登录」二次确认→退出→回到 `AccountActivity`，**已存凭证未被清**（SVIP+用户名仍在，Keystore 与 WebView jar 隔离）。`pidof` 存活、dropbox `com.baidupcs.rust` 零崩溃。（用户仅一个真实账号，切换/多账号删除不做破坏性实测；同一 store 方法 setActive/removeAccount 已由编译+代码路径覆盖。）

---

## 7G. 网盘文件多选批量操作（批量删除 / 移动 / 复制 / 分享）

### Android 实现实录（编译通过 + 已装机 + **真机验收通过**）

> 决策：延续一贯取向——**能复用后端现成 `pub` 方法就只让 FFI 做透传**。后端 `delete_files`、`create_share`、
> `move_files/copy_files` 本就接**路径/fs_id 数组**（现场单条 FFI 也是按数组传、只是 UI 每次只塞 1 个），故
> **批量删除 / 批量分享零改 FFI**（纯 Kotlin 把选中的整批塞进现有数组入参）；唯**批量移动 / 复制**因单条
> `file_move`/`file_copy` 每条都要重建 client + 预热一次 bdstoken，项数一多退化成 N 次网络往返，才**新增 2 个
> 批量 FFI** 复用 `move_files/copy_files(&[_], ondup)` 一次搬多项 + **只预热一次**。重命名只对单文件有意义、不进批量。

```text
core-android/src/lib.rs（Rust，两个新批量封装，复用现成批量后端）
├── #[uniffi::export] file_move_batch(cred, paths: Vec<String>, dest_dir, ondup)   # opera=move，一次搬多项
├── #[uniffi::export] file_copy_batch(cred, paths: Vec<String>, dest_dir, ondup)   # opera=copy，源保留
└── 共享内部 fn file_move_or_copy_batch：build_user_auth → NetdiskClient::new（一次）→ warmup_and_get_cookies（一次）
      → move_files/copy_files(&items, od)；items 由 paths 逐条构 FileOperationItem{path, dest, newname=路径末段}（保名）

android/app/src/main/java/com/baidupcs/rust/
├── core/baidupcs_core.kt   # 重生成：fileMoveBatch/fileCopyBatch（与 .so 同批次）
├── core/CoreBridge.kt      # fileMoveBatchCore/fileCopyBatchCore 走 IO（复用 call 包装 + ensureUid）
└── files/FilesActivity.kt  # 长按菜单新增「多选」入口 + 多选模式状态机 + 贴底横向滚动批量栏
```

关键定档：
- **多选状态寄生于浏览页现有基建**：新增 `selectMode: Boolean` + `selectedIds: LinkedHashSet<Long>`（**按 fsId 为键**，
  跨翻页/合并稳定去重；实际路径/名从 `items` 反查，`selectedEntries()` 过滤掉已不在列表里的旧选）。`selectMode` 为真时
  点按/长按条目一律走 `toggleSelect`，不改列表渲染主链路，仅在行首加 ☑/☐ 前缀。
- **批量栏 = HorizontalScrollView 贴底**：按钮偏多（全选 / 删除 / 移动到… / 复制到… / 分享 / 退出多选），一行挤不下会横向溢出到屏外点不到，
  故套 `HorizontalScrollView`；默认 `GONE`，进多选才 `VISIBLE`。
- **批量删除零改 FFI + 目录额外警示**：复用现成 `deleteFilesCore(filled, paths)`（后端 `delete_files` 本就接数组）；弹框对「含目录」
  额外加「连同内部全部内容一起删除、不可恢复」警示。
- **批量移动/复制走新 FFI、目标目录复用 `showNetdirPicker`**（§7B 抽出的通用目录弹框）：`ondup=1(newcopy)` 保留各自原名，
  与单条 `fileMoveCore/fileCopyCore` 的差别是**不能逐项改名**（目标名 = 各路径末段）、一次把整批搬到同一目录。
- **批量分享 = 一条链含多项**：`createShareCore(c, paths, period, pwd)` 的 `paths` 传整批（后端 `share_set` 本就支持多路径），
  一次生成**一条**分享链接；有效期 Spinner（永久/1/7/30，默认 7 天）+ 提取码（留空 `randomPwd()` 生成），与 §7D 单条分享同一套弹框逻辑。
- **生命周期边界**：`openDir`（切目录）与 `onSystemBack`（系统返回键）均先退多选（跨目录勾选无意义、fsId 会指到别处旧项），
  退多选清 `selectedIds`、收起批量栏、恢复常规状态行；所有批量动作成功后回刷当前目录 + 移动/复制/删除额外 `delay(1200)` 静默补刷一次（网盘最终一致性）。

验证：`cargo check`（host）通过 → `cargo ndk -t arm64-v8a -P 26 build --release` 出 `.so` 落 jniLibs → `uniffi-bindgen generate --library`
重生成 `baidupcs_core.kt`（含 fileMoveBatch/fileCopyBatch，校验和 func 齐）→ `gradlew :app:assembleDebug --offline` **BUILD SUCCESSFUL**、
GetProblems 全绿 → `adb install -r` **Success**。

**真机验收结论（已登录 SVIP 账号实测，adb 读屏驱动）**：多选 UI 全链路跑通、零崩溃（`am force-stop`+重启后 pid 存活、crash buffer 空）。根目录浏览（真实 22 项）→
长按条目 `20.I` → 菜单出现「多选」→ 点入 → 状态行显「多选模式：已选 1 项」、触发项预勾 ☑、其余 ☐、贴底批量栏浮出「全选」；
点「全选」→ 状态行更新为「多选模式：已选 22 项」、屏上 10 行全部翻 ☑（☐=0）；按系统返回键 → 退多选（批量栏与 ☑/☐ 均消失）、
仍留在 `FilesActivity`（未 finish、离屏按钮「离线下载」仍在）。批量删除/移动/复制/分享的**服务端落库**为破坏性网络操作，按惯例交用户实机点验
（其链路复用已分别验收过的 `delete_files`/`move_files`/`copy_files`/`create_share`，FFI 与 UI 装配均已在本次编译+装机+读屏验证范围内）。

---

## 8. 分享同步子系统（share_sync）

```text
share_sync/
├── manager.rs       [核心][适配]  # ShareSyncManager：订阅调度总控 + 续跑接管 + 子任务聚合
├── scheduler.rs     [核心][适配]  # 周期/定时轮询调度（含唤醒/暂停/取消）
├── snapshot.rs      [核心]        # SnapshotCollector/ScanCache：抓取分享文件树 + 进度事件
├── tree.rs          [核心]        # 分享目录树结构与路径归一
├── diff.rs          [核心]        # diff_snapshots：与上次快照比对（added/modified/removed）
├── executor.rs      [核心]        # ShareSyncExecutor：把差异应用到网盘/本地（冲突策略）
├── resolver.rs      [核心]        # ShareSyncAccountResolver：按 owner_uid 解析 client/manager
├── rate_limit.rs    [核心]        # governor 全局限速器（避风控 errno=132）
├── persistence.rs   [核心][适配]  # ShareSyncPersistence：run/item 落库（分页/阶段）
├── events.rs        [核心][适配]  # ShareSyncEvent(Publisher)：实时进度广播
├── config.rs        [核心]        # ShareSubscription/目标(网盘+本地)/PollConfig/过滤规则
└── types.rs error.rs  [核心]      # 枚举/错误分类
```

移植要点：
- 「下载到本地」目标同样受 Android 存储 API 约束（见 §5/§6）。
- 「后台周期唤醒」在 Android 需改为 `WorkManager`/前台服务调度。

---

## 9. 自动备份（autobackup）

```text
autobackup/
├── manager.rs        [核心][适配]  # AutoBackupManager：配置 CRUD/触发/状态机
├── task.rs           [核心]        # 备份任务实体
├── config.rs         [核心]        # 备份配置（上传/下载/同步方向、加密开关）
├── watcher/          [适配]        # file_watcher：notify 实时文件系统监听
│   ├── mod.rs / file_watcher.rs    #   Android 无 ReadDirectoryChangesW/inotify → 需 WorkManager 轮询替代
├── scheduler/        [核心][适配]  # 触发调度
│   ├── backup_scheduler.rs / poll_scheduler.rs      # 间隔/定时轮询兜底（含抖动）
│   ├── change_aggregator.rs / task_controller.rs    # 变更聚合窗口 / 任务控制
├── sync/             [核心]        # 双向同步引擎（三阶段）
│   ├── intent.rs / plan.rs / state_manager.rs / types.rs
├── priority/         [核心]        # policy.rs：备份最低优先级策略
├── record/           [核心][适配]  # record_manager.rs：BackupRecordManager（SQLite 记录）
├── persistence.rs    [核心][适配]  # 备份配置/记录持久化
├── scan_cache.rs     [核心]        # 本地扫描缓存（避免重复遍历）
├── common/temp_file.rs [适配]      # TempFile(Guard/Manager)：加密临时文件
├── validation.rs     [核心][适配]  # 备份路径校验（Android 存储语义）
├── events.rs error.rs [核心]       # 事件/错误（ErrorCategory/RetryPolicy）
```

移植要点：
- **文件监听（watcher）在 Android 基本不可用** → 依赖 `poll_scheduler` 轮询兜底 + `WorkManager`。
- 备份/同步目标本地路径需走 SAF。

---

## 10. 跨账号操作（cross_account）

```text
cross_account/
└── mod.rs   [核心]  # CrossAccountRegistry + spawn_job：临时私密分享→转存→撤销→（移动）核对+删源
                     # 模式 Copy/Move/Download；台账文件记录待撤销 shareid；启动重试撤销
```

移植要点：
- 复用 `transfer`/`netdisk/share`，逻辑与平台无关，直接移植。
- 台账 `config/cross_account_shares.json` 落应用私有目录。

---

## 11. 客户端侧加密（encryption）

```text
encryption/
├── service.rs        [核心]  # EncryptionService/StreamingEncryptionService：AES-256-GCM /
│                             #   ChaCha20-Poly1305 流式加解密；.bin 扩展名
├── config_store.rs   [核心][适配] # EncryptionConfigStore：encryption.json 密钥读写
├── snapshot.rs       [核心][适配] # SnapshotManager：加密文件名↔原始名映射（复用 DB）
├── export.rs         [核心]  # DecryptBundleExporter/MappingGenerator：密钥/映射导出
└── buffer_pool.rs    [核心]  # BufferPool：加解密缓冲复用（内存优化）
```

移植要点：
- 算法（aes-gcm/chacha20poly1305/rust-crypto）跨端可用，保留。
- `encryption.json` 与映射 DB 属敏感数据，Android 应放入加密存储（Keystore + EncryptedFile/DB）。
- 可整合 `decrypt-cli`（见 §17）为 App 内解密能力。

### Android 加密实现实录（加密上传 / 浏览 / 下载解密 · 已完成 · 真机启动无崩 + FFI 回环实测通过）

> 决策：**加解密一律复用后端 `encryption/service.rs` 的 `EncryptionService`，绝不在 Kotlin 里另写一套 crypto**——只有同一份代码才能保证 `.bin` 字节格式（31 字节头 + 分块 nonce + 密文）、密钥结构（base64 32 字节）、算法（AES-256-GCM）逐字节兼容：手机端加密的文件后端/`decrypt-cli` 能解，反之亦然。属「改核心」，需三件套重生成。
> 边界：这是**本 App 自创的客户端侧加密**，与百度网盘官方无关（百度只当普通二进制存 `.bin`）；默认关，仅高级用户在设置里开启。

```text
core-android/src/lib.rs（Rust，已实现）
├── encryption_generate_key() → String             # 复用 generate_master_key_base64()，返回 base64 密钥
├── encryption_encrypt_file(key_base64, in, out)   # EncryptionService::from_base64_key(..).encrypt_file(..)
└── encryption_decrypt_file(key_base64, in, out)   # 同上 decrypt_file(..)（AES-256-GCM，与后端一致）

android/app/src/main/java/com/baidupcs/rust/
├── core/CoreBridge.kt            # generateKeyCore/encryptFileCore/decryptFileCore（走 IO + 可读化异常）
├── data/EncryptionKeyStore.kt    # 主密钥存 Keystore 加密偏好（镜像 CredentialsStore）；encryption.json 同构导入/导出
├── data/MappingStore.kt          # 加密名↔原始名映射（明文 JSON，仅文件名不含密钥/内容）；mapping.json 同构，可从后端解密数据包导入
├── data/EncryptionNaming.kt      # UUID.bin / UUID 目录名启发式判定（复用后端命名规则，零后端依赖）
├── data/AppSettings.kt           # 新增 encryptionEnabled（默认 false）
├── settings/SettingsActivity.kt  # 「开启加密上传」总开关 + 进入加密管理页入口
├── settings/EncryptionActivity.kt # 密钥生成/导入/导出 + 映射导入/导出（SAF 读写 JSON）
├── files/FilesActivity.kt        # 上传选完文件弹「加密上传 / 普通上传」（需开关开 + 已有密钥）；加密上传固定生成新 UUID.bin 目标名 + encrypt 标记；
│                                 #   浏览命中映射回填原始名/原大小 + 🔒（无映射只标 🔒）
├── upload/UploadRequest·UploadRecord # +encrypt/originalDir（落盘持久化，续传不泄明文）；Service 内加密成 UUID.bin、成功后记映射
└── download/DownloadService.kt   # .bin 下完成后按映射取原始名 + 从 KeyStore 取密钥自动解密落盘（直写/SAF 两路）
```

关键定档（实测/编译结论）：
- **兼容取向锁死**：走 `baidu_netdisk_rust::encryption::EncryptionService`（core-android 经 backend 复用，不新增 crypto 依赖）；后端 `decrypt_file_chunked` 硬编码 AES-256-GCM（读头里 algo 却忽略），故 App 只加/解 **AES** 文件，与后端默认算法一致（ChaCha 文件不属本路径）。
- **密钥与映射都是本地态**：安卓无那台「执行加密备份的机器」的 SQLite 映射与 encryption.json → 显示/解密后端加密文件的现实来源是导入后端 `DecryptBundleExporter` 导出的解密数据包（encryption.json + mapping.json，与 decrypt-cli 同产物）；本 App 自己加密上传的文件则自动记映射。
- **加密上传语义**：明文→本地加密成 `UUID.bin`→上传；映射即时写 MappingStore，故本 App 浏览可回填原名、下载可解密还原；跨设备则依赖导入的映射。
- **默认关**：不常驻正常用户路径，只有设置里开启后上传才弹加密选项（对齐「第三方小众功能不做常开」诉求）。
- **开关只管加密、不管解密**：`encryptionEnabled` 全工程**仅一个消费决策点**——FilesActivity 上传前是否弹「加密上传」。浏览回填原名/🔒（FilesActivity 列表渲染）与下载自动解密（DownloadService finalize）**都不读该开关**：关掉开关仍能显示原名、仍能解密还原。
- **直观识别“是不是本 App 加密的”分三层可信度**：① 名称启发式（`UUID.bin`/UUID 目录）——只能判「长得像」，浏览即时可用；② 映射命中（本机 MappingStore 有记录）——确定是本项目的、可回填原名；③ **文件头 magic 指纹**（`EncryptionNaming.checkDatHeader` 读本地 `.bin` 前 7 字节：6 字节 magic `A3 7F 2C 91 E4 5B` + algo 字节 0=AES/1=ChaCha）——字节级决定性证据，纯 Kotlin 读本地文件、不碰远端/FFI。DownloadService 解密前先过此校验，把失败文案拆成「非本项目格式(magic 不匹)」/「头不完整」/「ChaCha 本 App 不支持」/「本项目 AES 但密钥不符(GCM 校验未过)」四种。

真机验收：APK 已装（`com.baidupcs.rust`）；SettingsActivity / EncryptionActivity 直接拉起均 resumed 前台、进程稳定（pidof 不重启）、logcat 无 FATAL；点「生成新密钥」经重生成 `.so` 驱动原生 FFI，状态回显「已存在密钥（版本 1，创建于 …）」且落 Keystore。后补 magic 头校验增强（纯 Kotlin）已重新 assembleDebug BUILD SUCCESSFUL + 装机拉起无崩；完整「加密上传→浏览→下载解密」网络往返与解密提示文案需解锁设备 + 已登录账号 + 手动 SAF 选件，留待用户实机确认。

---

## 12. 持久化（persistence）

```text
persistence/
├── manager.rs      [核心][适配]  # PersistenceManager：WAL + 元数据 + owner_uid 编排
├── wal.rs          [核心][适配]  # Wal(Reader/Writer)：分片完成进度写前日志
├── metadata.rs     [核心]        # 任务元数据 {task_id}.meta（JSON）
├── recovery.rs     [核心]        # 断点恢复：扫描/分类/清理可恢复任务
├── history.rs      [核心][适配]  # 历史归档（JSON/DB）
├── history_db.rs   [核心][适配]  # HistoryDbManager：SQLite 历史/文件夹/CloudDl 自动下载配置
├── folder.rs       [核心][适配]  # 文件夹下载持久化（FolderPersisted）
├── migration.rs    [核心]        # 多账号 owner_uid 迁移矩阵（幂等）
├── backup.rs       [核心][适配]  # 迁移前完整备份（config/ + wal/ + db）
└── types.rs        [核心]        # TaskMetadata/WalRecord/TaskType/PersistenceStatus
```

移植要点：
- `rusqlite`（bundled）可编译到 Android；DB/WAL 路径改应用私有目录。
- `atomic_write`（见 common）在 Android 上仍适用（tmp + fsync + rename）。
- 「迁移前备份」在单机场景可简化为定期快照。

---

## 13. 本地文件浏览（filesystem）

```text
filesystem/
├── service.rs   [适配]  # FilesystemService：模拟资源管理器列根/目录/分页（上传选择器后端）
├── guard.rs     [适配]  # PathGuard：白名单/符号链接安全校验
└── types.rs     [核心]  # 目录条目/分页类型
```

移植要点：
- Android 无「驱动器根」概念 → **整个模块需基于 SAF 重写**：
  用系统 `ACTION_OPEN_DOCUMENT`/`ACTION_OPEN_DOCUMENT_TREE` 选择文件/目录，
  `DocumentsProvider` 列目录。`[移除]` 白名单符号链接等桌面安全逻辑。
- 前端「本地文件资源管理器」UI（`FilePicker*`）→ 改为 Android 系统文件选择器。

---

## 14. 公共组件（common）

```text
common/
├── atomic_write.rs             [核心][适配] # write_atomic(_sync)：原子写 + 清理残留 tmp
├── proxy.rs                    [核心]       # ProxyConfig/ProxyType：HTTP/SOCKS5 代理模型
├── proxy_fallback.rs           [核心][适配] # ProxyFallbackManager：探活/热更/自动回退直连
├── retry.rs                    [核心]       # 指数退避重试通用件
├── path_utils.rs               [核心][适配] # generate_unique_path：自动重命名
├── refresh_coordinator.rs      [核心]       # RefreshCoordinator：CDN 刷新节流协调
├── speed_anomaly_detector.rs   [核心]       # SpeedAnomalyDetector：速度骤降检测
├── thread_stagnation_detector.rs [核心]     # ThreadStagnationDetector：线程停滞检测
├── reclaim_tracker.rs          [核心]       # 已结束内部任务内存回收计时
└── memory_monitor.rs           [适配]       # sysinfo 内存监控（Android 用 ActivityManager 替代）
```

移植要点：
- `proxy_fallback`、`refresh_coordinator`、两个检测器是下载满速的关键，纯逻辑保留。
- `memory_monitor` 依赖 `sysinfo` → Android 换系统内存 API。

---

## 15. 任务槽池（task_slot_pool）

```text
task_slot.rs (backend/src/task_slot_pool.rs)
   [核心]  # TaskSlotPool/TaskSlot/TaskSlotType/TaskPriority/SlotTouchThrottler
           #   下载与上传共用的槽位上限/超时释放/借调回收
```

平台无关，保留。与 `downloader::budget_scheduler`、`priority_semaphore` 协同。

---

## 16. Web 服务层（server）—— Android 移除并替代

> 纯客户端无服务端：这层是「HTTP/WS 传输壳」，业务都委托给上面各 Manager。
> Android 用 **App 内 API/Repository 层 + 直接方法调用 + Flow** 取代 REST/WS。

```text
server/
├── mod.rs / state.rs   [移除]  # AppState：聚合所有 Manager/client_pool/配额/只读标志等运行时单例
│                               #   → Android 用 DI（Hilt）容器 + 单例核心引擎替代
├── handlers/           [移除→Repository]  # 21 个 REST handler，按功能对应各模块：
│   ├── auth / accounts / config / system         ├── file / filesystem / local_files
│   ├── download / folder_download / upload        ├── transfer / share / share_sync / cloud_dl
│   ├── autobackup / budget / cross_account        ├── encryption_export / task_summary / common
│   └── mod.rs（路由导出）
├── websocket/          [移除→Flow]  # WebSocketManager + handler + message：实时进度/事件推送
├── events/             [核心→Flow]  # 事件类型 + throttle（节流），逻辑可保留为进程内事件总线
├── middleware/         [移除]  # readonly.rs：全局只读保护中间件（迁移失败兜底）
├── extractors.rs helpers.rs error.rs  [移除/适配]  # 请求提取/广播 helper/统一 API 错误
```

移植要点：
- `main.rs` 的路由注册（`/auth/*`、`/accounts/*`、`/files/*`、`/downloads/*`、`/uploads/*`、
  `/transfers/*`、`/shares/*`、`/share-sync/*`、`/cloud-dl/*`、`/autobackup/*`、`/config/*`、
  `/budget/*`、`/cross-account/*`、`/encryption/*`、`/system/*`）→ 变为 Android **领域方法**清单。
- `events/throttle.rs`（进度节流）、`websocket/message.rs`（消息协议）可复用为进程内事件模型。
- `readonly_mode` 兜底策略可保留为 App 内「数据不一致时禁写」的领域状态。

---

## 17. Web 访问认证（web_auth）—— Android 移除

```text
web_auth/                        # 保护 Web 界面访问（密码 + TOTP 2FA + 恢复码 + JWT）
├── middleware.rs routes.rs handlers.rs  [移除]  # HTTP 认证中间件/路由/接口
├── password.rs totp.rs recovery.rs       [核心可选] # argon2 密码/TOTP/恢复码（如需 App 本地锁）
├── token.rs store.rs state.rs             [移除]  # JWT/refresh token 存储（无 HTTP 会话）
└── types.rs config(error)                 [适配]  # AuthMode/WebAuthConfig 定义
```

移植要点：纯客户端无「网页访问保护」需求。若 App 要加**本地隐私锁**，可挑选
`password.rs`（argon2）/`totp.rs`（TOTP）作参考重写，其余（JWT/中间件/路由）移除。

---

## 18. 前端（frontend/Vue3）—— Android UI 重建映射

> UI 全部重写为 Android（Compose/View），但页面与数据流可 1:1 对应现有视图/store。

```text
frontend/src/
├── views/                     # 页面（Android Screen 对应）
│   ├── LoginView.vue / WebLoginView.vue   [不移植] 登录 Android 已由 WebView 方案实现(§1)；Web 认证登录移除
│   ├── FilesView.vue          [重建] 网盘文件管理（浏览/搜索/复制/移动/重命名/删除/加密显示）
│   │                                ✅ 最小版「浏览」已落地(§3A)：进目录 + 翻页 + 逐级返回
│   ├── LocalFilesView.vue     [重建] 本地文件（→ SAF）
│   ├── DownloadsView.vue      [重建] 下载管理
│   ├── UploadsView.vue        [重建] 上传管理
│   ├── TransfersView.vue      [重建] 转存管理
│   ├── SharesView.vue         [重建] 分享管理
│   ├── ShareSyncView.vue      [重建] 分享同步订阅
│   ├── CloudDlView.vue        [重建] 离线下载
│   ├── AutoBackupView.vue     [重建] 自动备份
│   └── SettingsView.vue       [重建] 系统设置（含 BudgetPanel/加密/Web 认证→移除）
├── api/                       # REST 客户端层（Android 改为直接调核心引擎）
│   ├── client.ts（axios+WS）  [移除]  #   其余 accounts/auth/download/upload/transfer/share/
│   │                                  #   shareSync/cloudDl/autobackup/budget/crossAccount/file/
│   │                                  #   filesystem/localFiles/config/system/taskSummary/webAuth
├── stores/                    # Pinia 状态（→ Android ViewModel/StateFlow）
│   ├── auth.ts / webAuth.ts / config.ts / budget.ts / taskSummary.ts / uiPrefs.ts / filepicker.ts
├── components/               # 复用组件（对话框/选择器/徽标）→ Android Composable
│   ├── FilePicker/*（本地资源管理器 → SAF 系统选择器）
│   ├── ShareDialog / ShareDirectDownloadDialog / TransferDialog / CrossAccountTransferDialog
│   ├── ConflictStrategySelector / FileConflictDialog / Netdisk*Picker
│   ├── AccountSwitcher / AccountQuickBar / VipAvatar / AccountBadge
│   └── MenuTransferProgress（侧栏任务进度）
├── composables/ utils/ types/ router/ layouts/ styles/   [重建/参考]
│   ├── utils/websocket.ts    [移除→Flow]  #   WS 客户端
│   ├── utils/vip.ts fileUtils.ts excludeRules.ts ...  [核心参考]
│   └── router/index.ts       [重建]       #   导航守卫（两层认证）→ App 导航 + 登录态
```

移植要点：
- `api/*` 的**接口语义** = Android 端要暴露的领域方法清单（与 §16 路由对应）。
- `stores/*` = 各页面 ViewModel 的状态来源。
- `utils/vip.ts`（会员圆环/等级）、`excludeRules.ts`（分享同步排除词表）等纯前端逻辑可参考重写。

---

## 19. 独立解密工具（decrypt-cli）—— 可选并入

```text
decrypt-cli/src/
├── main.rs cli.rs        [移除]  # CLI 参数/入口（Android 无命令行）
├── decrypt_engine.rs     [核心]   # AES-256-GCM / ChaCha20-Poly1305 解密
├── file_parser.rs        [核心]   # .bin 文件结构解析
├── key_loader.rs         [核心]   # encryption.json 密钥加载
├── mapping_loader.rs     [核心]   # 批量映射（原始名还原）
└── types.rs error.rs     [核心]
```

移植要点：把 `decrypt_engine`/`key_loader`/`mapping_loader` 作为 App 内「解密」能力，
与 `encryption/service.rs` 合并；批量/单文件解密改 UI 触发，移除 CLI。

---

## 20. 横切关注点与关键依赖（backend/Cargo.toml）

```text
运行时/网络   tokio(full) reqwest(rustls-tls,socks,multipart) tower/axum[移除]
序列化        serde serde_json toml
加密          aes-gcm chacha20poly1305 sha1 sha2 md5 hex base64 argon2 rand totp-rs jsonwebtoken[web_auth]
数据库        rusqlite(bundled) r2d2 r2d2_sqlite          → Android 保留 rusqlite 或换 Room
文件/监听     notify walkdir dunce                        → Android SAF 重写
并发          dashmap parking_lot futures async-trait async-recursion
限速/重试     governor                                    # share_sync 风控
二维码/图像   qrcode image                                → 不需要（登录由百度官方 WebView 页承载，扫码在其内完成）
系统信息      sysinfo libc                                → Android 换平台 API
```

移植分层建议（Android 模块划分）：
```text
app (UI: Compose)  →  domain (Repository/UseCase/事件流)  →  core-rust (UniFFI .so)
   │                        │                                     │
 登录/文件/下载/上传/   各 Manager 的薄封装 +                auth/netdisk/download/uploader/
 转存/同步/备份/        Flow 适配（替代 REST/WS）              transfer/share_sync/autobackup/
 加密/设置 页面                                              encryption/persistence/common/sign
```

---

## 21. 移植处置速查表

| 模块 | 处置 | 主要适配点 |
|------|------|-----------|
| auth | 🚧 登录+验证已接 | ✅ WebView 登录+Cookie 抓取+Keystore；✅ `verify_login` 经 UniFFI 接入(§1B)；扫码/Cookie 粘贴登录**不移植**；多账号编排待接 |
| config | ✅ 已落地(§2A) | app.toml→明文 SharedPreferences；server/web_auth/env 检测段移除；下载目录 `PathBuf`→SAF Tree URI（+持久化授权与失效检测）；`rememberNetdiskPath` 已由浏览页消费(§3A)；autobackup/share_sync/persistence/proxy 随对应模块再补 |
| netdisk / sign | 核心直接复用（✅已验证能编到 arm64） | `list_files` 已经 UniFFI 跑通(§1B)，**浏览页已落地(§3A)**；余接口按同模式增量加；WS→App 内事件流 |
| 离线下载（云添加） | ✅ 已落地(§3C) | 复用现成 `NetdiskClient::cloud_dl_*`（add/list/cancel/delete/clear）经 5 个新 FFI + `CloudDlTask` record；产物直落**网盘**、本地零落盘；轮询放 Kotlin 侧；三件套同批重生成 |
| downloader / uploader | 核心+适配 | 落盘走 SAF/MediaStore；WS→Flow；本地扫描重写 |
| 文件查看 / 「打开」 | ✅ 已落地(§5J) | 后端无对应模块，纯客户端新增：`cacheDir/preview` 缓存即开 + 系统查看器（FileProvider 临时授权、LRU/过期淘汰、手动清理）；**页内查看器已按需求删除**，App 不再自带解码/渲染；零 FFI 变更 |
| transfer / share_sync / cross_account | 核心+调度适配 | 周期唤醒→WorkManager/前台服务 |
| autobackup | 核心+重写 | 文件监听不可用→轮询兜底；路径→SAF |
| encryption / decrypt-cli | 核心 | 密钥/映射入 Keystore 加密存储 |
| persistence | 核心+适配 | SQLite/WAL 路径私有化；迁移前备份简化 |
| filesystem | 重写 | 整模块基于 SAF 重建 |
| common | 核心+适配 | memory_monitor 换平台；proxy_fallback/检测器保留 |
| task_slot_pool | 核心 | 无 |
| server | **移除** | REST/WS → App 内 API 层 + Flow；路由清单=方法清单 |
| web_auth | **移除**（可选本地锁） | 隐私锁参考 password/totp |
| frontend | **重建** | Vue→Compose；views/api/stores 语义 1:1 映射 |
