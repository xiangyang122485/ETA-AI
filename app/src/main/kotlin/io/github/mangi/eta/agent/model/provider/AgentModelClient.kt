package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.model.AgentPresetCatalog

import io.github.mangi.eta.agent.evolution.EvolutionLesson
import io.github.mangi.eta.agent.mcp.McpServerUsageNote
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.roleplay.RoleplayRunContext
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.DiagnosticFileLog
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.AgentToolRequirements
import io.github.mangi.eta.data.model.AnthropicProviderSetting
import io.github.mangi.eta.data.model.CustomBody
import io.github.mangi.eta.data.model.CustomHeader
import io.github.mangi.eta.data.model.GeminiEndpointMode
import io.github.mangi.eta.data.model.GeminiProviderSetting
import io.github.mangi.eta.data.model.OpenAiEndpointMode
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ProviderSourceTypes
import io.github.mangi.eta.data.model.ProviderTypes
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.provider.BuiltinProviders
import io.github.mangi.eta.data.provider.GeminiModelCapabilities
import io.github.mangi.eta.data.provider.ProviderSourceRegistry
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import io.github.mangi.eta.agent.terminal.TerminalExecutionContext
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.AgentContextSnapshot
import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.model.AgentLoop
import io.github.mangi.eta.agent.model.SignedToolContext
import io.github.mangi.eta.agent.model.AgentPromptBuilder
import io.github.mangi.eta.agent.model.AgentSessionContextCache
import io.github.mangi.eta.agent.model.AgentToolBatchRecovery
import io.github.mangi.eta.agent.model.AgentToolDefinition
import io.github.mangi.eta.agent.model.AgentToolLoadout
import io.github.mangi.eta.agent.model.AssistantScreenContextProjection
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog
import io.github.mangi.eta.agent.model.format.AgentTraceFormatter
import java.io.File
import io.github.mangi.eta.agent.model.provider.gemini.GeminiEphemeralState
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalogInputs
import io.github.mangi.eta.agent.model.catalog.ToolCatalogSplit
import io.github.mangi.eta.agent.model.catalog.AgentToolGateway
import io.github.mangi.eta.agent.model.AgentPromptPreset
import io.github.mangi.eta.agent.model.AgentToolResultView

internal object AgentModelClient {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }
    private val traceFormatter = AgentTraceFormatter()

    fun loadConfig(): ModelConfig {
        val runtimeJson = Prefs.getString(Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON)
        if (runtimeJson.isNotBlank()) {
            decodeRuntimeConfig(runtimeJson)?.let { runtime ->
                val thinkingAllowed = Prefs.isEnabled(Prefs.Keys.AGENT_THINKING_ENABLED)
                val effort = if (thinkingAllowed) {
                    runtime.effectiveReasoningEffort
                } else {
                    ReasoningEffort.OFF
                }
                return runtime.copy(
                    fastMode = Prefs.isEnabled(Prefs.Keys.AGENT_FAST_MODE) &&
                        runtime.providerType == ProviderTypes.OPENAI_COMPATIBLE,
                    terminalTools = Prefs.isEnabled(Prefs.Keys.AGENT_TERMINAL_TOOLS),
                    browserTools = Prefs.isEnabled(Prefs.Keys.AGENT_BROWSER_TOOLS),
                    deviceDirectTools = Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS),
                    deviceSensitiveReadTools =
                        Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS),
                    deviceSensitiveActionTools =
                        Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS),
                    thinkingEnabled = effort.enablesReasoning,
                    reasoningEffort = effort,
                    autoCompactionEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED),
                    subagentTools = Prefs.isEnabled(Prefs.Keys.AGENT_SUBAGENT_ENABLED),
                )
            }
        }
        return ModelConfig(
            providerId = "builtin-openai",
            providerName = "OpenAI",
            providerType = ProviderTypes.OPENAI_COMPATIBLE,
            providerSourceType = ProviderSourceRegistry.resolve(
                providerId = "builtin-openai",
                baseUrl = "https://api.openai.com/v1",
                providerType = ProviderTypes.OPENAI_COMPATIBLE,
            ),
            baseUrl = "https://api.openai.com/v1",
            apiKey = "",
            model = "gpt-5.5",
            modelDisplayName = "GPT-5.5",
            systemPrompt = BuiltinProviders.DEFAULT_SYSTEM_PROMPT,
            autoCompactionEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED),
            subagentTools = Prefs.isEnabled(Prefs.Keys.AGENT_SUBAGENT_ENABLED),
            terminalTools = Prefs.isEnabled(Prefs.Keys.AGENT_TERMINAL_TOOLS),
            browserTools = Prefs.isEnabled(Prefs.Keys.AGENT_BROWSER_TOOLS),
            deviceDirectTools = Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS),
            deviceSensitiveReadTools =
                Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS),
            deviceSensitiveActionTools =
                Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS),
            thinkingEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_THINKING_ENABLED),
            reasoningEffort = ReasoningEffort.fromLegacy(
                Prefs.isEnabled(Prefs.Keys.AGENT_THINKING_ENABLED)
            ),
        )
    }

    /**
     * 运行配置由本进程写入，语音与钩子入口读取。
     * 解析失败必须留下原因：否则这一轮改用内置默认配置（空 Key），报错指向服务商认证，看不出真因。
     * 只记异常类型：配置 JSON 里可能带着 API Key，序列化异常会把原文片段抄进消息。
     */
    internal fun decodeRuntimeConfig(
        runtimeJson: String,
        logger: AgentLogger = AndroidAgentLogger,
    ): ModelConfig? =
        try {
            json.decodeFromString<ModelConfig>(runtimeJson)
        } catch (failure: Exception) {
            logger.warn(
                "运行配置无法解析，本轮改用内置默认配置：bytes=${runtimeJson.length} " +
                    "error=${failure::class.java.simpleName}",
            )
            null
        }

    fun complete(
        config: ModelConfig,
        prompt: String,
        toolExecutor: ToolExecutor,
        images: List<ModelImage> = emptyList(),
        history: List<ConversationMessage> = emptyList(),
        provider: AgentProviderClient = ProviderClientFactory.getClient(config),
        runController: AgentRunController = AgentRunController(),
        skillContext: SkillContext = SkillContext.EMPTY,
        memoryContext: AgentMemoryContext = AgentMemoryContext.DISABLED,
        additionalTools: JSONArray = JSONArray(),
        /**
         * 本次 run 的冷工具启用集；null 表示不分层，目录保持完整（旧行为，也是回退开关）。
         * 非 null 时目录只下发热工具，模型通过 tools_enable 逐族启用。
         */
        toolActivation: ToolCatalogSplit.ToolActivation? = null,
        executionContext: TerminalExecutionContext? = null,
        evolutionLessons: List<EvolutionLesson> = emptyList(),
        evolutionSelfRules: List<String> = emptyList(),
        evolutionEnabled: Boolean = false,
        capabilitiesProvider: () -> AgentToolCapabilities = { AgentToolCapabilities(rootAvailable = false) },
        sessionId: String = java.util.UUID.randomUUID().toString(),
        compactOnly: Boolean = false,
        operationId: String = sessionId,
        initialUserMessageId: String = "user-$operationId",
        initialSupplementIndex: Int = 0,
        roleplayContext: RoleplayRunContext? = null,
        rewriteReply: Boolean = false,
        assistantScreenContext: String = "",
        extraSystemContext: String = "",
        toolFilter: ((JSONArray) -> JSONArray)? = null,
        maxRounds: Int? = null,
        repeatToolBreakerEnabled: Boolean = false,
        subagentsDigestProvider: (() -> String)? = null,
        sessionCache: AgentSessionContextCache? = null,
        onForkHistoryProviderReady: ((() -> List<ConversationMessage>) -> Unit)? = null,
        onContextSnapshot: (AgentContextSnapshot) -> Unit = {},
        onTranscript: (List<ConversationMessage>) -> Unit = {},
        /**
         * 每轮实际发给模型的工具目录（含 MCP 等附加工具）。`read_tool_sources` 据此回答
         * "现在到底注册了哪些工具"，而不是另拼一份可能与实际目录不一致的静态清单。
         */
        onToolCatalog: (JSONArray) -> Unit = {},
        /**
         * 本轮可用的动态工具：每个已保存的界面流程各有一条 `gui_macro_<id>` 工具。
         * 每轮重新求值，保存流程之后目录会整体重建一次，下一轮就能直接调用。
         */
        dynamicTools: () -> JSONArray = { JSONArray() },
        /** 本次运行允许的工具步数，0 表示不设预算；主对话链路传 AgentLoop.DEFAULT_STEP_BUDGET。 */
        stepBudget: Int = 0,
        /** 收尾自检回调：参数是最后一批工具是否含失败；返回非空文本就再补一轮请求。 */
        finalCheckNudge: (Boolean) -> String? = { null },
        /** 工具结果落盘根目录；null 表示只截断不落盘。 */
        toolResultSpillRoot: File? = null,
        /** 新版自动审批的响应级预检；返回需要拒绝的调用结果。 */
        toolBatchPreflight: ((List<AgentModelClient.ToolCall>) -> Map<String, AgentModelClient.ToolResult>)? = null,
        explicitContextReference: Pair<String, String>? = null,
        contextReferenceAccess: io.github.mangi.eta.agent.model.AgentContextReferenceAccess =
            io.github.mangi.eta.plugin.EtaKernel.contextReferenceAccess,
        workflowDecision: ((String, () -> Boolean) -> io.github.mangi.eta.plugin.AgentWorkflowDecision?)? = null,
        workflowId: String? = null,
        initialWorkflowStateJson: String = "{}",
        onWorkflowStateChanged: (String) -> Unit = {},
        subagentsDigestProvider: (() -> String)? = null,
        onForkHistoryProviderReady: ((() -> List<ConversationMessage>) -> Unit)? = null,
        modelMiddleware: AgentModelMiddleware? = null,
        onEvent: (AgentEvent) -> Unit = {}
    ): ModelResponse.Text {
        config.validate()
        val initialCapabilities = capabilitiesProvider()
        val messages = AgentPromptBuilder.buildInitialMessages(
            config,
            prompt,
            images,
            history,
            skillContext,
            memoryContext,
            privilegedAvailable = initialCapabilities.privilegedAvailable,
            roleplayContext = roleplayContext,
            executionContext = executionContext,
            evolutionLessons = evolutionLessons,
            evolutionSelfRules = evolutionSelfRules,
            evolutionEnabled = evolutionEnabled,
            presetAppendInstructions = promptPreset?.appendInstructions.orEmpty(),
            mcpInstructions = mcpInstructions,
            knowledgeEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_KNOWLEDGE_TOOLS),
            extraSystemContext = extraSystemContext,
            toolGatingEnabled = toolActivation != null,
        )
        if (rewriteReply) {
            messages.put(messages.length() - 1, AgentConversationCodec.userTextMessage(
                "请只改写下面这条角色回复，保持已有事实与实际工具结果，以当前角色设定改善表达。" +
                    "这不是重新执行任务；不得调用任何工具、重读设备、更新记忆或编造缺失证据。只输出替代正文。\n" +
                    "<reply_to_rewrite>\n$prompt\n</reply_to_rewrite>",
            ))
        } else if (!compactOnly) {
            messages.getJSONObject(messages.length() - 1).put("_eta_message_id", initialUserMessageId)
            AssistantScreenContextProjection.attach(messages.getJSONObject(messages.length() - 1), assistantScreenContext)
        }
        if (!compactOnly && config.providerType == ProviderTypes.GEMINI) {
            GeminiEphemeralState.markRunStart(messages.getJSONObject(messages.length() - 1))
        }
        if (compactOnly) messages.remove(messages.length() - 1)
        val transcript = JSONArray()
        // 旧 history 中的无效消息可能在组装时被跳过，系统边界不能由 history 条数倒推。
        val systemCount = AgentPromptBuilder.buildSystemMessages(
            config, skillContext, memoryContext, initialCapabilities.privilegedAvailable, roleplayContext, executionContext, evolutionLessons,
            evolutionSelfRules, evolutionEnabled, promptPreset?.appendInstructions.orEmpty(), mcpInstructions,
            knowledgeEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_KNOWLEDGE_TOOLS),
            extraSystemContext = extraSystemContext,
            toolGatingEnabled = toolActivation != null,
        ).length()
        var gatewayState = AgentToolGateway.Wrapped(JSONArray(), emptyMap())
        fun toolsFor(capabilities: AgentToolCapabilities): JSONArray {
            if (rewriteReply) return JSONArray()
            val tools = AgentToolCatalog.build(
                terminalTools = config.terminalTools,
                browserTools = config.browserTools,
                deviceDirectTools = config.deviceDirectTools,
                deviceSensitiveReadTools = config.deviceSensitiveReadTools,
                deviceSensitiveActionTools = config.deviceSensitiveActionTools,
                skillGitHubDiscovery = true,
                skillGitHubInstall = true,
                memoryTools = memoryContext.enabled,
                memoryWritable = roleplayContext == null,
                knowledgeTools = Prefs.isEnabled(Prefs.Keys.AGENT_KNOWLEDGE_TOOLS),
                knowledgeWritable = roleplayContext == null,
                cloudDriveTools = Prefs.isEnabled(Prefs.Keys.AGENT_CLOUD_DRIVE_TOOLS),
                capabilities = capabilities,
                localWebSearch = !config.usesHostedWebSearch,
                evolutionTools = evolutionEnabled,
                disabledTools = Prefs.disabledTools(),
                teamTools = config.teamTools,
                superAgentTools = config.superAgentMode,
            )
            for (index in 0 until additionalTools.length()) {
                tools.put(additionalTools.opt(index))
            }
            // 动态工具（已保存的界面流程宏）排在附加工具之后：它们由用户数据生成，不进静态能力表。
            dynamicTools().let { extra ->
                for (index in 0 until extra.length()) tools.put(extra.opt(index))
            }
            // 热/冷分层：只下发热工具，冷工具待模型用 tools_enable 逐族启用。
            // 启用的冷工具追加在尾部，热工具的相对顺序与字节保持不变。
            val gated = if (toolActivation == null) {
                tools
            } else {
                tools.put(ToolCatalogSplit.enableSchema())
                ToolCatalogSplit.split(tools, toolActivation).hot
            }
            val filtered = toolFilter?.invoke(gated) ?: gated
            val presetFiltered = promptPreset?.filterTools(filtered) ?: filtered
            val wrapped = AgentToolGateway.wrap(presetFiltered)
            gatewayState = wrapped
            onToolCatalog(wrapped.tools)
            return wrapped.tools
        }
        val hasInstalledSkills = skillContext.installedSkills.isNotEmpty()
        fun loadoutFor(capabilities: AgentToolCapabilities): AgentToolLoadout =
            AgentToolLoadout.build(
                allTools = toolsFor(capabilities),
                hasInstalledSkills = hasInstalledSkills,
            )
        val initialLoadout = loadoutFor(initialCapabilities)
        val tools = initialLoadout.directTools
        val initialVisibleToolNames = if (rewriteReply) emptySet() else initialLoadout.directToolNames
        val initialReachableToolNames = if (rewriteReply) emptySet() else initialLoadout.allToolNames
        val initialSystemMessages = AgentPromptBuilder.buildSystemMessages(
            config = config,
            skillContext = skillContext,
            memoryContext = memoryContext,
            rootAvailable = initialCapabilities.rootAvailable,
            roleplayContext = roleplayContext,
            executionContext = executionContext,
            extraSystemContext = extraSystemContext,
            deviceProfile = deviceProfile,
            visibleToolNames = initialVisibleToolNames,
            allReachableToolNames = initialReachableToolNames,
            deferredSummary = if (rewriteReply) "" else initialLoadout.renderDeferredSummary(),
        )
        val decodedHistory = buildList {
            history.forEach { item ->
                runCatching { AgentConversationCodec.toAgentMessage(item) }
                    .getOrNull()
                    ?.let(::add)
            }
        }
        val restoredHistory = if (sessionCache != null && !rewriteReply) {
            val targetOrigin = ProtocolCompat.replayOrigin(provider.capabilities.endpoint, config)
            sessionCache.restoreHistory(sessionId, decodedHistory, targetOrigin)
        } else {
            AgentSessionContextCache.RestoredHistory(decodedHistory, emptyMap())
        }
        val messages = buildList {
            addAll(initialSystemMessages)
            addAll(restoredHistory.messages)
            add(AgentMessage.user(prompt, images))
        }.toMutableList()
        if (rewriteReply) {
            messages[messages.lastIndex] = AgentMessage.userText(
                "请只改写下面这条角色回复，保持已有事实与实际工具结果，以当前角色设定改善表达。" +
                    "这不是重新执行任务；不得调用任何工具、重读设备、更新记忆或编造缺失证据。只输出替代正文。\n" +
                    "<reply_to_rewrite>\n$prompt\n</reply_to_rewrite>",
            )
        } else if (!compactOnly) {
            val initialUser = (messages.last() as AgentMessage.User).copy(
                messageId = initialUserMessageId,
                isRunStart = true,
            )
            sessionCache?.recordUserMessage(sessionId, initialUser)
            messages[messages.lastIndex] = AssistantScreenContextProjection.attach(
                initialUser,
                assistantScreenContext,
            )
        }
        onEvent(
            AgentEvent.RunStarted(
                initialImages = images.size,
                initialImageBytes = images.sumOf { it.bytes },
                toolCount = tools.length(),
                terminalTools = config.terminalTools
            )
        )
        // 工具目录与系统提示都是请求前缀，按轮重算会让一次瞬时状态抖动废掉整段缓存。
        // Root 授权真正变化时整体重建；其余能力只增不减：直达工具只追加，延迟工具仅刷新扩展表而不动顶层 tools 前缀。
        var promptRootAvailable = initialCapabilities.rootAvailable
        var publishedLoadout = initialLoadout
        fun toolsForRound(): List<AgentToolDefinition> {
            val capabilities = capabilitiesProvider()
            if (capabilities.rootAvailable != promptRootAvailable) {
                publishedLoadout = loadoutFor(capabilities)
                val visibleNames = if (rewriteReply) emptySet() else publishedLoadout.directToolNames
                val reachableNames = if (rewriteReply) emptySet() else publishedLoadout.allToolNames
                val systemMessages = AgentPromptBuilder.buildSystemMessages(
                    config,
                    skillContext,
                    memoryContext,
                    capabilities.rootAvailable,
                    roleplayContext,
                    executionContext,
                    extraSystemContext,
                    deviceProfile = deviceProfile,
                    visibleToolNames = visibleNames,
                    allReachableToolNames = reachableNames,
                    deferredSummary = if (rewriteReply) "" else publishedLoadout.renderDeferredSummary(),
                )
                for (index in systemMessages.indices) {
                    if (index < systemCount) messages[index] = systemMessages[index]
                }
                promptRootAvailable = capabilities.rootAvailable
                return publishedLoadout.directTools
            }
            publishedLoadout = publishedLoadout.mergeAdditive(
                latestAllTools = toolsFor(capabilities),
                hasInstalledSkills = hasInstalledSkills,
            )
            return publishedLoadout.directTools
        }
        fun executeConcreteTool(call: ToolCall): ToolResult {
            val unavailable = AgentToolRequirements.find(call.name)?.let {
                val args = runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }) }.getOrNull() ?: JSONObject()
                capabilitiesProvider().unavailableCode(call.name, args)
            }
            return if (unavailable == null) {
                toolExecutor.execute(call)
            } else {
                ToolResult(
                    JSONObject().put("ok", false).put("code", unavailable)
                        .put("message", "该工具当前不可用（$unavailable），本次未执行").toString(),
                )
            }
        }
        val runPluginBindings = io.github.mangi.eta.plugin.EtaKernel.agentToolBindings().associateBy { it.modelName }
        val pluginSkillReads = mutableMapOf<String, io.github.mangi.eta.agent.skill.SkillIndexEntry>()
        fun discardRevokedPluginSkillReads() {
            pluginSkillReads.entries.removeAll { (toolCallId, entry) ->
                val current = io.github.mangi.eta.plugin.EtaKernel.skillEntries().any {
                    it.id == entry.id && it.pluginOwnerId == entry.pluginOwnerId &&
                        it.pluginGeneration == entry.pluginGeneration
                }
                if (current) return@removeAll false
                val replacement = JSONObject()
                    .put("ok", false)
                    .put("code", "SKILL_UNAVAILABLE")
                    .put("message", "插件 Skill 已撤权或停用，旧代际正文已丢弃")
                    .toString()
                listOf(messages, transcript).forEach { history ->
                    for (index in 0 until history.length()) {
                        val message = history.optJSONObject(index) ?: continue
                        if (message.optString("role") == "tool" &&
                            message.optString("tool_call_id") == toolCallId
                        ) {
                            message.put("content", replacement)
                        }
                    }
                }
                true
            }
        }
        fun refreshSystemMessages() {
            if (SignedToolContext.hasPendingResponse(messages)) return
            val systemMessages = AgentPromptBuilder.buildSystemMessages(
                config, skillContext, memoryContext, promptPrivilegedAvailable, roleplayContext, executionContext, evolutionLessons,
                evolutionSelfRules, evolutionEnabled, promptPreset?.appendInstructions.orEmpty(), mcpInstructions,
                knowledgeEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_KNOWLEDGE_TOOLS),
                extraSystemContext = extraSystemContext,
                toolGatingEnabled = toolActivation != null,
            )
            check(systemMessages.length() == systemCount) { "system message boundary changed during agent run" }
            for (index in 0 until systemCount) {
                messages.put(index, systemMessages.getJSONObject(index))
            }
        }
        lateinit var guardedToolExecutor: (AgentModelClient.ToolCall) -> ToolResult
        guardedToolExecutor = { call ->
            val gatewayHandled = AgentToolGateway.handle(call, gatewayState) { inner ->
                guardedToolExecutor(inner)
            }
            if (gatewayHandled != null) {
                gatewayHandled
            } else {
                val arguments = runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }) }.getOrNull()
                val unavailable = if (arguments == null) {
                    null
                } else {
                    AgentToolRequirements.find(call.name)
                        ?.let { capabilitiesProvider().unavailableCode(call.name, arguments) }
                }
                val executed = if (unavailable == null) {
                    toolExecutor.execute(call)
                } else {
                    ToolResult(
                        JSONObject().put("ok", false).put("code", unavailable)
                            .put("message", "该工具当前不可用（$unavailable），本次未执行").toString(),
                    )
                }
                val raw = if (call.name == "skills_read") {
                    val result = runCatching { JSONObject(executed.content) }.getOrNull()
                    val entry = result?.optString("id")?.let { skillId ->
                        skillContext.installedSkills.firstOrNull { it.id == skillId && it.source.startsWith("plugin:") }
                    }
                    if (result?.optString("source_role") == "untrusted_plugin_skill") {
                        if (
                            entry == null || io.github.mangi.eta.plugin.EtaKernel.skillEntries().none {
                                it.id == entry.id && it.pluginOwnerId == entry.pluginOwnerId &&
                                    it.pluginGeneration == entry.pluginGeneration
                            }
                        ) {
                            pluginSkillReads.remove(call.id)
                            ToolResult(
                                content = JSONObject().put("ok", false).put("code", "SKILL_UNAVAILABLE")
                                    .put("message", "插件 Skill 已撤权或停用，旧代际正文已丢弃").toString(),
                                sensitive = true,
                            )
                        } else {
                            pluginSkillReads[call.id] = entry
                            executed.copy(sensitive = true)
                        }
                    } else executed
                } else executed
                // 双视图在这里落地：模型拿完整文本，界面另拿渲染声明。
                val (modelContent, displayCommand) =
                    AgentToolResultView.decorate(call.name, raw.content, raw.command)
                if (modelContent != raw.content || displayCommand != raw.command) {
                    raw.copy(content = modelContent, command = displayCommand)
                } else {
                    raw
                }
            }
        }
        val loop = AgentLoop(
            transcript = transcript,
            systemCount = systemCount,
            operationId = operationId,
            onContextSnapshot = if (rewriteReply) ({ _ -> }) else onContextSnapshot,
            onTranscript = onTranscript,
            sessionId = sessionId,
            config = config,
            messages = messages,
            tools = tools,
            provider = provider,
            // 目录在运行内只增不减，可见不再等于可用：执行前用同一规则复核；
            // 扩展网关 `use_tool` 在检索时直接返回延迟目录，在 call 时将目标工具交回同一能力复核与执行管线。
            toolExecutor = AgentModelClient.ToolExecutor { call ->
                if (call.name == AgentToolLoadout.GATEWAY_TOOL_NAME) {
                    publishedLoadout.executeGateway(call, ::executeConcreteTool)
                } else {
                    executeConcreteTool(call)
                }
            },
            runController = runController,
            modelMiddleware = modelMiddleware,
            traceFormatter = traceFormatter,
            onEvent = onEvent,
            purpose = if (rewriteReply) ProviderRequestPurpose.REPLY_REWRITE else ProviderRequestPurpose.CHAT,
            roleplayContext = roleplayContext,
            initialSupplementIndex = initialSupplementIndex,
            toolsForRound = ::toolsForRound,
            missingToolHint = { name -> publishedLoadout.directCallHint(name) },
            maxRounds = maxRounds,
            repeatToolBreakerEnabled = repeatToolBreakerEnabled,
            subagentsDigestProvider = subagentsDigestProvider,
            initialToolResultImages = restoredHistory.toolResultImages,
            sessionCache = if (rewriteReply) null else sessionCache,
        )
        onForkHistoryProviderReady?.invoke(loop::completedHistoryForFork)
        val result = try {
            if (compactOnly) loop.compactOnly() else loop.run()
        } catch (throwable: Throwable) {
            throw AgentModelExecutionException(
                cause = throwable,
                contextSnapshot = if (rewriteReply) null else loop.contextSnapshot(),
                reasoningContent = loop.reasoningSnapshot(),
                transcript = AgentToolBatchRecovery.completeInterrupted(AgentConversationCodec.transcript(
                    transcript,
                    0,
                    loop.sensitiveToolCallIdsSnapshot(),
                )),
            )
        }
        return ModelResponse.Text(
            content = result.content,
            contextSnapshot = if (rewriteReply) null else loop.contextSnapshot(),
            reasoningContent = result.reasoningContent,
            transcript = AgentConversationCodec.transcript(
                transcript,
                0,
                result.sensitiveToolCallIds,
            ),
        )
    }

    private fun toolName(tool: JSONObject): String? = tool.optJSONObject("function")?.optString("name")

    private fun toolNames(tools: JSONArray): Set<String> =
        (0 until tools.length()).mapNotNullTo(mutableSetOf()) { toolName(tools.getJSONObject(it)) }

    private fun ModelConfig.validate() {
        require(baseUrl.isNotBlank()) {
            AppStrings.get(R.string.model_err_base_url_required, "请先配置 API 地址")
        }
        when {
            // Kilo、Pollinations 公共免费池与 DSH 侧车插件模型由宿主/插件自行处理鉴权，不需要 API Key。
            authMode == ProviderAuthModes.API_KEY -> require(
                apiKey.isNotBlank() ||
                    providerSourceType == ProviderSourceTypes.KILO ||
                    providerSourceType == ProviderSourceTypes.POLLINATIONS ||
                    providerSourceType == ProviderSourceTypes.DSH_SIDECAR,
            ) {
                AppStrings.get(R.string.model_err_api_key_required, "请先配置 API Key")
            }
            ProviderAuthModes.isOAuth(authMode) -> {
                require(providerId.isNotBlank()) {
                    AppStrings.get(
                        R.string.model_err_oauth_provider_required,
                        "账号登录缺少服务商标识，请重新选择服务商",
                    )
                }
                require(apiKey.isEmpty()) {
                    AppStrings.get(
                        R.string.model_err_oauth_api_key_forbidden,
                        "账号登录配置不能包含 API Key",
                    )
                }
            }
            else -> error(
                AppStrings.get(R.string.model_err_auth_mode_unsupported, "不支持的服务商认证方式")
            )
        }
        require(model.isNotBlank()) {
            AppStrings.get(R.string.model_err_model_required, "请先配置模型名")
        }
        require(
            reasoningCapabilities?.mandatory != true ||
                effectiveReasoningEffort != ReasoningEffort.OFF
        ) {
            AppStrings.get(
                R.string.model_err_mandatory_thinking,
                "当前模型强制启用思考，不能选择 Off 或禁用思考权限",
            )
        }
        if (extraBodyJson.isNotBlank()) {
            runCatching { JSONObject(extraBodyJson) }
                .getOrElse { throwable ->
                    error(
                        AppStrings.get(
                            R.string.model_err_extra_body_invalid,
                            "额外请求体 JSON 无效：%1\$s",
                            throwable.message ?: throwable.javaClass.simpleName,
                        )
                    )
                }
        }
    }

    fun buildUserHistoryMessage(
        text: String,
        images: List<ModelImage>,
    ): ConversationMessage =
        AgentConversationCodec.durableMessage(AgentConversationCodec.userMessage(text, images))

    internal fun summarizeOpenUriArguments(argumentsJson: String): String =
        traceFormatter.summarizeOpenUriArguments(argumentsJson)

    internal fun summarizeBrowserToolArguments(argumentsJson: String): String =
        traceFormatter.summarizeBrowserArguments(argumentsJson)

    internal fun summarizeToolResult(toolName: String, result: ToolResult): String =
        traceFormatter.summarizeResult(toolName, result)

    @Serializable
    data class ModelConfig(
        val providerId: String = "",
        val providerName: String = "",
        val providerType: String = ProviderTypes.OPENAI_COMPATIBLE,
        val providerSourceType: String = "",
        val baseUrl: String,
        val apiKey: String,
        val model: String,
        val modelDisplayName: String = "",
        val contextWindow: Int? = null,
        val maxOutputTokens: Int? = null,
        val supportsImageInput: Boolean = true,
        val supportsTemperature: Boolean? = null,
        val reasoningReplayField: String? = null,
        val systemPrompt: String,
        val assistantName: String = "",
        val userAppellation: String = "",
        val userInstructions: String = "",
        val anthropicVersion: String = AnthropicProviderSetting.DEFAULT_ANTHROPIC_VERSION,
        val openAiEndpointMode: String = OpenAiEndpointMode.CHAT_COMPLETIONS,
        val geminiEndpointMode: String = GeminiEndpointMode.AI_STUDIO,
        val vertexProject: String = "",
        val vertexLocation: String = GeminiProviderSetting.DEFAULT_VERTEX_LOCATION,
        val hostedWebSearchEnabled: Boolean = false,
        val supportsSearchSuggestions: Boolean = false,
        val terminalTools: Boolean = true,
        val browserTools: Boolean = true,
        val deviceDirectTools: Boolean = true,
        val deviceSensitiveReadTools: Boolean = false,
        val deviceSensitiveActionTools: Boolean = false,
        val thinkingEnabled: Boolean = false,
        val reasoningEffort: ReasoningEffort? = null,
        val reasoningCapabilities: ModelReasoningCapabilities? = null,
        val extraBodyJson: String = "",
        /** OpenAI 协议模型的 Fast 模式：请求携带 service_tier=fast。 */
        val fastMode: Boolean = false,
        val customHeaders: List<CustomHeader> = emptyList(),
        val customBody: List<CustomBody> = emptyList(),
        val autoCompactionEnabled: Boolean = Prefs.Keys.BOOLEAN_DEFAULTS.getValue(Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED),
        val subagentTools: Boolean = Prefs.Keys.BOOLEAN_DEFAULTS.getValue(Prefs.Keys.AGENT_SUBAGENT_ENABLED),
        /** Agent Team 共享任务板与团队消息工具。 */
        val teamTools: Boolean = false,
        /** 当前会话是 Super Agent 任务会话：附带编排状态工具与总控提示。 */
        val superAgentMode: Boolean = false,
        val authMode: String = ProviderAuthModes.API_KEY,
        /** 会话绑定的 Agent 预设 id（标准/创造/聊天）；提示词与工具能力由 AgentPresetCatalog 统一解释。 */
        val agentPresetId: String = AgentPresetCatalog.DEFAULT_ID,
        /** 省 Token 精简指令集：把同一套系统规则压缩到约一半。 */
        val compactInstructions: Boolean = false,
    ) {
        val usesHostedWebSearch: Boolean
            get() = hostedWebSearchEnabled && when (providerType) {
                ProviderTypes.OPENAI_COMPATIBLE -> openAiEndpointMode == OpenAiEndpointMode.RESPONSES
                ProviderTypes.GEMINI -> GeminiEndpointMode.normalize(geminiEndpointMode) == GeminiEndpointMode.AI_STUDIO &&
                    supportsSearchSuggestions && GeminiModelCapabilities.supportsHostedSearch(model)
                else -> false
            }

        val hostedWebSearchToolName: String
            get() = if (providerType == ProviderTypes.GEMINI) "google_search" else "web_search"

        val effectiveReasoningEffort: ReasoningEffort
            get() = reasoningEffort ?: ReasoningEffort.fromLegacy(thinkingEnabled)

        /** 未知窗口不阻断对话：只关闭依赖窗口的自动压缩，手动压缩与服务商溢出错误照常可用。 */
        val knownContextWindow: Int?
            get() = contextWindow?.takeIf { it > 0 }

        val knownMaxOutputTokens: Int?
            get() = maxOutputTokens?.takeIf { it > 0 }
    }

    @Serializable
    data class ConversationMessage(
        val role: String,
        val content: String = "",
        val contentJson: String = "",
        val toolCallId: String = "",
        val reasoningContent: String = "",
        val toolCallsJson: String = "",
        val contextSummary: Boolean = false,
        val compactedUserTurns: Int = 0,
        val summaryThroughUserTurn: Int = 0,
        val messageId: String = "",
        val compactionArchiveId: String = "",
    )

    fun interface ToolExecutor {
        fun execute(toolCall: ToolCall): ToolResult
    }

    data class ToolCall(
        val id: String,
        val name: String,
        val argumentsJson: String,
        val round: Int = 1,
    )

    data class ToolResult(
        val content: String,
        val images: List<ModelImage> = emptyList(),
        /**
         * 敏感结果仍会供当前 Agent loop 使用，但工具参数与原始结果不会进入持久会话。
         * 最终 assistant 自己组织的答复不受此标记影响。
         */
        val sensitive: Boolean = false,
        val command: String? = null,
    )

    /** 图片引用：入口侧可为本地 URI/路径，进入模型协议前必须解析为远程 URL 或 data URL。 */
    data class ModelImage(
        val reference: String,
        val mimeType: String,
        val bytes: Int,
        val width: Int? = null,
        val height: Int? = null,
        val source: String = "unknown",
        /** 截图已具有可上传编码，跨进程物化时保留字节，不走附件转码。 */
        val preserveOriginal: Boolean = false,
    )

    sealed interface ModelResponse {
        data class Text(
            val content: String,
            val reasoningContent: String = "",
            val transcript: List<ConversationMessage> = emptyList(),
            val contextSnapshot: AgentContextSnapshot? = null,
        ) : ModelResponse
    }

}

internal class AgentModelExecutionException(
    cause: Throwable,
    val reasoningContent: String,
    val transcript: List<AgentModelClient.ConversationMessage>,
    val contextSnapshot: AgentContextSnapshot? = null,
) : RuntimeException(cause.message ?: cause.javaClass.simpleName, cause)
