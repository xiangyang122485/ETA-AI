package io.github.mangi.eta.agent.terminal

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import io.github.mangi.eta.agent.terminal.linux.AlpineEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.SharedFolderMount

class TerminalExecutionContextTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun androidDefaultFollowsThePrivilegedChannelAndNamesEachWorkspace() {
        val context = TerminalExecutionContext(TerminalEnvironment.DEBIAN, null, "/eta/workspace")
        // JVM 单测里 adb 不可能开着：默认退回 App 自己的身份，工作区就是本次运行带进来的那一个。
        assertEquals(ExecutionIdentity.USER, context.identityFor(TerminalEnvironment.ANDROID))
        assertEquals("/eta/workspace", context.androidWorkspacePath)
        val description = context.description()
        assertTrue(description.contains("identity=user"))
        assertTrue(description.contains(JSONObject.quote("/eta/workspace")))
        assertTrue(description.contains("adb is the highest execution identity available"))
        // 换身份等于换机器：两个目录都要写出来，否则模型会以为切到 adb 还能看见应用私有工作区。
        assertTrue(description.contains("the workspace follows the identity"))
        assertTrue(description.contains(JSONObject.quote(TerminalRuntime.workspace(ExecutionIdentity.ADB))))
    }

    @Test fun ordinaryAndroidAndProotShareThePrivateWorkspace() {
        val workspace = File(temporary.root, "terminal-user/workspace").path
        val context = TerminalExecutionContext(
            linuxEnvironment = TerminalEnvironment.DEBIAN,
            // 真机路径一律是 '/'；测试里用 invariantSeparatorsPath，免得 Windows 的 '\' 让 backend 判定失真。
            linuxRootfsPath = File(temporary.root, "terminal-user/proot/debian/rootfs").invariantSeparatorsPath,
            userWorkspacePath = workspace,
        )

        assertEquals(workspace, context.androidWorkspacePath)
        assertEquals(LinuxExecutionBackend.PROOT, context.linuxBackend)
        assertEquals(ExecutionIdentity.USER, context.linuxIdentity)
        assertEquals("/workspace", context.linuxWorkspacePath)
        assertEquals(workspace, context.linuxHostWorkspacePath)
        assertFalse(context.linuxReady)
    }

    @Test fun chrootKeepsTheRootWorkspaceSeparateFromDefaultAndroid() {
        val workspace = File(temporary.root, "terminal-user/workspace").path
        val context = TerminalExecutionContext(
            linuxEnvironment = TerminalEnvironment.ALPINE,
            linuxRootfsPath = File(temporary.root, "terminal/alpine/rootfs").invariantSeparatorsPath,
            userWorkspacePath = workspace,
        )

        assertEquals(workspace, context.androidWorkspacePath)
        assertEquals(LinuxExecutionBackend.CHROOT, context.linuxBackend)
        assertEquals(ExecutionIdentity.ROOT, context.linuxIdentity)
        assertEquals("/data/local/tmp/eta", context.linuxHostWorkspacePath)
    }

    @Test fun legacyProotKeepsTheExistingPrivateWorkspace() {
        val workspace = File(temporary.root, "terminal/workspace").path
        val context = TerminalExecutionContext(
            linuxEnvironment = TerminalEnvironment.DEBIAN,
            linuxRootfsPath = File(temporary.root, "terminal/proot/debian/rootfs").invariantSeparatorsPath,
            userWorkspacePath = workspace,
        )

        assertEquals(workspace, context.androidWorkspacePath)
        assertEquals(ExecutionIdentity.USER, context.linuxIdentity)
        assertEquals(workspace, context.linuxHostWorkspacePath)
    }

    @Test fun descriptionReportsSelectedEnvironmentAndEscapesPaths() {
        val rootfs = File(temporary.root, "terminal-user/proot/debian/rootfs").apply { mkdirs() }
        File(rootfs, LinuxEnvironmentPaths.READY_MARKER).writeText("ready")
        val workspace = File(temporary.root, "work\n\"space").path
        val context = TerminalExecutionContext(TerminalEnvironment.DEBIAN, rootfs.invariantSeparatorsPath, workspace)

        val description = context.description()
        assertTrue(context.linuxReady)
        assertFalse(context.linuxCommonToolsReady)
        assertTrue(context.linuxInstalledProfiles.isEmpty())
        assertTrue(description.contains("debian, backend=proot, identity=user, ready=true, common_tools=false, profiles=none"))
        assertTrue(description.contains(JSONObject.quote(workspace)))
        assertFalse(description.contains(workspace))
        assertFalse(description.contains(rootfs.path))

        File(rootfs, AlpineEnvironmentPaths.COMMON_TOOLS_MARKER).writeText("toolset=${AlpineEnvironmentPaths.TOOLSET_REVISION}\n")
        File(rootfs, AlpineEnvironmentPaths.PYTHON_TOOLS_MARKER).writeText("profile=${AlpineEnvironmentPaths.PYTHON_TOOLS_REVISION}\n")
        File(rootfs, AlpineEnvironmentPaths.APK_ANALYSIS_MARKER).writeText("profile=${AlpineEnvironmentPaths.APK_ANALYSIS_REVISION}\n")
        File(rootfs, AlpineEnvironmentPaths.ANDROID_BUILD_MARKER).writeText("profile=${AlpineEnvironmentPaths.ANDROID_BUILD_REVISION}\n")
        assertTrue(context.linuxCommonToolsReady)
        assertEquals(listOf("python", "apk_analysis", "android_build"), context.linuxInstalledProfiles)
        assertTrue(
            context.description(rootAvailable = false)
                .contains("ready=true, common_tools=true, profiles=python/apk_analysis/android_build"),
        )

        val alpineContext = TerminalExecutionContext(TerminalEnvironment.ALPINE, rootfs.path, workspace)
        assertEquals(listOf("python", "apk_analysis"), alpineContext.linuxInstalledProfiles)
    }

    @Test fun descriptionIncludesConfiguredSharedFolderMappings() {
        val context = TerminalExecutionContext(
            linuxEnvironment = TerminalEnvironment.DEBIAN,
            linuxRootfsPath = File(temporary.root, "terminal-user/proot/debian/rootfs").invariantSeparatorsPath,
            userWorkspacePath = "/eta/workspace",
            sharedMounts = listOf(
                SharedFolderMount(name = "Download", sourcePath = "/sdcard/Download"),
                SharedFolderMount(name = "repos", sourcePath = "/sdcard/Projects"),
            ),
        )
        val description = context.description()
        assertTrue(description.contains("\"/workspace/mounts/Download\" <-> \"/sdcard/Download\""))
        assertTrue(description.contains("\"/workspace/mounts/repos\" <-> \"/sdcard/Projects\""))
        assertTrue(description.contains("the same physical folder"))
    }
}
