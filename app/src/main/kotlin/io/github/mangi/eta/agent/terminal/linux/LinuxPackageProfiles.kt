package io.github.mangi.eta.agent.terminal.linux

import android.content.Context
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import io.github.mangi.eta.agent.terminal.LinuxDistribution
import io.github.mangi.eta.agent.terminal.shellQuote
import io.github.mangi.eta.agent.terminal.terminalEnvironment
import io.github.mangi.eta.agent.terminal.shellQuote

internal enum class PackageProfileInstallStage {
    CHECKING,
    DOWNLOADING,
    INSTALLING,
    COMPLETE,
}

internal data class PackageProfileInstallProgress(
    val stage: PackageProfileInstallStage,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
)

internal sealed interface PackageProfileInstallResult {
    data object AlreadyReady : PackageProfileInstallResult
    data object EnvironmentNotReady : PackageProfileInstallResult

    /** 依赖的前置工具集尚未安装，按依赖链先装它。 */
    data class DependencyMissing(val profileId: String) : PackageProfileInstallResult
    data object Installed : PackageProfileInstallResult

    /**
     * 安装失败。日志行与工具回执同源：只给 stage 时模型读不出是窗口耗尽还是命令自己退出，
     * 所以 [failure] 带着与 `eta-diagnostic.log` 那一行相同的归因。
     */
    data class Failed(
        val stage: PackageProfileInstallStage,
        val failure: PackageProfileFailureDetail? = null,
    ) : PackageProfileInstallResult
}

/** 装包与自检共用的默认窗口；闭包更大的档位按 profile 单独放宽。 */
internal const val DEFAULT_PACKAGE_PROFILE_TIMEOUT_SECONDS = 600L

/**
 * 离线解包/配置段窗口。这一段只读本地缓存与 dpkg/apk 数据库，耗时由存储和 CPU 决定；
 * 与下载段分开计时，网络慢不会再把本地阶段一起判成超时。
 */
internal const val PACKAGE_INSTALL_TIMEOUT_SECONDS = 900L

/** 刷新 guest 内助手脚本的窗口；写几 KB 并做一次 `sh -n`，冷启动也在一秒级。 */
internal const val PACKAGE_HELPER_REFRESH_TIMEOUT_SECONDS = 120L

internal data class PackageInstallSegment(
    val step: String,
    val command: String,
    val timeoutSeconds: Long,
    val stage: PackageProfileInstallStage,
)

/**
 * 拆段的前提是 guest 里的助手脚本认识 download / install-offline（本轮之前建的 rootfs 只有 install）。
 * 刷新失败就整段退回单段 install：少一层归因可以接受，让老环境装不上不行。
 * 下载段沿用档位窗口（大闭包的网络阶段本来就慢），解包段用独立的本地窗口。
 */
internal fun packageInstallSegments(
    helperRefreshed: Boolean,
    helperPath: String,
    packages: List<String>,
    profileTimeoutSeconds: Long,
): List<PackageInstallSegment> {
    val arguments = packages.joinToString(" ")
    return if (helperRefreshed) {
        listOf(
            PackageInstallSegment(
                step = "download",
                command = "$helperPath download $arguments",
                timeoutSeconds = profileTimeoutSeconds,
                stage = PackageProfileInstallStage.DOWNLOADING,
            ),
            PackageInstallSegment(
                step = "packages",
                command = "$helperPath install-offline $arguments",
                timeoutSeconds = PACKAGE_INSTALL_TIMEOUT_SECONDS,
                stage = PackageProfileInstallStage.INSTALLING,
            ),
        )
    } else {
        listOf(
            PackageInstallSegment(
                step = "packages",
                command = "$helperPath install $arguments",
                timeoutSeconds = profileTimeoutSeconds,
                stage = PackageProfileInstallStage.INSTALLING,
            ),
        )
    }
}

/** 一次安装失败的归因；[line] 是写进诊断日志的那一行，工具回执直接取这里的字段。 */
internal data class PackageProfileFailureDetail(
    val step: String,
    val cause: String,
    val exitCode: Int? = null,
    val reason: String? = null,
    val windowSeconds: Long = 0L,
    val elapsedMs: Long = 0L,
    val outputChars: Int = 0,
) {
    fun line(distribution: String, profileId: String): String = buildString {
        append("Package profile action=install distribution=").append(distribution)
        append(" profile=").append(profileId)
        append(" step=").append(step)
        append(" outcome=failed cause=").append(cause)
        if (exitCode != null) append(" exitCode=").append(exitCode)
        if (reason != null) append(" reason=").append(reason)
        if (windowSeconds > 0) append(" windowSeconds=").append(windowSeconds)
        if (elapsedMs > 0) append(" elapsedMs=").append(elapsedMs)
        append(" outputChars=").append(outputChars)
    }
}

/**
 * 安装失败的唯一归因。窗口耗尽被杀与命令自己退出非零是两件事，前者要换更长的窗口或拆段，
 * 后者要看命令输出；只写 exitCode=-2 会让读日志的人无从分辨，所以这里把因由写成词。
 * 没有 exitCode 的失败（前置检查、托管工具下载）必须自带 reason，不许落到一个空因由上。
 */
private fun packageProfileFailureCause(
    step: String,
    profileId: String,
    exitCode: Int?,
    reason: String?,
): String = when (exitCode) {
    INSTALLER_EXIT_TIMEOUT -> "timeout"
    INSTALLER_EXIT_NOT_STARTED -> "process_not_started"
    null -> requireNotNull(reason) { "安装失败必须给出因由：step=$step profile=$profileId" }
    else -> "command_exit"
}

internal fun packageProfileFailureLine(
    distribution: String,
    profileId: String,
    step: String,
    exitCode: Int? = null,
    reason: String? = null,
    windowSeconds: Long = 0L,
    elapsedMs: Long = 0L,
    outputChars: Int = 0,
): String = PackageProfileFailureDetail(
    step = step,
    cause = packageProfileFailureCause(step, profileId, exitCode, reason),
    exitCode = exitCode,
    reason = reason,
    windowSeconds = windowSeconds,
    elapsedMs = elapsedMs,
    outputChars = outputChars,
).line(distribution, profileId)

internal data class LinuxPackageSpec(
    val packages: List<String> = emptyList(),
    val managedTool: ManagedLinuxTool? = null,
    val setupScript: String? = null,
)

internal data class LinuxPackageProfile(
    val id: String,
    val markerName: String,
    val revision: Int,
    val specs: Map<LinuxDistribution, LinuxPackageSpec>,
    /** 安装前必须就绪的前置工具集。 */
    val dependsOn: LinuxPackageProfile? = null,
) {
    fun spec(distribution: LinuxDistribution): LinuxPackageSpec = requireNotNull(specs[distribution])

    fun supports(distribution: LinuxDistribution): Boolean = distribution in supportedDistributions
}

internal object LinuxPackageProfiles {
    /**
     * uv 的托管 CPython 从 python-build-standalone 的 GitHub Release 取，`UV_PYTHON_INSTALL_MIRROR` 整段替换那条基地址。
     * 与本文件 Kimi 的 npm registry、APK 分析档的 jadx 用同一套规矩：镜像优先、官方兜底；
     * 镜像取不到就退回官方原地址重跑一次，两条都不成才算安装失败。
     */
    private const val UV_PYTHON_ENV =
        "UV_PYTHON_INSTALL_DIR=/opt/eta/python UV_PYTHON_BIN_DIR=/usr/local/bin UV_PYTHON_INSTALL_BIN=1"
    private const val PYTHON_STANDALONE_BASE_URL = "https://github.com/astral-sh/python-build-standalone/releases/download"

    private val pythonInstallScript: String =
        "$UV_PYTHON_ENV UV_PYTHON_INSTALL_MIRROR=https://gh-proxy.com/$PYTHON_STANDALONE_BASE_URL uv python install --default --force || " +
            "$UV_PYTHON_ENV uv python install --default --force"

    val PYTHON = LinuxPackageProfile(
        id = "python",
        markerName = AlpineEnvironmentPaths.PYTHON_TOOLS_MARKER,
        revision = AlpineEnvironmentPaths.PYTHON_TOOLS_REVISION,
        specs = mapOf(
            LinuxDistribution.ALPINE to LinuxPackageSpec(
                managedTool = ManagedLinuxTool.UV,
                setupScript = pythonInstallScript,
            ),
            LinuxDistribution.DEBIAN to LinuxPackageSpec(
                managedTool = ManagedLinuxTool.UV,
                setupScript = pythonInstallScript,
            ),
        ),
    )
    val NODE = LinuxPackageProfile(
        id = "node",
        markerName = AlpineEnvironmentPaths.NODE_TOOLS_MARKER,
        revision = AlpineEnvironmentPaths.NODE_TOOLS_REVISION,
        specs = mapOf(
            LinuxDistribution.ALPINE to LinuxPackageSpec(
                packages = listOf("nodejs-current", "npm"),
            ),
            LinuxDistribution.DEBIAN to LinuxPackageSpec(
                // Node 官方 arm64 二进制链接 libatomic.so.1，归档安装不含系统依赖，需补装。
                packages = listOf("libatomic1"),
                managedTool = ManagedLinuxTool.NODE,
            ),
        ),
    )
    val SSH = LinuxPackageProfile(
        id = "ssh",
        markerName = AlpineEnvironmentPaths.SSH_TOOLS_MARKER,
        revision = AlpineEnvironmentPaths.SSH_TOOLS_REVISION,
        specs = mapOf(
            LinuxDistribution.ALPINE to LinuxPackageSpec(
                packages = listOf("openssh"),
                setupScript = "ssh-keygen -A >/dev/null 2>&1 || true",
            ),
            LinuxDistribution.DEBIAN to LinuxPackageSpec(
                packages = listOf("openssh-client", "openssh-server"),
                setupScript = "ssh-keygen -A >/dev/null 2>&1 || true",
            ),
        ),
    )

    /**
     * Kimi Code 使用 npm 分发，运行在 Node profile 之上；可选原生扩展由 npm 按平台安装。
     * 始终安装最新正式版（升级重装即可）；--prefix /usr/local 让 kimi 进入 PATH 首位，
     * 与 Node 归档自身的 prefix 无关。国内镜像优先，官方 registry 兜底。
     */
    private const val KIMI_INSTALL_SCRIPT =
        "npm install -g --prefix /usr/local --registry=https://registry.npmmirror.com " +
            "@moonshot-ai/kimi-code@latest || " +
            "npm install -g --prefix /usr/local @moonshot-ai/kimi-code@latest"

    val KIMI = LinuxPackageProfile(
        id = "kimi",
        markerName = AlpineEnvironmentPaths.KIMI_TOOLS_MARKER,
        revision = AlpineEnvironmentPaths.KIMI_TOOLS_REVISION,
        dependsOn = listOf(NODE),
        specs = mapOf(
            LinuxDistribution.ALPINE to LinuxPackageSpec(setupScript = KIMI_INSTALL_SCRIPT),
            LinuxDistribution.DEBIAN to LinuxPackageSpec(setupScript = KIMI_INSTALL_SCRIPT),
        ),
    )
    /**
     * 编译工具链档：C/C++ 编译器、make 与 cmake/ninja 两级构建系统、autotools，以及常见的 -dev 头包。
     * Go、Rust、JDK 这类单包数百 MB 的语言运行时不预装——发行版软件包本就在终端里可自选，
     * 预装会把「装完就能用」变成「装半小时还不确定」；这一档只保证编译与构建这条主干。
     */
    private val TOOLCHAIN_ALPINE_PACKAGES = listOf(
        "build-base", "make", "cmake", "ninja-build", "pkgconf",
        "autoconf", "automake", "libtool", "bison", "flex", "binutils",
        "musl-dev", "linux-headers",
        "zlib-dev", "openssl-dev", "libffi-dev", "sqlite-dev", "readline-dev",
        "ncurses-dev", "xz-dev", "libxml2-dev", "bzip2-dev",
        "git-lfs", "ccache", "perl",
    )

    private val TOOLCHAIN_DEBIAN_PACKAGES = listOf(
        "build-essential", "make", "cmake", "ninja-build", "pkgconf",
        "autoconf", "automake", "libtool", "bison", "flex", "binutils",
        "libc6-dev", "linux-libc-dev",
        "zlib1g-dev", "libssl-dev", "libffi-dev", "libsqlite3-dev", "libreadline-dev",
        "libncurses-dev", "liblzma-dev", "libxml2-dev", "libbz2-dev",
        "git-lfs", "ccache", "perl",
    )

    /**
     * 「就绪」在这里不是装完就算：脚本在 guest 里真编真跑，七道闸门缺一不可。
     * C 与 C++ 各编一个程序并运行到输出正确（含 libstdc++ 真的能链接）；make 跑一条规则；
     * 分别用 `pkgconf` 与 `pkg-config` 两个名字取 zlib 的编译与链接参数，各编一个调用
     * `zlibVersion()` 的程序并跑起来——这两个名字必须都成立，因为真实工程两头都在用：
     * autotools 的 `PKG_CHECK_MODULES` 与 CMake 的 FindPkgConfig 找的是 `pkg-config`，
     * 只有 `pkgconf` 可执行文件而没有那个名字，配出来的工程会在链接阶段失败。
     * 两个发行版都核实过这个名字确实由本档已装的包提供：Alpine `pkgconf` 2.5.1-r0 的 provides
     * 含 `cmd:pkg-config`，Debian `pkgconf` 1.8.1-4 的 data.tar 里有 `/usr/bin/pkg-config -> pkgconf`。
     * 最后用 cmake + Ninja 配置、构建并运行一个 add_executable 工程，而不只是问版本号。
     * autotools 同样要真配一遍：现写一份 `configure.ac` 与 `Makefile.am`，跑 `autoreconf -i`、
     * `./configure`、`make`，再把生成的程序运行到输出正确。只把 autoconf/automake/libtool 装上，
     * 说明里那句「另有 autotools」讲的还是包管理器的答案，而不是「工程配得起来」；这一档要的是后者。
     * 任一步非零退出，安装脚本就在这里停住，就绪标记不写；设置页与 profiles= 那行都不会把它报成已就绪。
     * 头包（zlib/openssl/libffi 那一类）只做安装、不做闸门：它们不参与「能不能编出一个可执行文件」这个判断。
     */
    private val toolchainSelfCheckScript: String = listOf(
        "eta_tc=/tmp/.eta-toolchain-check",
        "rm -rf \"\$eta_tc\"",
        "mkdir -p \"\$eta_tc\"",
        "printf '%s\\n' '#include <stdio.h>' 'int main(void){puts(\"eta-ok\");return 0;}' > \"\$eta_tc/hello.c\"",
        "gcc -O0 -o \"\$eta_tc/hello-c\" \"\$eta_tc/hello.c\"",
        "test \"\$(\"\$eta_tc/hello-c\")\" = eta-ok",
        "printf '%s\\n' '#include <string>' 'int main(){return std::string(\"eta-ok\")==\"eta-ok\"?0:1;}' > \"\$eta_tc/hello.cpp\"",
        "g++ -O0 -o \"\$eta_tc/hello-cpp\" \"\$eta_tc/hello.cpp\"",
        "\"\$eta_tc/hello-cpp\"",
        "printf 'all:\\n\\t@echo eta-ok\\n' > \"\$eta_tc/Makefile\"",
        "test \"\$(cd \"\$eta_tc\" && make -s)\" = eta-ok",
        "printf '%s\\n' '#include <stdio.h>' '#include <zlib.h>' 'int main(void){puts(zlibVersion());return 0;}' > \"\$eta_tc/checkz.c\"",
        "gcc -O0 -o \"\$eta_tc/hello-z\" \"\$eta_tc/checkz.c\" \$(pkgconf --cflags --libs zlib)",
        "\"\$eta_tc/hello-z\" >/dev/null",
        "gcc -O0 -o \"\$eta_tc/hello-z-pc\" \"\$eta_tc/checkz.c\" \$(pkg-config --cflags --libs zlib)",
        "\"\$eta_tc/hello-z-pc\" >/dev/null",
        "mkdir -p \"\$eta_tc/at\"",
        "printf '%s\\n' '#include <stdio.h>' 'int main(void){puts(\"eta-ok\");return 0;}' > \"\$eta_tc/at/hello.c\"",
        "printf '%s\\n' 'AC_INIT([etaautotools],[1.0])' 'AM_INIT_AUTOMAKE([foreign])' 'AC_PROG_CC' 'AC_CONFIG_FILES([Makefile])' 'AC_OUTPUT' > \"\$eta_tc/at/configure.ac\"",
        "printf '%s\\n' 'bin_PROGRAMS = etahello' 'etahello_SOURCES = hello.c' > \"\$eta_tc/at/Makefile.am\"",
        "(cd \"\$eta_tc/at\" && autoreconf -i >/dev/null)",
        "(cd \"\$eta_tc/at\" && ./configure >/dev/null)",
        "(cd \"\$eta_tc/at\" && make >/dev/null)",
        "test \"\$(\"\$eta_tc/at/etahello\")\" = eta-ok",
        "printf '%s\\n' 'cmake_minimum_required(VERSION 3.20)' 'project(etacheck CXX)' 'add_executable(hello-cmake hello.cpp)' > \"\$eta_tc/CMakeLists.txt\"",
        "rm -f \"\$eta_tc/Makefile\"",
        "cmake -S \"\$eta_tc\" -B \"\$eta_tc/build\" -G Ninja >/dev/null",
        "cmake --build \"\$eta_tc/build\" >/dev/null",
        "\"\$eta_tc/build/hello-cmake\"",
        "rm -rf \"\$eta_tc\"",
    ).joinToString("\n")

    val TOOLCHAIN = LinuxPackageProfile(
        id = "toolchain",
        markerName = AlpineEnvironmentPaths.TOOLCHAIN_TOOLS_MARKER,
        revision = AlpineEnvironmentPaths.TOOLCHAIN_TOOLS_REVISION,
        // 两侧各 25 条规格。按发行版索引实测的传递闭包（已扣掉 common_tools 里装过的包）：
        // Alpine 51 包 / 下载 121.8 MB / 占用 352.1 MB，Debian 77 包 / 下载 90.0 MB / 占用 364.3 MB。
        // 默认 600 秒窗口在这个量级上属于「网络稍慢就判失败」，单独放宽到 30 分钟。
        timeoutSeconds = 1800L,
        specs = mapOf(
            LinuxDistribution.ALPINE to LinuxPackageSpec(
                packages = TOOLCHAIN_ALPINE_PACKAGES,
                setupScript = toolchainSelfCheckScript,
            ),
            LinuxDistribution.DEBIAN to LinuxPackageSpec(
                packages = TOOLCHAIN_DEBIAN_PACKAGES,
                setupScript = toolchainSelfCheckScript,
            ),
        ),
    )

    /**
     * 交叉编译档：在 arm64 的 Debian 环境里产出别的平台能运行的程序。
     * Windows 用 mingw-w64 产出 PE32+ 可执行文件，Linux x86_64 用 gcc-x86-64-linux-gnu 产出 x86-64 ELF。
     * 这两套编译器只有 Debian 侧的 arm64 包，Alpine 侧没有对应规格，所以 specs 只给 DEBIAN，
     * [LinuxPackageProfile.supportedDistributions] 随之只含 Debian，Alpine 上安装返回 UnsupportedDistribution。
     *
     * 产物在本机（arm64）运行不了，就绪判据因此不是「跑起来」而是「真编出来且产物格式对」：
     * 各编一个 C 与 C++ 程序，再用公共工具里的 `file` 核对产物确实是 PE32+ / x86-64 ELF。
     * mingw 的规范命令名 x86_64-w64-mingw32-gcc 由 update-alternatives 注册；若该名字未落地，
     * 自检先把规范名链接到已装的 -posix 变体，保证模型按规范名调用时与自检用的是同一个编译器。
     * 任一步非零退出，标记不写，设置页与 profiles= 都不会把它报成已就绪。
     */
    private val windowsCrossSelfCheckScript: String = listOf(
        "eta_wc=/tmp/.eta-windows-cross-check",
        "rm -rf \"\$eta_wc\"",
        "mkdir -p \"\$eta_wc\"",
        "command -v x86_64-w64-mingw32-gcc >/dev/null 2>&1 || ln -sf \"\$(command -v x86_64-w64-mingw32-gcc-posix)\" /usr/local/bin/x86_64-w64-mingw32-gcc",
        "command -v x86_64-w64-mingw32-g++ >/dev/null 2>&1 || ln -sf \"\$(command -v x86_64-w64-mingw32-g++-posix)\" /usr/local/bin/x86_64-w64-mingw32-g++",
        "printf '%s\\n' '#include <stdio.h>' 'int main(void){puts(\"eta-ok\");return 0;}' > \"\$eta_wc/hello.c\"",
        "x86_64-w64-mingw32-gcc -O0 -static -o \"\$eta_wc/hello.exe\" \"\$eta_wc/hello.c\"",
        "file \"\$eta_wc/hello.exe\" | grep -F 'PE32+' >/dev/null",
        "file \"\$eta_wc/hello.exe\" | grep -F 'x86-64' >/dev/null",
        "printf '%s\\n' '#include <string>' 'int main(){return std::string(\"eta-ok\")==\"eta-ok\"?0:1;}' > \"\$eta_wc/hello.cpp\"",
        "x86_64-w64-mingw32-g++ -O0 -static -o \"\$eta_wc/hello-cpp.exe\" \"\$eta_wc/hello.cpp\"",
        "file \"\$eta_wc/hello-cpp.exe\" | grep -F 'PE32+' >/dev/null",
        "rm -rf \"\$eta_wc\"",
    ).joinToString("\n")

    private val linuxX86CrossSelfCheckScript: String = listOf(
        "eta_lc=/tmp/.eta-linux-x86-cross-check",
        "rm -rf \"\$eta_lc\"",
        "mkdir -p \"\$eta_lc\"",
        "printf '%s\\n' '#include <stdio.h>' 'int main(void){puts(\"eta-ok\");return 0;}' > \"\$eta_lc/hello.c\"",
        "x86_64-linux-gnu-gcc -O0 -o \"\$eta_lc/hello\" \"\$eta_lc/hello.c\"",
        "file \"\$eta_lc/hello\" | grep -F 'ELF 64-bit' >/dev/null",
        "file \"\$eta_lc/hello\" | grep -F 'x86-64' >/dev/null",
        "printf '%s\\n' '#include <string>' 'int main(){return std::string(\"eta-ok\")==\"eta-ok\"?0:1;}' > \"\$eta_lc/hello.cpp\"",
        "x86_64-linux-gnu-g++ -O0 -o \"\$eta_lc/hello-cpp\" \"\$eta_lc/hello.cpp\"",
        "file \"\$eta_lc/hello-cpp\" | grep -F 'ELF 64-bit' >/dev/null",
        "rm -rf \"\$eta_lc\"",
    ).joinToString("\n")

    val WINDOWS_CROSS = LinuxPackageProfile(
        id = "windows_cross",
        markerName = AlpineEnvironmentPaths.WINDOWS_CROSS_MARKER,
        revision = AlpineEnvironmentPaths.WINDOWS_CROSS_REVISION,
        // mingw 传递闭包数百 MB，与编译档同量级，单独放宽到 30 分钟。
        timeoutSeconds = 1800L,
        specs = mapOf(
            LinuxDistribution.DEBIAN to LinuxPackageSpec(
                packages = listOf("gcc-mingw-w64-x86-64", "g++-mingw-w64-x86-64"),
                setupScript = windowsCrossSelfCheckScript,
            ),
        ),
    )

    val LINUX_X86_CROSS = LinuxPackageProfile(
        id = "linux_x86_cross",
        markerName = AlpineEnvironmentPaths.LINUX_X86_CROSS_MARKER,
        revision = AlpineEnvironmentPaths.LINUX_X86_CROSS_REVISION,
        timeoutSeconds = 1800L,
        specs = mapOf(
            LinuxDistribution.DEBIAN to LinuxPackageSpec(
                packages = listOf("gcc-x86-64-linux-gnu", "g++-x86-64-linux-gnu"),
                setupScript = linuxX86CrossSelfCheckScript,
            ),
        ),
    )

    /**
     * UI 设计这一组走两条可核实的能力：
     * 桌面界面用 Xvfb 在无显示器环境真渲染窗口并截图，截图尺寸与像素分布都核对；
     * 网页界面用 npm 安装精选组件库，逐个核对分发文件。两者都不以「装完包了」为就绪。
     *
     * ui_preview 是无头渲染的地基：Xvfb、scrot、ImageMagick 与中文字体。
     * 自检真的启动 Xvfb、显示一个窗口、截图，再核对 PNG 尺寸为 800x600 且标准差不小于 0.01——
     * 截图全黑（渲染或截图没有真正发生）时标准差为 0，自检失败，标记不写。
     */
    private val uiPreviewSelfCheckScript: String = listOf(
        "eta_up=/tmp/.eta-ui-preview-check",
        "rm -rf \"\$eta_up\"",
        "mkdir -p \"\$eta_up\"",
        "mkdir -p /tmp/.X11-unix",
        "chmod 1777 /tmp/.X11-unix",
        "test -n \"\$(fc-list :lang=zh | head -n 1)\"",
        "xvfb-run -a -s \"-screen 0 800x600x24 -nolisten tcp -extension MIT-SHM\" sh -c 'xmessage -geometry 400x200+100+100 eta-ui-preview >/dev/null 2>&1 & sleep 2; scrot \"\$1\"' sh \"\$eta_up/shot.png\"",
        "test \"\$(identify -format '%wx%h' \"\$eta_up/shot.png\")\" = 800x600",
        "identify -format '%[fx:standard_deviation]' \"\$eta_up/shot.png\" | awk '{exit !(NF >= 1 && \$1 > 0.01)}'",
        "rm -rf \"\$eta_up\"",
    ).joinToString("\n")

    /**
     * GTK 3 档：开发文件与 Adwaita 图标主题。自检编译一个 560x360 的窗口程序，
     * 在 Xvfb 中运行并截图，按与预览档相同的尺寸与像素分布判据核对。
     * 依赖 toolchain（gcc 与 pkg-config）与 ui_preview（Xvfb、scrot、ImageMagick）。
     */
    private val uiGtkSelfCheckScript: String = listOf(
        "eta_ug=/tmp/.eta-ui-gtk-check",
        "rm -rf \"\$eta_ug\"",
        "mkdir -p \"\$eta_ug\"",
        "mkdir -p /tmp/.X11-unix",
        "chmod 1777 /tmp/.X11-unix",
        "printf '%s\\n' '#include <gtk/gtk.h>' 'int main(int argc, char **argv) {' '  gtk_init(&argc, &argv);' '  GtkWidget *window = gtk_window_new(GTK_WINDOW_TOPLEVEL);' '  gtk_window_set_default_size(GTK_WINDOW(window), 560, 360);' '  GtkWidget *label = gtk_label_new(\"eta-ui-ok\");' '  gtk_container_add(GTK_CONTAINER(window), label);' '  gtk_widget_show_all(window);' '  gtk_main();' '  return 0;' '}' > \"\$eta_ug/ui.c\"",
        "gcc -O0 -o \"\$eta_ug/ui\" \"\$eta_ug/ui.c\" \$(pkg-config --cflags --libs gtk+-3.0)",
        "xvfb-run -a -s \"-screen 0 800x600x24 -nolisten tcp -extension MIT-SHM\" sh -c '\"\$1\" >/dev/null 2>&1 & sleep 3; scrot \"\$2\"' sh \"\$eta_ug/ui\" \"\$eta_ug/shot.png\"",
        "test \"\$(identify -format '%wx%h' \"\$eta_ug/shot.png\")\" = 800x600",
        "identify -format '%[fx:standard_deviation]' \"\$eta_ug/shot.png\" | awk '{exit !(NF >= 1 && \$1 > 0.02)}'",
        "rm -rf \"\$eta_ug\"",
    ).joinToString("\n")

    /**
     * Qt 6 档：Widgets 开发文件与 xcb 平台插件。自检用 g++ 编译窗口程序，
     * 在 Xvfb 中运行并截图核对，判据与 GTK 档相同。依赖 toolchain 与 ui_preview。
     */
    private val uiQtSelfCheckScript: String = listOf(
        "eta_uq=/tmp/.eta-ui-qt-check",
        "rm -rf \"\$eta_uq\"",
        "mkdir -p \"\$eta_uq\"",
        "mkdir -p /tmp/.X11-unix",
        "chmod 1777 /tmp/.X11-unix",
        "printf '%s\\n' '#include <QApplication>' '#include <QLabel>' 'int main(int argc, char **argv) {' '  QApplication app(argc, argv);' '  QLabel label(\"eta-ui-ok\");' '  label.resize(560, 360);' '  label.show();' '  return app.exec();' '}' > \"\$eta_uq/ui.cpp\"",
        "g++ -O0 -fPIC -o \"\$eta_uq/ui\" \"\$eta_uq/ui.cpp\" \$(pkg-config --cflags --libs Qt6Widgets)",
        "QT_QPA_PLATFORM=xcb xvfb-run -a -s \"-screen 0 800x600x24 -nolisten tcp -extension MIT-SHM\" sh -c 'QT_QPA_PLATFORM=xcb \"\$1\" >/dev/null 2>&1 & sleep 4; scrot \"\$2\"' sh \"\$eta_uq/ui\" \"\$eta_uq/shot.png\"",
        "test \"\$(identify -format '%wx%h' \"\$eta_uq/shot.png\")\" = 800x600",
        "identify -format '%[fx:standard_deviation]' \"\$eta_uq/shot.png\" | awk '{exit !(NF >= 1 && \$1 > 0.02)}'",
        "rm -rf \"\$eta_uq\"",
    ).joinToString("\n")

    /**
     * 网页 UI 组件库档：面向无构建步骤的静态页面，安装 Bootstrap、Font Awesome、Animate.css、
     * Tailwind CSS 及其命令行到 /opt/eta/web-ui，工程可直接复制对应 dist 文件或按需用 npm 另行安装。
     * 自检真实执行 npm 安装，逐个核对分发文件存在、Bootstrap 的 CSS 内容可读、Tailwind 命令行可执行，
     * 并把各库版本写进 LIBRARIES.txt。国内镜像优先，官方 registry 兜底。
     */
    private val webUiSelfCheckScript: String = listOf(
        "eta_ww=/opt/eta/web-ui",
        "mkdir -p \"\$eta_ww\"",
        "printf '%s\\n' '{\"name\":\"eta-web-ui\",\"private\":true}' > \"\$eta_ww/package.json\"",
        "cd \"\$eta_ww\"",
        "npm install --prefix \"\$eta_ww\" --no-audit --no-fund --save-exact --registry=https://registry.npmmirror.com bootstrap @fortawesome/fontawesome-free animate.css tailwindcss @tailwindcss/cli || npm install --prefix \"\$eta_ww\" --no-audit --no-fund --save-exact bootstrap @fortawesome/fontawesome-free animate.css tailwindcss @tailwindcss/cli",
        "test -f \"\$eta_ww/node_modules/bootstrap/dist/css/bootstrap.min.css\"",
        "grep -q '\\.container' \"\$eta_ww/node_modules/bootstrap/dist/css/bootstrap.min.css\"",
        "test -f \"\$eta_ww/node_modules/@fortawesome/fontawesome-free/css/all.min.css\"",
        "test -f \"\$eta_ww/node_modules/animate.css/animate.min.css\"",
        "test -f \"\$eta_ww/node_modules/tailwindcss/package.json\"",
        "test -x \"\$eta_ww/node_modules/.bin/tailwindcss\"",
        "printf 'bootstrap=%s\\n' \"\$(jq -r .version \"\$eta_ww/node_modules/bootstrap/package.json\")\" > \"\$eta_ww/LIBRARIES.txt\"",
        "printf 'font_awesome=%s\\n' \"\$(jq -r .version \"\$eta_ww/node_modules/@fortawesome/fontawesome-free/package.json\")\" >> \"\$eta_ww/LIBRARIES.txt\"",
        "printf 'animate_css=%s\\n' \"\$(jq -r .version \"\$eta_ww/node_modules/animate.css/package.json\")\" >> \"\$eta_ww/LIBRARIES.txt\"",
        "printf 'tailwindcss=%s\\n' \"\$(jq -r .version \"\$eta_ww/node_modules/tailwindcss/package.json\")\" >> \"\$eta_ww/LIBRARIES.txt\"",
        "printf 'tailwindcss_cli=%s\\n' \"\$(jq -r .version \"\$eta_ww/node_modules/@tailwindcss/cli/package.json\")\" >> \"\$eta_ww/LIBRARIES.txt\"",
    ).joinToString("\n")

    val UI_PREVIEW = LinuxPackageProfile(
        id = "ui_preview",
        markerName = AlpineEnvironmentPaths.UI_PREVIEW_MARKER,
        revision = AlpineEnvironmentPaths.UI_PREVIEW_REVISION,
        timeoutSeconds = 1200L,
        specs = mapOf(
            LinuxDistribution.DEBIAN to LinuxPackageSpec(
                packages = listOf(
                    "xvfb", "xauth", "x11-utils", "scrot", "imagemagick",
                    "fontconfig", "fonts-dejavu-core", "fonts-noto-cjk", "fonts-noto-color-emoji",
                ),
                setupScript = uiPreviewSelfCheckScript,
            ),
        ),
    )

    val UI_GTK = LinuxPackageProfile(
        id = "ui_gtk",
        markerName = AlpineEnvironmentPaths.UI_GTK_MARKER,
        revision = AlpineEnvironmentPaths.UI_GTK_REVISION,
        dependsOn = listOf(TOOLCHAIN, UI_PREVIEW),
        // GTK 3 开发包的传递闭包较大，与编译档同量级，单独放宽到 30 分钟。
        timeoutSeconds = 1800L,
        specs = mapOf(
            LinuxDistribution.DEBIAN to LinuxPackageSpec(
                packages = listOf("libgtk-3-dev", "adwaita-icon-theme"),
                setupScript = uiGtkSelfCheckScript,
            ),
        ),
    )

    val UI_QT = LinuxPackageProfile(
        id = "ui_qt",
        markerName = AlpineEnvironmentPaths.UI_QT_MARKER,
        revision = AlpineEnvironmentPaths.UI_QT_REVISION,
        dependsOn = listOf(TOOLCHAIN, UI_PREVIEW),
        // Qt 6 开发包与平台插件同样是大闭包，单独放宽到 30 分钟。
        timeoutSeconds = 1800L,
        specs = mapOf(
            LinuxDistribution.DEBIAN to LinuxPackageSpec(
                packages = listOf("qt6-base-dev", "qt6-qpa-plugins", "libxcb-cursor0", "libxkbcommon-x11-0", "libgl1"),
                setupScript = uiQtSelfCheckScript,
            ),
        ),
    )

    val WEB_UI = LinuxPackageProfile(
        id = "web_ui",
        markerName = AlpineEnvironmentPaths.WEB_UI_MARKER,
        revision = AlpineEnvironmentPaths.WEB_UI_REVISION,
        dependsOn = listOf(NODE),
        // 五个 npm 包连同传递依赖需要下载，默认 600 秒不够宽裕。
        timeoutSeconds = 1800L,
        specs = mapOf(
            LinuxDistribution.ALPINE to LinuxPackageSpec(setupScript = webUiSelfCheckScript),
            LinuxDistribution.DEBIAN to LinuxPackageSpec(setupScript = webUiSelfCheckScript),
        ),
    )

    val ALL = listOf(
        TOOLCHAIN, PYTHON, NODE, SSH, KIMI, WINDOWS_CROSS, LINUX_X86_CROSS,
        UI_PREVIEW, UI_GTK, UI_QT, WEB_UI,
    )
}

internal fun linuxPackageProfileReady(rootfs: File, profile: LinuxPackageProfile): Boolean {
    val marker = File(rootfs, profile.markerName)
    if (!marker.isFile) return false
    return marker.useLines { lines ->
        lines.any { line -> line.trim() == "profile=${profile.revision}" }
    }
}

/**
 * 仅安装尚未就绪的系统包；若确需联网安装，先原子刷新环境内的 eta-apk / eta-apt 脚本，
 * 让既有 rootfs 也能直接获得最新的镜像与超时修复，避免重复拉取或无超时挂死。
 */
internal fun linuxEnsurePackagesCommand(
    distribution: LinuxDistribution,
    packages: List<String>,
    requiredExecutables: List<String> = emptyList(),
): String {
    require(packages.isNotEmpty())
    val quotedPackages = packages.joinToString(" ", transform = ::shellQuote)
    val checkInstalled = when (distribution) {
        LinuxDistribution.ALPINE -> "apk info -e \"\$eta_pkg\" >/dev/null 2>&1"
        LinuxDistribution.DEBIAN ->
            "dpkg-query -W -f='\${Status}' \"\$eta_pkg\" 2>/dev/null | grep -qx 'install ok installed'"
    }
    val helperPath = when (distribution) {
        LinuxDistribution.ALPINE -> "/usr/local/bin/eta-apk"
        LinuxDistribution.DEBIAN -> "/usr/local/bin/eta-apt"
    }
    val helperContent = when (distribution) {
        LinuxDistribution.ALPINE -> AlpineEnvironmentInstaller.apkMirrorScript()
        LinuxDistribution.DEBIAN -> DebianEnvironmentInstaller.aptMirrorScript()
    }
    return buildString {
        appendLine("set -e")
        appendLine("eta_missing=\"\"")
        appendLine("for eta_pkg in $quotedPackages; do")
        appendLine("  if ! $checkInstalled; then")
        appendLine("    eta_missing=\"\$eta_missing \$eta_pkg\"")
        appendLine("  fi")
        appendLine("done")
        if (requiredExecutables.isNotEmpty()) {
            val quotedExecs = requiredExecutables.joinToString(" ", transform = ::shellQuote)
            appendLine("if [ -z \"\$eta_missing\" ]; then")
            appendLine("  for eta_bin in $quotedExecs; do")
            appendLine("    if [ ! -x \"\$eta_bin\" ]; then")
            appendLine("      eta_missing=${shellQuote(packages.joinToString(" "))}")
            appendLine("      break")
            appendLine("    fi")
            appendLine("  done")
            appendLine("fi")
        }
        appendLine("if [ -z \"\$eta_missing\" ]; then exit 0; fi")
        appendLine("mkdir -p /usr/local/bin")
        if (distribution == LinuxDistribution.DEBIAN) {
            appendLine("mkdir -p /etc/apt/apt.conf.d")
            appendLine("cat > /etc/apt/apt.conf.d/99eta-network <<'ETA_APT_NET_EOF'")
            appendLine(DebianEnvironmentInstaller.APT_NETWORK_CONFIG)
            appendLine("ETA_APT_NET_EOF")
        }
        appendLine("cat > $helperPath.eta.tmp <<'ETA_PKG_HELPER_EOF'")
        appendLine(helperContent.trimEnd())
        appendLine("ETA_PKG_HELPER_EOF")
        appendLine("chmod 0755 $helperPath.eta.tmp")
        appendLine("mv $helperPath.eta.tmp $helperPath")
        append("exec $helperPath install \$eta_missing")
    }
}

/** 为当前选中的发行版按需安装单个可选工具集；成功后只写对应完成标记。 */
internal class LinuxPackageProfileInstaller(
    private val context: Context,
    private val distribution: LinuxDistribution,
    private val profile: LinuxPackageProfile,
) {
    private val rootfs = LinuxEnvironmentPaths.rootfsDir(context, distribution)
    private val managedToolInstaller = PinnedLinuxToolInstaller(context)

    fun isReady(): Boolean = linuxPackageProfileReady(rootfs, profile)

    suspend fun install(
        onProgress: suspend (PackageProfileInstallProgress) -> Unit = {},
    ): PackageProfileInstallResult {
        installMutex.lock()
        return try {
            installLocked(onProgress)
        } finally {
            installMutex.unlock()
        }
    }

    private suspend fun installLocked(
        onProgress: suspend (PackageProfileInstallProgress) -> Unit,
    ): PackageProfileInstallResult = withContext(Dispatchers.IO) {
        if (isReady()) return@withContext PackageProfileInstallResult.AlreadyReady
        onProgress(PackageProfileInstallProgress(PackageProfileInstallStage.CHECKING))
        if (!profile.supports(distribution)) {
            val failure = failureDetail(step = "precheck", reason = "unsupported_distribution:${distribution.wireName}")
            logFailure(failure)
            return@withContext PackageProfileInstallResult.UnsupportedDistribution
        }
        if (!LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath) ||
            !File(rootfs, AlpineEnvironmentPaths.COMMON_TOOLS_MARKER).isFile
        ) {
            val failure = failureDetail(step = "precheck", reason = "environment_not_ready")
            logFailure(failure)
            return@withContext PackageProfileInstallResult.EnvironmentNotReady
        }
        for (dependency in profile.dependsOn) {
            if (!linuxPackageProfileReady(rootfs, dependency)) {
                val failure = failureDetail(step = "precheck", reason = "dependency_missing:${dependency.id}")
                logFailure(failure)
                return@withContext PackageProfileInstallResult.DependencyMissing(dependency.id)
            }
        }

        val spec = profile.spec(distribution)
        spec.managedTool?.let { tool ->
            val installed = managedToolInstaller.install(
                tool = tool,
                distribution = distribution,
                rootfs = rootfs,
            ) { downloadedBytes, totalBytes ->
                onProgress(
                    PackageProfileInstallProgress(
                        stage = PackageProfileInstallStage.DOWNLOADING,
                        downloadedBytes = downloadedBytes,
                        totalBytes = totalBytes,
                    ),
                )
            }
            if (!installed) {
                val failure = failureDetail(
                    step = "managed_tool",
                    reason = "download_or_verify_failed:${tool.name.lowercase()}",
                )
                logFailure(failure)
                return@withContext PackageProfileInstallResult.Failed(
                    PackageProfileInstallStage.DOWNLOADING,
                    failure,
                )
            }
        }

        onProgress(PackageProfileInstallProgress(PackageProfileInstallStage.INSTALLING))
        if (spec.packages.isNotEmpty()) {
            val installResult = InstallerShellRunner.run(
                command = linuxEnsurePackagesCommand(distribution, spec.packages),
                timeoutSeconds = INSTALL_TIMEOUT_SECONDS,
                environment = distribution.terminalEnvironment,
                linuxRootfsPath = rootfs.absolutePath,
            )
            if (installResult.exitCode != 0) {
                val launchFailure = LinuxLaunchDiagnostics.extractFailureTag(installResult.exitCode, installResult.output)
                AndroidAgentLogger.info(
                    "Package profile action=install_packages distribution=${distribution.wireName} profile=${profile.id} " +
                        "outcome=failed exitCode=${installResult.exitCode} outputChars=${installResult.output.length}" +
                        (launchFailure?.let { " failure=$it" }.orEmpty()),
                )
                return@withContext PackageProfileInstallResult.Failed(
                    PackageProfileInstallStage.INSTALLING,
                )
            }
        }
        onProgress(PackageProfileInstallProgress(PackageProfileInstallStage.INSTALLING))

        val activateCommand = buildString {
            append("set -e\n")
            spec.setupScript?.let { script -> append(script).append('\n') }
            if (profile == LinuxPackageProfiles.KIMI) append("kimi --version >/dev/null\nkimi web --help >/dev/null\n")
            append("cat > /").append(profile.markerName).append(" <<'ETA_PROFILE_EOF'\n")
            append("profile=").append(profile.revision).append('\n')
            append("ETA_PROFILE_EOF\n")
            append("chmod 0644 /").append(profile.markerName).append(" || exit 71")
        }
        val activateStartedAt = System.nanoTime()
        val result = InstallerShellRunner.run(
            command = activateCommand,
            timeoutSeconds = profile.timeoutSeconds,
            environment = distribution.terminalEnvironment,
            linuxRootfsPath = rootfs.absolutePath,
        )
        val launchFailure = LinuxLaunchDiagnostics.extractFailureTag(result.exitCode, result.output)
        AndroidAgentLogger.info(
            "Package profile action=activate distribution=${distribution.wireName} profile=${profile.id} " +
                "outcome=${if (result.exitCode == 0) "succeeded" else "failed"} " +
                "exitCode=${result.exitCode} outputChars=${result.output.length}" +
                (launchFailure?.let { " failure=$it" }.orEmpty()),
        )

        onProgress(PackageProfileInstallProgress(PackageProfileInstallStage.COMPLETE))
        PackageProfileInstallResult.Installed
    }

    /**
     * 用当前版本的助手脚本覆盖 guest 里那份。老 rootfs 的脚本只有 install 子命令，
     * 不刷新就只能走单段；刷新后用 `sh -n` 验一遍，失败即回退单段（见 [packageInstallSegments]）。
     */
    private suspend fun refreshPackageHelper(helperPath: String): Boolean {
        val script = when (distribution) {
            LinuxDistribution.ALPINE -> AlpineEnvironmentInstaller.apkMirrorScript()
            LinuxDistribution.DEBIAN -> DebianEnvironmentInstaller.aptMirrorScript()
        }
        val command = buildString {
            append("mkdir -p /usr/local/bin || exit 68\n")
            append("printf '%s' ").append(shellQuote(script)).append(" > ").append(helperPath).append(" || exit 68\n")
            append("chmod 0755 ").append(helperPath).append(" || exit 68\n")
            append("sh -n ").append(helperPath).append(" || exit 68\n")
        }
        val startedAt = System.nanoTime()
        val result = InstallerShellRunner.run(
            command = command,
            timeoutSeconds = PACKAGE_HELPER_REFRESH_TIMEOUT_SECONDS,
            environment = distribution.terminalEnvironment,
            linuxRootfsPath = rootfs.absolutePath,
        )
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
        AndroidAgentLogger.info(
            "Package profile action=helper_refresh distribution=${distribution.wireName} profile=${profile.id} " +
                "outcome=${if (result.exitCode == 0) "succeeded" else "failed"} exitCode=${result.exitCode} " +
                "fallback=${if (result.exitCode == 0) "none" else "single_segment"} elapsedMs=$elapsedMs",
        )
        return result.exitCode == 0
    }

    private fun failureDetail(
        step: String,
        exitCode: Int? = null,
        reason: String? = null,
        windowSeconds: Long = 0L,
        elapsedMs: Long = 0L,
        outputChars: Int = 0,
    ): PackageProfileFailureDetail = PackageProfileFailureDetail(
        step = step,
        cause = packageProfileFailureCause(step, profile.id, exitCode, reason),
        exitCode = exitCode,
        reason = reason,
        windowSeconds = windowSeconds,
        elapsedMs = elapsedMs,
        outputChars = outputChars,
    )

    private fun logFailure(failure: PackageProfileFailureDetail) {
        AndroidAgentLogger.info(failure.line(distribution.wireName, profile.id))
    }

    companion object {
        private val installMutex = Mutex()
    }
}
