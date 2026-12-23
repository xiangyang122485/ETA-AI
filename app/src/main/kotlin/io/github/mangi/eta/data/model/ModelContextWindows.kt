package io.github.mangi.eta.data.model

/**
 * 供应商 `/models` 不返回上下文窗口时的兜底表。
 *
 * 为什么要有：大多数兼容端点只给模型 id，不给 `context_length`；窗口未知时 Eta 会关掉
 * 自动压缩、也不显示上下文圆环。其他 Agent 能显示，靠的就是按模型名查表。
 *
 * 两条纪律：
 * - 只收公开可核对的家族值，宁可返回 null 也不猜；
 * - id 先规范化（去命名空间、免费后缀），再按「最具体 → 最宽泛」匹配。
 */
internal object ModelContextWindows {

    fun guess(modelId: String): Int? {
        val id = normalize(modelId)
        if (id.isEmpty()) return null
        return when {
            // OpenAI
            "gpt-5" in id -> 400_000
            "gpt-4.1" in id -> 1_047_576
            "gpt-4o" in id -> 128_000
            "gpt-4-turbo" in id -> 128_000
            id.startsWith("o3") || id.startsWith("o4") -> 200_000
            // Anthropic
            "claude" in id -> 200_000
            // Google
            "gemini" in id -> 1_048_576
            // DeepSeek
            "deepseek" in id -> 128_000
            // 通义千问
            "qwen3" in id -> 262_144
            "qwen2.5" in id || "qwen2-5" in id || "qwen" in id -> 131_072
            // 月之暗面
            "kimi-k2" in id -> 262_144
            "kimi" in id || "moonshot" in id -> 128_000
            // 智谱
            "glm-4.5" in id || "glm-4.6" in id || "glm-5" in id -> 200_000
            "glm-4" in id -> 128_000
            // 字节豆包
            "doubao" in id -> 256_000
            // Meta
            "llama-4" in id -> 1_048_576
            "llama-3" in id -> 128_000
            // Mistral
            "mistral-large" in id -> 128_000
            "mistral" in id -> 32_000
            // 零一万物
            id.startsWith("yi-") || id.startsWith("yi_") -> 32_768
            // xAI
            "grok-4" in id -> 256_000
            "grok" in id -> 131_072
            else -> null
        }
    }

    /** 去掉 `vendor/` 前缀、免费后缀与常见部署后缀，只留下可匹配的模型名。 */
    internal fun normalize(modelId: String): String =
        modelId.substringAfterLast('/')
            .substringBefore(':')
            .substringBefore('@')
            .trim()
            .lowercase()
}
