# core-android · Rust 核心 Android 绑定（UniFFI）

把 `backend`（baidu-netdisk-rust）包装成 `libbaidupcs_core.so`，供 `android/` 工程加载。
最小切片：`verify_login`（BDUSS 校验 + 用户信息）、`list_files`（网盘列目录）、
`get_download_url`（取 locate 下载直链，只给链接不落盘）、`download_file`（复用核心 `DownloadEngine`
独立下载模式，把整文件下到一个**真实文件系统路径**落盘，供 App 私有外部目录写入）；
另有 `QrLogin`（扫码登录，包住 `QRCodeAuth` 的有状态 UniFFI Object：`generate()` 出码 + `poll(sign)` 轮询）。

## 一次性环境准备（Windows 国内网络）

```powershell
# rustup + stable（实测 static.rust-lang.org 可直连；rsproxy 镜像 404 勿用）
winget install Rustlang.Rustup   # 或官方 rustup-init.exe
rustup target add aarch64-linux-android
cargo install cargo-ndk --locked
cargo install uniffi --locked --bin uniffi-bindgen --features cli
```

NDK 复用 Android Studio 已装的：`D:\ruanjian\Android\Sdk\ndk\27.2.12479018`。

## 重新构建（改了 src/lib.rs 或 backend 之后）

```powershell
$env:PATH = "$env:USERPROFILE\.cargo\bin;$env:PATH"
$env:ANDROID_NDK_HOME = "D:\ruanjian\Android\Sdk\ndk\27.2.12479018"
Set-Location core-android

# 1. 编 so 并直接落到 android/ 工程 jniLibs（arm64，API 26 = minSdk）
cargo ndk -t arm64-v8a -P 26 -o ../android/app/src/main/jniLibs build --release

# 2. 生成 Kotlin 绑定（提交进仓库，AS 里无需装 cargo 即可编译）
#    必须从 so 读元数据（--library），包名取自本目录 uniffi.toml 的 package_name
uniffi-bindgen generate --library `
  target\aarch64-linux-android\release\libbaidupcs_core.so `
  --no-format --language kotlin `
  -o ..\android\app\src\main\java\com\baidupcs\rust\core

# 3. bindgen 会按包路径多套一层子目录，把生成文件上移一层并删空壳
Move-Item -Force ..\android\app\src\main\java\com\baidupcs\rust\core\com\baidupcs\rust\core\baidupcs_core.kt `
  ..\android\app\src\main\java\com\baidupcs\rust\core\baidupcs_core.kt
Remove-Item -Recurse -Force ..\android\app\src\main\java\com\baidupcs\rust\core\com
```

### 不依赖 AS 的本地编译验证

工程已有 Gradle wrapper（`android/gradlew.bat`，9.6.0），直接用它：

```powershell
$env:JAVA_HOME = "E:\ruanjian\java"; $env:ANDROID_HOME = "D:\ruanjian\Android\Sdk"
Set-Location android
.\gradlew.bat :app:assembleDebug --offline
```

> `--offline` 是为国内网络加的：依赖早已本地缓存，联网解析会反复卡在 aliyun 镜像超时。
> 但**改动依赖声明后第一次构建必须去掉 `--offline` 跑一次**：例如删掉 `androidx.core:core-ktx`
> 后解析改选 `androidx.annotation:annotation:1.2.0`，本地缓存里只有 core-ktx 带进来的高版本，
> 离线直接报 “No cached version available for offline mode”（已踩过）。
> Gradle 版本必须 ≥ 9.6.0：AS 已把工程自动升级到 **AGP 9.4.1**，8.x 会被
> `com.android.internal.version-check` 直接拦下。

## 与 android/ 工程的版本契约

| 件 | 位置 | 备注 |
|---|---|---|
| `libbaidupcs_core.so` | `android/app/src/main/jniLibs/arm64-v8a/` | 未提交 git（体积大），CI/他人需按上文重建。**打包时会被 `stripJniLibs` strip 成约 7.5MB**，见「已知坑」 |
| `baidupcs_core.kt` | `android/app/src/main/java/com/baidupcs/rust/core/` | 已提交，绑定须与 so 同批次生成 |
| `CoreBridge.kt` | 同上目录（手写） | 唯一调用入口，业务代码不直接摸生成物 |

错批次不会在编译期报错：record 的读写是按字段声明顺序裸拼字节流的
（`FfiConverterTypeCredentials.write/read`），so 加了字段而 .kt 还是旧的 →
运行时读出错值或崩在缓冲区上，而不是一个清晰的类型错误。改过 `lib.rs` 的
record/接口就必须重跑上面第 2、3 步（so 也要重编，元数据从 so 里读）。

## 已知坑

- `cargo ndk` v4 的参数顺序：cargo 参数放 `build` **之后**（`build --release`），
  ndk 参数（`-t/-P/-o`）放 `build` 之前。
- `Cargo.toml` 的 `[profile.release] strip` 必须为 `false`：UniFFI 元数据是
  `.symtab` 里的 `UNIFFI_META_*` 符号，goblin 只读 `.symtab`（不读 `.dynsym`），
  strip 后 bindgen 报 “No UniFFI metadata”。
- 但**装进 APK 的那份可以 strip**：`android/app/build.gradle.kts` 的 `stripJniLibs` 会在
  `merge*NativeLibs` 之前对 `jniLibs/` 里的 `.so` 跑 `llvm-strip --strip-unneeded`
  （14.25MB → 7.46MB，APK 18.5MB → 11.7MB）。运行时 JNA 用 `dlsym` 找 `.dynsym` 里的
  导出符号，`--strip-unneeded` 正好保留它。
  所以：**生成绑定指向 `target/<triple>/release/libbaidupcs_core.so`**，
  别指向 `jniLibs/` 里这份（可能已被 strip、且此时 bindgen 会失败）。
- **错误变体字段禁止叫 `message`**：uniffi 0.32 生成的 Kotlin 会与 `Throwable.message`
  冲突（Conflicting declarations / hides member of supertype），Kotlin 2.2 直接编译失败，
  故本 crate 用 `detail`；新接口同理避开 `message/cause/stackTrace`。
- record 字段名：Rust `snake_case` → Kotlin `camelCase`（`csrf_token` → `csrfToken`），
  手写 `CoreBridge` 时按生成物为准。
- `libc::AT_EACCESS` 在 Android 未导出，backend `filesystem/service.rs` 已按
  `cfg(target_os = "android")` 用原始值 0x2 兜底。
- 依赖树无 C 阻塞点：flate2 已是 miniz_oxide 纯 Rust；rusqlite bundled 由
  NDK clang 交叉编译（cargo-ndk 自动注入 CC/ar）。
- `uniffi-bindgen` 0.32 的 `--config` 是**全局**配置入口（只认 [defaults]/[crates.x]/[crate-roots]），
  传本目录 uniffi.toml 不生效；crate 级配置由 bindgen 按 crate root 自动合并。
