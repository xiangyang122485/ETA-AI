package io.github.mangi.eta.agent.memory

import io.github.mangi.eta.data.repository.AgentMemoryException
import io.github.mangi.eta.data.repository.AgentMemorySnapshot

internal data class AgentMemoryContext(
    val enabled: Boolean,
    val revision: String,
    val byteSize: Int,
    val coreContent: String,
    val coreTruncated: Boolean,
    val headingIndex: String,
    val headingIndexTruncated: Boolean,
    val coreBudgetChars: Int,
    /**
     * `MEMORY.md` 本轮没读出来时的原因；null 表示确实读到了（包括文件为空）。
     *
     * 读数失败早先折成一份"内容为空"的快照一起注入：模型看到 `bytes=0` 与空文件的 SHA，
     * 结论就是"用户没有记忆"，于是把已存在的偏好重记一遍，还会把"你的记忆是空的"说给用户。
     * 文件到底存不存在，模型只能从这里判断。
     */
    val readFailure: String? = null,
) {
    companion object {
        val DISABLED = AgentMemoryContext(
            enabled = false,
            revision = "",
            byteSize = 0,
            coreContent = "",
            coreTruncated = false,
            headingIndex = "",
            headingIndexTruncated = false,
            coreBudgetChars = 0,
        )
    }
}

internal object AgentMemoryContextBuilder {
    fun empty(contextWindow: Int?): AgentMemoryContext = build(
        snapshot = AgentMemorySnapshot(
            content = "",
            revision = EMPTY_SHA256,
            byteSize = 0,
            lineCount = 0,
        ),
        contextWindow = contextWindow,
    )

    /**
     * 本轮读不到 `MEMORY.md`。
     *
     * `revision` 留空而不是空文件的哈希：那串哈希的含义是"文件存在且为空"，我们并没有读出来，
     * 报不出去就是替用户的事实下结论。模型拿空 revision 调 memory_write 会撞到真实 revision 的
     * 冲突回执，那条回执带的是文件现状——这条路径自己会纠正。
     */
    fun unavailable(contextWindow: Int?, reason: String): AgentMemoryContext = AgentMemoryContext(
        enabled = true,
        revision = "",
        byteSize = 0,
        coreContent = "",
        coreTruncated = false,
        headingIndex = "",
        headingIndexTruncated = false,
        coreBudgetChars = coreBudgetChars(contextWindow),
        readFailure = reason,
    )

    /** 只把已经写在异常里的客观事实转给模型；未知异常不带类名，类型另走日志。 */
    fun readFailureReason(throwable: Throwable): String = when (throwable) {
        is AgentMemoryException -> "记忆文件未载入（${throwable.message ?: "读取失败"}）"
        else -> "记忆文件未载入（本轮读取记忆文件时发生错误）"
    }

    fun build(
        snapshot: AgentMemorySnapshot,
        contextWindow: Int?,
    ): AgentMemoryContext {
        val coreBudget = coreBudgetChars(contextWindow)
        val core = extractCore(snapshot.content)
        val headings = extractHeadings(snapshot.content)
        return AgentMemoryContext(
            enabled = true,
            revision = snapshot.revision,
            byteSize = snapshot.byteSize,
            coreContent = truncateCore(core, coreBudget),
            coreTruncated = core.length > coreBudget,
            headingIndex = headings.text,
            headingIndexTruncated = headings.truncated,
            coreBudgetChars = coreBudget,
        )
    }

    fun coreBudgetChars(contextWindow: Int?): Int {
        val resolvedWindow = contextWindow?.takeIf { it > 0 } ?: DEFAULT_CONTEXT_WINDOW
        return (resolvedWindow / CONTEXT_WINDOW_DIVISOR)
            .coerceIn(MIN_CORE_CHARS, MAX_CORE_CHARS)
    }

    private fun extractCore(content: String): String {
        if (content.isEmpty()) return ""
        val lines = content.split('\n')
        val start = lines.indexOfFirst { it.trim() == CORE_HEADING }
        if (start < 0) return ""
        val end = ((start + 1) until lines.size)
            .firstOrNull { index -> lines[index].startsWith("# ") }
            ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    /**
     * 只在整行边界截断：半句话会被模型当成完整事实。
     * 单行本身超过预算时没有可用的行边界，退回硬切。
     */
    private fun truncateCore(core: String, budget: Int): String {
        if (core.length <= budget) return core
        val taken = core.take(budget)
        val lastBreak = taken.lastIndexOf('\n')
        return if (lastBreak >= budget * 3 / 4) taken.substring(0, lastBreak) else taken
    }

    private fun extractHeadings(content: String): HeadingIndex {
        val builder = StringBuilder()
        var count = 0
        var truncated = false
        for (line in content.lineSequence()) {
            if (!HEADING.matches(line.trimEnd())) continue
            val extra = if (count == 0) line.length else line.length + 1
            if (builder.length + extra > MAX_HEADING_INDEX_CHARS) {
                truncated = true
                break
            }
            if (count > 0) builder.append('\n')
            builder.append(line)
            count++
        }
        return HeadingIndex(builder.toString(), truncated)
    }

    private class HeadingIndex(val text: String, val truncated: Boolean)

    private val HEADING = Regex("^#{1,2}\\s+.+$")
    private const val CORE_HEADING = "# 核心记忆"
    /** 窗口未知时用于按比例分配记忆、世界书等注入预算的保守基准，不参与压缩判定。 */
    const val DEFAULT_CONTEXT_WINDOW = 128_000
    private const val CONTEXT_WINDOW_DIVISOR = 16
    private const val MIN_CORE_CHARS = 4_000
    private const val MAX_CORE_CHARS = 32_000
    private const val MAX_HEADING_INDEX_CHARS = 4_000
    private const val EMPTY_SHA256 =
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
}
