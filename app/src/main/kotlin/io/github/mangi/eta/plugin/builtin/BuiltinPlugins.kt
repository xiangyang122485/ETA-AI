package io.github.mangi.eta.plugin.builtin

import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.PluginContext
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.policy.DefaultReflectionPolicy
import io.github.mangi.eta.plugin.policy.ReflectionPolicy
import io.github.mangi.eta.plugin.policy.DefaultCompactionPolicy
import io.github.mangi.eta.plugin.policy.CompactionPolicy
import io.github.mangi.eta.plugin.policy.DefaultPromptPolicy
import io.github.mangi.eta.plugin.policy.PromptPolicy
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import io.github.mangi.eta.plugin.PluginComposition
import io.github.mangi.eta.plugin.PluginCompositionEntry
import io.github.mangi.eta.plugin.PluginCompositionId
import io.github.mangi.eta.plugin.PluginCompositionLayer
import io.github.mangi.eta.plugin.PluginCompositionOperation
import io.github.mangi.eta.plugin.PluginCompositionSpec

/**
 * 把宿主原有的反思行为包成插件：行为不变，只是注册点从硬编码变成服务表。
 * 插件被停用或安全模式跳过时，内核回落到同一份默认实现。
 */
internal object CoreReflectionPlugin : EtaPlugin {
    val manifest = PluginManifest(
        id = "core.reflection",
        name = "反思注入",
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        capabilities = setOf(PluginCapability.SERVICES),
    )

    override fun enable(context: PluginContext) {
        context.provide(ReflectionPolicy::class.java, DefaultReflectionPolicy)
    }
}

/** 把上下文压缩预算包成插件；停用后回落默认预算。 */
internal object CoreCompactionPlugin : EtaPlugin {
    val manifest = PluginManifest(
        id = "core.compaction",
        name = "上下文压缩预算",
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        capabilities = setOf(PluginCapability.SERVICES),
    )

    override fun enable(context: PluginContext) {
        val config = context.config()
        context.provide(
            CompactionPolicy::class.java,
            object : CompactionPolicy {
                override val toolLedgerMaxEntries = config.optInt(
                    "toolLedgerMaxEntries",
                    DefaultCompactionPolicy.toolLedgerMaxEntries,
                )
                override val toolLedgerBudgetChars = config.optInt(
                    "toolLedgerBudgetChars",
                    DefaultCompactionPolicy.toolLedgerBudgetChars,
                )
                override val compactLedgerMaxEntries = config.optInt(
                    "compactLedgerMaxEntries",
                    DefaultCompactionPolicy.compactLedgerMaxEntries,
                )
                override val compactLedgerBudgetChars = config.optInt(
                    "compactLedgerBudgetChars",
                    DefaultCompactionPolicy.compactLedgerBudgetChars,
                )
                override val maxSummaryChars = config.optInt(
                    "maxSummaryChars",
                    DefaultCompactionPolicy.maxSummaryChars,
                )
            },
        )
    }
}

/** 让插件可以整体替换核心提示词；默认实现沿用内置规则，开发者覆盖仍优先。 */
internal object CorePromptPlugin : EtaPlugin {
    val manifest = PluginManifest(
        id = "core.prompt",
        name = "提示词策略",
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        capabilities = setOf(PluginCapability.SERVICES),
    )

    override fun enable(context: PluginContext) {
        context.provide(PromptPolicy::class.java, DefaultPromptPolicy)
    }
}

/** 一期内置插件清单；后续内置能力只在这里追加，不在内核里写死。 */
internal object BuiltinPlugins {
    internal val implementations = listOf(
        CoreReflectionPlugin.manifest,
        CoreCompactionPlugin.manifest,
        CorePromptPlugin.manifest,
        CoreAgentPresetsPlugin.manifest,
        CoreAgentControlsPlugin.manifest,
        CoreAgentTeamPlugin.manifest,
        CoreSuperAgentPlugin.manifest,
        CoreSystemPromptPlugin.manifest,
        CoreAndroidExecutionEnvironment.manifest,
        CoreLinuxExecutionEnvironment.manifest,
        CoreMultimodalProvidersPlugin.manifest,
        CoreSkillsPlugin.manifest,
        CoreMemoryPlugin.manifest,
        CoreKnowledgePlugin.manifest,
        CoreWebPlugin.manifest,
        CoreSubagentPlugin.manifest,
        CoreSchedulerPlugin.manifest,
        CoreMcpPlugin.manifest,
    ).associateBy { it.id }

    private val nativeFeaturePlugins = listOf(
        CoreSkillsPlugin.manifest,
        CoreMemoryPlugin.manifest,
        CoreKnowledgePlugin.manifest,
        CoreWebPlugin.manifest,
        CoreSubagentPlugin.manifest,
        CoreSchedulerPlugin.manifest,
        CoreMcpPlugin.manifest,
        CoreSystemPromptPlugin.manifest,
    )

    private val defaultManifests = (listOf(
        CoreReflectionPlugin.manifest,
        CoreCompactionPlugin.manifest,
        CorePromptPlugin.manifest,
        CoreAgentPresetsPlugin.manifest,
        CoreAgentControlsPlugin.manifest,
        CoreAgentTeamPlugin.manifest,
        CoreSuperAgentPlugin.manifest,
        CoreAndroidExecutionEnvironment.manifest,
        CoreLinuxExecutionEnvironment.manifest,
        CoreMultimodalProvidersPlugin.manifest,
    ) + nativeFeaturePlugins).distinctBy { it.id }

    val defaultComposition = PluginCompositionSpec(
        base = defaultManifests.map { manifest ->
            PluginCompositionEntry(PluginCompositionId(manifest.id), manifest.id, manifest)
        },
    )

    // These policies are looked up globally by service type, not by composition owner.
    private val singletonServiceImplementations = setOf(
        CoreReflectionPlugin.manifest.id,
        CoreCompactionPlugin.manifest.id,
        CorePromptPlugin.manifest.id,
    )

    /**
     * 为旧版本保存的内置组合补入新增的内置插件（例如多模态服务商插件）。
     * 已由 layer 显式 Remove 的实现不会补回；已有条目的 enabled/config 保持不变。
     */
    fun withNewDefaults(composition: PluginCompositionSpec): PluginCompositionSpec {
        val seenInstanceIds = mutableSetOf<PluginCompositionId>()
        val base = composition.base.filter { seenInstanceIds.add(it.instanceId) }
        val sanitized = if (base.size == composition.base.size) composition else composition.copy(base = base)
        val present = sanitized.base.map { it.implementationId }.toSet()
        val removedByLayer = sanitized.layers
            .flatMap { it.operations }
            .filterIsInstance<PluginCompositionOperation.Remove>()
            .map { it.target }
            .toSet()
        val missing = defaultComposition.base.filter { entry ->
            entry.implementationId !in present && entry.instanceId !in removedByLayer
        }
        if (missing.isEmpty()) return sanitized
        return sanitized.copy(base = sanitized.base + missing)
    }

    /** 内置插件目录投影：给插件页展示名称、说明、能力与启用状态。 */
    data class CatalogItem(
        val instanceId: String,
        val implementationId: String,
        val name: String,
        val version: String,
        val description: String,
        val capabilities: Set<String>,
        val enabled: Boolean,
        val essential: Boolean,
        val config: Map<String, Any?>,
    )

    private val descriptions = mapOf(
        CoreReflectionPlugin.manifest.id to "运行失败后的反思注入策略；关闭后回落到内核默认行为。",
        CoreCompactionPlugin.manifest.id to "上下文压缩的工具账本与摘要预算；关闭后使用默认预算。",
        CorePromptPlugin.manifest.id to "核心提示词策略；关闭后使用内核默认提示词。",
        CoreAgentPresetsPlugin.ID to "内置 Agent 预设（标准/创造/聊天）；预设内容由插件扩展点声明。",
        CoreAgentControlsPlugin.ID to "内置 Agent 控制项（计划模式/目标模式/省 Token 模式）；控制内容由插件扩展点声明。",
        CoreSystemPromptPlugin.manifest.id to "系统提示词装配与注入；关闭后模型请求不再带系统提示词。",
        CoreAndroidExecutionEnvironment.ID to "Android 原生终端、Shell 与 MCP 进程执行环境。",
        CoreLinuxExecutionEnvironment.ID to "Linux 用户态终端、Shell 与 MCP 进程执行环境。",
        CoreMultimodalProvidersPlugin.ID to "生图、生视频、生音频等原生多模态服务商通道。",
        CoreSkillsPlugin.manifest.id to "系统技能目录与技能工具；关闭后模型不再读取或安装技能。",
        CoreMemoryPlugin.manifest.id to "长期记忆读写与记忆上下文注入；关闭后不注入也不再提供记忆工具。",
        CoreKnowledgePlugin.manifest.id to "知识库检索、收录、删除工具；关闭后不再提供知识库工具。",
        CoreWebPlugin.manifest.id to "联网搜索与网页抓取工具；关闭后模型无法主动联网检索。",
        CoreSubagentPlugin.manifest.id to "子代理委派与子代理档案工具；关闭后模型只能单代理运行。",
        CoreSchedulerPlugin.manifest.id to "定时任务管理工具与到期执行器；关闭后不再触发计划任务。",
        CoreMcpPlugin.manifest.id to "MCP 工具注入与外部 MCP 工具运行时；关闭后主代理不加载 MCP 工具。",
    )

    fun catalog(composition: PluginCompositionSpec): List<CatalogItem> {
        val resolved = runCatching { PluginComposition.resolve(composition, implementations) }
            .getOrElse { return emptyList() }
        return resolved.entries.map { entry ->
            val manifest = entry.manifest
            CatalogItem(
                instanceId = entry.instanceId.value,
                implementationId = entry.implementationId,
                name = manifest.name,
                version = manifest.version,
                description = descriptions[entry.implementationId]
                    ?: "原生内置能力插件；关闭后该能力不再注册到内核。",
                capabilities = manifest.capabilities,
                enabled = entry.enabled,
                essential = manifest.essential,
                config = entry.config,
            )
        }
    }

    /** 追加一层 Patch 切换内置实例，不删除 base 声明；校验冲突/未知目标后返回新组合。 */
    fun withEnabled(
        composition: PluginCompositionSpec,
        instanceId: String,
        enabled: Boolean,
    ): PluginCompositionSpec {
        val resolved = PluginComposition.requireValid(composition, implementations)
        val entry = resolved.firstOrNull { it.instanceId.value == instanceId }
            ?: error("unknown builtin plugin instance: $instanceId")
        val layer = PluginCompositionLayer(
            id = "builtin-toggle-" + (composition.layers.size + 1),
            operations = listOf(PluginCompositionOperation.Patch(entry.instanceId, entry.config, enabled)),
        )
        val next = composition.copy(layers = composition.layers + layer)
        validateComposition(next)
        return next
    }

    internal fun validateComposition(composition: PluginCompositionSpec): List<PluginCompositionEntry> {
        val resolved = PluginComposition.requireValid(composition, implementations)
        val conflicts = resolved.filter { it.enabled && it.implementationId in singletonServiceImplementations }
            .groupBy { it.implementationId }.filterValues { it.size > 1 }
        require(conflicts.isEmpty()) {
            "invalid plugin composition: " + conflicts.entries.joinToString("; ") { (implementation, entries) ->
                "SINGLETON_SERVICE_CONFLICT:$implementation (enabled instances: ${entries.joinToString { it.instanceId.value }})"
            }
        }
        return resolved
    }

    fun registerAll(
        host: io.github.mangi.eta.plugin.PluginHost,
        context: android.content.Context,
        composition: PluginCompositionSpec = defaultComposition,
    ) {
        val resolved = validateComposition(composition)
        val applicationContext = context.applicationContext
        for (entry in resolved) {
            if (!entry.enabled) continue
            val plugin = when (entry.implementationId) {
                CoreReflectionPlugin.manifest.id -> CoreReflectionPlugin
                CoreCompactionPlugin.manifest.id -> CoreCompactionPlugin
                CorePromptPlugin.manifest.id -> CorePromptPlugin
                CoreAgentPresetsPlugin.ID -> CoreAgentPresetsPlugin
                CoreAgentControlsPlugin.ID -> CoreAgentControlsPlugin
                CoreAgentTeamPlugin.ID -> CoreAgentTeamPlugin
                CoreSuperAgentPlugin.ID -> CoreSuperAgentPlugin
                CoreSystemPromptPlugin.manifest.id -> CoreSystemPromptPlugin.plugin()
                CoreAndroidExecutionEnvironment.manifest.id -> CoreAndroidExecutionEnvironment(applicationContext)
                CoreLinuxExecutionEnvironment.manifest.id -> CoreLinuxExecutionEnvironment(applicationContext)
                CoreMultimodalProvidersPlugin.ID -> CoreMultimodalProvidersPlugin(applicationContext)
                CoreSkillsPlugin.manifest.id -> CoreSkillsPlugin.plugin()
                CoreMemoryPlugin.manifest.id -> CoreMemoryPlugin.plugin()
                CoreKnowledgePlugin.manifest.id -> CoreKnowledgePlugin.plugin()
                CoreWebPlugin.manifest.id -> CoreWebPlugin.plugin()
                CoreSubagentPlugin.manifest.id -> CoreSubagentPlugin.plugin()
                CoreSchedulerPlugin.manifest.id -> CoreSchedulerPlugin.plugin()
                CoreMcpPlugin.manifest.id -> CoreMcpPlugin.plugin()
                else -> error("validated builtin implementation is missing")
            }
            host.register(entry, plugin)
        }
    }

    val trustedCapabilities = mapOf(
        CoreReflectionPlugin.manifest.id to setOf(io.github.mangi.eta.plugin.PluginCapability.SERVICES),
        CoreCompactionPlugin.manifest.id to setOf(io.github.mangi.eta.plugin.PluginCapability.SERVICES),
        CorePromptPlugin.manifest.id to setOf(io.github.mangi.eta.plugin.PluginCapability.SERVICES),
        CoreAgentPresetsPlugin.ID to setOf(io.github.mangi.eta.plugin.PluginCapability.AGENT_PRESETS),
        CoreAgentControlsPlugin.ID to setOf(io.github.mangi.eta.plugin.PluginCapability.AGENT_CONTROLS),
        CoreAgentTeamPlugin.ID to setOf(
            io.github.mangi.eta.plugin.PluginCapability.AGENT_CONTROLS,
            io.github.mangi.eta.plugin.PluginCapability.AGENT_TOOLS,
        ),
        CoreSuperAgentPlugin.ID to setOf(
            io.github.mangi.eta.plugin.PluginCapability.AGENT_CONTROLS,
            io.github.mangi.eta.plugin.PluginCapability.AGENT_TOOLS,
        ),
        CoreSystemPromptPlugin.manifest.id to setOf(io.github.mangi.eta.plugin.PluginCapability.SERVICES),
        CoreAndroidExecutionEnvironment.ID to setOf(
            io.github.mangi.eta.plugin.PluginCapability.EXECUTION_ENVIRONMENT,
            io.github.mangi.eta.plugin.PluginCapability.TERMINAL,
            io.github.mangi.eta.plugin.PluginCapability.MCP,
            io.github.mangi.eta.plugin.PluginCapability.NETWORK,
        ),
        CoreLinuxExecutionEnvironment.ID to setOf(
            io.github.mangi.eta.plugin.PluginCapability.EXECUTION_ENVIRONMENT,
            io.github.mangi.eta.plugin.PluginCapability.TERMINAL,
            io.github.mangi.eta.plugin.PluginCapability.MCP,
            io.github.mangi.eta.plugin.PluginCapability.NETWORK,
        ),
        CoreMultimodalProvidersPlugin.ID to setOf(
            io.github.mangi.eta.plugin.PluginCapability.SERVICES,
            io.github.mangi.eta.plugin.PluginCapability.MULTIMODAL_GENERATION,
            io.github.mangi.eta.plugin.PluginCapability.NETWORK,
        ),
    ) + nativeFeaturePlugins.associate { it.id to setOf(io.github.mangi.eta.plugin.PluginCapability.SERVICES) }
}
