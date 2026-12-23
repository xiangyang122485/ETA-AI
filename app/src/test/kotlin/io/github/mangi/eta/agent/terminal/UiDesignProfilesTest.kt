package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.testing.assumePosixShell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.terminal.linux.LinuxPackageProfiles
import io.github.mangi.eta.agent.terminal.linux.DEFAULT_PACKAGE_PROFILE_TIMEOUT_SECONDS
import io.github.mangi.eta.agent.terminal.linux.AlpineEnvironmentPaths

/**
 * UI 设计四档的硬约束：
 * 一是发行版限制——桌面渲染与组件库只有 Debian 侧的包，Alpine 必须拒绝；网页组件库两侧都支持。
 * 二是就绪判据——桌面档以「真启动 Xvfb、真渲染窗口、真截图并核对尺寸与像素分布」为准，
 * 网页档以「真装 npm 包并核对分发文件与版本」为准；只装包写标记不算就绪。
 * 三是依赖——GTK/Qt 依赖构建工具链与渲染预览，网页组件库依赖 Node，安装器会先装前置。
 */
class UiDesignProfilesTest {
    private val preview = LinuxPackageProfiles.UI_PREVIEW
    private val gtk = LinuxPackageProfiles.UI_GTK
    private val qt = LinuxPackageProfiles.UI_QT
    private val webUi = LinuxPackageProfiles.WEB_UI

    @Test
    fun desktopProfilesAreDebianOnlyAndWebUiSupportsBoth() {
        listOf(preview, gtk, qt).forEach { profile ->
            assertTrue("${profile.id} 应在 Debian 支持", profile.supports(LinuxDistribution.DEBIAN))
            assertFalse("${profile.id} 不应在 Alpine 支持", profile.supports(LinuxDistribution.ALPINE))
            assertEquals(setOf(LinuxDistribution.DEBIAN), profile.specs.keys)
        }
        assertTrue(webUi.supports(LinuxDistribution.DEBIAN))
        assertTrue(webUi.supports(LinuxDistribution.ALPINE))
        assertEquals(
            setOf(LinuxDistribution.DEBIAN, LinuxDistribution.ALPINE),
            webUi.supportedDistributions,
        )
    }

    @Test
    fun previewSelfCheckRendersWindowAndVerifiesScreenshot() {
        val spec = preview.spec(LinuxDistribution.DEBIAN)
        val script = requireNotNull(spec.setupScript)
        assertTrue("缺少中文字体可用性检查", script.contains("fc-list :lang=zh"))
        assertTrue("缺少 Xvfb 启动", script.contains("xvfb-run -a"))
        assertTrue("缺少离屏显示参数", script.contains("-nolisten tcp"))
        assertTrue("缺少窗口程序 xmessage", script.contains("xmessage -geometry"))
        assertTrue("缺少截图调用 scrot", script.contains("scrot "))
        assertTrue("截图未核对 800x600", script.contains("identify -format '%wx%h'") && script.contains("= 800x600"))
        assertTrue("截图未核对像素分布（全黑截图会被当成就绪）", script.contains("standard_deviation") && script.contains("> 0.01"))
        assertTrue(
            "缺少 X11 socket 目录预处理（PRoot 下 Xvfb 需要它）",
            script.contains("/tmp/.X11-unix") && script.contains("chmod 1777"),
        )
        assertTrue(
            spec.packages.containsAll(
                listOf("xvfb", "xauth", "x11-utils", "scrot", "imagemagick", "fontconfig", "fonts-noto-cjk"),
            ),
        )
    }

    @Test
    fun gtkSelfCheckCompilesWindowAndVerifiesScreenshot() {
        val script = requireNotNull(gtk.spec(LinuxDistribution.DEBIAN).setupScript)
        assertTrue("缺少 GTK 头文件包含", script.contains("#include <gtk/gtk.h>"))
        assertTrue("缺少 gtk_init 调用", script.contains("gtk_init"))
        assertTrue("缺少 gtk+-3.0 的 pkg-config 链接", script.contains("pkg-config --cflags --libs gtk+-3.0"))
        assertTrue("缺少 gcc 编译调用", script.contains("gcc -O0 -o"))
        assertTrue("缺少窗口渲染截图", script.contains("scrot "))
        assertTrue("截图未核对尺寸", script.contains("= 800x600"))
        assertTrue("截图未核对像素分布", script.contains("standard_deviation") && script.contains("> 0.02"))
        assertTrue(
            "GTK 档未声明依赖构建工具链与渲染预览",
            gtk.dependsOn.containsAll(listOf(LinuxPackageProfiles.TOOLCHAIN, preview)),
        )
        assertTrue(
            gtk.spec(LinuxDistribution.DEBIAN).packages.containsAll(listOf("libgtk-3-dev", "adwaita-icon-theme")),
        )
    }

    @Test
    fun qtSelfCheckCompilesWindowAndVerifiesScreenshot() {
        val script = requireNotNull(qt.spec(LinuxDistribution.DEBIAN).setupScript)
        assertTrue("缺少 QApplication 头文件", script.contains("#include <QApplication>"))
        assertTrue("缺少 QLabel 窗口内容", script.contains("#include <QLabel>"))
        assertTrue("缺少 Qt6Widgets 的 pkg-config 链接", script.contains("pkg-config --cflags --libs Qt6Widgets"))
        assertTrue("缺少 g++ 编译调用", script.contains("g++ -O0 -fPIC"))
        assertTrue("缺少 xcb 平台插件选择", script.contains("QT_QPA_PLATFORM=xcb"))
        assertTrue("缺少窗口渲染截图", script.contains("scrot "))
        assertTrue("截图未核对尺寸", script.contains("= 800x600"))
        assertTrue("截图未核对像素分布", script.contains("standard_deviation") && script.contains("> 0.02"))
        assertTrue(
            "Qt 档未声明依赖构建工具链与渲染预览",
            qt.dependsOn.containsAll(listOf(LinuxPackageProfiles.TOOLCHAIN, preview)),
        )
        assertTrue(
            qt.spec(LinuxDistribution.DEBIAN).packages.containsAll(
                listOf("qt6-base-dev", "qt6-qpa-plugins", "libxcb-cursor0", "libxkbcommon-x11-0", "libgl1"),
            ),
        )
    }

    @Test
    fun webUiSelfCheckInstallsAndVerifiesDistFiles() {
        LinuxDistribution.entries.forEach { distribution ->
            val script = requireNotNull(webUi.spec(distribution).setupScript)
            assertTrue("缺少固定安装目录", script.contains("/opt/eta/web-ui"))
            assertTrue("缺少国内镜像 registry", script.contains("registry.npmmirror.com"))
            assertTrue("缺少官方 registry 兜底", script.contains("|| npm install"))
            assertTrue("缺少版本钉死参数", script.contains("--save-exact"))
            assertTrue(
                "$distribution 缺少组件包",
                script.contains("bootstrap @fortawesome/fontawesome-free animate.css tailwindcss @tailwindcss/cli"),
            )
            assertTrue("缺少 Bootstrap 分发文件核对", script.contains("bootstrap/dist/css/bootstrap.min.css"))
            assertTrue("缺少 Font Awesome 分发文件核对", script.contains("@fortawesome/fontawesome-free/css/all.min.css"))
            assertTrue("缺少 Animate.css 分发文件核对", script.contains("animate.css/animate.min.css"))
            assertTrue("缺少 Tailwind 包核对", script.contains("tailwindcss/package.json"))
            assertTrue("缺少 Tailwind 命令行核对", script.contains("node_modules/.bin/tailwindcss"))
            assertTrue("缺少版本清单输出", script.contains("LIBRARIES.txt") && script.contains("jq -r .version"))
            assertTrue("网页组件库未声明依赖 Node", webUi.dependsOn.contains(LinuxPackageProfiles.NODE))
        }
    }

    @Test
    fun uiProfilesPinMarkersRevisionsAndWideTimeouts() {
        listOf(preview, gtk, qt, webUi).forEach { profile ->
            assertTrue("${profile.id} 标记名前缀不对", profile.markerName.startsWith(".eta-"))
            assertTrue("${profile.id} 修订号必须从 1 起", profile.revision >= 1)
            assertTrue(
                "${profile.id} 的安装闭包撑不住默认 600 秒窗口",
                profile.timeoutSeconds > DEFAULT_PACKAGE_PROFILE_TIMEOUT_SECONDS,
            )
        }
        assertEquals(AlpineEnvironmentPaths.UI_PREVIEW_MARKER, preview.markerName)
        assertEquals(AlpineEnvironmentPaths.UI_GTK_MARKER, gtk.markerName)
        assertEquals(AlpineEnvironmentPaths.UI_QT_MARKER, qt.markerName)
        assertEquals(AlpineEnvironmentPaths.WEB_UI_MARKER, webUi.markerName)
        assertEquals(AlpineEnvironmentPaths.UI_PREVIEW_REVISION, preview.revision)
        assertEquals(AlpineEnvironmentPaths.UI_GTK_REVISION, gtk.revision)
        assertEquals(AlpineEnvironmentPaths.UI_QT_REVISION, qt.revision)
        assertEquals(AlpineEnvironmentPaths.WEB_UI_REVISION, webUi.revision)
    }

    @Test
    fun toolTargetsMapToTheUiProfiles() {
        assertEquals(preview, LinuxEnvironmentTarget.UI_PREVIEW.profile)
        assertEquals("ui_preview", LinuxEnvironmentTarget.UI_PREVIEW.wireName)
        assertEquals(gtk, LinuxEnvironmentTarget.UI_GTK.profile)
        assertEquals("ui_gtk", LinuxEnvironmentTarget.UI_GTK.wireName)
        assertEquals(qt, LinuxEnvironmentTarget.UI_QT.profile)
        assertEquals("ui_qt", LinuxEnvironmentTarget.UI_QT.wireName)
        assertEquals(webUi, LinuxEnvironmentTarget.WEB_UI.profile)
        assertEquals("web_ui", LinuxEnvironmentTarget.WEB_UI.wireName)
        listOf(
            LinuxEnvironmentTarget.UI_PREVIEW,
            LinuxEnvironmentTarget.UI_GTK,
            LinuxEnvironmentTarget.UI_QT,
            LinuxEnvironmentTarget.WEB_UI,
        ).forEach { target ->
            assertTrue("${target.wireName} 应可从工具安装", target.publiclyInstallable)
        }
        assertTrue(LinuxPackageProfiles.ALL.containsAll(listOf(preview, gtk, qt, webUi)))
    }

    @Test
    fun uiSelfChecksAreValidPosixShell() {
        assumePosixShell()
        listOf(preview, gtk, qt, webUi).forEach { profile ->
            profile.specs.values.forEach { spec ->
                val script = "set -e\n" + requireNotNull(spec.setupScript)
                val process = ProcessBuilder("sh", "-n").start()
                process.outputStream.use { output -> output.write(script.toByteArray()) }
                assertEquals(
                    "`sh -n` 拒绝了 ${profile.id} 自检：${process.errorStream.readBytes().decodeToString()}",
                    0,
                    process.waitFor(),
                )
            }
        }
    }
}
