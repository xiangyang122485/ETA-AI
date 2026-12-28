package io.github.mangi.eta.plugin.builtin

import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginContext
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime

/**
 * 原生能力的插件化标记服务。
 *
 * 每个内置插件在启用时向内核提供自己的标记服务；调用方通过
 * [NativeFeatures.isEnabled] 查询。插件关闭后服务消失，对应原生能力立即停用。
 * 插件宿主不存在（未安装内核）或安全模式时按“保持原生可用”处理，避免插件系统自身故障导致主流程不可用。
 */
internal class NativeSkillsFeature
internal class NativeMemoryFeature
internal class NativeKnowledgeFeature
internal class NativeWebFeature
internal class NativeSubagentFeature
internal class NativeSchedulerFeature
internal class NativeMcpFeature
internal class NativeMultimodalFeature
internal class NativeSystemPromptFeature

internal object NativeFeatures {
    @Suppress("UNCHECKED_CAST")
    fun isEnabled(type: Class<*>): Boolean {
        val host = runCatching { EtaKernel.pluginHost() }.getOrNull() ?: return true
        if (host.safeModeActive) return true
        return runCatching { host.serviceBinding(type as Class<Any>) != null }.getOrDefault(true)
    }
}

private class NativeFeaturePlugin<T : Any>(
    private val type: Class<T>,
    private val instance: T,
) : EtaPlugin {
    override fun enable(context: PluginContext) {
        context.provide(type, instance)
    }
}

internal object CoreSkillsPlugin {
    val manifest = PluginManifest(
        id = "core.skills",
        name = "技能目录",
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        capabilities = setOf(PluginCapability.SERVICES),
    )
    fun plugin(): EtaPlugin = NativeFeaturePlugin(NativeSkillsFeature::class.java, NativeSkillsFeature())
}

internal object CoreMemoryPlugin {
    val manifest = PluginManifest(
        id = "core.memory",
        name = "长期记忆",
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        capabilities = setOf(PluginCapability.SERVICES),
    )
    fun plugin(): EtaPlugin = NativeFeaturePlugin(NativeMemoryFeature::class.java, NativeMemoryFeature())
}

internal object CoreKnowledgePlugin {
    val manifest = PluginManifest(
        id = "core.knowledge",
        name = "知识库",
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        capabilities = setOf(PluginCapability.SERVICES),
    )
    fun plugin(): EtaPlugin = NativeFeaturePlugin(NativeKnowledgeFeature::class.java, NativeKnowledgeFeature())
}

internal object CoreWebPlugin {
    val manifest = PluginManifest(
        id = "core.web",
        name = "联网搜索与网页读取",
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        capabilities = setOf(PluginCapability.SERVICES),
    )
    fun plugin(): EtaPlugin = NativeFeaturePlugin(NativeWebFeature::class.java, NativeWebFeature())
}

internal object CoreSubagentPlugin {
    val manifest = PluginManifest(
        id = "core.subagent",
        name = "子代理",
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        capabilities = setOf(PluginCapability.SERVICES),
    )
    fun plugin(): EtaPlugin = NativeFeaturePlugin(NativeSubagentFeature::class.java, NativeSubagentFeature())
}

internal object CoreSchedulerPlugin {
    val manifest = PluginManifest(
        id = "core.scheduler",
        name = "定时任务",
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        capabilities = setOf(PluginCapability.SERVICES),
    )
    fun plugin(): EtaPlugin = NativeFeaturePlugin(NativeSchedulerFeature::class.java, NativeSchedulerFeature())
}

internal object CoreMcpPlugin {
    val manifest = PluginManifest(
        id = "core.mcp",
        name = "MCP 工具运行时",
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        capabilities = setOf(PluginCapability.SERVICES),
    )
    fun plugin(): EtaPlugin = NativeFeaturePlugin(NativeMcpFeature::class.java, NativeMcpFeature())
}

internal object CoreSystemPromptPlugin {
    val manifest = PluginManifest(
        id = "core.system_prompt",
        name = "系统提示词",
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        capabilities = setOf(PluginCapability.SERVICES),
    )
    fun plugin(): EtaPlugin = NativeFeaturePlugin(NativeSystemPromptFeature::class.java, NativeSystemPromptFeature())
}

