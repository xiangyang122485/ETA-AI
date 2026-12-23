package io.github.mangi.eta.agent.subagent

import android.content.Context
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelExecutionException
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.ProviderClientFactory
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.roleplay.RoleplayRunContext
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.terminal.TerminalExecutionContext
import io.github.mangi.eta.agent.terminal.files.FileActivityPayload
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.ToolExecutionDecision
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.SubagentSettings
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * 执行单次同构 `subagent` 委派调用：
 * - 通过全局公平信号量透明排队控制并发度，避免撞击服务商限流或撑爆手机进程内存与 Binder 池；
 * - 保持与父会话一致的 `System Prompt + Tools Schema` 前缀以复用服务端 KV Cache；
 * - 按单实例隔离离屏浏览器、屏幕 GUI 租约与终端会话，并将完整上下文冷持久化至 Room。
 */
internal class SubagentExecutor(
    private val conversationKey: String,
    private val parentController: AgentRunController,
    private val configProvider: (forked: Boolean) -> AgentModelClient.ModelConfig,
    private val capabilitiesProvider: () -> AgentToolCapabilities,
    private val baseToolExecutor: AgentModelClient.ToolExecutor,
    private val skillContext: SkillContext,
    private val memoryContext: AgentMemoryContext,
    private val mcpTools: JSONArray,
    private val executionContext: TerminalExecutionContext?,
    private val toolResultSpillRoot: File? = null,
    private val onProgress: (AgentEvent.SubagentProgress) -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
    private val context: Context? = null,
    private val conversationId: String? = null,
    private val parentRunId: String = "",
    private val settingsProvider: () -> SubagentSettings = { SubagentSettings() },
    private val providerFactory: (AgentModelClient.ModelConfig) -> AgentProviderClient = ProviderClientFactory::getClient,
    private val scopedToolsFactory: (
        subagentId: String,
        childController: AgentRunController,
        resourceScope: SubagentResourceScope,
    ) -> AgentModelClient.ToolExecutor? = { _, _, _ -> null },
    private val roleplayContext: RoleplayRunContext? = null,
    private val extraSystemContext: String = "",
    private val additionalToolsProvider: (() -> JSONArray)? = null,
    private val parentToolFilter: ((JSONArray) -> JSONArray)? = null,
    private val forkHistoryProvider: () -> List<AgentModelClient.ConversationMessage> = ::emptyList,
    private val concurrencyPool: SubagentConcurrencyPool = GLOBAL_CONCURRENCY_POOL,
) {
    fun execute(
        parentRound: Int,
        toolCall: AgentModelClient.ToolCall,
    ): AgentModelClient.ToolResult {
        parentController.throwIfCancelled()
        val args = runCatching { JSONObject(toolCall.argumentsJson) }.getOrNull()
            ?: return errorResult("INVALID_ARGUMENTS", "subagent 参数必须是合法的 JSON 对象")

        val rawPrompt = args.optString("prompt").trim()
        val description = args.optString("description").trim()
            .replace(Regex("\\s+"), " ")
            .takeUtf16Safe(120)
        if (rawPrompt.isEmpty()) {
            return errorResult("INVALID_ARGUMENTS", "prompt 不能为空")
        }
        if (description.isEmpty()) {
            return errorResult("INVALID_ARGUMENTS", "description 不能为空")
        }

        val resumeId = args.optString("resume").trim()
        val agentId = args.optString("agent_id").trim().lowercase()
        val requestedType = args.optString("subagent_type").trim().lowercase()
        val intent = args.optString("intent").trim()
        val targetApp = args.optString("target_app").trim()
        val requestedBudget = args.optInt("max_steps", 0)
        val requestedName = args.optString("name").trim()
        val requestedFork = args.optBoolean("fork", false)
        val requestedReadonly = args.optBoolean("readonly", false)
        val isResume = resumeId.isNotEmpty() || agentId.isNotEmpty()

        if (agentId.isNotEmpty() && !AGENT_ID_PATTERN.matches(agentId)) {
            return errorResult(
                "INVALID_ARGUMENTS",
                "agent_id 只能使用小写字母、数字、连字符与下划线（1–48 位）",
            )
        }
        if (isResume && requestedFork) {
            return errorResult(
                "RESUME_WITH_FORK_UNAVAILABLE",
                "resume 续接已有子智能体时不得同时设置 fork=true；该子智能体已保留自身历史。",
            )
        }
        if (isResume && requestedType.isNotEmpty()) {
            return errorResult(
                "RESUME_WITH_TYPE_UNAVAILABLE",
                "续接已有 Subagent（resume 或 agent_id）时不得同时指定 subagent_type；请仅传递标识与 prompt。",
            )
        }

        var resolvedResumeId = resumeId
        if (isResume) {
            if (agentId.isNotEmpty()) {
                val byAgent = SubagentSessionStore.findSessionIdByAgentId(context, conversationKey, agentId)
                if (resumeId.isNotEmpty() && byAgent != null && byAgent != resumeId) {
                    return errorResult(
                        "AGENT_ID_MISMATCH",
                        "agent_id=$agentId 已属于另一个 Subagent（$byAgent），与 resume=$resumeId 不一致",
                    )
                }
                if (resumeId.isEmpty()) {
                    resolvedResumeId = byAgent ?: return errorResult(
                        "SUBAGENT_NOT_FOUND",
                        "未找到可续接的 Subagent：agent_id=$agentId（可能已过期或不属于当前会话）",
                    )
                }
            }
            if (requestedName.isNotEmpty() && requestedName != resolvedResumeId) {
                return errorResult(
                    "RESUME_WITH_RENAME_UNAVAILABLE",
                    "resume 续接已有子智能体（$resolvedResumeId）时不可更改其名称（收到 name=\"$requestedName\"）；请省略 name 或保持一致。",
                )
            }
        }

        val childController = AgentRunController()
        val controllerBinding = parentController.register(childController::cancel)

        var record: SubagentSessionStore.SessionRecord
        val activeHandle: SubagentSessionStore.ActiveHandle
        var profile: SubagentProfile
        try {
            if (isResume) {
                when (
                    val outcome = SubagentSessionStore.acquireForResume(
                        context = context,
                        sessionScopeKey = conversationKey,
                        subagentId = resolvedResumeId,
                        parentRunId = parentRunId,
                        parentToolCallId = toolCall.id,
                        controller = childController,
                    )
                ) {
                    is SubagentSessionStore.AcquireResumeOutcome.Ready -> {
                        record = outcome.record
                        activeHandle = outcome.handle
                    }
                    SubagentSessionStore.AcquireResumeOutcome.AlreadyRunning -> {
                        controllerBinding.close()
                        return errorResult(
                            "SUBAGENT_ALREADY_RUNNING",
                            "子智能体 $resolvedResumeId 当前正在运行中，无法并发重入续接",
                        )
                    }
                    SubagentSessionStore.AcquireResumeOutcome.NotFound -> {
                        controllerBinding.close()
                        return errorResult(
                            "SUBAGENT_NOT_FOUND",
                            "未找到可续接的子智能体：$resolvedResumeId（不存在或不属于当前会话）",
                        )
                    }
                }
                if (agentId.isNotEmpty()) {
                    val existingAgent = record.agentId
                    if (!existingAgent.isNullOrBlank() && existingAgent != agentId) {
                        SubagentSessionStore.releaseActive(conversationKey, record.subagentId)
                        controllerBinding.close()
                        return errorResult(
                            "AGENT_ID_MISMATCH",
                            "Subagent ${record.subagentId} 已绑定 agent_id=$existingAgent，不能再绑定 $agentId",
                        )
                    }
                    if (!SubagentSessionStore.bindSessionAgentId(conversationKey, record.subagentId, agentId, context)) {
                        SubagentSessionStore.releaseActive(conversationKey, record.subagentId)
                        controllerBinding.close()
                        return errorResult(
                            "AGENT_ID_MISMATCH",
                            "agent_id=$agentId 已属于另一个 Subagent，不能绑定到 ${record.subagentId}",
                        )
                    }
                    record = record.copy(agentId = agentId)
                }
                profile = SubagentProfile.resolve(
                    name = record.profileName,
                    catalog = SubagentProfileCatalog.listAll(),
                )
            } else {
                val catalog = SubagentProfileCatalog.listAll()
                val customRole = args.optString("role").trim()
                val customTools = args.optJSONArray("tools").toStringList()
                val resolvedProfile = SubagentProfile.resolve(
                    name = requestedType,
                    catalog = catalog,
                    customRole = customRole,
                    customTools = customTools,
                )
                profile = resolvedProfile
                val seedHistory = if (requestedFork) forkHistoryProvider() else emptyList()
                when (
                    val created = SubagentSessionStore.createNew(
                        context = context,
                        sessionScopeKey = conversationKey,
                        conversationId = conversationId,
                        parentRunId = parentRunId,
                        parentToolCallId = toolCall.id,
                        requestedName = requestedName.ifEmpty { null },
                        description = description,
                        prompt = rawPrompt,
                        readonly = requestedReadonly,
                        forked = requestedFork,
                        initialHistory = seedHistory,
                        controller = childController,
                        profileName = resolvedProfile.name,
                        agentId = agentId.ifEmpty { null },
                    )
                ) {
                    is SubagentSessionStore.CreateOutcome.Created -> {
                        record = created.record
                        activeHandle = created.handle
                    }
                    is SubagentSessionStore.CreateOutcome.InvalidName -> {
                        controllerBinding.close()
                        return errorResult(
                            "INVALID_SUBAGENT_NAME",
                            "子智能体名称 \"${created.requestedName}\" 无效：请使用 1~32 位小写字母、数字或连字符（-），以小写字母开头，且不能使用保留名 \"lead\"。",
                        )
                    }
                    is SubagentSessionStore.CreateOutcome.DuplicateName -> {
                        controllerBinding.close()
                        val hint = if (created.currentlyRunning) {
                            "名称为 \"${created.requestedName}\" 的子智能体当前正在运行中；如需并行启动新子任务请换用不同的 name。"
                        } else {
                            "当前会话已存在名为 \"${created.requestedName}\" 的子智能体；若要在此前上下文基础上继续推进请改传 resume=\"${created.requestedName}\"，若要开启全新独立子智能体请换用不同的 name。"
                        }
                        return errorResult("DUPLICATE_SUBAGENT_NAME", hint)
                    }
                    is SubagentSessionStore.CreateOutcome.DuplicateAgentId -> {
                        controllerBinding.close()
                        return errorResult(
                            "AGENT_ID_IN_USE",
                            "agent_id=${created.agentId} 已属于本会话的另一个 Subagent（${created.existingSubagentId}），请换一个标识；若要续接请直接传 resume 或仅传 agent_id。",
                        )
                    }
                }
            }
        } catch (throwable: Throwable) {
            controllerBinding.close()
            throw throwable
        }

        val subagentId = record.subagentId
        val effectiveReadonly = if (isResume && args.has("readonly")) {
            // 续接时只允许收紧为只读，不允许将原本只读实例中途提权为可写。
            record.readonly || requestedReadonly
        } else {
            record.readonly
        }
        val effectiveForked = record.forked
        // 本地档案名（explore/coder/gui/自定义角色）继续作为 subagent_type 对 UI 与续接保持兼容。
        val modeLabel = profile.name
        val boundAgentId = record.agentId.orEmpty()

        val settings = runCatching { settingsProvider() }.getOrDefault(SubagentSettings())
        val resolvedConfig = runCatching {
            configProvider(effectiveForked)
        }.getOrElse { throwable ->
            val message = throwable.message ?: "无法加载子智能体模型配置"
            SubagentSessionStore.settle(
                context = context,
                record = record.copy(readonly = effectiveReadonly),
                parentToolCallId = toolCall.id,
                description = description,
                prompt = rawPrompt,
                modelId = "",
                modelDisplayName = "",
                status = SubagentActivitySnapshot.STATUS_FAILED,
                stopReason = SubagentActivitySnapshot.STOP_PROVIDER_ERROR,
                updatedHistory = null,
                fullSteps = emptyList(),
                outputText = "",
                errorText = message,
                usage = null,
                totalToolSteps = 0,
                hasSensitiveReads = false,
            )
            SubagentSessionStore.releaseActive(conversationKey, subagentId)
            controllerBinding.close()
            return errorResult("SUBAGENT_CONFIG_ERROR", message)
        }

        val modelLabel = resolvedConfig.modelDisplayName.ifBlank { resolvedConfig.model }
        val stepBudget = when {
            requestedBudget > 0 -> requestedBudget.coerceIn(1, MAX_STEP_BUDGET)
            profile.guiAccess -> SubagentProfile.DEFAULT_GUI_STEP_BUDGET
            else -> 0
        }
        val actionLog = SubagentActionLog()
        var budgetExhausted = false
        var guiLeaseHeld = false
        if (profile.guiAccess) {
            if (!SubagentGuiLease.acquire()) {
                val message = "已有另一个 GUI Subagent 正在操作屏幕；屏幕操作必须串行，等它结束后再派发，或改派非 GUI 任务。"
                SubagentSessionStore.settle(
                    context = context,
                    record = record.copy(readonly = effectiveReadonly),
                    parentToolCallId = toolCall.id,
                    description = description,
                    prompt = rawPrompt,
                    modelId = resolvedConfig.model,
                    modelDisplayName = modelLabel,
                    status = SubagentActivitySnapshot.STATUS_FAILED,
                    stopReason = SubagentActivitySnapshot.STOP_PROVIDER_ERROR,
                    updatedHistory = null,
                    fullSteps = emptyList(),
                    outputText = "",
                    errorText = message,
                    usage = null,
                    totalToolSteps = 0,
                    hasSensitiveReads = false,
                )
                SubagentSessionStore.releaseActive(conversationKey, subagentId)
                controllerBinding.close()
                return errorResult("GUI_SUBAGENT_BUSY", message)
            }
            guiLeaseHeld = true
        }
        val tracker = StepTracker(
            subagentId = subagentId,
            modeLabel = modeLabel,
            description = description,
            prompt = rawPrompt.truncateWithEllipsis(MAX_SNAPSHOT_PROMPT_CHARS),
            model = modelLabel,
            resumed = isResume,
            readonly = effectiveReadonly,
            forked = effectiveForked,
            parentRunId = parentRunId,
            parentToolCallId = toolCall.id,
            sessionScopeKey = conversationKey,
        )

        var lastEmitNanos = 0L
        var lastEmittedJson: String? = null
        fun publishSnapshot(force: Boolean): String {
            val now = nanoTime()
            if (!force && lastEmittedJson != null && now - lastEmitNanos < PROGRESS_THROTTLE_NANOS) {
                return lastEmittedJson.orEmpty()
            }
            val encoded = tracker.wireSnapshot().encodeForWire()
            if (!force && encoded == lastEmittedJson) {
                return encoded
            }
            lastEmitNanos = now
            lastEmittedJson = encoded
            onProgress(
                AgentEvent.SubagentProgress(
                    round = parentRound,
                    toolCallId = toolCall.id,
                    subagentId = subagentId,
                    subagentType = modeLabel,
                    snapshotJson = encoded,
                ),
            )
            return encoded
        }

        publishSnapshot(force = true)

        val resourceScope = SubagentResourceScope(
            parentBrowserKey = conversationKey,
            parentRunId = parentRunId.ifBlank { conversationKey },
            subagentId = subagentId,
            isCancelled = { childController.isCancelled || parentController.isCancelled },
        )
        val resourceCancelBinding = childController.register(resourceScope::close)

        var permit: AutoCloseable? = null
        return try {
            permit = concurrencyPool.acquire(
                maxConcurrent = settings.effectiveMaxConcurrent,
                isCancelled = { childController.isCancelled || parentController.isCancelled },
                onQueued = {
                    tracker.markQueued()
                    publishSnapshot(force = true)
                },
            )
            tracker.markRunning()
            publishSnapshot(force = true)

            val capabilitiesSnapshot = capabilitiesProvider()
            val effectiveUserPrompt = if (isResume) {
                rawPrompt
            } else {
                SubagentContextEnvelope.wrapInitialPrompt(
                    subagentId = subagentId,
                    description = description,
                    prompt = rawPrompt,
                    readonly = effectiveReadonly,
                    forked = effectiveForked,
                    rootAvailable = capabilitiesSnapshot.rootAvailable,
                    terminalToolsEnabled = resolvedConfig.terminalTools,
                    executionContext = executionContext,
                )
            }

            val subagentConfig = resolvedConfig.copy(
                systemPrompt = buildString {
                    if (effectiveForked) {
                        append(resolvedConfig.systemPrompt)
                        append("\n\n")
                    }
                    append(profile.buildSystemPrompt())
                    if (intent.isNotEmpty()) {
                        append("\n\n本次意图与成功条件：").append(intent.take(MAX_INTENT_CHARS))
                    }
                    if (targetApp.isNotEmpty()) {
                        append("\n\n目标应用：").append(targetApp.take(MAX_TARGET_APP_CHARS))
                        append("。界面操作都应在这个应用内完成；需要系统对话框或其他应用时，操作完回到它。")
                    }
                },
                subagentTools = false,
                supportsSearchSuggestions = false,
            )
            val combinedToolFilter: (JSONArray) -> JSONArray = { sourceTools ->
                val profileFiltered = profile.filterTools(sourceTools)
                parentToolFilter?.invoke(profileFiltered) ?: profileFiltered
            }

            val scopedDelegate = scopedToolsFactory(subagentId, childController, resourceScope) ?: baseToolExecutor
            val guardedToolExecutor = AgentModelClient.ToolExecutor { subCall ->
                childController.throwIfCancelled()
                when {
                    // 本轮工具调用在进入执行器前已经计入步数，所以超出预算是从 max_steps+1 开始拦。
                    stepBudget > 0 && tracker.toolCount() > stepBudget -> {
                        budgetExhausted = true
                        AgentModelClient.ToolResult(
                            content = JSONObject()
                                .put("ok", false)
                                .put("code", "STEP_BUDGET_EXCEEDED")
                                .put("steps", tracker.toolCount())
                                .put("max_steps", stepBudget)
                                .put(
                                    "message",
                                    "已达本次步数上限（max_steps=$stepBudget），工具不再执行。" +
                                        "请立即用最终回复总结：已完成的操作、当前所在界面、未完成的事项。",
                                )
                                .toString(),
                        )
                    }

                    !profile.isToolAllowed(subCall.name) -> AgentModelClient.ToolResult(
                        content = JSONObject()
                            .put("ok", false)
                            .put("code", "SUBAGENT_TOOL_FORBIDDEN")
                            .put(
                                "message",
                                "当前 Subagent (${profile.name}) 不允许调用工具 ${subCall.name}",
                            )
                            .toString(),
                    )

                    else -> when (
                        val decision = SubagentToolGuard.evaluate(
                            toolName = subCall.name,
                            argumentsJson = subCall.argumentsJson,
                            readonly = effectiveReadonly,
                        )
                    ) {
                        ToolExecutionDecision.Allow ->
                            resourceScope.executeWithResourceGuards(subCall, scopedDelegate).also { result ->
                                actionLog.record(subCall.name, result.content)
                            }
                        is ToolExecutionDecision.Reject ->
                            AgentModelClient.ToolResult(
                                content = JSONObject()
                                    .put("ok", false)
                                    .put("code", decision.code)
                                    .put("message", decision.message)
                                    .toString(),
                            )
                    }
                }
            }

            val response = AgentModelClient.complete(
                config = subagentConfig,
                prompt = effectiveUserPrompt,
                toolExecutor = guardedToolExecutor,
                history = record.history,
                provider = providerFactory(resolvedConfig),
                runController = childController,
                skillContext = skillContext,
                memoryContext = memoryContext,
                roleplayContext = if (effectiveForked) roleplayContext else null,
                additionalTools = profile.filterTools(additionalToolsProvider?.invoke() ?: mcpTools),
                executionContext = executionContext,
                capabilitiesProvider = capabilitiesProvider,
                sessionId = if (effectiveForked) conversationKey else "$conversationKey-$subagentId",
                operationId = "${toolCall.id}-$subagentId",
                extraSystemContext = extraSystemContext,
                toolFilter = combinedToolFilter,
                toolResultSpillRoot = toolResultSpillRoot,
                onEvent = { childEvent ->
                    val force = tracker.onChildEvent(childEvent)
                    publishSnapshot(force = force)
                },
            )

            val updatedHistory = record.history +
                AgentModelClient.buildUserHistoryMessage(effectiveUserPrompt, emptyList()) +
                response.transcript
            val stopReason = if (budgetExhausted) {
                SubagentActivitySnapshot.STOP_MAX_STEPS
            } else {
                SubagentActivitySnapshot.STOP_COMPLETED
            }
            tracker.markCompleted(response.content, stopReason)
            SubagentSessionStore.settle(
                context = context,
                record = record.copy(readonly = effectiveReadonly, agentId = boundAgentId.ifEmpty { null }),
                parentToolCallId = toolCall.id,
                description = description,
                prompt = rawPrompt,
                modelId = resolvedConfig.model,
                modelDisplayName = modelLabel,
                status = SubagentActivitySnapshot.STATUS_COMPLETED,
                stopReason = stopReason,
                updatedHistory = updatedHistory,
                fullSteps = tracker.fullSteps(),
                outputText = response.content,
                errorText = null,
                usage = tracker.currentUsage(),
                totalToolSteps = tracker.toolCount(),
                hasSensitiveReads = false,
            )
            val terminalSnapshot = publishSnapshot(force = true)

            val backgroundJobs = resourceScope.startedTerminalJobIds()
            val resultJson = buildCompletedResultJson(
                subagentId = subagentId,
                modeLabel = modeLabel,
                resumed = isResume,
                readonly = effectiveReadonly,
                forked = effectiveForked,
                description = description,
                modelLabel = modelLabel,
                stopReason = stopReason,
                toolCalls = tracker.toolCount(),
                summary = response.content,
                startedJobs = backgroundJobs,
            ).also {
                putContract(it, boundAgentId, intent, targetApp, tracker, stepBudget, budgetExhausted, actionLog)
            }.toString()
            AgentModelClient.ToolResult(
                content = resultJson,
                command = terminalSnapshot,
            )
        } catch (throwable: Throwable) {
            val userStoppedSingle = activeHandle.userCancelled.get() && !parentController.isCancelled
            val parentCancelled = parentController.isCancelled
            val cancelled = parentCancelled ||
                userStoppedSingle ||
                childController.isCancelled ||
                throwable is AgentRunCancelledException

            val partialTranscript = (throwable as? AgentModelExecutionException)?.transcript
            val updatedHistory = partialTranscript?.let { transcript ->
                val savedPrompt = if (isResume) rawPrompt else "[$description]\n$rawPrompt"
                record.history +
                    AgentModelClient.buildUserHistoryMessage(savedPrompt, emptyList()) +
                    transcript
            }
            val partialText = tracker.partialOutput()
            val stopReason = classifyFailureStopReason(
                throwable = throwable,
                userStoppedSingle = userStoppedSingle,
                parentCancelled = parentCancelled,
                cancelled = cancelled,
            )
            val errorMessage = when {
                userStoppedSingle -> AppStrings.get(R.string.subagent_status_stopped, "已停止")
                cancelled -> AppStrings.get(R.string.subagent_status_stopped, "已停止")
                else -> throwable.message ?: throwable.javaClass.simpleName
            }
            if (cancelled) {
                tracker.markCancelled(partialText, stopReason)
            } else {
                tracker.markFailed(errorMessage, partialText, stopReason)
            }

            SubagentSessionStore.settle(
                context = context,
                record = record.copy(readonly = effectiveReadonly, agentId = boundAgentId.ifEmpty { null }),
                parentToolCallId = toolCall.id,
                description = description,
                prompt = rawPrompt,
                modelId = resolvedConfig.model,
                modelDisplayName = modelLabel,
                status = if (cancelled) {
                    SubagentActivitySnapshot.STATUS_CANCELLED
                } else {
                    SubagentActivitySnapshot.STATUS_FAILED
                },
                stopReason = stopReason,
                updatedHistory = updatedHistory,
                fullSteps = tracker.fullSteps(),
                outputText = partialText,
                errorText = errorMessage,
                usage = tracker.currentUsage(),
                totalToolSteps = tracker.toolCount(),
                hasSensitiveReads = false,
            )
            val terminalSnapshot = publishSnapshot(force = true)

            if (parentCancelled) {
                throw AgentRunCancelledException()
            }

            val resultJson = buildFailedResultJson(
                subagentId = subagentId,
                modeLabel = modeLabel,
                resumed = isResume,
                readonly = effectiveReadonly,
                forked = effectiveForked,
                description = description,
                modelLabel = modelLabel,
                cancelled = cancelled,
                userStoppedSingle = userStoppedSingle,
                stopReason = stopReason,
                errorMessage = errorMessage,
                partialOutput = partialText,
                toolCalls = tracker.toolCount(),
            ).also {
                putContract(it, boundAgentId, intent, targetApp, tracker, stepBudget, budgetExhausted, actionLog)
            }.toString()
            AgentModelClient.ToolResult(
                content = resultJson,
                command = terminalSnapshot,
            )
        } finally {
            closeQuietly("permit") { permit?.close() }
            closeQuietly("resource_cancel_binding") { resourceCancelBinding.close() }
            closeQuietly("resource_scope") { resourceScope.close() }
            closeQuietly("controller_binding") { controllerBinding.close() }
            if (guiLeaseHeld) runCatching { SubagentGuiLease.release() }
            SubagentSessionStore.releaseActive(conversationKey, subagentId)
        }
    }

    private fun putContract(
        target: JSONObject,
        agentId: String,
        intent: String,
        targetApp: String,
        tracker: StepTracker,
        stepBudget: Int,
        budgetExhausted: Boolean,
        actionLog: SubagentActionLog,
    ): JSONObject {
        if (agentId.isNotEmpty()) target.put("agent_id", agentId)
        if (intent.isNotEmpty()) target.put("intent", intent.take(MAX_INTENT_CHARS))
        if (targetApp.isNotEmpty()) target.put("target_app", targetApp)
        target.put("steps", tracker.toolCount())
        if (stepBudget > 0) target.put("max_steps", stepBudget)
        if (budgetExhausted) target.put("budget_exhausted", true)
        actionLog.putInto(target)
        return target
    }

    private inline fun closeQuietly(tag: String, block: () -> Unit) {
        runCatching(block).onFailure { err ->
            AndroidAgentLogger.warn("Subagent cleanup failed: resource=$tag type=${err.javaClass.simpleName}")
        }
    }

    private fun buildCompletedResultJson(
        subagentId: String,
        modeLabel: String,
        resumed: Boolean,
        readonly: Boolean,
        forked: Boolean,
        description: String,
        modelLabel: String,
        stopReason: String,
        toolCalls: Int,
        summary: String,
        startedJobs: List<String>,
    ): JSONObject = JSONObject()
        .put("ok", true)
        .put("subagent_id", subagentId)
        .put("subagent_type", modeLabel)
        .put("resumed", resumed)
        .put("readonly", readonly)
        .put("forked", forked)
        .put("description", description)
        .put("model", modelLabel)
        .put("status", SubagentActivitySnapshot.STATUS_COMPLETED)
        .put("stop_reason", stopReason)
        .put("tool_calls", toolCalls)
        .put("summary", summary)
        .apply {
            if (startedJobs.isNotEmpty()) {
                put("started_background_jobs", JSONArray(startedJobs))
            }
            if (stopReason == SubagentActivitySnapshot.STOP_MAX_STEPS) {
                put(
                    "notice",
                    "该子智能体已触达单次步数上限（max_steps）并输出阶段交接；若仍有关键步骤未完成，可通过 resume 续接继续推进。",
                )
            } else if (stopReason == SubagentActivitySnapshot.STOP_REPEAT_BREAKER) {
                put(
                    "notice",
                    "该子智能体因连续重复相同工具调用触发防空转收尾（repeat_breaker）；如需继续，请在 resume 时补充缺失输入或明确更换执行路径。",
                )
            }
            put(
                "resume_hint",
                "如需在此子智能体已有上下文基础上继续追问或深挖，可调用 subagent(resume=\"$subagentId\", description=\"...\", prompt=\"...\")。",
            )
        }

    private fun buildFailedResultJson(
        subagentId: String,
        modeLabel: String,
        resumed: Boolean,
        readonly: Boolean,
        forked: Boolean,
        description: String,
        modelLabel: String,
        cancelled: Boolean,
        userStoppedSingle: Boolean,
        stopReason: String,
        errorMessage: String,
        partialOutput: String,
        toolCalls: Int,
    ): JSONObject = JSONObject()
        .put("ok", false)
        .put(
            "code",
            when {
                userStoppedSingle -> "SUBAGENT_STOPPED_BY_USER"
                cancelled -> "SUBAGENT_CANCELLED"
                else -> "SUBAGENT_FAILED"
            },
        )
        .put("subagent_id", subagentId)
        .put("subagent_type", modeLabel)
        .put("resumed", resumed)
        .put("readonly", readonly)
        .put("forked", forked)
        .put("description", description)
        .put("model", modelLabel)
        .put(
            "status",
            if (cancelled) {
                SubagentActivitySnapshot.STATUS_CANCELLED
            } else {
                SubagentActivitySnapshot.STATUS_FAILED
            },
        )
        .put("stop_reason", stopReason)
        .put("tool_calls", toolCalls)
        .put("message", errorMessage)
        .apply {
            if (partialOutput.isNotBlank()) {
                put("partial_output", partialOutput)
            }
            if (userStoppedSingle) {
                // 用户主动停止单实例时故意不提供 resume_hint，避免主模型违背用户意图自动重启。
                put(
                    "next_step",
                    "用户已手动停止该子智能体（$subagentId）。请尊重用户意图，结合现有信息直接回复，除非用户再次要求，否则不要重启或重试该子任务。",
                )
            } else if (!cancelled) {
                val guidance = when (stopReason) {
                    SubagentActivitySnapshot.STOP_CONTENT_FILTER ->
                        "上游服务商内容审核拦截了该子任务输出；请勿原样 resume，建议改写拆分任务或由主 Agent 直接处理。"
                    SubagentActivitySnapshot.STOP_MAX_TOKENS ->
                        "子任务单轮输出达到长度上限；可调用 subagent(resume=\"$subagentId\", description=\"$description\", prompt=\"请精简输出未完结论\") 续接。"
                    else ->
                        "可调用 subagent(resume=\"$subagentId\", description=\"$description\", prompt=\"继续完成未完部分\") 恢复执行，或由主 Agent 直接接手。"
                }
                put("next_step", guidance)
                if (stopReason != SubagentActivitySnapshot.STOP_CONTENT_FILTER) {
                    put(
                        "resume_hint",
                        "subagent(resume=\"$subagentId\", description=\"$description\", prompt=\"继续完成未完部分\")",
                    )
                }
            }
        }

    private fun classifyFailureStopReason(
        throwable: Throwable,
        userStoppedSingle: Boolean,
        parentCancelled: Boolean,
        cancelled: Boolean,
    ): String {
        if (userStoppedSingle) return SubagentActivitySnapshot.STOP_USER_CANCELLED
        if (parentCancelled || cancelled) return SubagentActivitySnapshot.STOP_PARENT_CANCELLED
        val modelFailure = (throwable as? AgentModelExecutionException)?.cause as? AgentModelFailure
            ?: (throwable as? AgentModelFailure)
        return when (modelFailure?.code) {
            "MODEL_OUTPUT_LIMIT" -> SubagentActivitySnapshot.STOP_MAX_TOKENS
            "MODEL_CONTENT_FILTER" -> SubagentActivitySnapshot.STOP_CONTENT_FILTER
            else -> SubagentActivitySnapshot.STOP_PROVIDER_ERROR
        }
    }

    fun executeProfileManagement(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        parentController.throwIfCancelled()
        val args = runCatching { JSONObject(toolCall.argumentsJson) }.getOrNull()
            ?: return errorResult("INVALID_ARGUMENTS", "subagent_profile 参数必须是合法的 JSON 对象")
        return when (val action = args.optString("action").trim().lowercase()) {
            "list" -> {
                val query = args.optString("query").trim().lowercase()
                val group = args.optString("group").trim()
                val limit = args.optInt("limit", DEFAULT_LIST_LIMIT).coerceIn(1, MAX_LIST_LIMIT)
                val offset = args.optInt("offset", 0).coerceAtLeast(0)
                val matched = SubagentProfileCatalog.listAll()
                    .filter { profile ->
                        (group.isEmpty() || profile.group == group) &&
                            (query.isEmpty() || profile.matchesQuery(query))
                    }
                val page = matched.drop(offset).take(limit)
                val items = JSONArray().also { array ->
                    page.forEach { profile ->
                        array.put(
                            JSONObject()
                                .put("name", profile.name)
                                .put("builtin", profile.builtin)
                                .put("description", profile.summary)
                                .put("when_to_use", profile.whenToUse)
                                .put("tools", JSONArray(profile.toolHighlights))
                                .apply {
                                    profile.group?.let { put("group", it) }
                                    profile.roleName?.let { put("role_name", it) }
                                },
                        )
                    }
                }
                AgentModelClient.ToolResult(
                    content = JSONObject()
                        .put("ok", true)
                        .put("action", "list")
                        .put("agents_dir", SubagentProfileCatalog.defaultAgentsDir().absolutePath)
                        .put("total", matched.size)
                        .put("returned", page.size)
                        .put("offset", offset)
                        .put("profiles", items)
                        .toString(),
                )
            }

            "get" -> {
                val name = args.optString("name").trim().lowercase()
                if (name.isEmpty()) return errorResult("INVALID_ARGUMENTS", "get 需要提供 name")
                val profile = SubagentProfileCatalog.get(name)
                    ?: return errorResult("SUBAGENT_NOT_FOUND", "未找到 Subagent Profile：$name")
                AgentModelClient.ToolResult(
                    content = JSONObject()
                        .put("ok", true)
                        .put("action", "get")
                        .put("name", profile.name)
                        .put("builtin", profile.builtin)
                        .put("description", profile.summary)
                        .put("when_to_use", profile.whenToUse)
                        .put("tools", JSONArray(profile.toolHighlights))
                        .put("disallowed_tools", JSONArray(profile.disallowedTools.toList()))
                        .put("prompt", profile.roleInstruction)
                        .apply {
                            profile.group?.let { put("group", it) }
                            profile.roleName?.let { put("role_name", it) }
                            profile.filePath?.let { put("file_path", it) }
                        }
                        .toString(),
                )
            }

            "save" -> {
                val name = args.optString("name").trim().lowercase()
                val description = args.optString("description").trim()
                val whenToUse = args.optString("when_to_use").trim()
                val prompt = args.optString("prompt").trim()
                val tools = args.optJSONArray("tools").toStringList()
                val disallowedTools = args.optJSONArray("disallowed_tools").toStringList()
                runCatching {
                    SubagentProfileCatalog.saveCustomProfile(
                        name = name,
                        description = description,
                        whenToUse = whenToUse,
                        tools = tools,
                        disallowedTools = disallowedTools,
                        prompt = prompt,
                    )
                }.fold(
                    onSuccess = { saved ->
                        AgentModelClient.ToolResult(
                            content = JSONObject()
                                .put("ok", true)
                                .put("action", "save")
                                .put("name", saved.name)
                                .put("description", saved.summary)
                                .put("tools", JSONArray(saved.toolHighlights))
                                .put("file_path", saved.filePath.orEmpty())
                                .put("message", "已保存自定义 Subagent \"${saved.name}\"，现在可直接通过 subagent(subagent_type=\"${saved.name}\", ...) 调用。")
                                .toString(),
                        )
                    },
                    onFailure = { error ->
                        errorResult("SUBAGENT_SAVE_FAILED", error.message ?: "保存自定义 Subagent 失败")
                    },
                )
            }

            "delete" -> {
                val name = args.optString("name").trim().lowercase()
                if (name.isEmpty()) return errorResult("INVALID_ARGUMENTS", "delete 需要提供 name")
                if (name in SubagentProfile.BUILTIN_NAMES) {
                    return errorResult("BUILTIN_SUBAGENT_IMMUTABLE", "内置 Subagent ($name) 不可删除")
                }
                val deleted = SubagentProfileCatalog.deleteCustomProfile(name)
                if (!deleted) {
                    return errorResult("SUBAGENT_NOT_FOUND", "未找到可删除的自定义 Subagent：$name")
                }
                AgentModelClient.ToolResult(
                    content = JSONObject()
                        .put("ok", true)
                        .put("action", "delete")
                        .put("name", name)
                        .toString(),
                )
            }

            else -> errorResult("INVALID_ARGUMENTS", "未知的 action：$action（可选：list, get, save, delete）")
        }
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length())
            .mapNotNull { optString(it)?.trim()?.takeIf(String::isNotEmpty) }
    }

    private fun errorResult(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .toString(),
        )

    /**
     * 进程级子分身公平排队信号量池。
     *
     * 支持运行时按最新的 `maxConcurrent` 设置动态伸缩许可上限，超额调用进入 FIFO 等待队列而非报错失败。
     */
    internal class SubagentConcurrencyPool {
        private val lock = ReentrantLock()
        private val condition = lock.newCondition()
        private val waiters = ArrayDeque<Any>()
        private var activeCount = 0

        fun acquire(
            maxConcurrent: Int,
            isCancelled: () -> Boolean,
            onQueued: () -> Unit = {},
        ): AutoCloseable {
            val limit = maxConcurrent.coerceAtLeast(1)
            val fastAcquired = lock.withLock {
                if (isCancelled()) throw AgentRunCancelledException()
                if (activeCount < limit && waiters.isEmpty()) {
                    activeCount += 1
                    true
                } else {
                    false
                }
            }
            if (fastAcquired) {
                return PermitRelease()
            }

            onQueued()
            val token = Any()
            lock.withLock {
                waiters.addLast(token)
            }
            var acquired = false
            try {
                lock.withLock {
                    while (true) {
                        if (isCancelled()) {
                            waiters.remove(token)
                            condition.signalAll()
                            throw AgentRunCancelledException()
                        }
                        if (waiters.peekFirst() === token && activeCount < limit) {
                            waiters.removeFirst()
                            activeCount += 1
                            acquired = true
                            condition.signalAll()
                            break
                        }
                        condition.await(150L, TimeUnit.MILLISECONDS)
                    }
                }
                return PermitRelease()
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                lock.withLock {
                    waiters.remove(token)
                    if (acquired) {
                        activeCount = (activeCount - 1).coerceAtLeast(0)
                    }
                    condition.signalAll()
                }
                throw AgentRunCancelledException()
            }
        }

        private inner class PermitRelease : AutoCloseable {
            private var released = false

            override fun close() {
                lock.withLock {
                    if (released) return
                    released = true
                    activeCount = (activeCount - 1).coerceAtLeast(0)
                    condition.signalAll()
                }
            }
        }
    }

    private class StepTracker(
        private val subagentId: String,
        private val modeLabel: String,
        private val description: String,
        private val prompt: String,
        private val model: String,
        private val resumed: Boolean,
        private val readonly: Boolean,
        private val forked: Boolean,
        private val parentRunId: String,
        private val parentToolCallId: String,
        private val sessionScopeKey: String,
    ) {
        private val lock = Any()
        private val steps = mutableListOf<SubagentStepSnapshot>()
        private var totalToolSteps = 0
        private var status = SubagentActivitySnapshot.STATUS_RUNNING
        private var stopReason = ""
        private var currentAction = AppStrings.get(R.string.subagent_i18n_action_thinking, "正在思考…")
        private val roundTexts = linkedMapOf<Int, StringBuilder>()
        private var finalOutput = ""
        private var errorText: String? = null
        private var latestTurnUsage: AgentTokenUsage? = null
        private var pendingStepUsage: AgentTokenUsage? = null
        private var compactionInputTokens = 0
        private var compactionCachedTokens = 0
        private var compactionCacheWriteTokens = 0
        private var compactionOutputTokens = 0
        private var compactionReasoningTokens = 0
        private var compactionLlmMs = 0L

        fun markQueued() = synchronized(lock) {
            status = SubagentActivitySnapshot.STATUS_QUEUED
            currentAction = AppStrings.get(R.string.subagent_status_queued, "排队等待执行…")
        }

        fun markRunning() = synchronized(lock) {
            if (status == SubagentActivitySnapshot.STATUS_QUEUED) {
                status = SubagentActivitySnapshot.STATUS_RUNNING
                currentAction = AppStrings.get(R.string.subagent_i18n_action_thinking, "正在思考…")
            }
        }

        fun onChildEvent(event: AgentEvent): Boolean = synchronized(lock) {
            when (event) {
                is AgentEvent.RoundStarted -> {
                    status = SubagentActivitySnapshot.STATUS_RUNNING
                    pendingStepUsage = null
                    currentAction = if (event.round <= 1) {
                        AppStrings.get(R.string.subagent_i18n_action_thinking, "正在思考…")
                    } else {
                        AppStrings.get(R.string.subagent_i18n_action_thinking_round, "第 %1\$d 轮思考…", event.round)
                    }
                    true
                }

                is AgentEvent.AssistantBlockDelta -> when (event.kind) {
                    AgentEvent.AssistantBlockKind.THINKING -> {
                        val stepId = "thinking-${event.round}-${event.index}"
                        val existingIndex = steps.indexOfFirst { it.id == stepId }
                        if (existingIndex >= 0) {
                            val current = steps[existingIndex]
                            steps[existingIndex] = current.copy(
                                detail = (current.detail + event.delta).takeLastUtf16Safe(MAX_STEP_DETAIL_CHARS),
                                status = SubagentStepSnapshot.STATUS_RUNNING,
                            )
                        } else {
                            appendStepBounded(
                                SubagentStepSnapshot(
                                    id = stepId,
                                    kind = SubagentStepSnapshot.KIND_THINKING,
                                    title = AppStrings.get(R.string.subagent_i18n_step_thinking, "思考"),
                                    detail = event.delta.takeLastUtf16Safe(MAX_STEP_DETAIL_CHARS),
                                    status = SubagentStepSnapshot.STATUS_RUNNING,
                                ),
                            )
                        }
                        currentAction = AppStrings.get(R.string.subagent_i18n_action_thinking, "正在思考…")
                        false
                    }

                    AgentEvent.AssistantBlockKind.TEXT -> {
                        roundTexts.getOrPut(event.round) { StringBuilder() }.append(event.delta)
                        currentAction = AppStrings.get(R.string.subagent_i18n_action_summarizing, "正在整理汇报…")
                        false
                    }

                    AgentEvent.AssistantBlockKind.TOOL_CALL -> false
                }

                is AgentEvent.AssistantBlockEnd -> when (event.kind) {
                    AgentEvent.AssistantBlockKind.THINKING -> {
                        val stepId = "thinking-${event.round}-${event.index}"
                        val existingIndex = steps.indexOfFirst { it.id == stepId }
                        if (existingIndex >= 0) {
                            val current = steps[existingIndex]
                            steps[existingIndex] = current.copy(
                                detail = (event.replacementContent ?: current.detail)
                                    .trim()
                                    .takeLastUtf16Safe(MAX_STEP_DETAIL_CHARS),
                                status = SubagentStepSnapshot.STATUS_SUCCESS,
                            )
                        }
                        true
                    }

                    AgentEvent.AssistantBlockKind.TEXT -> {
                        if (event.replacementContent != null) {
                            roundTexts[event.round] = StringBuilder(event.replacementContent)
                        }
                        true
                    }

                    AgentEvent.AssistantBlockKind.TOOL_CALL -> false
                }

                is AgentEvent.ToolStarted -> {
                    finishRunningThinkingSteps()
                    val stepId = "tool-${event.round}-${event.toolCallId}"
                    val title = event.argsPreview.ifBlank { event.name }
                    val readableCommand = FileActivityPayload.decode(event.command)?.oneLineSummary()
                        ?: event.command?.trim().orEmpty()
                    val detail = readableCommand.takeUtf16Safe(MAX_STEP_DETAIL_CHARS)
                    if (steps.none { it.id == stepId }) {
                        totalToolSteps += 1
                        appendStepBounded(
                            SubagentStepSnapshot(
                                id = stepId,
                                kind = SubagentStepSnapshot.KIND_TOOL,
                                title = title,
                                detail = detail,
                                status = SubagentStepSnapshot.STATUS_RUNNING,
                                toolName = event.name,
                            ),
                        )
                    }
                    currentAction = title
                    true
                }

                is AgentEvent.ToolFinished -> {
                    val stepId = "tool-${event.round}-${event.toolCallId}"
                    val existingIndex = steps.indexOfLast { it.id == stepId }
                    val stepStatus = if (event.success == false) {
                        SubagentStepSnapshot.STATUS_FAILED
                    } else {
                        SubagentStepSnapshot.STATUS_SUCCESS
                    }
                    if (existingIndex >= 0) {
                        val current = steps[existingIndex]
                        val headDetail = FileActivityPayload.decode(event.command)?.oneLineSummary()
                            ?.takeIf { it.isNotBlank() }
                            ?: current.detail.takeIf { it.isNotBlank() }
                        val combinedDetail = listOfNotNull(
                            headDetail,
                            event.resultSummary.trim().takeIf { it.isNotBlank() },
                        ).joinToString("\n").takeUtf16Safe(MAX_STEP_DETAIL_CHARS)
                        steps[existingIndex] = current.copy(
                            status = stepStatus,
                            detail = combinedDetail,
                        )
                    }
                    currentAction = AppStrings.get(R.string.subagent_i18n_action_analyzing, "正在分析结果…")
                    true
                }

                is AgentEvent.UsageReceived -> {
                    if (event.usage.stepCount != null) {
                        latestTurnUsage = event.usage
                        pendingStepUsage = null
                    } else {
                        pendingStepUsage = event.usage
                    }
                    false
                }

                is AgentEvent.ContextCompaction -> {
                    if (event.phase == AgentEvent.ContextCompaction.PHASE_COMPLETED) {
                        event.usage?.let { usage ->
                            compactionInputTokens += usage.inputTokens ?: 0
                            compactionCachedTokens += usage.cachedTokens ?: 0
                            compactionCacheWriteTokens += usage.cacheWriteTokens ?: 0
                            compactionOutputTokens += usage.outputTokens ?: 0
                            compactionReasoningTokens += usage.reasoningTokens ?: 0
                            compactionLlmMs += usage.llmMs ?: 0L
                        }
                    }
                    false
                }

                else -> false
            }
        }

        fun markCompleted(content: String, reason: String) = synchronized(lock) {
            finishRunningThinkingSteps()
            status = SubagentActivitySnapshot.STATUS_COMPLETED
            stopReason = reason
            finalOutput = content.trim().takeUtf16Safe(MAX_PERSISTED_OUTPUT_CHARS)
            val tools = toolCount()
            currentAction = if (tools > 0) {
                AppStrings.get(R.string.subagent_completed_with_tools, "完成 · %1\$d 次工具调用", tools)
            } else {
                AppStrings.get(R.string.subagent_status_completed, "完成")
            }
        }

        fun markFailed(error: String, partial: String, reason: String) = synchronized(lock) {
            finishAllRunningSteps(SubagentStepSnapshot.STATUS_FAILED)
            status = SubagentActivitySnapshot.STATUS_FAILED
            stopReason = reason
            errorText = error.takeUtf16Safe(1_000)
            if (partial.isNotBlank()) finalOutput = partial.takeUtf16Safe(MAX_PARTIAL_OUTPUT_CHARS)
            currentAction = error.lineSequence().firstOrNull()?.takeUtf16Safe(80)
                ?: AppStrings.get(R.string.subagent_i18n_action_failed, "执行失败")
        }

        fun markCancelled(partial: String, reason: String) = synchronized(lock) {
            finishAllRunningSteps(SubagentStepSnapshot.STATUS_FAILED)
            status = SubagentActivitySnapshot.STATUS_CANCELLED
            stopReason = reason
            val stopped = AppStrings.get(R.string.subagent_status_stopped, "已停止")
            errorText = stopped
            if (partial.isNotBlank()) finalOutput = partial.takeUtf16Safe(MAX_PARTIAL_OUTPUT_CHARS)
            currentAction = stopped
        }

        fun partialOutput(): String = synchronized(lock) {
            if (finalOutput.isNotBlank()) return finalOutput.takeLastUtf16Safe(MAX_PARTIAL_OUTPUT_CHARS)
            val streamed = roundTexts.values
                .map { it.toString().trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n\n")
                .takeLastUtf16Safe(MAX_PARTIAL_OUTPUT_CHARS)
            if (streamed.isNotBlank()) return streamed
            val completedTools = steps.filter {
                it.kind == SubagentStepSnapshot.KIND_TOOL && it.status == SubagentStepSnapshot.STATUS_SUCCESS
            }.takeLast(8)
            if (completedTools.isEmpty()) return ""
            buildString {
                appendLine("[已完成步骤记录]")
                completedTools.forEach { step ->
                    append("- ").append(step.title.ifBlank { step.toolName })
                    if (step.detail.isNotBlank()) {
                        append(": ").append(step.detail.lineSequence().firstOrNull().orEmpty().takeUtf16Safe(160))
                    }
                    appendLine()
                }
            }.trim().takeLastUtf16Safe(MAX_PARTIAL_OUTPUT_CHARS)
        }

        fun toolCount(): Int = synchronized(lock) { totalToolSteps }

        fun fullSteps(): List<SubagentStepSnapshot> = synchronized(lock) { steps.toList() }

        fun currentUsage(): SubagentUsageSnapshot? = synchronized(lock) { buildUsageSnapshotLocked() }

        fun wireSnapshot(): SubagentActivitySnapshot = synchronized(lock) {
            val liveOutput = if (finalOutput.isNotBlank()) {
                finalOutput.takeUtf16Safe(MAX_WIRE_OUTPUT_CHARS)
            } else {
                roundTexts.values.lastOrNull()?.toString()?.trim().orEmpty().takeLastUtf16Safe(MAX_WIRE_OUTPUT_CHARS)
            }
            val retainedSteps = steps.takeLast(MAX_WIRE_STEPS)
            SubagentActivitySnapshot(
                subagentId = subagentId,
                subagentType = modeLabel,
                description = description,
                prompt = prompt,
                model = model,
                resumed = resumed,
                readonly = readonly,
                forked = forked,
                status = status,
                stopReason = stopReason,
                currentAction = currentAction,
                steps = retainedSteps,
                output = liveOutput,
                error = errorText,
                usage = buildUsageSnapshotLocked(),
                totalToolSteps = totalToolSteps,
                omittedSteps = (steps.size - retainedSteps.size).coerceAtLeast(0),
                parentRunId = parentRunId,
                parentToolCallId = parentToolCallId,
                sessionScopeKey = sessionScopeKey,
            )
        }

        private fun appendStepBounded(step: SubagentStepSnapshot) {
            if (steps.size >= MAX_PERSISTED_STEPS) {
                steps.removeAt(0)
            }
            steps += step
        }

        private fun buildUsageSnapshotLocked(): SubagentUsageSnapshot? {
            val settled = latestTurnUsage
            val pending = pendingStepUsage
            val totalInput = (settled?.inputTokens ?: 0) + (pending?.inputTokens ?: 0) + compactionInputTokens
            val totalCached = (settled?.cachedTokens ?: 0) + (pending?.cachedTokens ?: 0) + compactionCachedTokens
            val totalCacheWrite = (settled?.cacheWriteTokens ?: 0) + (pending?.cacheWriteTokens ?: 0) + compactionCacheWriteTokens
            val totalOutput = (settled?.outputTokens ?: 0) + (pending?.outputTokens ?: 0) + compactionOutputTokens
            val totalReasoning = (settled?.reasoningTokens ?: 0) + (pending?.reasoningTokens ?: 0) + compactionReasoningTokens
            val totalLlmMs = (settled?.llmMs ?: 0L) + (pending?.llmMs ?: 0L) + compactionLlmMs
            return if (
                totalInput > 0 || totalCached > 0 || totalCacheWrite > 0 || totalOutput > 0 || totalLlmMs > 0L
            ) {
                SubagentUsageSnapshot(
                    inputTokens = totalInput,
                    cachedTokens = totalCached,
                    cacheWriteTokens = totalCacheWrite,
                    outputTokens = totalOutput,
                    reasoningTokens = totalReasoning,
                    llmMs = totalLlmMs,
                )
            } else {
                null
            }
        }

        private fun finishRunningThinkingSteps() {
            for (index in steps.indices) {
                val step = steps[index]
                if (step.kind == SubagentStepSnapshot.KIND_THINKING &&
                    step.status == SubagentStepSnapshot.STATUS_RUNNING
                ) {
                    steps[index] = step.copy(status = SubagentStepSnapshot.STATUS_SUCCESS)
                }
            }
        }

        private fun finishAllRunningSteps(terminalStatus: String) {
            for (index in steps.indices) {
                val step = steps[index]
                if (step.status == SubagentStepSnapshot.STATUS_RUNNING) {
                    steps[index] = step.copy(status = terminalStatus)
                }
            }
        }
    }

    companion object {
        private val GLOBAL_CONCURRENCY_POOL = SubagentConcurrencyPool()

        private const val PROGRESS_THROTTLE_NANOS = 200_000_000L
        private const val MAX_SNAPSHOT_PROMPT_CHARS = 4_000
        private const val MAX_STEP_DETAIL_CHARS = 2_000
        private const val MAX_WIRE_OUTPUT_CHARS = 12_000
        private const val MAX_PARTIAL_OUTPUT_CHARS = 16_000
        private const val MAX_PERSISTED_OUTPUT_CHARS = 64_000
        private const val MAX_WIRE_STEPS = 48
        private const val MAX_PERSISTED_STEPS = 256
        private const val MAX_STEP_BUDGET = 120
        private const val DEFAULT_LIST_LIMIT = 20
        private const val MAX_LIST_LIMIT = 50
        private const val MAX_INTENT_CHARS = 2_000
        private const val MAX_TARGET_APP_CHARS = 200
        private val AGENT_ID_PATTERN = Regex("^[a-z0-9_-]{1,48}$")
    }
}
