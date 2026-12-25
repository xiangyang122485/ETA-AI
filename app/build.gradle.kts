plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// 用 providers.environmentVariable 而不是 System.getenv：配置缓存会把 env 读取记为输入，
// 签名变量从无到有时缓存自动失效，不会像 getenv 那样沿用"无签名"的旧快照出 debug 包。
val releaseStoreFile = providers.environmentVariable("ETA_RELEASE_STORE_FILE").orNull
val releaseStorePassword = providers.environmentVariable("ETA_RELEASE_STORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("ETA_RELEASE_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("ETA_RELEASE_KEY_PASSWORD").orNull
val hasReleaseSigning = listOf(
    releaseStoreFile,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword
).all { !it.isNullOrBlank() }

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

// CI 对非发版构建传入提交号，按 SemVer 构建元数据追加为 +<sha>，不影响版本先后；本地与发版构建不传
val buildMetadata = providers.gradleProperty("eta.buildMetadata").orNull?.takeIf { it.isNotBlank() }
require(buildMetadata == null || buildMetadata.matches(Regex("[0-9A-Za-z.-]+"))) {
    "eta.buildMetadata 只能包含字母、数字、点和连字符"
}
val buildMetadataSuffix = buildMetadata?.let { "+$it" }.orEmpty()

// CI 发版构建：产物名与包名保持官方形态（不带 .localrelease / -release）。
// 本机仍保留后缀，避免本地包覆盖手机上的官方安装；CI 由工作流传 -Peta.cleanReleaseArtifacts=true。
val cleanReleaseArtifacts = providers.gradleProperty("eta.cleanReleaseArtifacts").isPresent

android {
    namespace = "io.github.mangi.eta"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        applicationId = "io.github.mangi.eta"
        minSdk = 31
        targetSdk = 37
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // versionCode 规则：yyyyMMdd + 两位当日序号（01 起），发版时随 versionName 一起手动递增。
        versionCode = 2026120307
        versionName = "4.0.0.r1"

        ndk {
            // 同时过滤本地与依赖 AAR 的原生库，确保 APK 仅包含 ARM64。
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                // c++_static：这个 so 只用 BoringSSL 的 C 接口，静态链 libc++ 可以不再带
                // libc++_shared.so，ARM64 单 ABI 下省掉一个约 1MB 的运行时依赖。
                arguments += "-DANDROID_STL=c++_static"
                cppFlags += "-std=c++17"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(requireNotNull(releaseStoreFile))
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            // 本地开发包与手机上的官方发布包并存：applicationId 加后缀，避免签名冲突覆盖官方安装。
            applicationIdSuffix = ".dev"
            // 版本名带构建类型标记，设置页与 APK 文件名据此区分 Debug 包
            versionNameSuffix = "-DEV" + buildMetadataSuffix
            isDebuggable = true
            isMinifyEnabled = false
            isPseudoLocalesEnabled = true
        }
        release {
            // 正式包与 defaultConfig 使用同一包名 io.github.mangi.eta。
            versionNameSuffix = (if (cleanReleaseArtifacts) "" else "-release") + buildMetadataSuffix
            signingConfig = signingConfigs.findByName("release") ?: run {
                logger.warn(
                    "未配置 ETA_RELEASE_* 签名环境变量：release 将使用 debug 签名，仅可用于本机验证，" +
                        "不能覆盖已安装的官方版本。",
                )
                signingConfigs.getByName("debug")
            }
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_25
        targetCompatibility = JavaVersion.VERSION_25
    }

    buildFeatures {
        buildConfig = true
        compose = true
        // 让 CMake 能通过 find_package(boringssl CONFIG) 拿到 prefab 里的头文件与静态库。
        prefab = true
    }

    androidResources {
        localeFilters += listOf("en", "b+zh+Hans", "b+zh+Hant")
    }

    packaging {
        dex {
            useLegacyPackaging = true
        }
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += setOf("**/libproot_exec.so", "**/libproot_loader.so", "**/libeta_pty.so")
        }
        resources {
            // 合并 Xposed 模块声明，避免 release 裁剪后模块入口失效
            merges += "META-INF/xposed/*"
            // 仅排除会引发打包冲突的签名/版本元数据，避免误伤 Compose 资源
            excludes += "META-INF/*.kotlin_module"
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/io.netty.versions.properties"
            // J2V8 的 AAR 资源里带有桌面平台原生库，Android 只保留 jniLibs 下的 arm64 .so
            excludes += "libj2v8-*.dylib"
            excludes += "libj2v8-*.dll"
        }
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
        // versionCode 采用日期编码，已发布值只能递增；上限 2100000000 足够覆盖到 2099 年。
        disable += "HighAppVersionCode"
    }

    sourceSets {
        getByName("androidTest") {
            assets.srcDir("../samples/plugins")
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Robolectric 在高版本 JDK 下需要访问内部 API，参数只作用于测试 JVM。
        unitTests.all {
            // 大字段备份用例要搬 17 MB 文本的多份副本，默认堆会把这条压成 OOM 而不是检查结果。
            it.maxHeapSize = "2g"
            // adb 线上格式探针默认跳过，只有显式传端口 + 已授权 adbkey 时才连真机测量。
            it.systemProperty("eta.adb.probe.port", providers.gradleProperty("eta.adb.probe.port").orNull.orEmpty())
            it.systemProperty("eta.adb.probe.key", providers.gradleProperty("eta.adb.probe.key").orNull.orEmpty())
            // SSH 在线测试默认跳过；传 -Peta.ssh.it=1（本机已起 sshd）才连 2222 实测。
            it.systemProperty("eta.ssh.it", providers.gradleProperty("eta.ssh.it").orNull.orEmpty())
            // 某些受限环境不允许在 user.home 创建 Robolectric 下载锁；可通过 ETA_ROBOLECTRIC_HOME
            // 将测试 JVM 的 user.home 指向可写目录。不设置时保持默认行为，CI 不受影响。
            System.getenv("ETA_ROBOLECTRIC_HOME")?.takeIf { it.isNotBlank() }?.let { home ->
                it.systemProperty("user.home", file(home).absolutePath)
            }
            it.jvmArgs(
                "--add-opens=java.base/java.lang=ALL-UNNAMED",
                "--add-opens=java.base/java.util=ALL-UNNAMED",
                "--add-opens=java.base/java.io=ALL-UNNAMED",
                "--add-opens=java.base/java.net=ALL-UNNAMED",
                "--add-opens=java.base/java.security=ALL-UNNAMED",
                "--add-opens=java.base/java.text=ALL-UNNAMED",
                "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
                "--add-opens=java.desktop/java.awt.font=ALL-UNNAMED",
                "--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
                "--enable-native-access=ALL-UNNAMED",
            )
        }
    }
}

androidComponents {
    onVariants { variant ->
        // 文件名只取 versionName：构建类型标记与 CI 构建元数据都由 versionNameSuffix 带出
        variant.outputs.forEach { output ->
            output.outputFileName.set(output.versionName.map { "Eta-v$it.apk" })
        }
    }
}

dependencies {
    implementation(files("libs/sherpa-onnx-2.0.3.aar"))
    coreLibraryDesugaring(libs.desugar.jdk.libs.nio)
    implementation(libs.jsoup)
    // ADB 无线调试配对需要 SPAKE2，Java/Android 公版加密栈里没有这个原语，只能走 BoringSSL 原生库。
    implementation(libs.boringssl)
    implementation(libs.commons.compress)
    implementation(libs.xz)
    implementation(libs.zxing.core)
    implementation(libs.camera.core)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    compileOnly(libs.libxposed.api)
    // 隐藏建屏接口的编译期桩（app/stub-src），运行期由 boot classpath 提供真实现，不进 APK。
    // 生成方式见 scripts/build-hidden-stub.sh。
    compileOnly(files("libs/eta-hidden-stub.jar"))
    // SSH 客户端（mwiede JSch，纯 Java、支持 ed25519）；离线环境以 jar 形式随仓库分发。
    implementation(files("libs/jsch-0.2.20.jar"))
    // UI 侧 RemotePreferences 写入桥：通过 XposedService 将配置提交到 LSPosed 数据库；
    // Hook 侧用 XposedInterface.getRemotePreferences 读取当前进程持有的配置缓存。
    implementation(libs.libxposed.service)
    implementation(libs.dexkit)
    constraints {
        // 锁定窗口尺寸与 AndroidX 核心组件版本，避免依赖传递版本漂移。
        implementation(libs.androidx.compose.window.size)
        implementation(libs.androidx.core.ktx)
    }
    implementation(libs.miuix.ui)
    implementation(libs.miuix.blur)
    implementation(libs.miuix.glass)
    implementation(libs.miuix.glass.icons)
    implementation(libs.miuix.material)
    implementation(libs.miuix.nav)
    implementation(libs.miuix.preference)
    implementation(libs.material.icons.extended)
    implementation(libs.androidx.navigationevent)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.activity.compose)
    // 只使用 GFM 解析器；聊天渲染层由 ui/markdown 自建，按块冻结并接入逐字显现。
    implementation(libs.intellij.markdown)
    implementation(libs.ratex.android)
    implementation(libs.hidden.api.bypass)

    // DataStore：Provider / Model 结构化 JSON 与当前选中 ID 等键值
    implementation(libs.datastore.preferences)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // OkHttp：替代 HttpURLConnection，支持 SSE
    implementation(libs.okhttp)
    implementation(libs.nimbus.jose.jwt)
    implementation(libs.okhttp.sse)

    // Health Connect：健康数据在本机没有 shell 可读路径，改由 App 自己带用户授权读取。
    implementation(libs.health.connect.client)

    // androidx.webkit：document-start 脚本，让浏览器钩子在页面脚本之前就位。
    implementation(libs.androidx.webkit)
    implementation(libs.j2v8)

    // Kotlinx Serialization：Provider 设置与运行时配置 JSON
    implementation(libs.kotlinx.serialization.json)

    // Coroutines：显式引入，避免依赖传递版本不确定
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.room.testing)
    testImplementation(libs.robolectric)
    androidTestImplementation(libs.androidxTestRunner)
    androidTestImplementation(libs.androidxTestExtJunit)
}
