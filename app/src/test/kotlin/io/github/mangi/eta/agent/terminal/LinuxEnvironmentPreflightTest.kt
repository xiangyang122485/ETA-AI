package io.github.mangi.eta.agent.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.terminal.linux.LinuxPackageProfiles

/**
 * 发行版预检要回答两件事：一是用户请求的组件在当前发行版能不能装，二是在任何下载发生前就给出答案。
 * Alpine 上 UI_GTK 的完整计划里 UI_PREVIEW 和 UI_GTK 都没有规格；若按计划顺序走到依赖，
 * 会先真装构建工具链再报 ui_preview，用户请求的 ui_gtk 反而没出现在失败信息里。
 */
class LinuxEnvironmentPreflightTest {
    @Test
    fun alpineReportsRequestedDesktopProfileNotItsPreviewDependency() {
        listOf(LinuxPackageProfiles.UI_GTK, LinuxPackageProfiles.UI_QT).forEach { profile ->
            val target = LinuxEnvironmentTarget.entries.single { it.profile === profile }
            val unsupported = requireNotNull(unsupportedProfileFor(target, LinuxDistribution.ALPINE)) {
                "${target.wireName} 应在 Alpine 被拒绝"
            }
            assertEquals("失败信息应点名用户请求的组件", profile.id, unsupported.id)
        }
    }

    @Test
    fun alpineNamesEachDebianOnlyTargetAfterItself() {
        val debianOnly = LinuxEnvironmentTarget.entries.filter { target ->
            target.publiclyInstallable && target.profile?.supports(LinuxDistribution.ALPINE) == false
        }
        assertTrue(
            "仅 Debian 的公开目标应覆盖预览、桌面两档与两档交叉编译，实际 ${debianOnly.map { it.wireName }}",
            debianOnly.size >= 5,
        )
        debianOnly.forEach { target ->
            assertEquals(
                "${target.wireName} 的失败信息点名了别的组件",
                target.profile?.id,
                unsupportedProfileFor(target, LinuxDistribution.ALPINE)?.id,
            )
        }
    }

    @Test
    fun alpineAcceptsProfilesThatHaveAlpineSpecs() {
        listOf(
            LinuxEnvironmentTarget.BASE,
            LinuxEnvironmentTarget.COMMON_TOOLS,
            LinuxEnvironmentTarget.TOOLCHAIN,
            LinuxEnvironmentTarget.PYTHON,
            LinuxEnvironmentTarget.NODE,
            LinuxEnvironmentTarget.SSH,
            LinuxEnvironmentTarget.KIMI,
            LinuxEnvironmentTarget.WEB_UI,
        ).forEach { target ->
            assertNull("${target.wireName} 在 Alpine 有规格，不应被预检拦下", unsupportedProfileFor(target, LinuxDistribution.ALPINE))
        }
    }

    @Test
    fun debianAcceptsEveryPublicTarget() {
        LinuxEnvironmentTarget.entries.filter { it.publiclyInstallable }.forEach { target ->
            assertNull("${target.wireName} 在 Debian 不应被预检拦下", unsupportedProfileFor(target, LinuxDistribution.DEBIAN))
        }
    }

    @Test
    fun reasonNamesComponentAndBothDistributions() {
        val reason = unsupportedDistributionReason(LinuxPackageProfiles.UI_GTK, LinuxDistribution.ALPINE)
        assertTrue(reason, reason.contains("组件 ui_gtk"))
        assertTrue(reason, reason.contains("debian"))
        assertTrue(reason, reason.contains("alpine"))
        assertFalse("支持的发行版列表不能留空", reason.contains("仅支持  环境"))
    }
}
