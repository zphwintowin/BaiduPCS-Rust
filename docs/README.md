# 文档索引

这个仓库有两套东西：**上游的 Rust + Vue 网盘客户端**（`backend/` + `frontend/`），和在此基础上移植的
**Android 纯客户端**（`android/` + `core-android/`）。文档按"读的人想干什么"来组织，而不是按"移植过程"。

## 先看业务链路

从用户入口定位到页面、状态、后台服务、Rust 核心和数据存储，请先看 [Android 业务链路与代码导航](business-flows.md)。需要跨端架构时看 [架构](architecture.md)。

## 按需求找

| 我想… | 看这里 |
|---|---|
| 先跑起来看看 | [build.md](build.md)（构建）→ [README](../README.md)（Docker/安装） |
| 搞懂整体架构、三端怎么分工 | [architecture.md](architecture.md) |
| 从用户操作追到具体代码 | [business-flows.md](business-flows.md)（浏览、传输、分享、备份与平台支撑） |
| 改 Android 客户端（加页面、调交互） | [android.md](android.md)（包结构/页面/权限/调试） → [conventions.md](conventions.md) |
| 调整网盘列表缩略图或缓存 | [android.md](android.md#列表缩略图与缓存)（接口字段、设置开关、缓存清理） |
| 调整网盘目录缓存、Tab 切换或后台刷新 | [android.md](android.md#网盘-tab-切换与目录刷新)（LRU 快照、24 小时有效期、失效条件与 2 小时后台刷新） |
| 调整底栏、首页快捷菜单、Miuix 控件或页面切换动画 | [android.md](android.md#底部导航与-miuix)（导航、快捷操作、尺寸与过渡） |
| 调整首页分类、横向滑动或下拉刷新 | [android.md](android.md#分类切换与缩略图行复用)（分类按钮、分页吸附、缓存与手势方向） |
| 修自动备份的 bug | [backup.md](backup.md)（这套逻辑最绕，单列一篇） |
| 改分享同步（双树勾选 / 索引 / 版本号） | [share-sync.md](share-sync.md) |
| 用户报错、要看日志 | [logging.md](logging.md)（落盘日志、脱敏规则、导出与排查话术） |
| 参与贡献 | [conventions.md](conventions.md) + [CONTRIBUTING.md](../CONTRIBUTING.md) |
| 看还没做什么 | [roadmap.md](roadmap.md) |
| 查某个后端模块是怎么移植的（历史） | [porting-log.md](porting-log.md) — 仅供追溯，**不要当现状读** |

## 文档地图

### 业务与架构

- [architecture.md](architecture.md) — 三端架构、模块职责、关键设计取舍
- [business-flows.md](business-flows.md) — 从 Android 用户入口到页面、服务、核心接口与存储的调用链
- [android.md](android.md) — Android 客户端：包结构、页面清单、触发模型、权限模型、真机调试
- [android.md：列表缩略图与缓存](android.md#列表缩略图与缓存) — 百度缩略图字段链路、默认开启的缓存设置及手动清理
- [android.md：分类切换与缩略图行复用](android.md#分类切换与缩略图行复用) — 行复用崩溃、请求串行化与真机复验
- [backup.md](backup.md) — 相册自动备份：配置/台账/远端去重/目录约定/调度/通知/失败分层
- [share-sync.md](share-sync.md) — 分享同步：落盘索引、双树勾选、版本号与覆盖、取消语义、进备份

### 开发、运维与历史

- [logging.md](logging.md) — 日志与诊断：两个开关、落盘与轮转、脱敏规则、导出、排查话术
- [build.md](build.md) — 构建与打包（Rust / Vue / Android / Docker）
- [conventions.md](conventions.md) — 代码约定（Kotlin 手写 View 的取舍、注释风格、包边界规则）
- [roadmap.md](roadmap.md) — 已完成 / 已知缺口 / 风险
- [porting-log.md](porting-log.md) — 移植实录索引（完整史料仍是仓库根的 [`ANDROID_PORT_COMPONENT_MAP.md`](../ANDROID_PORT_COMPONENT_MAP.md)）

## 维护约定

1. **文档只写现状**。"移植到哪一步了"进 [porting-log.md](porting-log.md)，不要混进正文。
2. **状态标记要真**：写"已实现"之前先在代码里找到它；找不到就写缺口（见 [roadmap.md](roadmap.md)）。
   同理，写"未实现"之前也去代码里找一遍——文档里最容易错的就是这两类断言。
3. **改了结构就改文档**：新增/重命名包、页面、配置文件时，同一提交里更新 [android.md](android.md)。
4. 文档里的路径一律写**相对仓库根**的完整路径（如 `android/app/src/main/java/com/baidupcs/rust/backup/BackupEngine.kt`），
   不要只写文件名——文档里出现 `BackupEngine.kt` 而不知道在哪个包，等于没写。
5. 数字（行数、文件数、常量值）要么不写，要么写清楚它是**实测值**并附上核对日期，因为数字最容易腐坏。

## 文档自检（改完文档跑一遍）

这些命令的输出应当为空（或只剩历史档案/CHANGELOG 里的记录）。它们是过去真实踩过的坑：

```powershell
# 1) 加密后缀：代码里是 .bin，文档里出现 .dat 就是错的（史料与 CHANGELOG 除外）
Select-String -Path docs\*.md, README.md -Pattern '\.dat'

# 2) 曾经写过"文件管理拆成浏览/操作/传输/上传"——那次拆分没有发生
Select-String -Path docs\*.md, README.md -Pattern '浏览 / 操作 / 传输 / 上传'

# 3) 曾写过"文件夹暂不支持下载"——早已实现
Select-String -Path docs\*.md, README.md -Pattern '文件夹暂不支持下载'

# 4) 大文件行数是实测值，改过就要同步
(Get-ChildItem android\app\src\main\java\com\baidupcs\rust -Recurse -Filter *.kt |
  ForEach-Object { [System.IO.File]::ReadAllLines($_.FullName).Count }) | Measure-Object -Sum
```

第 4 条的实测结果如果和 [roadmap.md](roadmap.md)、[conventions.md](conventions.md) 里写的不一致，
说明代码改了而文档没跟——先改文档，再继续。

