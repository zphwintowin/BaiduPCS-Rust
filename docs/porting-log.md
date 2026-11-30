# 移植实录（索引）

Android 客户端是从"Rust 后端 + Vue3 前端"的 Web 架构搬过来的：`backend` 里的业务/网络/存储逻辑通过
UniFFI 变成 `.so` 进 APK，`server`（Axum/WS）这层被 App 内直接方法调用取代，前端界面则用 Kotlin 手写 View 重建。

逐模块的移植记录保留在仓库根的 **[`ANDROID_PORT_COMPONENT_MAP.md`](../ANDROID_PORT_COMPONENT_MAP.md)**（2121 行，
按 backend 模块分 §0–§21）。它是**史料**：写于移植过程中，里面的"已完成/验收通过"是当时的状态，
不保证与当前代码一致。要看现状请回到：

- [architecture.md](architecture.md) — backend 各模块与 Android 的对应关系（含"是否移植"列，这是唯一维护的版本）
- [android.md](android.md) — 当前包结构、页面、触发与权限模型
- [roadmap.md](roadmap.md) — 还没搬的部分

## 看历史档案时怎么用

| 你的问题 | 去哪一节 |
|---|---|
| Rust 核心怎么接进 App 的（UniFFI / JNA / `.so`） | §1B |
| 登录（WebView 抓 Cookie + Keystore 加密） | §1 |
| 下载引擎为什么要做 CDN 刷新检测 | §5 |
| 上传的秒传与冲突策略怎么定的 | §6 |
| 分享转存、分享管理的接口差异 | §7 / §7D / §7E |
| 多账号编排 | §7F |
| 哪些模块明确不移（server / web_auth / persistence） | §16 / §17 / §12 |
| 客户端侧加密与 decrypt-cli 的互通 | §11 / §19 |

## 当初的几个关键决定（现在仍然成立）

1. **不做 HTTP 服务**：`server` 整层移除，UI 与 Rust 核心同进程调用。
2. **不引 GMS/FCM**：`share_sync` / `autobackup` 里依赖"常驻进程 + 推送唤醒"的机制不搬，
   改用 WorkManager + 进程内定时器 + `ContentObserver`（见 [android.md](android.md) 的后台触发模型）。
3. **不搬 `persistence`（SQLite）**：改用 SharedPreferences + JSON 文件（`data/JsonListStore`）。
4. **`filesystem` 换成 SAF**：上传选择器不再直接扫本地目录树。
