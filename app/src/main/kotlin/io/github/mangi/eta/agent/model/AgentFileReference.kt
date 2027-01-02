package io.github.mangi.eta.agent.model

enum class AgentFileReferenceKind {
    File,
    Directory,
}

data class AgentFileReference(
    val displayName: String,
    val absolutePath: String,
    val kind: AgentFileReferenceKind,
)

data class AgentPromptReference(
    val kind: String,
    val id: String,
    val name: String,
)

internal data class AgentFileReferencePrompt(
    val request: String,
    val references: List<AgentFileReference>,
    val promptReferences: List<AgentPromptReference> = emptyList(),
)

internal object AgentFileReferencePolicy {
    fun canSend(
        references: List<AgentFileReference>,
        terminalToolsEnabled: Boolean,
    ): Boolean = references.isEmpty() || terminalToolsEnabled

    fun titleSource(
        request: String,
        references: List<AgentFileReference>,
    ): String = request.ifBlank { references.firstOrNull()?.displayName.orEmpty() }
}

/** 生成并解析 Eta 自己写入用户消息的本地路径上下文。 */
internal object AgentFileReferencePromptCodec {
    private const val FILES_HEADER = "# Files mentioned by the user:"
    private const val CAPABILITIES_HEADER = "# Referenced skills and plugins:"
    private const val REQUEST_HEADER = "## My request:"
    private const val ENTRY_PREFIX = "## "

    fun format(
        request: String,
        references: List<AgentFileReference>,
        promptReferences: List<AgentPromptReference> = emptyList(),
    ): String {
        val uniqueReferences = references.distinctBy { it.absolutePath }
        val uniquePromptReferences = promptReferences
            .filter { it.kind.isNotBlank() && it.id.isNotBlank() }
            .distinctBy { it.kind to it.id }
        if (uniqueReferences.isEmpty() && uniquePromptReferences.isEmpty()) return request

        return buildString {
            if (uniqueReferences.isNotEmpty()) {
                appendLine(FILES_HEADER)
                appendLine()
                uniqueReferences.forEachIndexed { index, reference ->
                    if (index > 0) appendLine()
                    append(ENTRY_PREFIX)
                    append(reference.displayLabel)
                    append(": ")
                    appendLine(reference.absolutePath)
                }
            }
            if (uniquePromptReferences.isNotEmpty()) {
                if (uniqueReferences.isNotEmpty()) appendLine()
                appendLine(CAPABILITIES_HEADER)
                appendLine()
                uniquePromptReferences.forEachIndexed { index, reference ->
                    if (index > 0) appendLine()
                    append(ENTRY_PREFIX)
                    append(if (reference.kind == "skill") "Skill" else "Plugin")
                    append(": ")
                    append(reference.name.replace('\n', ' ').replace('\r', ' ').trim().ifBlank { reference.id })
                    append(" [id=")
                    append(reference.id.replace('\n', ' ').replace('\r', ' ').trim())
                    append("]")
                    appendLine()
                }
            }
            appendLine()
            append(REQUEST_HEADER)
            if (request.isNotEmpty()) {
                appendLine()
                appendLine()
                append(request)
            }
        }
    }

    fun parse(content: String): AgentFileReferencePrompt {
        val raw = AgentFileReferencePrompt(request = content, references = emptyList())
        var cursor = 0
        var references = emptyList<AgentFileReference>()

        val filesPrefix = "$FILES_HEADER\n\n"
        if (content.startsWith(filesPrefix)) {
            val entriesStart = filesPrefix.length
            val capsDelimiter = "\n\n$CAPABILITIES_HEADER"
            val requestDelimiter = "\n\n$REQUEST_HEADER"
            val capsIndex = content.indexOf(capsDelimiter, entriesStart)
            val requestIndex = content.indexOf(requestDelimiter, entriesStart)
            val delimiterIndex = listOf(capsIndex, requestIndex).filter { it >= 0 }.minOrNull()
                ?: return raw
            val entriesText = content.substring(entriesStart, delimiterIndex)
            val parsed = parseEntries(entriesText, ::parseReference) ?: return raw
            references = parsed.distinctBy { it.absolutePath }
            cursor = delimiterIndex + 2
        }

        var promptReferences = emptyList<AgentPromptReference>()
        if (content.startsWith(CAPABILITIES_HEADER, cursor)) {
            val capsPrefix = "$CAPABILITIES_HEADER\n\n"
            if (!content.startsWith(capsPrefix, cursor)) return raw
            val entriesStart = cursor + capsPrefix.length
            val requestIndex = content.indexOf("\n\n$REQUEST_HEADER", entriesStart)
            if (requestIndex < 0) return raw
            val entriesText = content.substring(entriesStart, requestIndex)
            val parsed = parseEntries(entriesText, ::parsePromptReference) ?: return raw
            promptReferences = parsed.distinctBy { it.kind to it.id }
            cursor = requestIndex + 2
        }

        if (cursor == 0 || !content.startsWith(REQUEST_HEADER, cursor)) return raw
        val requestStart = cursor + REQUEST_HEADER.length
        val request = when {
            requestStart == content.length -> ""
            content.getOrNull(requestStart) == '\n' -> {
                val textStart = requestStart + 1
                when {
                    textStart == content.length -> ""
                    content.getOrNull(textStart) == '\n' -> content.substring(textStart + 1)
                    else -> content.substring(textStart)
                }
            }
            else -> return raw
        }
        return AgentFileReferencePrompt(
            request = request,
            references = references,
            promptReferences = promptReferences,
        )
    }

    private fun <T> parseEntries(text: String, parser: (String) -> T?): List<T>? {
        val chunks = text.split("\n\n")
        val result = chunks.map { parser(it) ?: return null }
        return result
    }

    private fun parseReference(line: String): AgentFileReference? {
        if (!line.startsWith(ENTRY_PREFIX) || line.contains('\n')) return null
        val body = line.removePrefix(ENTRY_PREFIX)
        val delimiterIndex = body.lastIndexOf(": /")
        if (delimiterIndex <= 0) return null
        val rawLabel = body.substring(0, delimiterIndex)
        val absolutePath = body.substring(delimiterIndex + 2)
        val isDirectory = rawLabel.endsWith('/')
        val displayName = rawLabel.removeSuffix("/")
        if (
            displayName.isBlank() ||
            displayName.hasUnsupportedControlCharacter() ||
            !absolutePath.startsWith('/') ||
            absolutePath.hasUnsupportedControlCharacter()
        ) {
            return null
        }
        return AgentFileReference(
            displayName = displayName,
            absolutePath = absolutePath,
            kind = if (isDirectory) AgentFileReferenceKind.Directory else AgentFileReferenceKind.File,
        )
    }

    private fun parsePromptReference(line: String): AgentPromptReference? {
        if (!line.startsWith(ENTRY_PREFIX) || line.contains('\n')) return null
        val body = line.removePrefix(ENTRY_PREFIX)
        val kind = when {
            body.startsWith("Skill: ") -> "skill"
            body.startsWith("Plugin: ") -> "plugin"
            else -> return null
        }
        val rest = body.substringAfter(": ")
        val idStart = rest.lastIndexOf(" [id=")
        if (idStart <= 0 || !rest.endsWith("]")) return null
        val name = rest.substring(0, idStart).trim()
        val id = rest.substring(idStart + 5, rest.length - 1).trim()
        if (name.isBlank() || id.isBlank()) return null
        if (name.hasUnsupportedControlCharacter() || id.hasUnsupportedControlCharacter()) return null
        return AgentPromptReference(kind = kind, id = id, name = name)
    }

    private val AgentFileReference.displayLabel: String
        get() = displayName + if (kind == AgentFileReferenceKind.Directory) "/" else ""
}

internal fun String.hasUnsupportedControlCharacter(): Boolean =
    any { it == '\u0000' || it == '\r' || it == '\n' || it.isISOControl() }
