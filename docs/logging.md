# 日志与诊断

Android 客户端的日志**必须落盘**。原因很简单也很致命：作者那台机器（HyperOS / Android 17）
上 `adb logcat -d` 恒为空，root 也一样——`android.util.Log` 写进去的东西谁也看不到。
崩溃、上传失败、备份不跑，用户报上来时如果没有磁盘日志，就完全无从追溯。

代码位置：`android/app/src/main/java/com/baidupcs/rust/log/`（4 个文件 + `PcsApp`）。
设置入口：「系统设置 → 日志与诊断」。

---

## 一、两个开关

| 开关 | 默认 | 行为 |
|---|---|---|
| 记录报错信息 | **开** | 只写 `w`/`e`：崩溃栈、失败原因、非致命异常。没出事就不会产生任何文件 |
| 详细运行日志 | **关** | 额外写 `v`/`d`/`i`：逐步流程（领取任务、开始/完成传输、FFI 调用名、定时器启停…） |

两个开关只决定**记录多少**，不改变脱敏强度——详细档不会因为"要排查"就多写明文。

关键实现：`log/Logger.kt`

```kotlin
Logger.configure(errors = true, verbose = false)   // PcsApp 启动时按设置调用
Logger.d("DownloadService", "开始下载 id=… → …")     // 仅 verbose 打开时落盘
Logger.e("DownloadService", "下载失败 id=…", e)       // 仅 errors 打开时落盘，且同步写
```

- `e` 走**同步写**（崩溃前必须落盘），其余走单线程 `log-writer`（不阻塞主线程）。
- 开关改动立即生效：`SettingsActivity.save()` 里直接 `Logger.configure(...)`，无需重启。

## 二、文件布局与轮转

私有目录 `/data/data/com.baidupcs.rust/files/logs/`：

| 文件 | 上限 | 内容 |
|---|---|---|
| `app.log` | 512 KB | 运行日志，满则 `app.log → app.1.log → app.2.log` |
| `app.1.log` / `app.2.log` | 512 KB | 历史分片（最多保留 3 个文件） |
| `crash.log` | 256 KB | 崩溃栈，每次崩溃追加一段抬头 |

崩溃钩子：`log/CrashHandler.kt` 用 `Thread.setDefaultUncaughtExceptionHandler` 包一层，
**先写文件、再把异常转交给上一层处理器**；没有上一层才 `Process.killProcess(...)`。
绝不吞异常——吞掉会让「崩了但没崩」的假象更难查。

崩溃抬头样例（`verbose=false errors=true` 下也能拿到完整栈）：

```
===== crash 10-30 23:30:19.663 =====
app=0.1.0
device=Xiaomi 2206123SC / android 17 (sdk 37)
thread=main
verbose=false errors=true
type=android.app.RemoteServiceException$CrashedByAdbException
    at android.app.ActivityThread.throwRemoteServiceException(ActivityThread.java:3028)
    ...
```

## 三、脱敏（核心）

日志会被导出、可能被发到聊天窗口里，所以**在写盘之前**就替换，磁盘上永远不存在明文凭证。
实现：`log/Redactor.kt`，`Logger` 的每个入口都过一遍 `Redactor.sanitize(text)`。

| 类别 | 规则 | 例子 |
|---|---|---|
| 凭证/令牌/密码/签名/Cookie | `key=value`、`key: value`、`"key":"value"` 三种形态，值替换为 `***` | `BDUSS=abc…` → `BDUSS=***` |
| 接口里的文件/切片标识 | 同上，键名含 `etag`/`slice_md5`/`pmk`/`fid`/`fsid`/`fidlist`/`sekey` | `etag=2dfed…` → `etag=***` |
| **URL** | 只留 `scheme://host`，路径与查询串整段替换为 `/<url>` | `https://bdcm06.baidupcs.com/video/…?sign=…` → `https://bdcm06.baidupcs.com/<url>` |
| 路径里的长 hex 段 | 16–64 位 hex（紧跟 `/`）→ `<id>` | `/netdisk-videotran-x/2ac2…_1081_1_ts` → `/<id>` |
| 通用长串密钥 | 43+ 位 base64/hex → `<secret>` | AES 密钥 → `<secret>` |
| AES-256 密钥 hex | 64 位 hex → `<key>` | — |
| 手机号 | `<phone>` | — |
| 邮箱 | `***@域名` | `a@b.com` → `***@b.com` |
| 应用私有目录 | `/data/data/<pkg>`、`/data/user/0/<pkg>` → `<app>` | — |
| 共享存储前缀 | `/storage/emulated/0` → `<sdcard>` | — |
| 设备目录名 | `来自：2206123SC` → `来自：<device>` | 备份目录名含机型 |
| **文件名** | 换成 6 位指纹：`IMG_2025.jpg` → `<file-3f2a9c.jpg>` | 指纹 = SHA-256(原名) 前 3 字节 |

URL 整段收口的理由：转码分片 URL 的 query 里塞着 `sign`/`slice_md5`/`pmk`/`fsid`，百度随时会加新参数，
逐个打码必然漏；而排查真正需要的是"哪个节点/机房"（`host` 已保留，如 `bdcm06.baidupcs.com`）。
文件名与切片改用 `源指纹=2ac2890f`（文件 md5 前 8 位）+ 片号来串联，可诊断性不降。

指纹而非打码的意义：同一个文件在整份日志里始终是同一个标记，所以还能看出
「是这一条在一直失败」，但真实文件名不会落盘。

### 踩过的三个坑（改这块之前先读）

1. **`kt`/`java`/`rs` 曾经在扩展名白名单里**，于是崩溃栈 `at Foo.bar(Baz.kt:48)` 被整段吞成
   `<file-xxxx.kt>`，包括方法名——日志彻底没法读。源码文件名不是用户数据，白名单里已移除。
2. **文件名正则的前界一度排除 `/`**，导致 `/相册/Pictures/xxx.jpg` 这种带路径的文件名永远匹配不上，
   等于对最需要脱敏的场景完全失效。前界现在只排除「词字符」和「点」。
3. **长串密钥规则一度把路径段整段吃掉**：`.../com.baidupcs.rust/files/Download/<40位hex>.jpg`
   被当成密钥变成 `<secret>.jpg`。前界/后界里必须带上 `.`，否则路径会被误伤。

验真方式（不必依赖 `logcat`）：

```bash
adb shell "run-as com.baidupcs.rust cat files/logs/app.log"
```

走一遍下载/上传后，日志里应当是 `<file-791ca8.jpg>` 这样的指纹，而不是真实文件名；
用正则扫一遍（`[A-Za-z0-9]{8,}\.jpg`）应当零命中。

## 四、导出

「系统设置 → 日志与诊断 → 导出日志」：`log/LogExport.kt`

1. 收集 `files/logs/` 下所有日志 + 生成 `info.txt`（导出时间、设备/版本、语言时区、两个开关状态、
   每个文件大小、脱敏说明）；
2. 打成 `cache/logs/baidupcs-logs-yyyyMMdd-HHmmss.zip`（只保留最近一个旧包）；
3. 经 `FileProvider`（authority `${applicationId}.fileprovider`，路径白名单 `res/xml/preview_paths.xml`
   里新增的 `<cache-path name="logs" path="logs/" />`）发 `ACTION_SEND`，由用户选目标应用。

没日志时点导出会提示「先复现问题，或先勾选详细运行日志再操作一次」——不生成空包。
拉起分享失败时会 toast 出 zip 的绝对文件名，用户仍可自己找。

> 导出的 zip 一旦发出去就不再受本 App 控制。分享给谁由用户决定，`info.txt` 里也写明了这一点。

## 五、排查话术

| 症状 | 步骤 |
|---|---|
| 崩了 | 让用户打开「记录报错信息」（默认已开），复现一次，导出日志 → 看 `crash.log` 抬头 + 栈根因 |
| 上传/下载失败 | 打开「详细运行日志」，复现，导出 → 搜 `E/UploadService` / `E/DownloadService` / `E/CoreBridge` |
| 日志目录不见了 | 「系统设置 → 缓存与临时文件 → 清理缓存」会连 `files/logs` 和导出包一起删；不影响开关，下一次 `w`/`e` 写盘时会自动重建目录 |
| 备份没跑 | 搜 `BackupEngine`：每轮有 `本轮备份[trigger]：扫到 x / 入队 y / 跳过 z / 失败 w`，先确认触发源（boot/page/manual/session/periodic/observer） |
| 订阅检查没动 | 搜 `ShareCheckWorker`：`本轮检查完成：共 n 条，成功 x，瞬时失败 y，耗时 z ms` |
| FFI 报错但不知道哪个调用 | 搜 `CoreBridge`：`<调用名> 失败：<可读消息>`，调用名来自栈帧（`verifyLoginCore` / `listFilesCore`…） |
| 视频卡/放不了 | 搜 `StreamVideoActivity`：检查 `获取百度播放列表失败`、`百度 HLS 列表就绪` 和 `Media3 播放失败`；网络失败时会记录刷新列表重试次数。 |
| 播放总是从头/总弹到结尾 | 搜 `PlaybackPositionStore`：`续播位置 mm:ss` / `记住进度 mm:ss / 总长` / `已看完（…），清掉进度记录` / `进度记录超过 20 条，淘汰最旧 n 条` |
| 视频中途卡住不动 | 搜 `StreamVideoActivity` 的 `网络/分片请求失败，刷新百度播放列表并重试` 和 `Media3 播放失败`，结合网络及播放器错误码排查。 |
| 切换视频分类后文件页退回主界面 | 查 DropBox `data_app_crash` 的 `ClassCastException`；缩略图行复用曾把 `ImageView` 强转为 `TextView`。修复与验证见 [android.md：分类切换与缩略图行复用](android.md#分类切换与缩略图行复用)。普通列表 API 错误查 `文件列表 API 失败` 的 HTTP 状态/errno/errmsg；不会记录响应体或文件路径。 |
| 打开页面发卡 | 搜 `首帧：onCreate 主线程 Nms`（浏览页，正常 < 60ms）、`创建加密存储（xxx）用时 Nms`（进程内首次，~90–280ms 属正常，只该出现在启动预热里）、`加密偏好预热完成（Nms）`；主线程上出现「创建加密存储」即说明又有页面自己 new 了加密 prefs |
| 上传列表打开很慢/记录太多 | 搜 `UploadListActivity` 的 `上传列表：未完成 n 条，记录总 m 条`、`UploadRepository` 的 `上传记录裁剪：保留 x 条，丢弃 y 条历史记录` / `记录裁剪：A → B 条`（`JsonListStore.retain`）/ `旧上传记录的临时件回收：n 条，成功 k` |
| 视频进度条时间轴不对 | 检查 `StreamVideoActivity` 的 HLS 列表加载及 Media3 播放错误日志；时长来自播放器的媒体时间线。 |

`CoreBridge` 的调用名有个易踩的坑：`call()` 里**必须先取名字再切线程**。
一旦进了 `withContext(Dispatchers.IO)`，栈上只剩协程调度帧，取出来全是 `core`。

## 六、边界与取舍

- **不做日志上传**：没有遥测、没有 GMS、没有自建上报端点。用户自己决定导给谁。
- **不记分享链接全文**：分享链接里带 `shareid`，等于访问凭证，只记前 8 位用于串联。
- **设备型号会留在日志里**（`info.txt` 与崩溃抬头）。机型是排障必需信息（ROM 差异影响后台策略），
  且不属于个人身份信息，故保留；真机名/序列号从不在日志里出现。
- 新增日志时：用 `Logger`（`import com.baidupcs.rust.log.Logger`），**不要**再用 `android.util.Log`——
  仓库里已无 `android.util.Log` 引用，别把它引回来。

## 七、改动这套东西的检查清单

> 这份清单是[强制项](conventions.md#日志与脱敏强制)，不是建议。新增功能/修 bug 都要过一遍。

1. 新加一条日志前问一句：这条会帮到"用户报问题、我不在现场"吗？不会就别加（尤其别在 catch 里刷屏）。
2. 日志里出现**用户数据**（文件名、目录名、凭证、链接、接口里的 `etag`/`fid`）时，确认 `Redactor` 覆盖了它，
   或改成指纹；顺手把新参数补进 `KEY_VALUE`。
3. 失败分支**不许静默**：要么 `w`/`e`，要么给 UI 出口（toast/状态行/通知）。
4. 跑一次真机复现，再执行下面三条自查（**输出必须为空**）：

```bash
adb shell "run-as com.baidupcs.rust cat files/logs/app*.log" | grep -aE '/storage/|/data/data/|BDUSS=|sign=|slice_md5=|etag='
adb shell "run-as com.baidupcs.rust cat files/logs/app*.log" | grep -aE '[0-9]{11}'
adb shell "run-as com.baidupcs.rust cat files/logs/app*.log" | grep -aE 'https?://[^ ]+/[^ ]+'
```

5. 改了 `preview_paths.xml` 或 `FileProvider` 相关内容，重新验一遍导出流程（zip 能出现在分享面板）。
