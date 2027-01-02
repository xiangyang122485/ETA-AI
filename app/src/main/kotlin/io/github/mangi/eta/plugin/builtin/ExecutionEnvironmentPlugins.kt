package io.github.mangi.eta.plugin.builtin

import android.content.Context
import io.github.mangi.eta.agent.mcp.McpNativeProcessStarter
import io.github.mangi.eta.agent.mcp.McpGuestProcessStarter
import io.github.mangi.eta.agent.mcp.McpProcessStarter
import io.github.mangi.eta.agent.terminal.ExecutionIdentity
import io.github.mangi.eta.agent.terminal.ShellProcessSupervisor
import io.github.mangi.eta.agent.terminal.linux.SharedFolderMount
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.ExecutionEnvironmentContribution
import io.github.mangi.eta.plugin.ExecutionEnvironmentIds
import io.github.mangi.eta.plugin.ExecutionManagedProcess
import io.github.mangi.eta.plugin.ExecutionProcessStarter
import io.github.mangi.eta.plugin.ExecutionProcessStartException
import io.github.mangi.eta.plugin.ExecutionShellRequest
import io.github.mangi.eta.plugin.TerminalProfileContribution
import io.github.mangi.eta.plugin.TerminalProfileKind
import io.github.mangi.eta.plugin.TerminalWorkingDirectoryPolicy
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginContext
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime

internal class CoreAndroidExecutionEnvironment(private val context: Context) : EtaPlugin {
    override fun enable(context: PluginContext) {
        context.contribute(ExtensionPoints.EXECUTION_ENVIRONMENTS, androidEnvironment(this.context))
    }

    companion object {
        const val ID = "core.execution.android"
        val manifest = PluginManifest(
            id = ID,
            name = "Android 原生执行环境",
            version = "1.0.0",
            runtime = PluginRuntime.BUILTIN,
            defaultEnabled = true,
            essential = true,
            capabilities = setOf(
                PluginCapability.EXECUTION_ENVIRONMENT,
                PluginCapability.TERMINAL,
                PluginCapability.MCP,
                PluginCapability.NETWORK,
            ),
        )
    }
}

internal class CoreLinuxExecutionEnvironment(private val context: Context) : EtaPlugin {
    override fun enable(context: PluginContext) {
        context.contribute(ExtensionPoints.EXECUTION_ENVIRONMENTS, linuxEnvironment(this.context))
    }

    companion object {
        const val ID = "core.execution.linux"
        val manifest = PluginManifest(
            id = ID,
            name = "Linux 用户态执行环境",
            version = "1.0.0",
            runtime = PluginRuntime.BUILTIN,
            defaultEnabled = true,
            essential = true,
            capabilities = setOf(
                PluginCapability.EXECUTION_ENVIRONMENT,
                PluginCapability.TERMINAL,
                PluginCapability.MCP,
                PluginCapability.NETWORK,
            ),
        )
    }
}

internal fun androidEnvironment(context: Context) = ExecutionEnvironmentContribution(
    id = ExecutionEnvironmentIds.ANDROID,
    label = "Android 原生",
    aliases = setOf(ExecutionEnvironmentIds.NATIVE),
    terminalProfiles = listOf(
        TerminalProfileContribution(
            id = "android",
            label = "Android",
            executionEnvironmentId = ExecutionEnvironmentIds.ANDROID,
            kind = TerminalProfileKind.ANDROID_NATIVE,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.ANDROID_IDENTITY_WORKSPACE,
        ),
    ),
    shellPayload = { request ->
        ShellProcessSupervisor().buildAndroidPayload(
            identity = ExecutionIdentity.require(request.identity).wireName,
            command = request.command,
            interactivePty = request.interactivePty,
        )
    },
    mcpProcessStarter = { mcpStarter(McpNativeProcessStarter(context)) },
    mcpDefaultForCommands = true,
)

internal fun linuxEnvironment(context: Context) = ExecutionEnvironmentContribution(
    id = ExecutionEnvironmentIds.LINUX,
    label = "Linux 用户态",
    aliases = setOf(ExecutionEnvironmentIds.ALPINE, ExecutionEnvironmentIds.DEBIAN),
    terminalProfiles = listOf(
        TerminalProfileContribution(
            id = ExecutionEnvironmentIds.ALPINE,
            label = "Alpine",
            executionEnvironmentId = ExecutionEnvironmentIds.LINUX,
            kind = TerminalProfileKind.LINUX_ROOTFS,
            rootfsKey = ExecutionEnvironmentIds.ALPINE,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE,
        ),
        TerminalProfileContribution(
            id = ExecutionEnvironmentIds.DEBIAN,
            label = "Debian",
            executionEnvironmentId = ExecutionEnvironmentIds.LINUX,
            kind = TerminalProfileKind.LINUX_ROOTFS,
            rootfsKey = ExecutionEnvironmentIds.DEBIAN,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE,
        ),
    ),
    shellPayload = { request ->
        ShellProcessSupervisor().buildLinuxPayload(
            rootfsPath = requireNotNull(request.rootfsPath) { "Linux 工具环境 rootfs 未配置" },
            command = request.command,
            sharedMounts = request.sharedMounts.map { SharedFolderMount(it.name, it.sourcePath) },
            termType = request.termType,
        )
    },
    mcpProcessStarter = { mcpStarter(McpGuestProcessStarter(context)) },
    mcpPreferredExecutables = setOf(
        "npx", "npm", "node", "nodejs", "bun", "bunx", "deno",
        "uv", "uvx", "python", "python3", "pip", "pip3",
        "go", "cargo", "rustc", "java", "gradle", "ruby", "gem", "perl", "php",
    ),
)

private fun mcpStarter(starter: McpProcessStarter) = ExecutionProcessStarter { argv, environment ->
    val child = try {
        starter.start(argv, environment)
    } catch (failure: Exception) {
        throw ExecutionProcessStartException(failure.message ?: "MCP process start failed", failure)
    }
    object : ExecutionManagedProcess {
        override val stdin get() = child.toChild
        override val stdout get() = child.fromChild
        override fun stderrTail(): String = child.stderrTail()
        override fun isAlive(): Boolean = child.isAlive()
        override fun waitForExit(timeoutMs: Long): Int? = child.waitForExit(timeoutMs)
        override fun close() = child.destroy()
    }
}
