# 架构

## 一句话

同一个百度网盘客户端，两套代码形态、三种跑法：

| 形态 | 代码 | 怎么跑 |
|---|---|---|
| Web 部署 | `backend/` + `frontend/` | Docker 或服务器上常驻 |
| 桌面/本机 | 同上 | 本机 `cargo run` + 打开浏览器（同一进程伺服 API 与静态页） |
| Android | `android/` + `core-android/` + `core-recycle-android/` | APK，Kotlin UI 通过 UniFFI/JNA 调 Rust 核心 |

三者共用同一套网盘协议实现，但**不共用 UI 层**，也不共用持久化层。

```
┌─────────────────────────── Android APK ───────────────────────────┐
│  android/  (Kotlin, Miuix Compose UI + legacy View migration)      │
│    UI 页面 ── 存储(SharedPreferences/JSON) ── 调度(WorkManager)     │
│                    │  JNA + uniffi 绑定                            │
│                    ├──────────────────┐                            │
│                    ▼                  ▼                            │
│  core-android/                    core-recycle-android/             │
│  (Rust cdylib)                    (独立轻量 UniFFI 库)              │
│       └──────────────复用 backend 的 netdisk 模块───────────────┘    │
└───────────────────────────────────────────────────────────────────┘

┌──────────────────── Web / 桌面版 ────────────────────┐
│  frontend/ (Vue 3 + Element Plus + Vite)             │
│        │ HTTP / WebSocket (localhost:18888)          │
│        ▼                                             │
│  backend/ (axum + tokio, 单进程同时伺服 API 与静态页) │
│    下载引擎 / 上传引擎 / 转存 / 分享同步 / 自动备份      │
│    持久化: SQLite + 文件 + WAL                        │
└─────────────────────────────────────────────────────┘
```

## 目录职责

| 路径 | 是什么 | 备注 |
|---|---|---|
| `backend/` | Rust 服务端：网盘 API、下载/上传引擎、转存、分享同步、自动备份、Web 服务 | 桌面版与 Web 版的全部业务逻辑 |
| `frontend/` | Vue 3 + TypeScript 的 Web 界面 | 只在 Web/桌面形态使用 |
| `core-android/` | Rust `cdylib`，通过 [uniffi](https://mozilla.github.io/uniffi-rs/) 把后端能力暴露给 Kotlin | **只挑需要的模块**编译进 APK，不含 server/web_auth |
| `core-recycle-android/` | Android 回收站专用 UniFFI `cdylib`，复用 backend 网盘客户端的分页列表和恢复接口 | 单独打包，避免改动 Android 主核心 |
| `android/` | Android App（Kotlin，Miuix Compose 为统一组件层，旧 View 页面迁移中） | UI、本地存储、后台调度 |
| `decrypt-cli/` | 独立的命令行解密工具 | 与主程序解耦，可单独分发 |
| `docs/` | 本文档 | 见 [README](README.md) |
| `scripts/`、`tests/`、`config/` | 打包脚本、集成测试、运行期配置样例 | |

## backend 模块（Rust）

按职责分组，Android 侧是否需要移植在最后一列：

| 模块 | 职责 | Android |
|---|---|---|
| `auth` | 登录（扫码 / Cookie）、会话、多账号 | ✅ 已移植 |
| `netdisk` | 网盘 HTTP API 客户端（列出、上传、下载、分享、回收站…） | ✅ 核心 |
| `sign` | 请求签名 | ✅ 核心 |
| `downloader` | 多线程分片下载、断点续传、CDN 刷新检测 | ✅ 已移植 |
| `uploader` | 分片上传、秒传、冲突策略、目录扫描、调度队列 | ⚠️ 部分：分片与秒传在核心里（`uploadFileCore`），扫描/冲突/调度未移植（见 [roadmap.md](roadmap.md)） |
| `transfer` | 分享链接转存、分享直下 | ✅ 已移植 |
| `share_sync` | 分享订阅与增量同步 | ⚠️ 客户端侧自建（WorkManager） |
| `autobackup` | 定时/监听备份 | ⚠️ 客户端侧自建（相册备份） |
| `encryption` | 客户端侧 AES-256-GCM 加密与文件名映射 | ✅ 已移植 |
| `persistence` | SQLite 持久化、任务恢复 | ❌ 用 SharedPreferences/JSON 替代 |
| `filesystem` | 本地文件浏览（上传选择器） | ❌ 系统 SAF |
| `cross_account` | 跨账号复制/移动/下载 | ❌ 未移植（手机端只有多账号切换，没有跨账号搬运） |
| `config` | 运行期配置（`app.toml`）、原子写入 | ❌ Android 用 `SettingsStore` |
| `server`、`web_auth` | axum 路由、JWT/TOTP 访问认证 | ❌ Android 无 HTTP 服务 |
| `common`、`task_slot_pool` | 公共类型、并发槽位分配 | ❌ 未移植：并发由 `DownloadRepository`/`UploadRepository` 的计数控制在 Kotlin 侧 |

## Android 侧分层

```
android/app/src/main/java/com/baidupcs/rust/
├── MainActivity.kt        启动路由与「我的」页（含该页面的调度装配）
├── core/                  Rust 绑定（CoreBridge 手写封装 + uniffi 生成代码）
├── ui/                    通用 UI 基建（BaseActivity、表单助手、通知渠道、电池豁免组件）
├── data/                  本地存储与平台封装（凭证、设置、记录、SAF、WebDAV）
├── work/                  通用后台设施（周期任务模板、会话定时器）
├── files/                 网盘文件管理页
├── download/ upload/      传输列表 + 前台服务 + 仓库
├── share/ transfer/       分享订阅 / 分享转存
├── backup/                相册自动备份（最复杂的一块，见 backup.md）
├── archive/ clouddl/      归档打包、离线下载
├── login/ account/        登录与账号管理
├── settings/              系统设置、加密、归档设置
└── log/                   落盘日志（Logger / Redactor / CrashHandler / LogExport，见 logging.md）
```

依赖方向是一条向下的漏斗：**页面 → data/work/ui → core**。`core/` 不反向依赖任何 UI；
`work/` 不认识具体业务（拿 lambda 或 worker class）；`ui/` 不认识业务模型。
`log/` 是横切设施：谁都可以 `Logger.*`，但它自己不依赖任何业务包。

## 关键设计取舍（以及为什么）

1. **Android 不做 HTTP 服务**：桌面版的 UI 与逻辑之间隔着一条 HTTP，Android 直接把 UI 建在同一进程里，
   少一层序列化、少一个端口、少一个被局域网攻击的入口。代价是 UI 与 Rust 核心耦合更紧（`CoreBridge`）。
2. **Miuix 作为统一 UI 层**：所有 Compose 页统一经过 `ui/PcsMiuixTheme`；可复用导航、刷新、卡片、表单和动效放在 `ui/` 公共组件。旧 View 页面按页面迁移到 Miuix Compose，在迁移完成前不得继续扩充原生控件实现。
3. **不依赖 GMS / FCM**：国内环境没有 Google 服务，任何"服务器推醒死进程"的方案都不可用。
   后台工作统一走 WorkManager 与进程存活期的会话定时器；相册实时扫描使用 `ContentObserver`
   （本地 Binder 回调，不走网络）。网盘目录另外在整个应用退后台 2 小时后排一次联网刷新，回前台取消并在下次退后台重计时。详见 [android.md](android.md)。
4. **持久化用 SharedPreferences + JSON 文件**，不引 Room：数据结构是"最多几十条配置 + 上千条记录 key"，
   SQLite 的收益不抵它的迁移成本。记录类存储统一继承 `data/JsonListStore<T>`。
5. **凭证走 `EncryptedSharedPreferences`**：BDUSS 等同账号口令，明文落盘等于送号。代价是 root 也读不出明文
   （keystore 里的密钥不可导出），调试时只能让 App 自己去请求。
6. **周期任务收敛到 `work/PeriodicWork.kt`**：WorkManager 的 `enqueueUniquePeriodicWork + UPDATE`、
   指数退避、网络约束这套样板原来在两个调度器里各写一遍，语义一致而代码重复。
