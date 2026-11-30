# 代码约定

Rust / TypeScript / Vue 部分的规范见 [CONTRIBUTING.md](../CONTRIBUTING.md)。这篇只讲 Android 侧
（Kotlin）以及跨端的通用约定。

## 通用

- **注释写"为什么"，不写"是什么"**。`// 增加计数` 这类注释不要写；`// 台账只是快路缓存，远端才是真相`
  这种必须写——它解释了代码为什么长这样。
- **不为将来预留抽象**。一个接口只有一个实现就别抽接口（`backup/` 里曾有一批单实现抽象，已收敛）。
- **失败要能被看见**。这个项目在作者机器上 `logcat` 恒为空，所以"只打日志"等于不可见：
  用户操作产生的失败必须有 UI 出口（toast / 状态行 / 通知）。落盘日志用 `Logger`（见
  [logging.md](logging.md)），它是"事后复盘"的补充，不是替代品。

## Kotlin / Android

### 布局

- **Miuix 是 Android 用户界面的统一组件与主题入口**。Compose 页面统一经 `ui/PcsMiuixTheme`；共享页签、刷新、卡片、按钮和表单样式集中在 `ui/`，页面不得各自复制动画或外观。旧 View 页面迁移期间由 Manifest 的 `Theme.BaiduPCS` 使用同一组 Miuix 调色板给系统控件做兼容着色；新增/改造页面优先用 Miuix Compose，不再新增原生 View 页面或原生控件样式。
- `ui/Forms.kt` 只保留存储键到选项下标的 `indexOfKey` 小函数；表单和按钮直接使用 Miuix Compose 组件。
- `BaseActivity` 提供 `pageScope`、`dp`、`toast` / `toastLong` 与公共 Miuix 提示入口，供页面和页面助手类共用。

### 包边界

| 包 | 只做 | 不要 |
|---|---|---|
| `ui/` | 与业务无关的 UI 基建（基类、通用控件、通知渠道、电池豁免组件） | 引用 `backup/`、`files/` 等业务包 |
| `data/` | 存储与平台封装（SharedPreferences、SAF、凭证、密钥） | 持有 Activity / 弹窗 |
| `work/` | 与业务无关的后台设施（`PeriodicWork`、`SessionTicker`） | 认识 `BackupConfig` 之类业务模型 |
| 业务包 | 页面 + 该业务的引擎/调度/通知 | 被 `ui/`、`data/`、`work/` 反向依赖 |

`core/` 是唯一允许被所有层依赖的包；它不反向依赖任何 UI。

> 判据是"依赖谁"而不是"名字像什么"：`backup/BaiduAlbumDir.kt` 描述的是百度网盘 App 的目录约定，看起来像
> 通用平台知识，但它要返回 `BackupConfig.GROUP_*` 这些枚举值——一旦挪进 `data/`，就变成 `data → backup` 的
> 反向依赖。当前留在 `backup/` 是刻意的。

### 页面大小

目标（不是现状）：

- Activity ≤300 行。超过说明该拆了：把"表单构建/校验"抽成 `XxxForm`，把"一段独立流程"抽成
  `XxxAligner` / `XxxPicker`，把"文本拼装"抽成 `TextView` 扩展（`backup/` 的四个文件就是这么拆的：
  `BackupActivity` 从 655 行降到 225 行）。
- 单个文件 ≤450 行（`core/baidupcs_core.kt` 是 uniffi 生成物，不受此限）。

现状（2026-10-31 实测，全仓 97 个 `.kt` / 24,995 行；超标的是历史债，新代码不要再加进去）：

| 文件 | 行数 | 拆分阻力 |
|---|---|---|
| `files/FilesActivity.kt` | 2645 | 预览/批量流与 `onActivityResult`、`observeDownloads` 耦合，需先解耦时序 |
| `settings/SettingsActivity.kt` | 886 | 每加一个设置项就长一截，可先抽「下载/上传/加密/日志/缓存」五个分组 |
| `transfer/ShareTransferActivity.kt` | 原 753 | 转存控制器现由首页浮层承载，已移除独立页面分支 |
| `settings/ArchiveActivity.kt` | 607 | 归档任务列表 + 配置 |
| `share/ShareSyncActivity.kt` | 593 | 双树 UI + 进度弹窗 + 动作编排，可把树与适配器抽成独立文件 |
| `core/CoreBridge.kt` | 527 | 36 个 FFI 封装函数，可按域拆成 download/upload/share/encryption 几个文件 |
| `login/LoginActivity.kt` | 466 | WebView 抓 Cookie 与扫码两套流程 |

超过 300 行的 Activity 另还有 `ShareSubscriptionActivity`（405）、`DownloadListActivity`（400）、
`EncryptionActivity`（354）、`MainActivity`（314）。**新代码不要往这些文件里加**，先想清楚该落在哪个新文件。

### 持久化

- 键值设置走 `data/SettingsStore`；列表型记录继承 `data/JsonListStore<T>`（它统一了 `commit()` 落盘与
  "PREFS_FILE 不能带 `.xml`" 这些坑）。
- 需要加密落盘的一律走 `data/SecurePrefs`（进程内缓存同一个 `EncryptedSharedPreferences` 实例，
  避免每次 new store 都去 Keystore 解一遍主密钥）：凭证 `CredentialsStore`、备份口令 `ArchivePasswordStore`、
  加密映射 `MappingStore`。**不要**把 BDUSS/口令/原始文件名写进普通 prefs、普通文件或日志。
- 加密映射表早期是明文 `files/encryption_mapping.json`，现在是 `baidupcs_encryption_mapping` 加密存储；
  旧明文文件在首次读取时自动迁移并删除（见 `MappingStore.migrateLegacy`）。
- JSON 手工组/解（`org.json`），不引序列化框架。

### 权限与后台

- 用户发起动作时才申请权限，不在启动时弹一长串。
- requestCode：**9xxx 给共享组件**（`BackgroundPower.REQ_NOTIFICATIONS = 9101`），1xxx–2xxx 给页面私有。
- 不要连着发两个 `requestPermissions`；要串行就用一个 `pending` lambda 排队。
- 需要电池豁免/通知能力时用 `ui/BackgroundPower`，不要自己写 Intent 回退链；入口和状态由页面以 Miuix Compose 呈现。
- 周期任务用 `work/PeriodicWork`；按需任务用 `CoroutineWorker` + 唯一任务名。

### 日志与脱敏（强制）

> 这一节是**硬性要求**，不是建议：新增功能、修 bug、重构，只要碰到用户可见的行为，就必须同时满足
> 下面四条，否则不合并。原因很实际——作者机器上 `logcat -d` 恒为空，用户导出的日志是唯一的事后证据；
> 而那段日志会离开设备（发给开发者），所以它同时又必须是"泄露了也无害"的。

1. **新增功能必须自带日志**。至少覆盖：入口（做了什么、参数用指纹）、关键步骤与耗时、
   每一条失败分支（含可自愈的重试）。级别按原有两档开关（`log/Logger.kt`）分工，**不要混用**：

   | 级别 | 用途 | 落盘条件 |
   |---|---|---|
   | `v` | 逐步流水（每个循环项、每个回调） | 详细档 |
   | `d` | 一次操作的细粒度：耗时、缓存裁剪、退避/节流命中、每次状态保存 | 详细档 |
   | `i` | 生命周期与结果：进入/退出、成功结论、计数（`在线播放走转码流`、`续播：从 04:16 起`、`上传列表：未完成 0 条`） | 详细档 |
   | `w` | 可恢复失败/降级：会自动重试、退回默认值、跳过 | **报错档（默认开）** |
   | `e` | 需要人介入的失败：用户点了没成、数据可能不一致 | **报错档（默认开）** |

   两条硬约束：①**高频路径（进度回调、每片拉取、每 5 秒落盘）不许用 `i` 及以上**，只能 `d`，并且要合并或节流
   （`PlaybackPositionStore` 落盘 5 秒一次、日志 60 秒一条就是这个模式）；②默认档只开「记录报错信息」，
   所以**失败绝不能用 `i`/`d` 打**——那样用户开着默认档导出的日志里什么都没有。
2. **一律用 `Logger` + `Redactor`，不许手写打码**。`android.util.Log` 全仓禁用（现在 0 引用，别引回来）。
   调用处直接把原始值传给 `Logger`，脱敏是 `Redactor` 的唯一职责——手写打码迟早漏一处。
3. **落在磁盘上的日志不得出现**：真实文件名（换 `<file-xxxxxx.ext>` 指纹）、本机绝对路径、
   URL 的路径与查询串（只留 `scheme://host` 判节点）、凭证/令牌/签名/Cookie、手机号、邮箱、`来自：<机型>`。
   排查需要的关联信息改用**指纹/片号/计数**表达，见 [logging.md](logging.md) 的规则表。
4. **新增敏感字段 → 同步补 `Redactor` 规则**，并真的跑一遍验证（打开「详细运行日志」复现一次，
   导出日志确认是 `<file-…>`/`<url>` 而不是原文）。新接口参数（如 `etag`/`slice_md5`/`pmk`/`fid`）也算。

自查命令（导出日志后跑一遍，**必须为空**）：

```bash
grep -aE '/storage/|/data/data/|BDUSS=|sign=|slice_md5=|etag=' app.log
grep -aE '[0-9]{11}' app.log          # 裸手机号
grep -aE 'https?://[^ ]+/[^ ]+' app.log   # 带路径的 URL
```

### 日志

- 相关细则（两档开关、轮转、规则表、排查话术）见 [logging.md](logging.md)。
- 每条日志都要能回答"用户报问题时它有用吗"。catch 里逐条刷屏式的日志不要加；
  高频回调（进度、每片）要合并或降级到 `d`。

## 文档

- 改了包结构/页面/配置文件 → 同一提交里更新 [android.md](android.md) 对应的表。
- 新的"坑"（设备差异、平台限制、第三方行为）写进对应文档的"已知问题"段，不要只留在 PR 描述里。
