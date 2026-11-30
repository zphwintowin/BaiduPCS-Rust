plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.baidupcs.rust"
    // Miuix 0.9.4 and its Compose 1.12 artifacts require API 37 at compile time.
    compileSdk = 37

    defaultConfig {
        applicationId = "com.baidupcs.rust"
        // minSdk 26：CookieManager.setAcceptThirdPartyCookies 为 API 26+，且 Android 8+ 机型覆盖率接近全量
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"

        // Rust 核心目前只交叉编译了 arm64-v8a；JNA aar 自带全 ABI，
        // 不限定会出现“x86 设备装得上但缺 libbaidupcs_core.so”的启动崩溃。
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    // 说明：libbaidupcs_core.so 由 cargo-ndk 产出到 src/main/jniLibs/arm64-v8a/；
    // Cargo 侧刻意 strip=false，因为 UniFFI 生成 Kotlin 绑定要读 .symtab 里的
    // UNIFFI_META_* 符号。但「生成绑定」只需要 target/ 里那份，装进 APK 的副本用不上。
    //
    // 所以下面注册了 stripJniLibs：打包前对 jniLibs 里的 .so 跑一次
    // llvm-strip --strip-unneeded（实测 14.25MB → 7.46MB，.dynsym 里 65 个
    // UNIFFI_META_* 动态符号一个不少，运行时 JNA 靠 dlsym 找的就是它们）。
    // 重新生成绑定时请指向 core-android/target/<triple>/release/libbaidupcs_core.so，
    // 不要用 jniLibs 里这份已 strip 的副本。
    //
    // UniFFI Kotlin 绑定的 FFI 加载层依赖 JNA（见 dependencies 的 @aar）。

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // Miuix Compose UI (same component library used by D:\idea_project\miuix).
    implementation("top.yukonga.miuix.kmp:miuix-ui:0.9.4")
    implementation("top.yukonga.miuix.kmp:miuix-icons:0.9.4")
    // Expose the dispatcher owner API used by Miuix WindowDialog to the shared theme host.
    implementation("androidx.navigationevent:navigationevent-compose:1.1.2")
    // Media3 HLS backend for Baidu's signed, segmented playback playlists.
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.google.zxing:core:3.5.4")
    implementation("androidx.lifecycle:lifecycle-runtime-android:2.9.4")
    implementation("androidx.compose.ui:ui:1.9.4")
    implementation("androidx.compose.ui:ui-tooling-preview:1.9.4")
    // 注：不引 androidx.activity / AppCompat。页面基类直接用 framework
    // Activity + WindowInsets（见 ui/BaseActivity.kt），无 XML 资源也不需要 AppCompat 主题。
    // androidx.core 仅为 FileProvider 引入（见下方「打开」功能），通知等仍用 framework API。
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // 凭证加密存储（Android Keystore + 加密偏好文件）
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    // 「打开」功能用 FileProvider 把缓存文件以临时可读的 content:// URI 交给系统查看器
    // （targetSdk 24+ 不再允许向外传 file://；私有目录也只能由自家 provider 代发）。
    // 只用到 androidx.core.content.FileProvider / MimeTypeMap 周边，不引 AppCompat / activity。
    implementation("androidx.core:core:1.13.1")
    // 网盘浏览「下拉刷新」：Google 官方推荐的 SwipeRefreshLayout（纯 framework Activity 下可直接 new、
    // 无需 AppCompat 主题）。依赖仅 annotation/core/interpolator，不会拖进 AppCompat。
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    // UniFFI Kotlin 绑定的 FFI 加载层（官方要求 >= 5.12.0，aar 形式）
    implementation("net.java.dev.jna:jna:5.14.0@aar")
    // 分享订阅的周期后台检查：谷歌官方推荐的 WorkManager（非侵入式保活，见 §分享订阅 A4）
    implementation("androidx.work:work-runtime-ktx:2.9.1")
}

// ---------------------------------------------------------------------------
// 打包前 strip .so（见 android {} 里的说明）。
// 只动 src/main/jniLibs 这份拷贝，core-android/target 里那份保持不 strip，
// 留给 uniffi-bindgen 生成绑定用。
// ---------------------------------------------------------------------------
val stripJniLibs by tasks.registering {
    group = "build"
    description = "对 src/main/jniLibs 下的 .so 跑 llvm-strip --strip-unneeded（保留 .dynsym）"

    doLast {
        // 顺手删旧 APK：ZIP 原地重写若不截断，会在文件里留下十几 MB 死字节
        // （表现为「APK 32MB，但条目加起来只有 18MB」，见 docs/build.md）。
        val apkRoot = project.layout.buildDirectory.dir("outputs/apk").get().asFile
        if (apkRoot.isDirectory) {
            apkRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".apk") }.forEach { stale ->
                logger.lifecycle("stripJniLibs：删除旧 APK ${stale.relativeTo(apkRoot)}（避免残留死字节）")
                stale.delete()
            }
        }

        val jniLibsDir = project.layout.projectDirectory.dir("src/main/jniLibs").asFile

        // 不走 android.sdkDirectory（AGP 里已废弃且不稳定），改从环境变量 / local.properties 找 SDK。
        fun findSdk(): File? {
            val fromEnv = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
            if (!fromEnv.isNullOrBlank()) return File(fromEnv)
            val props = project.rootProject.file("local.properties")
            if (!props.isFile) return null
            val raw = props.readLines()
                .firstOrNull { it.trimStart().startsWith("sdk.dir") }
                ?.substringAfter("=")?.trim()
                ?: return null
            return File(raw.replace("\\:", ":").replace("\\\\", "\\"))
        }

        val sdkDir = findSdk()
        if (sdkDir == null || !sdkDir.isDirectory) {
            logger.warn("stripJniLibs：找不到 Android SDK（ANDROID_HOME / local.properties 都没有），跳过 —— APK 会明显变大")
            return@doLast
        }

        val osName = System.getProperty("os.name").lowercase()
        val hostTag = when {
            osName.contains("win") -> "windows-x86_64"
            osName.contains("mac") -> "darwin-x86_64"
            else -> "linux-x86_64"
        }
        val strip: File? = File(sdkDir, "ndk").listFiles { f ->
            f.isDirectory && File(f, "toolchains/llvm/prebuilt/$hostTag").isDirectory
        }
            ?.sortedByDescending { it.name }
            ?.map { ndk -> File(ndk, "toolchains/llvm/prebuilt/$hostTag/bin/llvm-strip.exe") }
            ?.plus(
                File(sdkDir, "ndk").listFiles { f -> f.isDirectory }?.sortedByDescending { it.name }
                    ?.map { ndk -> File(ndk, "toolchains/llvm/prebuilt/$hostTag/bin/llvm-strip") }
                    ?: emptyList(),
            )
            ?.firstOrNull { it.isFile }
        if (strip == null) {
            logger.warn("stripJniLibs：SDK 里找不到 llvm-strip（host=$hostTag），跳过 —— APK 会明显变大")
            return@doLast
        }

        val targets = jniLibsDir.walkTopDown().filter { it.isFile && it.name.endsWith(".so") }.toList()
        if (targets.isEmpty()) {
            logger.warn("stripJniLibs：jniLibs 下没有 .so，跳过")
            return@doLast
        }
        targets.forEach { so ->
            val before = so.length()
            providers.exec {
                commandLine(strip.absolutePath, "--strip-unneeded", so.absolutePath)
            }.result.get()
            logger.lifecycle("stripJniLibs：${so.name} ${before / 1024 / 1024}MB → ${so.length() / 1024 / 1024}MB")
        }
    }
}

// merge*NativeLibs 负责把 jniLibs 拷进 APK，让它先等 strip 跑完。
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("NativeLibs") }
    .configureEach { dependsOn(stripJniLibs) }


