package io.github.mangi.eta.data.repository

import android.content.Context
import android.util.AtomicFile
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.datastore.SettingsDataStore
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.flow.Flow

internal data class AgentMemorySnapshot(
    val content: String,
    val revision: String,
    val byteSize: Int,
    val lineCount: Int,
)

internal data class AgentMemoryReadResult(
    val snapshot: AgentMemorySnapshot,
    val content: String,
    val startLine: Int?,
    val endLine: Int?,
    val startChar: Int,
    val nextStartLine: Int?,
    val nextStartChar: Int,
    val lineTruncated: Boolean,
    val hasMore: Boolean,
    val matchedLines: Int,
    val skippedLongLines: List<Int>,
)

internal sealed interface AgentMemoryMutation {
    val revision: String

    data class ReplaceRange(
        override val revision: String,
        val startLine: Int,
        val endLine: Int,
        val content: String,
    ) : AgentMemoryMutation

    data class Append(
        override val revision: String,
        val content: String,
    ) : AgentMemoryMutation

    data class Clear(
        override val revision: String,
    ) : AgentMemoryMutation
}

internal sealed interface AgentMemoryWriteResult {
    data class Success(val snapshot: AgentMemorySnapshot) : AgentMemoryWriteResult
    data class Conflict(val snapshot: AgentMemorySnapshot) : AgentMemoryWriteResult
}

internal class AgentMemoryException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** 单一 MEMORY.md 的有界、原子文件存储。 */
internal class AgentMemoryStore(
    rootDir: File,
) {
    private val memoryDir = File(rootDir, DIRECTORY_NAME)
    private val atomicFile = AtomicFile(File(memoryDir, FILE_NAME))
    private val lock = Any()

    fun snapshot(): AgentMemorySnapshot = synchronized(lock) {
        snapshotLocked()
    }

    fun read(
        query: String? = null,
        startLine: Int = DEFAULT_START_LINE,
        maxChars: Int = DEFAULT_READ_CHARS,
        startChar: Int = 0,
    ): AgentMemoryReadResult = synchronized(lock) {
        val snapshot = snapshotLocked()
        val boundedChars = maxChars.coerceIn(MIN_READ_CHARS, MAX_READ_CHARS)
        if (query.isNullOrBlank()) {
            page(snapshot, startLine, startChar, boundedChars)
        } else {
            search(snapshot, query.trim(), startLine, boundedChars)
        }
    }

    fun mutate(mutation: AgentMemoryMutation): AgentMemoryWriteResult = synchronized(lock) {
        val current = snapshotLocked()
        if (mutation.revision != current.revision) {
            return@synchronized AgentMemoryWriteResult.Conflict(current)
        }
        val updated = when (mutation) {
            is AgentMemoryMutation.ReplaceRange -> replaceRange(current, mutation)
            is AgentMemoryMutation.Append -> append(current, mutation.content)
            is AgentMemoryMutation.Clear -> ""
        }
        writeLocked(updated)
        AgentMemoryWriteResult.Success(snapshotOf(updated))
    }

    fun replaceAll(content: String): AgentMemorySnapshot = synchronized(lock) {
        writeLocked(content)
        snapshotOf(content)
    }

    fun replaceAllIfRevision(content: String, revision: String): AgentMemoryWriteResult = synchronized(lock) {
        val current = snapshotLocked()
        if (current.revision != revision) return@synchronized AgentMemoryWriteResult.Conflict(current)
        writeLocked(content)
        AgentMemoryWriteResult.Success(snapshotOf(content))
    }

    private fun snapshotLocked(): AgentMemorySnapshot {
        val file = atomicFile.baseFile
        if (!file.exists()) return snapshotOf("")
        val bytes = try {
            atomicFile.openRead().use { it.readBytes() }
        } catch (throwable: IOException) {
            throw AgentMemoryException(
                code = "MEMORY_READ_FAILED",
                message = AppStrings.get(
                    R.string.repo_err_memory_read_failed,
                    "无法读取记忆文件",
                ),
                cause = throwable,
            )
        }
        if (bytes.size > MAX_FILE_BYTES) {
            throw AgentMemoryException(
                code = "MEMORY_TOO_LARGE",
                message = AppStrings.get(
                    R.string.repo_err_memory_file_exceeds_limit,
                    "记忆文件超过 1 MiB 安全上限",
                ),
            )
        }
        val content = bytes.toString(Charsets.UTF_8)
        return snapshotOf(content, bytes)
    }

    private fun writeLocked(content: String) {
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_FILE_BYTES) {
            throw AgentMemoryException(
                code = "MEMORY_TOO_LARGE",
                message = AppStrings.get(
                    R.string.repo_err_memory_write_exceeds_limit,
                    "记忆文件不能超过 1 MiB UTF-8 字节",
                ),
            )
        }
        if (!memoryDir.exists() && !memoryDir.mkdirs() && !memoryDir.isDirectory) {
            throw AgentMemoryException(
                code = "MEMORY_WRITE_FAILED",
                message = AppStrings.get(
                    R.string.repo_err_memory_dir_create_failed,
                    "无法创建记忆目录",
                ),
            )
        }
        val output = try {
            atomicFile.startWrite()
        } catch (throwable: IOException) {
            throw AgentMemoryException(
                code = "MEMORY_WRITE_FAILED",
                message = AppStrings.get(
                    R.string.repo_err_memory_write_start_failed,
                    "无法开始写入记忆文件",
                ),
                cause = throwable,
            )
        }
        try {
            output.write(bytes)
            atomicFile.finishWrite(output)
        } catch (throwable: Throwable) {
            atomicFile.failWrite(output)
            throw AgentMemoryException(
                code = "MEMORY_WRITE_FAILED",
                message = AppStrings.get(
                    R.string.repo_err_memory_save_failed,
                    "无法保存记忆文件",
                ),
                cause = throwable,
            )
        }
    }

    private fun replaceRange(
        snapshot: AgentMemorySnapshot,
        mutation: AgentMemoryMutation.ReplaceRange,
    ): String {
        val lines = snapshot.content.memoryLines().toMutableList()
        if (
            mutation.startLine < 1 ||
            mutation.endLine < mutation.startLine ||
            mutation.endLine > lines.size
        ) {
            throw AgentMemoryException(
                code = "MEMORY_RANGE_INVALID",
                message = AppStrings.get(
                    R.string.repo_err_memory_invalid_replace_range,
                    "替换行范围无效；请重新读取记忆后再试",
                ),
            )
        }
        val replacement = mutation.content.memoryLines()
        lines.subList(mutation.startLine - 1, mutation.endLine).clear()
        if (replacement.isNotEmpty()) {
            lines.addAll(mutation.startLine - 1, replacement)
        }
        return lines.joinToString("\n")
    }

    private fun append(snapshot: AgentMemorySnapshot, content: String): String {
        if (content.isEmpty()) return snapshot.content
        if (snapshot.content.isEmpty()) return content
        return snapshot.content.trimEnd('\n') + "\n" + content
    }

    private fun page(
        snapshot: AgentMemorySnapshot,
        requestedStartLine: Int,
        requestedStartChar: Int,
        maxChars: Int,
    ): AgentMemoryReadResult {
        val lines = snapshot.content.memoryLines()
        if (lines.isEmpty()) return emptyRead(snapshot)
        var lineIndex = (requestedStartLine - 1).coerceIn(0, lines.size)
        if (lineIndex >= lines.size) return emptyRead(snapshot)
        var charOffset = requestedStartChar.coerceAtLeast(0)
        if (charOffset > 0 && charOffset >= lines[lineIndex].length) {
            lineIndex++
            charOffset = 0
            if (lineIndex >= lines.size) return emptyRead(snapshot)
        }
        val startIndex = lineIndex
        val effectiveStartChar = charOffset
        val output = StringBuilder()
        var lastLine: Int? = null
        var nextLine: Int? = null
        var nextChar = 0
        var lineTruncated = false
        while (lineIndex < lines.size) {
            val line = lines[lineIndex]
            val prefix = "${lineIndex + 1}: "
            val offset = charOffset
            val separator = if (output.isEmpty()) 0 else 1
            val total = separator + prefix.length + (line.length - offset)
            if (output.length + total <= maxChars) {
                if (output.isNotEmpty()) output.append('\n')
                output.append(prefix).append(line, offset, line.length)
                lastLine = lineIndex + 1
                lineIndex++
                charOffset = 0
                if (output.length >= maxChars) break
            } else if (output.isEmpty()) {
                // 单行本身超过一页：只给这一行的一段并留下行内游标，绝不静默丢掉后半句。
                val room = maxChars - prefix.length
                if (room <= 0) {
                    // 连行号前缀都放不下：工具入口不接受 64 字以下的预算（MIN_REQUESTED_READ_CHARS），
                    // 能走到这里的只有内部调用方自己传了小值这一种可能。
                    // 必须整行跳过并往前走一行：写成 nextLine = lineIndex + 1 的话，游标停在原处，
                    // 模型每次续读都拿到同一张空页。
                    nextLine = if (lineIndex + 2 <= lines.size) lineIndex + 2 else null
                    nextChar = 0
                } else {
                    output.append(prefix).append(line, offset, offset + room)
                    lastLine = lineIndex + 1
                    nextLine = lineIndex + 1
                    nextChar = offset + room
                }
                lineTruncated = true
                break
            } else {
                break
            }
        }
        if (!lineTruncated && lineIndex < lines.size) {
            nextLine = lineIndex + 1
            nextChar = 0
        }
        return AgentMemoryReadResult(
            snapshot = snapshot,
            content = output.toString(),
            startLine = if (lastLine == null) null else startIndex + 1,
            endLine = lastLine,
            startChar = if (lastLine == null) 0 else effectiveStartChar,
            nextStartLine = nextLine,
            nextStartChar = nextChar,
            lineTruncated = lineTruncated,
            hasMore = nextLine != null,
            matchedLines = if (lastLine == null) 0 else lastLine - startIndex,
            skippedLongLines = emptyList(),
        )
    }

    private fun emptyRead(snapshot: AgentMemorySnapshot): AgentMemoryReadResult = AgentMemoryReadResult(
        snapshot = snapshot,
        content = "",
        startLine = null,
        endLine = null,
        startChar = 0,
        nextStartLine = null,
        nextStartChar = 0,
        lineTruncated = false,
        hasMore = false,
        matchedLines = 0,
        skippedLongLines = emptyList(),
    )

    private fun search(
        snapshot: AgentMemorySnapshot,
        query: String,
        requestedStartLine: Int,
        maxChars: Int,
    ): AgentMemoryReadResult {
        val lines = snapshot.content.memoryLines()
        val startIndex = (requestedStartLine - 1).coerceIn(0, lines.size)
        val matched = lines.indices.filter { index ->
            index >= startIndex && lines[index].contains(query, ignoreCase = true)
        }
        val included = linkedSetOf<Int>()
        matched.forEach { index ->
            for (candidate in (index - SEARCH_CONTEXT_LINES)..(index + SEARCH_CONTEXT_LINES)) {
                if (candidate in startIndex until lines.size) included += candidate
            }
        }
        val output = StringBuilder()
        var firstIncluded: Int? = null
        var lastIncluded: Int? = null
        var nextLine: Int? = null
        val skippedLongLines = ArrayList<Int>()
        for (index in included) {
            val rendered = "${index + 1}: ${lines[index]}"
            // 一行单页放不下就不切半句：点名让模型改用分页读取，切掉的尾部在搜索模式里补不回来。
            if (rendered.length > maxChars) {
                skippedLongLines += index + 1
                continue
            }
            val gap = when {
                output.isEmpty() -> ""
                lastIncluded != null && index > lastIncluded + 1 -> "\n…\n"
                else -> "\n"
            }
            if (output.isNotEmpty() && output.length + gap.length + rendered.length > maxChars) {
                nextLine = index + 1
                break
            }
            output.append(gap).append(rendered)
            firstIncluded = firstIncluded ?: index
            lastIncluded = index
            if (output.length >= maxChars) {
                nextLine = index + 2
                break
            }
        }
        return AgentMemoryReadResult(
            snapshot = snapshot,
            content = output.toString(),
            startLine = firstIncluded?.plus(1),
            endLine = lastIncluded?.plus(1),
            startChar = 0,
            nextStartLine = nextLine,
            nextStartChar = 0,
            lineTruncated = false,
            hasMore = nextLine != null,
            matchedLines = matched.size,
            skippedLongLines = skippedLongLines,
        )
    }

    private fun snapshotOf(
        content: String,
        bytes: ByteArray = content.toByteArray(Charsets.UTF_8),
    ): AgentMemorySnapshot = AgentMemorySnapshot(
        content = content,
        revision = sha256(bytes),
        byteSize = bytes.size,
        lineCount = content.memoryLines().size,
    )

    private fun String.memoryLines(): List<String> =
        if (isEmpty()) emptyList() else split('\n')

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString(separator = "") { byte ->
                (byte.toInt() and 0xff).toString(16).padStart(2, '0')
            }

    companion object {
        const val MAX_FILE_BYTES = 1024 * 1024
        const val DEFAULT_READ_CHARS = 12_000
        const val MAX_READ_CHARS = 32_000
        const val MIN_READ_CHARS = 1
        /**
         * 工具与目录接受的最小页：每行前面还有 `行号: ` 这段前缀，它不算内容。
         *
         * 目录原先声明下限 1，`max_chars=1` 却连"1: "都放不下：这一页排不出任何正文，模型按
         * next_start_line 续读拿到的是一圈圈空页（#132 那一族：参数收下却不生效）。现在在入口就把
         * 这种请求挡掉，报出可用的下限；[MIN_READ_CHARS] 仍是存储层自己的裁剪下限，内部调用方按
         * 更小的预算取片段不受影响。1 MiB 上限的文件最多约 105 万行，行号前缀最长 9 字，64 足够留出正文。
         */
        const val MIN_REQUESTED_READ_CHARS = 64
        const val MAX_WRITE_CONTENT_CHARS = 3_500
        private const val DIRECTORY_NAME = "memory"
        private const val FILE_NAME = "MEMORY.md"
        private const val DEFAULT_START_LINE = 1
        private const val SEARCH_CONTEXT_LINES = 1
    }
}

internal object AgentMemoryRepository {
    @Volatile
    private lateinit var store: AgentMemoryStore

    fun init(context: Context) {
        if (!::store.isInitialized) {
            store = AgentMemoryStore(context.applicationContext.filesDir)
        }
    }

    fun snapshot(): AgentMemorySnapshot {
        ensureInitialized()
        return store.snapshot()
    }

    fun read(
        query: String? = null,
        startLine: Int = 1,
        maxChars: Int = AgentMemoryStore.DEFAULT_READ_CHARS,
        startChar: Int = 0,
    ): AgentMemoryReadResult {
        ensureInitialized()
        return store.read(query, startLine, maxChars, startChar)
    }

    fun mutate(mutation: AgentMemoryMutation): AgentMemoryWriteResult {
        ensureInitialized()
        return store.mutate(mutation)
    }

    fun replaceAll(content: String): AgentMemorySnapshot {
        ensureInitialized()
        return store.replaceAll(content)
    }

    /**
     * 界面保存走这一条：只有磁盘内容仍是用户看到的那一版才写。
     *
     * `replaceAll` 无条件覆盖，用户在记忆页编辑期间 Agent 的 `memory_write` 会被这一次保存
     * 悄悄抹掉，界面上照旧显示"记忆已保存"。冲突返回磁盘现状，由界面决定是否再写。
     */
    fun replaceAllIfRevision(content: String, revision: String): AgentMemoryWriteResult {
        ensureInitialized()
        return store.replaceAllIfRevision(content, revision)
    }

    fun enabledFlow(): Flow<Boolean> = SettingsDataStore.memoryEnabledFlow()

    suspend fun isEnabled(): Boolean = SettingsDataStore.settings().memoryEnabled

    suspend fun setEnabled(enabled: Boolean) = SettingsDataStore.setMemoryEnabled(enabled)

    private fun ensureInitialized() {
        check(::store.isInitialized) {
            "AgentMemoryRepository.init(context) must be called in Application.onCreate()"
        }
    }
}
