package io.github.mangi.eta.agent.model

import org.json.JSONObject

/**
 * 服务商 4xx 的错误形状分类。
 *
 * 只根据协议字段与固定的英文关键词判断，**不回显服务商正文**：正文可能整段转述用户提示词。
 * 诊断需要原文时由 [ProviderHttpErrorClassifier.Classification.diagnosticText] 提供截断副本，
 * 只允许写本机日志。
 */
internal object ProviderHttpErrorClassifier {
    const val CONTEXT_OVERFLOW = "CONTEXT_OVERFLOW"
    const val TOOL_HISTORY_INVALID = "TOOL_HISTORY_INVALID"
    const val UNSUPPORTED_REASONING_PARAM = "UNSUPPORTED_REASONING_PARAM"
    const val UNSUPPORTED_IMAGE_INPUT = "UNSUPPORTED_IMAGE_INPUT"
    const val TOOL_SCHEMA_INVALID = "TOOL_SCHEMA_INVALID"
    const val MODEL_UNAVAILABLE = "MODEL_UNAVAILABLE"
    const val PROVIDER_ERROR = "PROVIDER_ERROR"
    const val UNKNOWN_PARAMETER = "UNKNOWN_PARAMETER"

    data class Classification(
        val code: String,
        /** 可执行的中文短句；不含服务商正文。 */
        val summary: String,
        /** type/code/status 里形状安全的标签，例如 `type=invalid_request_error`。 */
        val labels: String,
        val messageChars: Int,
        /** 已截断的服务商正文，仅用于本机诊断日志。 */
        val diagnosticText: String,
    )

    fun classify(error: JSONObject?, body: String): Classification {
        val providerMessage = providerMessage(error).ifBlank { body }
        // 协议枚举本身也承载语义（context_length_exceeded 等），与正文一起参与分类。
        val haystack = buildString {
            append(providerMessage).append(' ')
            append(error?.optString("code").orEmpty()).append(' ')
            append(error?.optString("type").orEmpty())
        }.lowercase()
        val labels = labels(error)
        val code = when {
            matches(haystack, contextOverflowHints) -> CONTEXT_OVERFLOW
            matches(haystack, toolHistoryHints) -> TOOL_HISTORY_INVALID
            matches(haystack, reasoningHints) -> UNSUPPORTED_REASONING_PARAM
            matches(haystack, imageHints) -> UNSUPPORTED_IMAGE_INPUT
            matches(haystack, toolSchemaHints) -> TOOL_SCHEMA_INVALID
            matches(haystack, modelUnavailableHints) -> MODEL_UNAVAILABLE
            haystack.contains("provider returned error") -> PROVIDER_ERROR
            else -> UNKNOWN_PARAMETER
        }
        return Classification(
            code = code,
            summary = summaryOf(code),
            labels = labels,
            messageChars = providerMessage.length,
            diagnosticText = providerMessage
                .replace('\n', ' ')
                .replace('\r', ' ')
                .take(MAX_DIAGNOSTIC_CHARS),
        )
    }

    fun isContextOverflow(error: JSONObject?): Boolean =
        error != null && classify(error, "").code == CONTEXT_OVERFLOW

    /** 这些分类可以给用户一句明确的下一步动作，值得替换通用 400 文案。 */
    fun actionable(code: String): Boolean = code != UNKNOWN_PARAMETER && code != PROVIDER_ERROR

    private fun summaryOf(code: String): String = when (code) {
        CONTEXT_OVERFLOW -> "模型上下文超过容量限制，将自动压缩后重试。"
        TOOL_HISTORY_INVALID -> "工具调用历史不完整，模型拒绝了该请求。"
        UNSUPPORTED_REASONING_PARAM -> "模型拒绝了当前思考参数，请在模型设置里关闭思考或改用默认强度。"
        UNSUPPORTED_IMAGE_INPUT -> "当前模型不接受图片输入，请移除图片后重试。"
        TOOL_SCHEMA_INVALID -> "工具参数结构被模型接口拒绝，请检查 MCP 或技能工具的参数定义。"
        MODEL_UNAVAILABLE -> "模型或接口地址不可用，请检查模型名称与接口地址。"
        PROVIDER_ERROR -> "服务商在处理这次请求时返回错误，稍后可重试；持续出现请检查模型与账户状态。"
        else -> ""
    }

    private fun matches(haystack: String, hints: List<String>): Boolean =
        hints.any(haystack::contains)

    /**
     * OpenAI 兼容接口的 message 在 `error.message`；OpenRouter 会再包一层
     * `error.metadata.raw`（有时是 JSON 字符串，有时是纯文本）；少数转发服务会嵌 `error.error`。
     */
    private fun providerMessage(error: JSONObject?): String {
        if (error == null) return ""
        val direct = error.optString("message").trim()
        val nested = error.optJSONObject("error")?.optString("message").orEmpty().trim()
        val raw = error.optJSONObject("metadata")?.optString("raw").orEmpty().trim()
        val rawMessage = runCatching {
            val parsed = JSONObject(raw)
            parsed.optJSONObject("error")?.optString("message").orEmpty()
                .ifBlank { parsed.optString("message") }
        }.getOrDefault("")
        return listOf(rawMessage, nested, direct, raw)
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
    }

    /**
     * 只采信协议枚举里的已知标签；数字状态码已经由 HTTP 行表达，不重复展示。
     * 不能只做形状校验：转发服务会把正文塞进 code 这类看着安全的键。
     */
    private fun labels(error: JSONObject?): String {
        if (error == null) return ""
        return listOf("type", "code", "status")
            .mapNotNull { key ->
                val value = error.optString(key).trim()
                if (value.matches(labelShape) && value in knownLabelValues) "$key=$value" else null
            }
            .distinct()
            .joinToString("; ")
    }

    private val labelShape = Regex("[A-Za-z0-9_.\\-]{1,64}")

    private val knownLabelValues = setOf(
        "invalid_request_error",
        "invalid_request",
        "invalid_argument",
        "unsupported_parameter",
        "model_not_found",
        "context_length_exceeded",
        "context_window_exceeded",
        "prompt_too_long",
        "input_too_long",
        "insufficient_quota",
        "quota_exceeded",
        "billing_error",
        "rate_limit_exceeded",
        "rate_limit_error",
        "overloaded_error",
        "server_error",
        "api_error",
        "internal_error",
        "provider_error",
        "provider_unavailable",
        "content_filter",
        "token_limit_exceeded",
        "authentication_error",
        "permission_error",
        "not_found_error",
        "INVALID_ARGUMENT",
        "FAILED_PRECONDITION",
        "NOT_FOUND",
        "RESOURCE_EXHAUSTED",
        "UNAVAILABLE",
        "INTERNAL",
        "DEADLINE_EXCEEDED",
        "UNAUTHENTICATED",
        "thinking",
        "reasoning",
        "reasoning_content",
        "enable_thinking",
        "reasoning_effort",
    )

    private val contextOverflowHints = listOf(
        "maximum context length",
        "context length exceeded",
        "context_length_exceeded",
        "exceed the context window",
        "exceeds the context window",
        "context window exceeded",
        "too many tokens",
        "input is too long",
        "request too large",
        "reduce the length",
        "prompt is too long",
        "token limit",
        "max_tokens is too large",
        "exceeds the maximum",
        // Gemini 对整包请求体超限的报法；和上下文超长同属"这次请求装不下"，同样不可重试。
        "payload size exceeds the limit",
    )

    private val toolHistoryHints = listOf(
        "must be followed by tool messages",
        "messages with role 'tool'",
        "messages with role \"tool\"",
        "must be a response to a preceding message",
        "tool_call_id",
    )

    private val reasoningHints = listOf(
        "reasoning_content",
        "enable_thinking",
        "reasoning_effort",
        "thinking",
        "reasoning is not supported",
    )

    private val imageHints = listOf(
        "image_url",
        "image input",
        "does not support image",
        "image is not supported",
    )

    private val toolSchemaHints = listOf(
        "function.parameters",
        "invalid schema",
        "parameters is not valid",
        "tools[",
    )

    private val modelUnavailableHints = listOf(
        "no endpoints found",
        "model_not_found",
        "is not a valid model",
        "model is not available",
        "no available channel",
    )

    private const val MAX_DIAGNOSTIC_CHARS = 300
}
