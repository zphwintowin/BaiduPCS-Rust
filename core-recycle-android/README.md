# core-recycle-android

Android UniFFI bridge for Baidu Netdisk recycle-bin listing and restore. It reuses `backend::NetdiskClient` and exports only the two operations needed by `RecycleBinActivity`.

## Build on Windows

```powershell
$env:ANDROID_NDK_HOME = "D:\ruanjian\Android\Sdk\ndk\27.2.12479018"
cargo ndk -t arm64-v8a -P 26 -o ../android/app/src/main/jniLibs build --release --offline
uniffi-bindgen generate --library target\aarch64-linux-android\release\libbaidupcs_recycle.so --no-format --language kotlin -o target\bindings
```

Copy `target\bindings\com\baidupcs\rust\recycle\baidupcs_recycle.kt` to
`android/app/src/main/java/com/baidupcs/rust/recycle/baidupcs_recycle.kt` after changing exported functions or records.
The generated binding and `libbaidupcs_recycle.so` must come from the same build.

The app exposes listing and per-item restore. Restore uses the temporary `fs_id` and returns the file to its original path; Baidu reports a conflict if that path now contains a same-name item. There is no permanent-delete or empty-bin operation.
