package io.github.mangi.eta.kernel

import org.json.JSONObject

/** Agent 执行链路上的可插拔中间件阶段。 */
enum class EtaMiddlewareStage {
    BEFORE_RUN,
    BEFORE_MODEL,
    AFTER_MODEL,
    BEFORE_TOOL,
    AFTER_TOOL,
    AFTER_RUN,
}

data class EtaMiddlewareRequest(
    val stage: EtaMiddlewareStage,
    val executionId: String,
    val round: Int? = null,
    val toolName: String? = null,
    val attempt: Int = 1,
)

/** 中间件对当前链路返回的决策。 */
sealed interface EtaMiddlewareOutcome {
    /** 不修改当前 payload，继续交给下一个中间件。 */
    data object Continue : EtaMiddlewareOutcome

    /** 用新的 JSON payload 继续链路。 */
    data class Replace(val payloadJson: String, val reason: String? = null) : EtaMiddlewareOutcome

    /** 终止本次调用并返回拒绝原因。 */
    data class Deny(val code: String, val message: String) : EtaMiddlewareOutcome

    /** 请求运行时按策略重试当前阶段。 */
    data class Retry(val reason: String, val delayMs: Int = 0) : EtaMiddlewareOutcome
}

data class EtaMiddlewareResult(
    val outcome: EtaMiddlewareOutcome,
    val payloadJson: String,
    val handlersRun: Int,
    val errors: List<String> = emptyList(),
)

fun interface EtaMiddlewareHandler {
    fun handle(request: EtaMiddlewareRequest, payloadJson: String): EtaMiddlewareOutcome
}

data class EtaMiddlewareDescriptor(
    val ownerId: String,
    val id: String,
    val stage: EtaMiddlewareStage,
    val priority: Int,
)

/**
 * 面向 before/after model/tool 的受控中间件链。
 *
 * - 处理器按 priority 从高到低执行，同优先级按注册顺序；
 * - Replace 必须提供合法且未超限的 JSON，否则视为该处理器失败并保持原 payload；
 * - Deny/Retry 立即终止后续处理器并把决策返回给调用方；
 * - 单个处理器抛异常只记入 errors，不影响其余中间件与主链路；
 * - 插件停用时按 owner 精确撤销，不需要重启运行时。
 */
class EtaMiddlewareChain(
    private val maxHandlers: Int = 16,
    private val maxPayloadBytes: Int = 512 * 1024,
) {
    private class Entry(
        val sequence: Long,
        val descriptor: EtaMiddlewareDescriptor,
        val handler: EtaMiddlewareHandler,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<Long, Entry>()
    private var nextSequence = 0L
    private var revisionCounter = 0L

    val revision: Long get() = synchronized(lock) { revisionCounter }

    fun register(
        ownerId: String,
        id: String,
        stage: EtaMiddlewareStage,
        priority: Int = 0,
        handler: EtaMiddlewareHandler,
    ): EtaMiddlewareHandle {
        if (!OWNER_PATTERN.matches(ownerId)) {
            throw EtaMiddlewareValidationException("MIDDLEWARE_OWNER_INVALID", "middleware owner id is invalid")
        }
        if (!ID_PATTERN.matches(id)) {
            throw EtaMiddlewareValidationException("MIDDLEWARE_ID_INVALID", "middleware id is invalid")
        }
        if (priority !in -1000..1000) {
            throw EtaMiddlewareValidationException("MIDDLEWARE_PRIORITY_INVALID", "middleware priority is out of range")
        }
        synchronized(lock) {
            entries.values.filter { it.descriptor.ownerId == ownerId && it.descriptor.id == id }.forEach {
                entries.remove(it.sequence)
            }
            if (entries.size >= maxHandlers) {
                throw EtaMiddlewareValidationException("MIDDLEWARE_LIMIT", "middleware chain has reached its limit")
            }
            val sequence = nextSequence
            nextSequence += 1
            entries[sequence] = Entry(
                sequence = sequence,
                descriptor = EtaMiddlewareDescriptor(ownerId, id, stage, priority),
                handler = handler,
            )
            revisionCounter += 1
            return EtaMiddlewareHandle(this, sequence)
        }
    }

    internal fun remove(sequence: Long) {
        synchronized(lock) {
            if (entries.remove(sequence) != null) revisionCounter += 1
        }
    }

    fun removeOwner(ownerId: String) {
        synchronized(lock) {
            val owned = entries.values.filter { it.descriptor.ownerId == ownerId }
            owned.forEach { entries.remove(it.sequence) }
            if (owned.isNotEmpty()) revisionCounter += 1
        }
    }

    fun snapshot(stage: EtaMiddlewareStage? = null): List<EtaMiddlewareDescriptor> = synchronized(lock) {
        entries.values
            .filter { stage == null || it.descriptor.stage == stage }
            .sortedWith(compareByDescending<Entry> { it.descriptor.priority }.thenBy { it.sequence })
            .map { it.descriptor }
    }

    fun run(
        stage: EtaMiddlewareStage,
        executionId: String,
        payloadJson: String,
        round: Int? = null,
        toolName: String? = null,
        attempt: Int = 1,
    ): EtaMiddlewareResult {
        if (executionId.isBlank() || executionId.length > 128) {
            throw EtaMiddlewareValidationException("MIDDLEWARE_EXECUTION_INVALID", "execution id is invalid")
        }
        if (attempt < 1 || attempt > 8) {
            throw EtaMiddlewareValidationException("MIDDLEWARE_ATTEMPT_INVALID", "attempt is out of range")
        }
        validatePayload(payloadJson)?.let { failure ->
            throw EtaMiddlewareValidationException("MIDDLEWARE_PAYLOAD_INVALID", failure)
        }
        val handlers = synchronized(lock) {
            entries.values
                .filter { it.descriptor.stage == stage }
                .sortedWith(compareByDescending<Entry> { it.descriptor.priority }.thenBy { it.sequence })
                .toList()
        }
        val request = EtaMiddlewareRequest(stage, executionId, round, toolName, attempt)
        var current = payloadJson
        val errors = mutableListOf<String>()
        var handlersRun = 0
        for (entry in handlers) {
            handlersRun += 1
            val outcome = try {
                entry.handler.handle(request, current)
            } catch (failure: Throwable) {
                errors += "${entry.descriptor.ownerId}/${entry.descriptor.id}: ${failure.javaClass.simpleName}"
                continue
            }
            when (outcome) {
                is EtaMiddlewareOutcome.Continue -> Unit
                is EtaMiddlewareOutcome.Replace -> {
                    val failure = validatePayload(outcome.payloadJson)
                    if (failure != null) {
                        errors += "${entry.descriptor.ownerId}/${entry.descriptor.id}: $failure"
                    } else {
                        current = outcome.payloadJson
                    }
                }
                is EtaMiddlewareOutcome.Deny -> return EtaMiddlewareResult(outcome, current, handlersRun, errors)
                is EtaMiddlewareOutcome.Retry -> return EtaMiddlewareResult(outcome, current, handlersRun, errors)
            }
        }
        val finalOutcome = if (current == payloadJson) {
            EtaMiddlewareOutcome.Continue
        } else {
            EtaMiddlewareOutcome.Replace(current, "middleware chain updated payload")
        }
        return EtaMiddlewareResult(finalOutcome, current, handlersRun, errors)
    }

    private fun validatePayload(payloadJson: String): String? {
        if (payloadJson.toByteArray(Charsets.UTF_8).size > maxPayloadBytes) return "PAYLOAD_TOO_LARGE"
        return if (runCatching { JSONObject(payloadJson) }.isSuccess) null else "PAYLOAD_NOT_JSON_OBJECT"
    }

    companion object {
        private val OWNER_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
        private val ID_PATTERN = Regex("^[a-z][a-z0-9._-]{1,63}$")
    }
}

class EtaMiddlewareValidationException(val code: String, message: String) : IllegalArgumentException(message)

class EtaMiddlewareHandle internal constructor(
    private val chain: EtaMiddlewareChain,
    private val sequence: Long,
) : AutoCloseable {
    @Volatile
    var active: Boolean = true
        private set

    override fun close() {
        if (!active) return
        active = false
        chain.remove(sequence)
    }
}