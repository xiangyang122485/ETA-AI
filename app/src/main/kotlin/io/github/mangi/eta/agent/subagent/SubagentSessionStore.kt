package io.github.mangi.eta.agent.subagent

import android.content.Context
import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.SubagentSessionEntity
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * 子分身持久化状态与活跃运行句柄中心。
 *
 * - 活跃期仅在内存中登记 [ActiveHandle]，支持按单实例精确停止且不影响同轮其他子分身；
 * - 结算后将完整脱敏 Transcript、未裁剪步骤列表与用量落入 Room `subagent_sessions` 并释放内存（空闲零内存驻留）；
 * - 续接（`resume`）优先从 Room 冷恢复；无 Android `Context` 的纯内存单测自动走有界内存回退。
 */
internal object SubagentSessionStore {
    const val RESERVED_ROOT_NAME = "lead"
    private const val MAX_MEMORY_SCOPES = 16
    private const val MAX_MEMORY_AGENTS_PER_SCOPE = 24
    private const val MAX_HISTORY_MESSAGES_PER_AGENT = 64
    private const val EPHEMERAL_TTL_MS = 24L * 60L * 60L * 1_000L
    // 限制 1~32 位小写字母开头的短横线标识符，避免与 36 位 UUID 混淆并保持终端/面板展示紧凑。
    private val SUBAGENT_NAME_REGEX = Regex("^[a-z][a-z0-9-]{0,31}$")
    private val SUBAGENT_SEQ_REGEX = Regex("^(?:agent-|sub_)(\\d+)$")

    fun isValidSubagentName(name: String): Boolean =
        name != RESERVED_ROOT_NAME && SUBAGENT_NAME_REGEX.matches(name)

    /** 当前内存中运行中的子代理会话摘要；只读，不触发 Room 冷加载。 */
    fun activeSummaries(): List<ActiveSessionSummary> = synchronized(lock) {
        activeHandles.values.map { handle ->
            ActiveSessionSummary(
                subagentId = handle.subagentId,
                sessionScopeKey = handle.sessionScopeKey,
                parentRunId = handle.parentRunId,
                parentToolCallId = handle.parentToolCallId,
                agentId = handle.agentId,
                running = true,
            )
        }
    }

    data class SessionRecord(
        val subagentId: String,
        val sessionScopeKey: String,
        val conversationId: String?,
        val readonly: Boolean,
        val forked: Boolean,
        val modelId: String = "",
        val modelDisplayName: String = "",
        val history: List<AgentModelClient.ConversationMessage> = emptyList(),
        val hasSensitiveReads: Boolean = false,
        val createdAt: Long = System.currentTimeMillis(),
        val profileName: String = SubagentProfile.DEFAULT_TYPE,
        val agentId: String? = null,
        val description: String = "",
        val prompt: String = "",
    )

    class ActiveHandle(
        val parentRunId: String,
        val parentToolCallId: String,
        val sessionScopeKey: String,
        val subagentId: String,
        val controller: AgentRunController,
        val userCancelled: AtomicBoolean = AtomicBoolean(false),
        val agentId: String? = null,
    )

    data class ActiveSessionSummary(
        val subagentId: String,
        val sessionScopeKey: String,
        val parentRunId: String,
        val parentToolCallId: String,
        val agentId: String?,
        val running: Boolean,
    )

    sealed interface CreateOutcome {
        data class Created(val record: SessionRecord, val handle: ActiveHandle) : CreateOutcome
        data class InvalidName(val requestedName: String) : CreateOutcome
        data class DuplicateName(val requestedName: String, val currentlyRunning: Boolean) : CreateOutcome
        data class DuplicateAgentId(val agentId: String, val existingSubagentId: String) : CreateOutcome
    }

    sealed interface AcquireResumeOutcome {
        data class Ready(val record: SessionRecord, val handle: ActiveHandle) : AcquireResumeOutcome
        data object NotFound : AcquireResumeOutcome
        data object AlreadyRunning : AcquireResumeOutcome
    }

    private class MemoryBucket {
        val sequence = AtomicInteger(0)
        var initializedFromDb = false
        val records = object : LinkedHashMap<String, SessionRecord>(8, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, SessionRecord>?,
            ): Boolean = size > MAX_MEMORY_AGENTS_PER_SCOPE
        }
    }

    private val lock = Any()
    private val activeHandles = LinkedHashMap<String, ActiveHandle>()
    private val activeAgentIds = HashMap<String, String>()

    class Entry(
        val subagentId: String,
        val profile: SubagentProfile,
        @Volatile var history: List<AgentModelClient.ConversationMessage> = emptyList(),
        val running: AtomicBoolean = AtomicBoolean(false),
        @Volatile var agentId: String? = null,
        val conversationId: String? = null,
        val description: String = "",
        val prompt: String = "",
        val createdAt: Long = System.currentTimeMillis(),
    )

    private class ConversationBucket {
        val sequence = AtomicInteger(0)
        val entries = object : LinkedHashMap<String, Entry>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
                size > MAX_MEMORY_AGENTS_PER_SCOPE && eldest?.value?.running?.get() != true
        }
    }

    private val legacyBuckets = object : LinkedHashMap<String, ConversationBucket>(8, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, ConversationBucket>?,
        ): Boolean = size > MAX_MEMORY_SCOPES
    }
    private val memoryBuckets = object : LinkedHashMap<String, MemoryBucket>(8, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, MemoryBucket>?,
        ): Boolean = size > MAX_MEMORY_SCOPES
    }

    fun createNew(
        context: Context?,
        sessionScopeKey: String,
        conversationId: String?,
        parentRunId: String,
        parentToolCallId: String,
        requestedName: String? = null,
        description: String,
        prompt: String,
        readonly: Boolean,
        forked: Boolean,
        initialHistory: List<AgentModelClient.ConversationMessage>,
        controller: AgentRunController,
        profileName: String = SubagentProfile.DEFAULT_TYPE,
        agentId: String? = null,
    ): CreateOutcome {
        val trimmedName = requestedName?.trim().orEmpty()
        if (trimmedName.isNotEmpty() && !isValidSubagentName(trimmedName)) {
            return CreateOutcome.InvalidName(trimmedName)
        }
        val existingIds = if (context != null) {
            runCatching {
                runBlocking {
                    val dao = EtaDatabase.get(context).subagentSessionDao()
                    dao.pruneExpiredEphemeral(System.currentTimeMillis() - EPHEMERAL_TTL_MS)
                    dao.listSubagentIds(sessionScopeKey)
                }
            }.getOrDefault(emptyList()).toSet()
        } else {
            emptySet()
        }
        val now = System.currentTimeMillis()
        val createdPair: Pair<SessionRecord, ActiveHandle>
        synchronized(lock) {
            val bucket = memoryBuckets.getOrPut(sessionScopeKey) { MemoryBucket() }
            if (!bucket.initializedFromDb && existingIds.isNotEmpty()) {
                val maxDbSeq = existingIds.maxOfOrNull { id ->
                    SUBAGENT_SEQ_REGEX.find(id)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                } ?: 0
                if (maxDbSeq > bucket.sequence.get()) {
                    bucket.sequence.set(maxDbSeq)
                }
                bucket.initializedFromDb = true
            }

            val trimmedAgentId = agentId?.trim()?.takeIf { it.isNotEmpty() }
            if (trimmedAgentId != null) {
                val existingDbId = if (context != null) {
                    runCatching {
                        runBlocking {
                            EtaDatabase.get(context).subagentSessionDao()
                                .findRowByAgentId(sessionScopeKey, trimmedAgentId)
                        }
                    }.getOrNull()?.subagentId
                } else {
                    null
                }
                val existingMemId = bucket.records.values.firstOrNull { it.agentId == trimmedAgentId }?.subagentId
                val existingId = existingDbId ?: existingMemId ?: activeAgentIds[composeKey(sessionScopeKey, trimmedAgentId)]
                if (existingId != null) {
                    return CreateOutcome.DuplicateAgentId(trimmedAgentId, existingId)
                }
            }
            val subagentId = if (trimmedName.isNotEmpty()) {
                val runningNow = activeHandles.containsKey(composeKey(sessionScopeKey, trimmedName))
                if (runningNow || trimmedName in existingIds || bucket.records.containsKey(trimmedName)) {
                    return CreateOutcome.DuplicateName(
                        requestedName = trimmedName,
                        currentlyRunning = runningNow,
                    )
                }
                val explicitOrdinal = SUBAGENT_SEQ_REGEX.find(trimmedName)?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (explicitOrdinal != null && explicitOrdinal > bucket.sequence.get()) {
                    bucket.sequence.set(explicitOrdinal)
                }
                trimmedName
            } else {
                var candidate: String
                do {
                    candidate = "agent-${bucket.sequence.incrementAndGet()}"
                } while (
                    candidate in existingIds ||
                    bucket.records.containsKey(candidate) ||
                    activeHandles.containsKey(composeKey(sessionScopeKey, candidate))
                )
                candidate
            }

            val boundedSeed = boundHistoryWithNotice(initialHistory)
            val record = SessionRecord(
                subagentId = subagentId,
                sessionScopeKey = sessionScopeKey,
                conversationId = conversationId,
                readonly = readonly,
                forked = forked,
                history = boundedSeed,
                createdAt = now,
                profileName = profileName.ifBlank { SubagentProfile.DEFAULT_TYPE },
                agentId = trimmedAgentId,
                description = description,
                prompt = prompt,
            )
            val handle = ActiveHandle(
                parentRunId = parentRunId,
                parentToolCallId = parentToolCallId,
                sessionScopeKey = sessionScopeKey,
                subagentId = subagentId,
                controller = controller,
                agentId = trimmedAgentId,
            )
            activeHandles[composeKey(sessionScopeKey, subagentId)] = handle
            if (trimmedAgentId != null) {
                activeAgentIds[composeKey(sessionScopeKey, trimmedAgentId)] = subagentId
            }
            if (context == null) {
                bucket.records[subagentId] = record
            }
            createdPair = record to handle
        }

        if (context != null) {
            val (record, _) = createdPair
            persistToRoom(
                context = context,
                entity = SubagentSessionEntity(
                    id = SubagentSessionEntity.composeId(sessionScopeKey, record.subagentId),
                    sessionScopeKey = sessionScopeKey,
                    subagentId = record.subagentId,
                    profileName = record.profileName,
                    agentId = record.agentId,
                    conversationId = conversationId,
                    parentToolCallId = parentToolCallId,
                    description = description,
                    prompt = prompt,
                    readonlyMode = readonly,
                    forkedContext = forked,
                    status = SubagentActivitySnapshot.STATUS_RUNNING,
                    stopReason = "",
                    transcriptJson = AgentConversationCodec.encodeTranscriptForStorage(record.history),
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
        return CreateOutcome.Created(createdPair.first, createdPair.second)
    }

    fun acquireForResume(
        context: Context?,
        sessionScopeKey: String,
        subagentId: String,
        parentRunId: String,
        parentToolCallId: String,
        controller: AgentRunController,
    ): AcquireResumeOutcome {
        val key = composeKey(sessionScopeKey, subagentId)
        synchronized(lock) {
            if (activeHandles.containsKey(key)) return AcquireResumeOutcome.AlreadyRunning
        }

        val dbEntity = if (context != null) {
            runCatching {
                runBlocking {
                    EtaDatabase.get(context).subagentSessionDao().findSession(sessionScopeKey, subagentId)
                }
            }.getOrNull()
        } else {
            null
        }

        synchronized(lock) {
            if (activeHandles.containsKey(key)) return AcquireResumeOutcome.AlreadyRunning
            val restoredRecord = if (dbEntity != null) {
                SessionRecord(
                    subagentId = dbEntity.subagentId,
                    sessionScopeKey = dbEntity.sessionScopeKey,
                    conversationId = dbEntity.conversationId,
                    readonly = dbEntity.readonlyMode,
                    forked = dbEntity.forkedContext,
                    modelId = dbEntity.modelId,
                    modelDisplayName = dbEntity.modelDisplayName,
                    history = boundHistoryWithNotice(AgentConversationCodec.decodeTranscript(dbEntity.transcriptJson)),
                    hasSensitiveReads = dbEntity.hasSensitiveReads,
                    createdAt = dbEntity.createdAt,
                    profileName = dbEntity.profileName.ifBlank { SubagentProfile.DEFAULT_TYPE },
                    agentId = dbEntity.agentId,
                    description = dbEntity.description,
                    prompt = dbEntity.prompt,
                )
            } else {
                memoryBuckets[sessionScopeKey]?.records?.get(subagentId)
            } ?: return AcquireResumeOutcome.NotFound

            val handle = ActiveHandle(
                parentRunId = parentRunId,
                parentToolCallId = parentToolCallId,
                sessionScopeKey = sessionScopeKey,
                subagentId = subagentId,
                controller = controller,
                agentId = restoredRecord.agentId,
            )
            activeHandles[key] = handle
            restoredRecord.agentId?.takeIf { it.isNotBlank() }?.let { aid ->
                activeAgentIds[composeKey(sessionScopeKey, aid)] = subagentId
            }
            return AcquireResumeOutcome.Ready(restoredRecord, handle)
        }
    }

    fun settle(
        context: Context?,
        record: SessionRecord,
        parentToolCallId: String,
        description: String,
        prompt: String,
        modelId: String,
        modelDisplayName: String,
        status: String,
        stopReason: String,
        updatedHistory: List<AgentModelClient.ConversationMessage>?,
        fullSteps: List<SubagentStepSnapshot>,
        outputText: String,
        errorText: String?,
        usage: SubagentUsageSnapshot?,
        totalToolSteps: Int,
        hasSensitiveReads: Boolean,
    ) {
        val boundedHistory = updatedHistory?.let(::boundHistoryWithNotice) ?: record.history
        val mergedSensitive = record.hasSensitiveReads || hasSensitiveReads
        val now = System.currentTimeMillis()

        synchronized(lock) {
            val removed = activeHandles.remove(composeKey(record.sessionScopeKey, record.subagentId))
            val aid = removed?.agentId ?: record.agentId
            if (!aid.isNullOrBlank()) {
                activeAgentIds.remove(composeKey(record.sessionScopeKey, aid))
            }
            val bucket = memoryBuckets.getOrPut(record.sessionScopeKey) { MemoryBucket() }
            if (context == null) {
                bucket.records[record.subagentId] = record.copy(
                    modelId = modelId,
                    modelDisplayName = modelDisplayName,
                    history = boundedHistory,
                    hasSensitiveReads = mergedSensitive,
                )
            } else {
                // Room 已落盘后不在内存中保留空闲会话历史。
                bucket.records.remove(record.subagentId)
            }
        }

        if (context != null) {
            val snapshotShell = SubagentActivitySnapshot(
                subagentId = record.subagentId,
                steps = fullSteps,
                usage = usage,
            )
            persistToRoom(
                context = context,
                entity = SubagentSessionEntity(
                    id = SubagentSessionEntity.composeId(record.sessionScopeKey, record.subagentId),
                    sessionScopeKey = record.sessionScopeKey,
                    subagentId = record.subagentId,
                    profileName = record.profileName,
                    agentId = record.agentId,
                    conversationId = record.conversationId,
                    parentToolCallId = parentToolCallId,
                    description = description,
                    prompt = prompt,
                    readonlyMode = record.readonly,
                    forkedContext = record.forked,
                    modelId = modelId,
                    modelDisplayName = modelDisplayName,
                    status = status,
                    stopReason = stopReason,
                    transcriptJson = AgentConversationCodec.encodeTranscriptForStorage(boundedHistory),
                    stepsJson = snapshotShell.encodeSteps(),
                    outputText = outputText,
                    errorText = errorText,
                    usageJson = snapshotShell.encodeUsage(),
                    totalToolSteps = totalToolSteps,
                    hasSensitiveReads = mergedSensitive,
                    createdAt = record.createdAt,
                    updatedAt = now,
                ),
            )
        }
    }

    fun releaseActive(sessionScopeKey: String, subagentId: String) {
        synchronized(lock) {
            val removed = activeHandles.remove(composeKey(sessionScopeKey, subagentId))
            val aid = removed?.agentId
            if (!aid.isNullOrBlank()) activeAgentIds.remove(composeKey(sessionScopeKey, aid))
        }
    }

    fun bindSessionAgentId(
        sessionScopeKey: String,
        subagentId: String,
        agentId: String,
        context: Context?,
    ): Boolean {
        val trimmed = agentId.trim()
        if (trimmed.isEmpty()) return true
        val key = composeKey(sessionScopeKey, trimmed)
        synchronized(lock) {
            val owner = activeAgentIds[key]
            if (owner != null && owner != subagentId) return false
            val handle = activeHandles[composeKey(sessionScopeKey, subagentId)]
            val card = memoryBuckets[sessionScopeKey]?.records?.get(subagentId)
            val existingAgent = handle?.agentId ?: card?.agentId
            if (!existingAgent.isNullOrBlank() && existingAgent != trimmed) return false
            activeAgentIds[key] = subagentId
            card?.let { memoryBuckets[sessionScopeKey]?.records?.put(subagentId, it.copy(agentId = trimmed)) }
        }
        if (context != null) {
            runCatching {
                runBlocking {
                    EtaDatabase.get(context).subagentSessionDao()
                        .updateAgentId(sessionScopeKey, subagentId, trimmed, System.currentTimeMillis())
                }
            }
        }
        return true
    }

    fun findSessionIdByAgentId(
        context: Context?,
        sessionScopeKey: String,
        agentId: String,
    ): String? {
        if (agentId.isBlank()) return null
        synchronized(lock) {
            activeAgentIds[composeKey(sessionScopeKey, agentId)]?.let { return it }
            legacyBuckets[sessionScopeKey]?.let { bucket ->
                bucket.entries.values.firstOrNull { it.agentId == agentId }?.let { return it.subagentId }
            }
            memoryBuckets[sessionScopeKey]?.let { bucket ->
                bucket.records.values.firstOrNull { it.agentId == agentId }?.let { return it.subagentId }
            }
        }
        if (context == null) return null
        return runCatching {
            runBlocking {
                EtaDatabase.get(context).subagentSessionDao()
                    .findRowByAgentId(sessionScopeKey, agentId)?.subagentId
            }
        }.getOrNull()
    }

    /**
     * 用户从检视面板单独停止某一个运行中的子分身。
     * 只取消目标子分身，不扩散到父运行或同轮并发的其他子分身。
     */
    fun cancelSubagentByUser(
        parentRunId: String,
        toolCallId: String,
        subagentId: String,
    ): Boolean {
        val target = synchronized(lock) {
            activeHandles.values.firstOrNull { handle ->
                (parentRunId.isBlank() || handle.parentRunId == parentRunId) &&
                    (
                        (toolCallId.isNotBlank() && handle.parentToolCallId == toolCallId) ||
                            (subagentId.isNotBlank() && handle.subagentId == subagentId)
                        )
            }
        } ?: return false
        target.userCancelled.set(true)
        target.controller.cancel()
        return true
    }

    fun getInMemoryForTest(sessionScopeKey: String, subagentId: String): SessionRecord? = synchronized(lock) {
        memoryBuckets[sessionScopeKey]?.records?.get(subagentId)
    }

    fun clearConversation(sessionScopeKey: String, context: Context? = null) {
        if (sessionScopeKey.isBlank()) return
        val handlesToStop = synchronized(lock) {
            memoryBuckets.remove(sessionScopeKey)
            legacyBuckets.remove(sessionScopeKey)
            val matched = activeHandles.values.filter { it.sessionScopeKey == sessionScopeKey }
            matched.forEach { activeHandles.remove(composeKey(it.sessionScopeKey, it.subagentId)) }
            activeAgentIds.keys.filter { it.startsWith("$sessionScopeKey::") }
                .forEach { activeAgentIds.remove(it) }
            matched
        }
        handlesToStop.forEach { handle ->
            runCatching { handle.controller.cancel() }.onFailure { err ->
                AndroidAgentLogger.warn("Subagent cancel on clear failed: type=${err.javaClass.simpleName}")
            }
        }
        if (context != null) {
            runCatching {
                runBlocking {
                    EtaDatabase.get(context).subagentSessionDao().deleteByScope(sessionScopeKey)
                }
            }.onFailure { err ->
                AndroidAgentLogger.warn("Subagent DB scope delete failed: type=${err.javaClass.simpleName}")
            }
        }
    }

    /**
     * 供 UI 检视面板异步加载本地未折叠的完整步骤列表与汇报正文。
     */
    suspend fun loadFullSnapshot(
        context: Context,
        sessionScopeKey: String,
        subagentId: String,
    ): SubagentActivitySnapshot? = withContext(Dispatchers.IO) {
        if (sessionScopeKey.isBlank() || subagentId.isBlank()) return@withContext null
        val row = runCatching {
            EtaDatabase.get(context).subagentSessionDao().findSession(sessionScopeKey, subagentId)
        }.getOrNull() ?: return@withContext null
        val steps = SubagentActivitySnapshot.decodeSteps(row.stepsJson)
        val usage = SubagentActivitySnapshot.decodeUsage(row.usageJson)
        SubagentActivitySnapshot(
            subagentId = row.subagentId,
            subagentType = SubagentActivitySnapshot.modeLabel(
                readonly = row.readonlyMode,
                forked = row.forkedContext,
            ),
            description = row.description,
            prompt = row.prompt,
            model = row.modelDisplayName.ifBlank { row.modelId },
            readonly = row.readonlyMode,
            forked = row.forkedContext,
            status = row.status,
            stopReason = row.stopReason,
            steps = steps,
            output = row.outputText,
            error = row.errorText,
            usage = usage,
            totalToolSteps = maxOf(row.totalToolSteps, steps.count { it.kind == SubagentStepSnapshot.KIND_TOOL }),
            omittedSteps = 0,
            parentToolCallId = row.parentToolCallId,
            sessionScopeKey = row.sessionScopeKey,
        )
    }

    /**
     * 主会话上下文压缩时生成的 `<subagents>` 索引块，防止压缩后父模型遗忘可续接的 `subagent_id`。
     */
    fun formatCompactionDigest(context: Context?, sessionScopeKey: String): String {
        if (sessionScopeKey.isBlank()) return ""
        val rows = if (context != null) {
            runCatching {
                runBlocking {
                    EtaDatabase.get(context).subagentSessionDao().listDigests(sessionScopeKey, limit = 12)
                }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        if (rows.isEmpty()) return ""
        return buildString {
            appendLine("<subagents>")
            rows.forEach { row ->
                val mode = SubagentActivitySnapshot.modeLabel(row.readonlyMode, row.forkedContext)
                val statusText = row.status.ifBlank { SubagentActivitySnapshot.STATUS_COMPLETED }
                val title = row.description.replace(Regex("\\s+"), " ").trim().takeUtf16Safe(100)
                append("- ").append(row.subagentId)
                    .append(" (").append(mode).append(", ").append(statusText)
                    .append(", tools=").append(row.totalToolSteps).append(")")
                if (title.isNotEmpty()) {
                    append(": ").append(title)
                }
                appendLine()
            }
            append("</subagents>")
        }
    }

    /**
     * 保留最近窗口并从完整的 user 边界切齐，同时在头部插入明确的裁剪说明，避免将删头历史冒充完整上下文。
     */
    internal fun boundHistoryWithNotice(
        history: List<AgentModelClient.ConversationMessage>,
    ): List<AgentModelClient.ConversationMessage> {
        if (history.size <= MAX_HISTORY_MESSAGES_PER_AGENT) return history
        val dropTarget = history.size - (MAX_HISTORY_MESSAGES_PER_AGENT - 1).coerceAtLeast(1)
        val startIndex = (dropTarget until history.size)
            .firstOrNull { history[it].role == "user" }
            ?: dropTarget
        if (startIndex <= 0) return history
        val notice = AgentModelClient.ConversationMessage(
            role = "user",
            content = "[Eta 子智能体历史裁剪提示：更早的 $startIndex 条消息已超出保留窗口并省略，以下为最近保留的完整对话轮次。]",
        )
        return buildList(history.size - startIndex + 1) {
            add(notice)
            addAll(history.subList(startIndex, history.size))
        }
    }

    // ---- 本地旧版 Entry API：保留给单元测试与旧调用方 ----

    fun create(
        conversationKey: String,
        profile: SubagentProfile,
        agentId: String? = null,
        context: Context? = null,
        conversationId: String? = null,
        description: String = "",
        prompt: String = "",
    ): Entry? {
        val existingDbIds = if (context != null) {
            runCatching {
                runBlocking {
                    val dao = EtaDatabase.get(context).subagentSessionDao()
                    dao.pruneExpiredEphemeral(System.currentTimeMillis() - EPHEMERAL_TTL_MS)
                    dao.listSubagentIds(conversationKey)
                }
            }.getOrDefault(emptyList()).toSet()
        } else {
            emptySet()
        }
        val created = synchronized(lock) {
            val bucket = legacyBuckets.getOrPut(conversationKey) { ConversationBucket() }
            existingDbIds.forEach { id ->
                val ordinal = SUBAGENT_SEQ_REGEX.find(id)?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (ordinal != null && ordinal > bucket.sequence.get()) bucket.sequence.set(ordinal)
            }
            if (agentId != null && (bucket.entries.values.any { it.agentId == agentId } ||
                    existingDbIds.any { it == agentId } || activeAgentIds.values.any { it == agentId })
            ) {
                return@synchronized null
            }
            var id: String
            do {
                id = "sub_${bucket.sequence.incrementAndGet()}"
            } while (id in existingDbIds)
            val entry = Entry(
                subagentId = id,
                profile = profile,
                running = AtomicBoolean(true),
                agentId = agentId,
                conversationId = conversationId,
                description = description,
                prompt = prompt,
            )
            bucket.entries[id] = entry
            entry
        } ?: return null
        if (context != null) {
            persistInitial(context, conversationKey, created)
        }
        return created
    }

    fun get(conversationKey: String, subagentId: String, context: Context? = null): Entry? {
        synchronized(lock) {
            legacyBuckets[conversationKey]?.entries?.get(subagentId)?.let { return it }
        }
        if (context == null) return null
        return restoreFromRoom(context, conversationKey, subagentId)
    }

    fun findByAgentId(conversationKey: String, agentId: String, context: Context? = null): Entry? {
        if (agentId.isEmpty()) return null
        synchronized(lock) {
            legacyBuckets[conversationKey]?.entries?.values?.firstOrNull { it.agentId == agentId }?.let { return it }
        }
        if (context == null) return null
        val row = runCatching {
            runBlocking {
                EtaDatabase.get(context).subagentSessionDao().findSessionByAgentId(conversationKey, agentId)
            }
        }.getOrNull() ?: return null
        return restoreEntry(context, conversationKey, row, agentId)
    }

    fun bindAgentId(
        conversationKey: String,
        subagentId: String,
        agentId: String,
        context: Context? = null,
    ): Boolean {
        if (agentId.isEmpty()) return true
        val bound = synchronized(lock) {
            val bucket = legacyBuckets[conversationKey] ?: return@synchronized false
            val entry = bucket.entries[subagentId] ?: return@synchronized false
            val owner = bucket.entries.values.firstOrNull { it.agentId == agentId }
            if (owner != null && owner.subagentId != subagentId) return@synchronized false
            entry.agentId = agentId
            true
        }
        if (bound && context != null) {
            runCatching {
                runBlocking {
                    EtaDatabase.get(context).subagentSessionDao()
                        .updateAgentId(conversationKey, subagentId, agentId, System.currentTimeMillis())
                }
            }
        }
        return bound
    }

    fun complete(
        conversationKey: String,
        subagentId: String,
        updatedHistory: List<AgentModelClient.ConversationMessage>,
        snapshot: SubagentActivitySnapshot? = null,
        context: Context? = null,
        stopReason: String = "",
    ) {
        val boundedHistory = boundHistory(updatedHistory)
        val entry = synchronized(lock) {
            val current = legacyBuckets[conversationKey]?.entries?.get(subagentId)
            current?.history = boundedHistory
            current?.running?.set(false)
            current
        }
        if (context == null || entry == null) return
        val status = snapshot?.status ?: SubagentActivitySnapshot.STATUS_COMPLETED
        val now = System.currentTimeMillis()
        persistEntity(
            context,
            SubagentSessionEntity(
                id = SubagentSessionEntity.composeId(conversationKey, subagentId),
                sessionScopeKey = conversationKey,
                subagentId = subagentId,
                profileName = entry.profile.name,
                agentId = entry.agentId,
                conversationId = entry.conversationId,
                description = entry.description.ifBlank { snapshot?.description.orEmpty() },
                prompt = entry.prompt.ifBlank { snapshot?.prompt.orEmpty() },
                readonlyMode = snapshot?.readonly ?: false,
                forkedContext = snapshot?.forked ?: false,
                modelId = snapshot?.model.orEmpty(),
                modelDisplayName = snapshot?.model.orEmpty(),
                status = status,
                stopReason = stopReason.ifBlank { snapshot?.stopReason.orEmpty() },
                transcriptJson = AgentConversationCodec.encodeTranscriptForStorage(boundedHistory),
                stepsJson = snapshot?.encodeSteps().orEmpty(),
                outputText = snapshot?.output.orEmpty(),
                errorText = snapshot?.error,
                usageJson = snapshot?.encodeUsage().orEmpty(),
                totalToolSteps = snapshot?.toolStepCount ?: 0,
                hasSensitiveReads = false,
                createdAt = entry.createdAt,
                updatedAt = now,
            ),
        )
    }

    fun releaseRunning(conversationKey: String, subagentId: String) {
        synchronized(lock) {
            legacyBuckets[conversationKey]?.entries?.get(subagentId)?.running?.set(false)
        }
    }

    private fun persistInitial(context: Context, conversationKey: String, entry: Entry) {
        val now = System.currentTimeMillis()
        persistEntity(
            context,
            SubagentSessionEntity(
                id = SubagentSessionEntity.composeId(conversationKey, entry.subagentId),
                sessionScopeKey = conversationKey,
                subagentId = entry.subagentId,
                profileName = entry.profile.name,
                agentId = entry.agentId,
                conversationId = entry.conversationId,
                description = entry.description,
                prompt = entry.prompt,
                readonlyMode = false,
                forkedContext = false,
                status = SubagentActivitySnapshot.STATUS_RUNNING,
                transcriptJson = AgentConversationCodec.encodeTranscriptForStorage(entry.history),
                createdAt = entry.createdAt,
                updatedAt = now,
            ),
        )
    }

    private fun restoreFromRoom(context: Context, conversationKey: String, subagentId: String): Entry? {
        val row = runCatching {
            runBlocking {
                EtaDatabase.get(context).subagentSessionDao().findSession(conversationKey, subagentId)
            }
        }.getOrNull() ?: return null
        return restoreEntry(context, conversationKey, row, row.agentId)
    }

    private fun restoreEntry(
        context: Context,
        conversationKey: String,
        row: SubagentSessionEntity,
        agentId: String?,
    ): Entry? {
        val profile = runCatching { SubagentProfileCatalog.get(row.profileName) }.getOrNull()
            ?: runCatching { SubagentProfileCatalog.listAll().firstOrNull { it.name == row.profileName } }.getOrNull()
            ?: SubagentProfileCatalog.listAll().firstOrNull()
            ?: return null
        val history = runCatching { AgentConversationCodec.decodeTranscript(row.transcriptJson) }
            .getOrDefault(emptyList())
        return synchronized(lock) {
            val bucket = legacyBuckets.getOrPut(conversationKey) { ConversationBucket() }
            bucket.entries[row.subagentId] ?: Entry(
                subagentId = row.subagentId,
                profile = profile,
                history = boundHistory(history),
                running = AtomicBoolean(false),
                agentId = agentId,
                conversationId = row.conversationId,
                description = row.description,
                prompt = row.prompt,
                createdAt = row.createdAt,
            ).also { bucket.entries[row.subagentId] = it }
        }
    }

    private fun persistEntity(context: Context, entity: SubagentSessionEntity) {
        runCatching {
            runBlocking {
                EtaDatabase.get(context).subagentSessionDao().upsert(entity)
            }
        }
    }

    private fun boundHistory(
        history: List<AgentModelClient.ConversationMessage>,
    ): List<AgentModelClient.ConversationMessage> {
        if (history.size <= MAX_HISTORY_MESSAGES_PER_AGENT) return history
        val dropTarget = history.size - MAX_HISTORY_MESSAGES_PER_AGENT
        val startIndex = (dropTarget until history.size)
            .firstOrNull { history[it].role == "user" }
            ?: dropTarget
        return history.subList(startIndex, history.size).toList()
    }

    private fun persistToRoom(context: Context, entity: SubagentSessionEntity) {
        runCatching {
            runBlocking {
                EtaDatabase.get(context).subagentSessionDao().upsert(entity)
            }
        }.onFailure { err ->
            AndroidAgentLogger.warn("Subagent session persist failed: type=${err.javaClass.simpleName}")
        }
    }

    private fun composeKey(sessionScopeKey: String, subagentId: String): String =
        "$sessionScopeKey::$subagentId"
}
