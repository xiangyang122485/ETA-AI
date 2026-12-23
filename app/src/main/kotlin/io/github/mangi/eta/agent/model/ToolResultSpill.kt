package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File

/**
 * 工具结果统一预算。
 *
 * 单条结果超过 [maxChars] 时，只把"头 60% + 尾 40%"放进上下文，中间插入省略说明；
 * 全文（非敏感结果）落到 `cache/tool-results/{runId}/{toolCallId}.txt`，
 * 让模型需要细节时用 read_file 分页读取，而不是把整段结果塞进每轮前缀。
 *
 * 敏感结果的原文不得进入磁盘：只做头尾截断，不写文件。
 */
internal class ToolResultSpill(
    /** 落盘根目录；null 表示只截断不落盘（JVM 测试或非 Android 进程）。 */
    private val root: File?,
    private val runId: String,
    private val maxChars: Int = MAX_CHARS,
    /** 单条结果最多落盘的字符数：再大也只留前一段，说明文字必须照实写。 */
    private val maxPersistChars: Int = MAX_PERSIST_CHARS,
    /** 旧 run 目录的保留时长；cache 不是仓库，超过就整目录删除。 */
    private val retentionMillis: Long = DEFAULT_RETENTION_MILLIS,
) {
    private var pruned = false

    private data class SpilledFile(val file: File, val savedChars: Int)
    fun apply(
        call: AgentModelClient.ToolCall,
        result: AgentModelClient.ToolResult,
    ): AgentModelClient.ToolResult {
        val content = result.content
        if (content.length <= maxChars) return result

        val headChars = maxChars * HEAD_PERCENT / 100
        val tailChars = maxChars - headChars
        val headEnd = safeEnd(content, headChars)
        val tailStart = safeStart(content, content.length - tailChars)
        val head = content.substring(0, headEnd)
        val tail = content.substring(tailStart)
        val omitted = content.length - head.length - tail.length

        // 落盘口径与持久会话一致：敏感工具、以及"结果不该留在磁盘"的只读工具都不写文件。
        val sensitive = result.sensitive || AgentSensitiveToolPolicy.isPrivateAtRest(call.name, call.argumentsJson)
        val spill = if (sensitive) null else persist(call, content)
        val marker = buildMarker(content.length, omitted, spill, sensitive)
        val emitted = head + marker + tail
        AndroidAgentLogger.info(
            "Tool result spilled: tool=${call.name}, call=${call.id}, chars=${content.length}, " +
                "saved_chars=${spill?.savedChars ?: -1}, emitted=${emitted.length}, " +
                "path=${spill?.file?.absolutePath ?: "-"}, sensitive=$sensitive",
        )
        return result.copy(content = emitted)
    }

    private fun buildMarker(
        totalChars: Int,
        omitted: Int,
        spill: SpilledFile?,
        sensitive: Boolean,
    ): String {
        val detail = when {
            spill != null && spill.savedChars >= totalChars ->
                "完整内容已保存到 ${spill.file.absolutePath} 。需要细节时用 read_file 按 offset/limit 分页读取该文件，不需要可忽略。"
            spill != null ->
                "结果超过落盘上限，已保存前 ${spill.savedChars} 字符到 ${spill.file.absolutePath} ；" +
                    "需要后面的内容请缩小查询范围或分页重试。"
            sensitive -> "敏感结果不落盘；如需细节请缩小查询范围或分页重试。"
            else -> "结果落盘失败；如需细节请缩小查询范围或分页重试。"
        }
        return "\n\n…[工具结果过长：全文 $totalChars 字符，中间 $omitted 字符已省略；$detail]…\n\n"
    }

    private fun persist(call: AgentModelClient.ToolCall, content: String): SpilledFile? {
        val directory = root ?: return null
        return runCatching {
            pruneOldRuns(directory)
            val runDirectory = File(directory, safeSegment(runId, "run")).apply { mkdirs() }
            val file = File(runDirectory, safeSegment(call.id, "call") + ".txt")
            val payload = if (content.length > maxPersistChars) {
                content.substring(0, safeEnd(content, maxPersistChars))
            } else {
                content
            }
            if (payload.length < content.length) {
                AndroidAgentLogger.warn(
                    "Tool result spill capped: tool=${call.name}, call=${call.id}, " +
                        "chars=${content.length}, saved_chars=${payload.length}, cap=$maxPersistChars",
                )
            }
            file.writeText(payload, Charsets.UTF_8)
            SpilledFile(file, payload.length)
        }.getOrElse { throwable ->
            AndroidAgentLogger.warn(
                "Tool result spill failed: tool=${call.name}, call=${call.id}, " +
                    "chars=${content.length}, type=${throwable.javaClass.simpleName}",
            )
            null
        }
    }

    /** 每个实例只扫一次：run 实例生命周期很短，没必要每条结果都遍历目录。 */
    private fun pruneOldRuns(directory: File) {
        if (pruned) return
        pruned = true
        val cutoff = System.currentTimeMillis() - retentionMillis
        directory.listFiles()?.forEach { child ->
            if (!child.isDirectory) return@forEach
            runCatching {
                val newest = child.walkTopDown().maxOfOrNull { it.lastModified() } ?: child.lastModified()
                if (newest < cutoff) {
                    child.deleteRecursively()
                    AndroidAgentLogger.info("Tool result spill pruned old run dir: ${child.name}")
                }
            }
        }
    }

    companion object {
        const val MAX_CHARS = 32_000
        const val HEAD_PERCENT = 60

        /** 单条结果落盘上限：再长就只留前一段，避免一次工具调用把 cache 撑爆。 */
        const val MAX_PERSIST_CHARS = 8_000_000
        /** 旧 run 目录保留 7 天；cache 目录由系统在空间紧张时回收，这里只清理明显陈旧的数据。 */
        const val DEFAULT_RETENTION_MILLIS = 7L * 24 * 60 * 60 * 1_000

        /** 截断点落在代理对中间时回退到完整码点边界，避免留下孤立代理项。 */
        internal fun safeEnd(text: String, end: Int): Int {
            if (end <= 0) return 0
            if (end >= text.length) return text.length
            return if (Character.isLowSurrogate(text[end])) end - 1 else end
        }

        /** 起点落在代理对中间时前进到完整码点边界。 */
        internal fun safeStart(text: String, start: Int): Int {
            if (start <= 0) return 0
            if (start >= text.length) return text.length
            return if (Character.isLowSurrogate(text[start])) start + 1 else start
        }

        /** 只保留文件名安全字符，防止 `/`、`..` 等把落盘位置带出运行目录。 */
        internal fun safeSegment(value: String, fallback: String): String {
            val safe = buildString {
                for (char in value.trim().take(120)) {
                    append(if (char.isLetterOrDigit() || char in "-._") char else '_')
                }
            }.trim('.', ' ')
            return safe.ifBlank { fallback }
        }
    }
}
