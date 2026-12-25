package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.agent.terminal.linux.VerifiedArtifact
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * 精选运行时清单：每个版本钉死官方制品、摘要与大小，镜像只替换传输路径，下载后仍按这里的摘要校验。
 *
 * 安装布局统一为 `/opt/eta/runtimes/<family>/<version>`，当前版本由同级的 `current` 符号链接指向；
 * `/usr/local/bin` 下的命令链接一律指向 `current`，所以切换版本只改这一个链接。
 * 运行时不走发行版包管理器：版本、摘要与解包路径都由 App 掌握，卸载与回滚才能只动自己的目录。
 */
/** 制品怎样落进版本目录；上游给什么就解什么，不在设备上重新打包。 */
internal sealed interface RuntimePayload {
    /** gzip/xz tar 包：guest 原生 tar 解包，剥掉归档里的前 N 层目录。 */
    data class Tar(val stripComponents: Int) : RuntimePayload

    /** Termux deb 里的单个 jar：按后缀找到成员，写到 `lib/<fileName>`。 */
    data class DebJar(val memberSuffix: String, val fileName: String) : RuntimePayload

    /** Termux aapt2 与它依赖的 bionic 运行库：可执行文件到 `libexec/aapt2`，运行库到 `lib/`。 */
    data object TermuxAapt2 : RuntimePayload

    /** zip 里的单个成员：写到版本目录下的相对路径。 */
    data class ZipMember(val entryName: String, val relativePath: String) : RuntimePayload

    /**
     * 整包 zip（如 Gradle 发行包）：剥离归档里的前 N 层目录后原样落盘；
     * zip 不带权限位语义，命中 [executablePrefixes] 的相对路径补上可执行位。
     */
    data class ZipTree(
        val stripComponents: Int,
        val executablePrefixes: List<String>,
    ) : RuntimePayload
}

internal data class RuntimeArtifact(
    val artifact: VerifiedArtifact,
    val payload: RuntimePayload,
)

/** 覆盖默认版本命令自检；body 里可用 `$eta_bin` 与 `$eta_root`。 */
internal data class RuntimeBuildProbe(
    val body: String,
    val timeoutSeconds: Long,
)

internal data class RuntimeVersion(
    val family: String,
    val version: String,
    val artifacts: List<RuntimeArtifact>,
    /** 解包后的保守占用估计，只用于装前磁盘预检。 */
    val installBytes: Long,
    /** 需要出现在 /usr/local/bin 的命令；版本内没有的那条会被跳过。 */
    val commands: List<String>,
    /** 版本自检命令，路径前缀由安装器补成 <prefix>/bin/ 或 /usr/local/bin/。 */
    val versionArgs: List<String>,
    val versionExpect: String,
    val environment: Map<String, String> = emptyMap(),
    /** 写进版本 `bin/` 的包装脚本，文件名即命令名；命令链接指向这里。 */
    val wrappers: Map<String, String> = emptyMap(),
    /** 非空时用它替代版本命令自检，例如整条构建链的端到端闸门。 */
    val buildProbe: RuntimeBuildProbe? = null,
    /** 装前必须在 guest PATH 上存在的命令；缺一个就在下载前失败，不白花流量。 */
    val requiredCommands: List<String> = emptyList(),
) {
    val downloadBytes: Long get() = artifacts.sumOf { it.artifact.sizeBytes }
}

internal data class RuntimeFamily(
    val id: String,
    val displayName: String,
    val versions: List<RuntimeVersion>,
    /** 非空表示由该外部插件提供；内置运行时为 null。 */
    val ownerId: String? = null,
)

internal object RuntimeCatalog {
    private const val GITHUB_PROXY = "https://gh-proxy.com/"
    private const val PYTHON_RELEASE = "20261026"
    private const val RUST_RELEASE = "2026-10-15"
    private const val RUST_VERSION = "1.99.1"
    private const val MB = 1024L * 1024L

    fun family(id: String): RuntimeFamily? = families.firstOrNull { it.id == id }

    fun version(familyId: String, version: String): RuntimeVersion? =
        family(familyId)?.versions?.firstOrNull { it.version == version }

    fun isBuiltinFamily(id: String): Boolean = builtinFamilies.any { it.id == id }

    /**
     * 注册或替换某个插件提供的运行时 family。内置 family 保留同名所有权，
     * 其他插件已占用的 ID 会整批拒绝，避免市场里出现同名不同来源的版本。
     */
    fun registerContributed(ownerId: String, contributed: List<RuntimeFamily>) {
        if (contributed.isEmpty()) return
        synchronized(lock) {
            val ids = contributed.map { it.id }
            require(ids.distinct().size == ids.size) { "duplicate runtime family id in contribution" }
            require(ids.none { id -> builtinFamilies.any { it.id == id } }) {
                "runtime family id conflicts with built-in catalog"
            }
            require(ids.none { id ->
                val existing = contributedFamilies[id]
                existing != null && existing.ownerId != ownerId
            }) { "runtime family id is already provided by another plugin" }
            contributedFamilies.entries.removeAll { it.value.ownerId == ownerId }
            contributed.forEach { family -> contributedFamilies[family.id] = family.copy(ownerId = ownerId) }
            revisions.update { it + 1L }
        }
    }

    fun unregisterOwner(ownerId: String) {
        synchronized(lock) {
            if (contributedFamilies.entries.removeAll { it.value.ownerId == ownerId }) {
                revisions.update { it + 1L }
            }
        }
    }

    /** 插件运行时清单变化时递增；运行时市场据此重扫。 */
    val revisions = MutableStateFlow(0L)

    /**
     * python-build-standalone 的 install_only 包自带解释器、标准库与 pip，解包即可用；
     * 官方产物在 GitHub Release，国内走 gh-proxy 前缀，取不到再回退官方地址。
     */
    private fun python(): RuntimeFamily {
        fun version(version: String, sizeBytes: Long, sha256: String): RuntimeVersion {
            val fileName = "cpython-$version+$PYTHON_RELEASE-aarch64-unknown-linux-gnu-install_only.tar.gz"
            val official = "https://github.com/astral-sh/python-build-standalone/releases/download/$PYTHON_RELEASE/$fileName"
            return RuntimeVersion(
                family = "python",
                version = version,
                artifacts = listOf(
                    RuntimeArtifact(
                        VerifiedArtifact(
                            id = "python-$version",
                            version = version,
                            fileName = fileName,
                            url = official,
                            sha256 = sha256,
                            sizeBytes = sizeBytes,
                            preferredUrls = listOf(GITHUB_PROXY + official),
                        ),
                        payload = RuntimePayload.Tar(1),
                    ),
                ),
                installBytes = 200L * MB,
                commands = listOf("python", "python3", "pip", "pip3"),
                versionArgs = listOf("python3", "--version"),
                versionExpect = version,
            )
        }
        return RuntimeFamily(
            id = "python",
            displayName = "Python",
            versions = listOf(
                version("3.14.10", 58_805_984L, "dcc31ce7b9ddbbffac160da7fff0cc069054f43eca52382a7d0eebf94e985b88"),
                version("3.13.18", 58_894_021L, "b48451865bde9a39e2f3e71d7fdcbf1f32615f50f24d78dc50d04ede6501cf81"),
                version("3.12.16", 53_051_192L, "a945427411dc6851a1393533b74a4a1ac434321ae397f2ec69897a9b4fde032b"),
            ),
        )
    }

    /** Node 官方二进制链接 libatomic，Debian 侧仍需公共工具档提供的 libatomic1；镜像优先、官方兜底。 */
    private fun node(): RuntimeFamily {
        fun version(version: String, sizeBytes: Long, sha256: String): RuntimeVersion {
            val fileName = "node-v$version-linux-arm64.tar.xz"
            val official = "https://nodejs.org/dist/v$version/$fileName"
            return RuntimeVersion(
                family = "node",
                version = version,
                artifacts = listOf(
                    RuntimeArtifact(
                        VerifiedArtifact(
                            id = "node-$version",
                            version = version,
                            fileName = fileName,
                            url = official,
                            sha256 = sha256,
                            sizeBytes = sizeBytes,
                            preferredUrls = listOf("https://cdn.npmmirror.com/binaries/node/v$version/$fileName"),
                        ),
                        payload = RuntimePayload.Tar(1),
                    ),
                ),
                installBytes = 140L * MB,
                commands = listOf("node", "npm", "npx"),
                versionArgs = listOf("node", "--version"),
                versionExpect = "v$version",
            )
        }
        return RuntimeFamily(
            id = "node",
            displayName = "Node.js",
            versions = listOf(
                version("26.13.0", 33_049_732L, "406fe3fbde1c054adff8b297c16fdb5af6659db327c1ac8acd46b56ef1af9a92"),
                version("24.22.2", 30_968_168L, "eb187837a2230d4047161ac0be008584e16b46f726e9c9490ee35dc6b17d9ba8"),
            ),
        )
    }

    /**
     * Temurin 的 arm64 产物同样托管在 GitHub Release；JAVA_HOME 指向 current，随切换自动生效。
     * 文件名里版本号保留小数点（`25.0.5_8`），写成全下划线是另一个不存在的制品；标题里的 `+`
     * 用字面量，`%2B` 在 gh-proxy 的路径匹配里也会 404。
     */
    private fun jdk(): RuntimeFamily {
        fun version(major: Int, base: String, build: String, sizeBytes: Long, sha256: String): RuntimeVersion {
            val tag = "jdk-$base+$build"
            val fileName = "OpenJDK${major}U-jdk_aarch64_linux_hotspot_${base}_$build.tar.gz"
            val official =
                "https://github.com/adoptium/temurin$major-binaries/releases/download/$tag/$fileName"
            return RuntimeVersion(
                family = "jdk",
                version = "$base+$build",
                artifacts = listOf(
                    RuntimeArtifact(
                        VerifiedArtifact(
                            id = "jdk-$base-$build",
                            version = "$base+$build",
                            fileName = fileName,
                            url = official,
                            sha256 = sha256,
                            sizeBytes = sizeBytes,
                            preferredUrls = listOf(
                                GITHUB_PROXY + official,
                                "https://mirrors.tuna.tsinghua.edu.cn/Adoptium/$major/jdk/aarch64/linux/$fileName",
                            ),
                        ),
                        payload = RuntimePayload.Tar(1),
                    ),
                ),
                installBytes = 400L * MB,
                commands = listOf("java", "javac", "jar", "javadoc", "jshell", "keytool"),
                versionArgs = listOf("javac", "--version"),
                versionExpect = base,
                environment = mapOf("JAVA_HOME" to "/opt/eta/runtimes/jdk/current"),
            )
        }
        return RuntimeFamily(
            id = "jdk",
            displayName = "JDK",
            versions = listOf(
                version(21, "21.0.13", "9", 205_995_218L, "e3522e707fc7dbe2a72c30746b1e7068301a0213ecd213d4491f35a14eb55578"),
                version(25, "25.0.5", "8", 140_178_170L, "bb5b2ded252f21c6090cf780b0a408ad0d83bbb557e702955643557f13231880"),
            ),
        )
    }

    /** Go 官方下载经 dl.google.com 转发，国内以阿里云镜像为首选；GOROOT 指向 current。 */
    private fun go(): RuntimeFamily {
        fun version(version: String, sizeBytes: Long, sha256: String): RuntimeVersion {
            val fileName = "go$version.linux-arm64.tar.gz"
            return RuntimeVersion(
                family = "go",
                version = version,
                artifacts = listOf(
                    RuntimeArtifact(
                        VerifiedArtifact(
                            id = "go-$version",
                            version = version,
                            fileName = fileName,
                            url = "https://go.dev/dl/$fileName",
                            sha256 = sha256,
                            sizeBytes = sizeBytes,
                            preferredUrls = listOf("https://mirrors.aliyun.com/golang/$fileName"),
                        ),
                        payload = RuntimePayload.Tar(1),
                    ),
                ),
                installBytes = 300L * MB,
                commands = listOf("go", "gofmt"),
                versionArgs = listOf("go", "version"),
                versionExpect = "go$version",
                environment = mapOf("GOROOT" to "/opt/eta/runtimes/go/current"),
            )
        }
        return RuntimeFamily(
            id = "go",
            displayName = "Go",
            versions = listOf(
                version("1.27.3", 67_076_044L, "a06e99309dbcbdca1a8ccd2282c3ee146e55930886e26b4f1193269587165f49"),
                version("1.26.10", 63_827_526L, "3f4227ce7b206a513e794f1393adb473a07b46e94d18bd15d1c684bbb7319797"),
            ),
        )
    }

    /**
     * Rust 按组件分发，装 rustc、cargo、rust-std、rustfmt 与 clippy 五件即可编译与检查，
     * 不带文档包；每个组件的归档里多一层组件目录，解包时剥掉两层。
     */
    private fun rust(): RuntimeFamily {
        fun component(name: String, sizeBytes: Long, sha256: String): RuntimeArtifact {
            val fileName = "$name-$RUST_VERSION-aarch64-unknown-linux-gnu.tar.xz"
            val official = "https://static.rust-lang.org/dist/$RUST_RELEASE/$fileName"
            return RuntimeArtifact(
                VerifiedArtifact(
                    id = "rust-$name",
                    version = RUST_VERSION,
                    fileName = fileName,
                    url = official,
                    sha256 = sha256,
                    sizeBytes = sizeBytes,
                    preferredUrls = listOf("https://mirrors.tuna.tsinghua.edu.cn/rustup/dist/$RUST_RELEASE/$fileName"),
                ),
                payload = RuntimePayload.Tar(2),
            )
        }
        return RuntimeFamily(
            id = "rust",
            displayName = "Rust",
            versions = listOf(
                RuntimeVersion(
                    family = "rust",
                    version = RUST_VERSION,
                    artifacts = listOf(
                        component("rustc", 68_717_724L, "acdcdfe09ae1f103aa9a2b7f88903a9588bc2e99288af10e6fbf5514e2e49f25"),
                        component("cargo", 10_588_432L, "5156832e0c1254e9b49a79edabdc6d4c35f32f8fc1cf3ca700f268ff96087ab0"),
                        component("rust-std", 31_796_492L, "e25668477083d6a9ddb87b9beb9c00742225f38233ccb4bfba3afa7a07427f52"),
                        component("rustfmt", 2_286_880L, "26b3200b1461921415927abf7fe410202a6eda2db3e419abde59e0abfcd93fc2"),
                        component("clippy", 3_805_468L, "3bea76c26dcf30c176c0a8a8cc283eb59fabd754e24a68b4ca0701e5f3245f6b"),
                    ),
                    installBytes = 1000L * MB,
                    commands = listOf("rustc", "rustdoc", "cargo", "rustfmt", "cargo-clippy", "clippy-driver"),
                    versionArgs = listOf("rustc", "--version"),
                    versionExpect = "rustc $RUST_VERSION",
                ),
            ),
        )
    }

    /**
     * Android 构建链：aapt2、d8、apksigner 与 android-37 平台 jar。
     * 主机版 build-tools 只有 x86_64，所以工具全部取 Termux 的 arm64 构建或官方 jar；
     * d8 与签名器要用 JDK 的 java/javac，装前缺 JDK 就在下载前停下，不白下 80+ MB。
     */
    private fun android(): RuntimeFamily {
        val artifacts = listOf(
            RuntimeArtifact(
                TermuxPackages.D8,
                RuntimePayload.DebJar("usr/share/java/d8.jar", "d8.jar"),
            ),
            RuntimeArtifact(
                TermuxPackages.APKSIGNER,
                RuntimePayload.DebJar("usr/share/java/apksigner.jar", "apksigner.jar"),
            ),
            RuntimeArtifact(TermuxPackages.AAPT2, RuntimePayload.TermuxAapt2),
        ) + TermuxPackages.AAPT2_LIBRARIES.map { library ->
            RuntimeArtifact(library, RuntimePayload.TermuxAapt2)
        } + RuntimeArtifact(
            AndroidSdkPackages.PLATFORM_37,
            RuntimePayload.ZipMember(
                "${AndroidSdkPackages.PLATFORM_DIR}/android.jar",
                "platform/android.jar",
            ),
        )
        return RuntimeFamily(
            id = "android",
            displayName = "Android SDK",
            versions = listOf(
                RuntimeVersion(
                    family = "android",
                    version = "37.0.0",
                    artifacts = artifacts,
                    installBytes = 300L * MB,
                    commands = listOf("aapt2", "d8", "apksigner"),
                    versionArgs = listOf("aapt2", "version"),
                    versionExpect = "2.20",
                    wrappers = ANDROID_WRAPPERS,
                    buildProbe = RuntimeBuildProbe(ANDROID_BUILD_PROBE, timeoutSeconds = 300L),
                    requiredCommands = listOf("java", "javac", "jar", "keytool"),
                ),
            ),
        )
    }

    /**
     * 三个包装脚本都从自身位置反解版本目录，暂存自检与切换后的链接走同一条路径；
     * d8 要用主类而不是 `-jar`（jar 没有 Main-Class），apksigner 的 jar 才带入口。
     */
    internal val ANDROID_AAPT2_WRAPPER = """
        #!/bin/sh
        eta_root=${'$'}(dirname "${'$'}(dirname "${'$'}(readlink -f "${'$'}0")")")
        LD_LIBRARY_PATH="${'$'}eta_root/lib"
        export LD_LIBRARY_PATH
        if [ "${'$'}{1:-}" = version ]; then
          eta_output=${'$'}("${'$'}eta_root/libexec/aapt2" version 2>&1)
          eta_status=${'$'}?
          printf '%s\n' "${'$'}eta_output" | grep -v '^WARNING: linker: '
          exit "${'$'}eta_status"
        fi
        exec "${'$'}eta_root/libexec/aapt2" "${'$'}@"
    """.trimIndent() + "\n"

    internal val ANDROID_D8_WRAPPER = """
        #!/bin/sh
        eta_root=${'$'}(dirname "${'$'}(dirname "${'$'}(readlink -f "${'$'}0")")")
        if [ -x /opt/eta/runtimes/jdk/current/bin/java ]; then
          eta_java=/opt/eta/runtimes/jdk/current/bin/java
        else
          eta_java=java
        fi
        exec "${'$'}eta_java" -cp "${'$'}eta_root/lib/d8.jar" com.android.tools.r8.D8 "${'$'}@"
    """.trimIndent() + "\n"

    internal val ANDROID_APKSIGNER_WRAPPER = """
        #!/bin/sh
        eta_root=${'$'}(dirname "${'$'}(dirname "${'$'}(readlink -f "${'$'}0")")")
        if [ -x /opt/eta/runtimes/jdk/current/bin/java ]; then
          eta_java=/opt/eta/runtimes/jdk/current/bin/java
        else
          eta_java=java
        fi
        exec "${'$'}eta_java" -jar "${'$'}eta_root/lib/apksigner.jar" "${'$'}@"
    """.trimIndent() + "\n"

    private val ANDROID_WRAPPERS = mapOf(
        "aapt2" to ANDROID_AAPT2_WRAPPER,
        "d8" to ANDROID_D8_WRAPPER,
        "apksigner" to ANDROID_APKSIGNER_WRAPPER,
    )

    /** 自检要真的产出一个签过名、能读出包名的 APK，任何一段工具链断掉都会在这里暴露。 */
    internal val ANDROID_BUILD_PROBE = """
        eta_check=/tmp/.eta-android-build-check
        rm -rf "${'$'}eta_check"
        mkdir -p "${'$'}eta_check/src/io/github/mangi/eta/buildprobe" "${'$'}eta_check/res/values" \
          "${'$'}eta_check/classes" "${'$'}eta_check/dex"
        cat > "${'$'}eta_check/src/io/github/mangi/eta/buildprobe/Main.java" <<'ETA_PROBE_JAVA'
        package io.github.mangi.eta.buildprobe;

        public final class Main {
            public static int answer() {
                return 42;
            }
        }
        ETA_PROBE_JAVA
        cat > "${'$'}eta_check/res/values/values.xml" <<'ETA_PROBE_VALUES'
        <resources><string name="eta_build_probe">Eta build probe</string></resources>
        ETA_PROBE_VALUES
        cat > "${'$'}eta_check/AndroidManifest.xml" <<'ETA_PROBE_MANIFEST'
        <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="io.github.mangi.eta.buildprobe" android:versionCode="1" android:versionName="1.0">
          <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="37"/>
          <application android:hasCode="true"/>
        </manifest>
        ETA_PROBE_MANIFEST
        command -v javac >/dev/null 2>&1 || { echo "missing javac"; exit 20; }
        command -v jar >/dev/null 2>&1 || { echo "missing jar"; exit 20; }
        command -v keytool >/dev/null 2>&1 || { echo "missing keytool"; exit 20; }
        javac --release 11 -d "${'$'}eta_check/classes" \
          "${'$'}eta_check/src/io/github/mangi/eta/buildprobe/Main.java" || exit 21
        jar cf "${'$'}eta_check/classes.jar" -C "${'$'}eta_check/classes" . || exit 22
        "${'$'}eta_bin/d8" --min-api 26 --lib "${'$'}eta_root/platform/android.jar" \
          --output "${'$'}eta_check/dex" "${'$'}eta_check/classes.jar" || exit 23
        "${'$'}eta_bin/aapt2" compile --dir "${'$'}eta_check/res" -o "${'$'}eta_check/compiled.zip" || exit 24
        "${'$'}eta_bin/aapt2" link -o "${'$'}eta_check/unsigned.apk" \
          -I "${'$'}eta_root/platform/android.jar" \
          --manifest "${'$'}eta_check/AndroidManifest.xml" "${'$'}eta_check/compiled.zip" || exit 25
        jar uf "${'$'}eta_check/unsigned.apk" -C "${'$'}eta_check/dex" classes.dex || exit 26
        keytool -genkeypair -keystore "${'$'}eta_check/probe.jks" -storepass etabuild -keypass etabuild \
          -alias eta -keyalg RSA -keysize 2048 -validity 1 -dname "CN=Eta" -noprompt || exit 27
        "${'$'}eta_bin/apksigner" sign --min-sdk-version 26 --ks "${'$'}eta_check/probe.jks" \
          --ks-pass pass:etabuild --in "${'$'}eta_check/unsigned.apk" \
          --out "${'$'}eta_check/signed.apk" || exit 28
        "${'$'}eta_bin/apksigner" verify "${'$'}eta_check/signed.apk" || exit 29
        "${'$'}eta_bin/aapt2" dump badging "${'$'}eta_check/signed.apk" 2>/dev/null | \
          grep -q "package: name='io.github.mangi.eta.buildprobe'" || exit 30
        "${'$'}eta_bin/d8" --version | grep -q "D8 " || exit 31
        "${'$'}eta_bin/aapt2" version | grep -q "2.20" || exit 32
        rm -rf "${'$'}eta_check"
    """.trimIndent() + "\n"

    /**
     * Gradle 官方只发 zip：发行包顶层是 `gradle-<版本>/`，剥一层后就是 `bin/` 与 `lib/`。
     * 自检真跑 `gradle --version`；构建要 Java，所以装前要求 guest PATH 上有 java
     * （apk_analysis 档或 jdk 运行时都行），缺了就在下载 137 MB 之前失败。
     */
    private fun gradle(): RuntimeFamily {
        val version = "8.14.3"
        val fileName = "gradle-$version-bin.zip"
        val official = "https://services.gradle.org/distributions/$fileName"
        return RuntimeFamily(
            id = "gradle",
            displayName = "Gradle",
            versions = listOf(
                RuntimeVersion(
                    family = "gradle",
                    version = version,
                    artifacts = listOf(
                        RuntimeArtifact(
                            VerifiedArtifact(
                                id = "gradle-$version",
                                version = version,
                                fileName = fileName,
                                url = official,
                                sha256 = "bd71102213493060956ec229d946beee57158dbd89d0e62b91bca0fa2c5f3531",
                                sizeBytes = 137_393_837L,
                                preferredUrls = listOf("https://mirrors.cloud.tencent.com/gradle/$fileName"),
                            ),
                            payload = RuntimePayload.ZipTree(
                                stripComponents = 1,
                                executablePrefixes = listOf("bin/"),
                            ),
                        ),
                    ),
                    installBytes = 400L * MB,
                    commands = listOf("gradle"),
                    versionArgs = listOf("gradle", "--version"),
                    versionExpect = version,
                    requiredCommands = listOf("java"),
                ),
            ),
        )
    }

    private val lock = Any()
    private val builtinFamilies: List<RuntimeFamily> by lazy {
        listOf(python(), node(), jdk(), go(), rust(), android(), gradle())
    }
    private val contributedFamilies = LinkedHashMap<String, RuntimeFamily>()

    val families: List<RuntimeFamily>
        get() = synchronized(lock) { builtinFamilies + contributedFamilies.values }
}
