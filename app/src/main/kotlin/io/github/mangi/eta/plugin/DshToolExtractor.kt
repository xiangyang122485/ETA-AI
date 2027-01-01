package io.github.mangi.eta.plugin

import org.json.JSONArray
import org.json.JSONObject

/**
 * 从 DSH 风格插件的 Cordis 模块源码中静态识别工具声明，并转换成 Eta 的 function schema。
 *
 * 这里只读取对象字面量里的 name/description/parameters，不执行任何脚本，也不解析变量引用或动态注册；
 * 识别不到或参数不是字面量的工具仍会生成一个无参数 schema，由用户在 ETAP 清单里覆盖。
 */
internal object DshToolExtractor {
    private const val MAX_SOURCE_TOOLS = 64
    private const val MAX_NAME_LENGTH = 64
    private const val MAX_DESCRIPTION_LENGTH = 2000

    data class ExtractedTool(
        val agentName: String,
        val sourceName: String,
        val description: String,
        val schema: JSONObject,
        val risk: String = "HIGH_RISK",
    )

    data class ExtractedPromptSection(
        val name: String,
        val order: Int,
        val text: String,
        val complete: Boolean = false,
    )

    fun extract(sources: Collection<String>): List<ExtractedTool> {
        val rawTools = LinkedHashMap<String, RawTool>()
        sources.forEach { source ->
            listOf("tools.register", "defineTool", "registerTool").forEach { marker ->
                var cursor = 0
                var inspected = 0
                while (cursor < source.length && inspected < MAX_SOURCE_TOOLS) {
                    val hit = source.indexOf(marker, cursor)
                    if (hit < 0) break
                    cursor = hit + marker.length
                    if (!isMarkerBoundary(source, hit, marker)) continue
                    inspected += 1
                    var open = cursor
                    while (open < source.length && source[open].isWhitespace()) open++
                    if (open >= source.length || source[open] != '(') continue
                    var literalStart = open + 1
                    while (literalStart < source.length && source[literalStart].isWhitespace()) literalStart++
                    if (literalStart >= source.length || source[literalStart] != '{') continue
                    val literal = readBalancedObject(source, literalStart) ?: continue
                    val parsed = parseToolLiteral(literal) ?: continue
                    if (parsed.name.isNotEmpty() && !rawTools.containsKey(parsed.name)) {
                        rawTools[parsed.name] = parsed
                    }
                }
            }
        }
        val usedNames = LinkedHashSet<String>()
        return rawTools.values.take(EtapPackageLoader.MAX_SIDECAR_TOOLS).map { raw ->
            val agentName = agentName(raw.name, usedNames)
            val description = raw.description.ifBlank { "DSH 兼容工具 ${raw.name}" }.take(MAX_DESCRIPTION_LENGTH)
            ExtractedTool(agentName, raw.name, description, buildSchema(agentName, description, raw.parameters), classifyRisk(raw))
        }
    }

    fun extractPromptSections(sources: Collection<String>): List<ExtractedPromptSection> {
        val sections = ArrayList<ExtractedPromptSection>()
        val seenTexts = LinkedHashSet<String>()
        sources.forEach { source ->
            var cursor = 0
            while (cursor < source.length && sections.size < 8) {
                val marker = "systemPrompt.section"
                val hit = source.indexOf(marker, cursor)
                if (hit < 0) break
                cursor = hit + marker.length
                var open = cursor
                while (open < source.length && source[open].isWhitespace()) open++
                if (open >= source.length || source[open] != '(') continue
                var literalStart = open + 1
                while (literalStart < source.length && source[literalStart].isWhitespace()) literalStart++
                if (literalStart >= source.length || source[literalStart] != '{') continue
                val literal = readBalancedObject(source, literalStart) ?: continue
                val section = parseSectionLiteral(literal) ?: continue
                if (seenTexts.add(section.text)) sections += section
            }
        }
        return sections
    }

    private fun parseSectionLiteral(literal: String): ExtractedPromptSection? {
        val body = literal.trim().removePrefix("{").removeSuffix("}")
        var name = "section"
        var order = 0
        var text = ""
        var complete = false
        splitTopLevel(body, ',').forEach { segment ->
            val colon = findTopLevelColon(segment) ?: return@forEach
            val rawKey = segment.substring(0, colon).trim()
            val key = when {
                rawKey.length >= 2 && (rawKey.first() == '"' || rawKey.first() == '\'') && rawKey.last() == rawKey.first() ->
                    unescape(rawKey.substring(1, rawKey.length - 1)) ?: return@forEach
                IDENTIFIER.matches(rawKey) -> rawKey
                else -> return@forEach
            }
            val rawValue = segment.substring(colon + 1).trim()
            when (key) {
                "name" -> name = parseStringLiteral(rawValue)?.take(80).orEmpty().ifBlank { "section" }
                "order" -> order = (parseJsLiteral(rawValue) as? Number)?.toInt() ?: 0
                "text" -> text = parseStringLiteral(rawValue).orEmpty()
                "complete" -> complete = rawValue.trim() == "true"
            }
        }
        val normalized = text.trim().take(EtapPackageLoader.MAX_PROMPT_TEXT_LENGTH)
        if (normalized.isEmpty()) return null
        return ExtractedPromptSection(name, order, normalized, complete)
    }

    private fun classifyRisk(raw: RawTool): String {
        val explicit = raw.risk.trim().lowercase().replace('-', '_').replace(' ', '_')
        when (explicit) {
            "read_only", "readonly", "read", "safe" -> return "READ_ONLY"
            "action", "write", "confirm" -> return "ACTION"
            "high_risk", "highrisk", "dangerous" -> return "HIGH_RISK"
        }
        val annotations = raw.annotations
        if (annotations != null && (
                annotations.optBoolean("readOnlyHint", false) ||
                    annotations.optBoolean("readonlyHint", false) ||
                    annotations.optBoolean("read_only_hint", false)
                )
        ) return "READ_ONLY"
        return "HIGH_RISK"
    }

    fun agentName(sourceName: String, used: MutableSet<String>): String {
        val cleaned = sourceName.lowercase()
            .replace(Regex("[^a-z0-9_]+"), "_")
            .trim('_')
            .take(MAX_NAME_LENGTH)
        val base = when {
            cleaned.isEmpty() -> "dsh_tool"
            !cleaned.first().isLetter() -> "t_$cleaned"
            else -> cleaned
        }.take(MAX_NAME_LENGTH).trimEnd('_').ifEmpty { "dsh_tool" }
        if (used.add(base)) return base
        for (suffixIndex in 2..99) {
            val suffix = "_$suffixIndex"
            val candidate = base.take(MAX_NAME_LENGTH - suffix.length).trimEnd('_') + suffix
            if (used.add(candidate)) return candidate
        }
        var fallback = "dsh_tool_${used.size}"
        while (!used.add(fallback)) fallback += "_x"
        return fallback.take(MAX_NAME_LENGTH)
    }

    fun buildSchema(agentName: String, description: String, rawParameters: JSONObject?): JSONObject {
        val parameters = JSONObject().put("type", "object").put("properties", JSONObject())
        if (rawParameters != null) {
            if (rawParameters.optJSONObject("properties") != null) {
                val sanitized = sanitizeSchemaObject(rawParameters)
                parameters.put("properties", sanitized.optJSONObject("properties") ?: JSONObject())
                val required = sanitized.optJSONArray("required")
                if (required != null && required.length() > 0) parameters.put("required", required)
            } else {
                val properties = JSONObject()
                val required = JSONArray()
                rawParameters.keys().forEach { key ->
                    val value = rawParameters.opt(key)
                    val spec = when (value) {
                        is JSONObject -> {
                            val copy = sanitizeSchemaObject(value)
                            copy.remove("required")
                            if (!copy.has("type")) copy.put("type", "string")
                            if (value.optBoolean("required", false)) required.put(key)
                            copy
                        }
                        is String -> JSONObject().put("type", value.takeIf { it in SCHEMA_TYPES } ?: "string")
                        else -> JSONObject().put("type", "string")
                    }
                    properties.put(key, spec)
                }
                parameters.put("properties", properties)
                if (required.length() > 0) parameters.put("required", required)
            }
        }
        return JSONObject()
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", agentName)
                    .put("description", description)
                    .put("parameters", parameters),
            )
    }

    private fun sanitizeSchemaObject(source: JSONObject): JSONObject {
        val result = JSONObject()
        val required = JSONArray()
        source.optJSONArray("required")?.let { existing ->
            for (index in 0 until existing.length()) {
                val item = existing.opt(index)
                if (item is String) required.put(item)
            }
        }
        source.keys().forEach { key ->
            if (key == "required") return@forEach
            val value = source.opt(key)
            if (key == "properties" && value is JSONObject) {
                val properties = JSONObject()
                value.keys().forEach { propertyKey ->
                    val propertyValue = value.opt(propertyKey)
                    if (propertyValue is JSONObject) {
                        if (propertyValue.optBoolean("required", false)) required.put(propertyKey)
                        val cleaned = sanitizeSchemaObject(propertyValue)
                        cleaned.remove("required")
                        if (!cleaned.has("type")) cleaned.put("type", "string")
                        properties.put(propertyKey, cleaned)
                    } else {
                        properties.put(propertyKey, propertyValue)
                    }
                }
                result.put("properties", properties)
            } else if (value is JSONObject) {
                result.put(key, sanitizeSchemaObject(value))
            } else {
                result.put(key, value)
            }
        }
        if (required.length() > 0) {
            val deduped = JSONArray()
            for (index in 0 until required.length()) {
                val item = required.optString(index)
                if (item.isNotEmpty() && (0 until deduped.length()).none { deduped.optString(it) == item }) deduped.put(item)
            }
            result.put("required", deduped)
        }
        return result
    }

    private data class RawTool(
        val name: String,
        val description: String,
        val parameters: JSONObject?,
        val risk: String = "",
        val annotations: JSONObject? = null,
    )

    private fun isMarkerBoundary(source: String, hit: Int, marker: String): Boolean {
        if (marker.contains('.')) return true
        val previous = source.getOrNull(hit - 1)
        return previous == null || !(previous.isLetterOrDigit() || previous == '_' || previous == '$')
    }

    private fun readBalancedObject(source: String, start: Int): String? {
        var depth = 0
        var index = start
        while (index < source.length) {
            val ch = source[index]
            when {
                ch == '\'' || ch == '"' || ch == '`' -> {
                    index = skipString(source, index)
                    if (index < 0) return null
                }
                ch == '/' && source.getOrNull(index + 1) == '/' -> {
                    index = source.indexOf('\n', index).let { if (it < 0) source.length else it + 1 }
                    continue
                }
                ch == '/' && source.getOrNull(index + 1) == '*' -> {
                    val end = source.indexOf("*/", index + 2)
                    if (end < 0) return null
                    index = end + 2
                    continue
                }
                ch == '{' -> depth += 1
                ch == '}' -> {
                    depth -= 1
                    if (depth == 0) return source.substring(start, index + 1)
                }
            }
            index += 1
        }
        return null
    }

    private fun skipString(source: String, start: Int): Int {
        val quote = source[start]
        var index = start + 1
        while (index < source.length) {
            val ch = source[index]
            if (ch == '\\') {
                index += 2
                continue
            }
            if (ch == quote) return index + 1
            index += 1
        }
        return -1
    }

    private fun parseToolLiteral(literal: String): RawTool? {
        val body = literal.trim().removePrefix("{").removeSuffix("}")
        var name = ""
        var description = ""
        var parameters: JSONObject? = null
        var risk = ""
        var annotations: JSONObject? = null
        splitTopLevel(body, ',').forEach { segment ->
            val colon = findTopLevelColon(segment) ?: return@forEach
            val rawKey = segment.substring(0, colon).trim()
            val key = when {
                rawKey.length >= 2 && (rawKey.first() == '"' || rawKey.first() == '\'') && rawKey.last() == rawKey.first() ->
                    unescape(rawKey.substring(1, rawKey.length - 1)) ?: return@forEach
                IDENTIFIER.matches(rawKey) -> rawKey
                else -> return@forEach
            }
            val rawValue = segment.substring(colon + 1).trim()
            when (key) {
                "name" -> name = parseStringLiteral(rawValue)?.take(MAX_NAME_LENGTH).orEmpty()
                "description" -> description = parseStringLiteral(rawValue)?.take(MAX_DESCRIPTION_LENGTH).orEmpty()
                "parameters", "inputSchema", "schema" -> if (parameters == null) {
                    parameters = parseJsLiteral(rawValue) as? JSONObject
                }
                "risk" -> risk = parseStringLiteral(rawValue).orEmpty()
                "annotations" -> annotations = parseJsLiteral(rawValue) as? JSONObject
            }
        }
        if (name.isBlank() || !TOOL_NAME_PATTERN.matches(name)) return null
        return RawTool(name, description, parameters, risk, annotations)
    }

    private fun splitTopLevel(text: String, delimiter: Char): List<String> {
        val parts = ArrayList<String>()
        var start = 0
        var index = 0
        var depth = 0
        while (index < text.length) {
            val ch = text[index]
            when {
                ch == '\'' || ch == '"' || ch == '`' -> {
                    index = skipString(text, index)
                    if (index < 0) return emptyList()
                    continue
                }
                ch == '/' && text.getOrNull(index + 1) == '/' -> {
                    index = text.indexOf('\n', index).let { if (it < 0) text.length else it + 1 }
                    continue
                }
                ch == '/' && text.getOrNull(index + 1) == '*' -> {
                    val end = text.indexOf("*/", index + 2)
                    if (end < 0) return emptyList()
                    index = end + 2
                    continue
                }
                ch == '{' || ch == '[' || ch == '(' -> depth += 1
                ch == '}' || ch == ']' || ch == ')' -> depth -= 1
                ch == delimiter && depth == 0 -> {
                    parts += text.substring(start, index)
                    start = index + 1
                }
            }
            index += 1
        }
        if (depth != 0) return emptyList()
        parts += text.substring(start)
        return parts
    }

    private fun findTopLevelColon(text: String): Int? {
        var index = 0
        var depth = 0
        while (index < text.length) {
            val ch = text[index]
            when {
                ch == '\'' || ch == '"' || ch == '`' -> {
                    index = skipString(text, index)
                    if (index < 0) return null
                    continue
                }
                ch == '/' && text.getOrNull(index + 1) == '/' -> {
                    index = text.indexOf('\n', index).let { if (it < 0) text.length else it + 1 }
                    continue
                }
                ch == '/' && text.getOrNull(index + 1) == '*' -> {
                    val end = text.indexOf("*/", index + 2)
                    if (end < 0) return null
                    index = end + 2
                    continue
                }
                ch == '{' || ch == '[' || ch == '(' -> depth += 1
                ch == '}' || ch == ']' || ch == ')' -> depth -= 1
                ch == ':' && depth == 0 -> return index
            }
            index += 1
        }
        return null
    }

    private fun parseStringLiteral(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.length < 2) return null
        val quote = trimmed.first()
        if (quote != '\'' && quote != '"' && quote != '`') return null
        if (trimmed.last() != quote) return null
        val inner = trimmed.substring(1, trimmed.length - 1)
        if (quote == '`' && inner.contains("\${")) return null
        return unescape(inner)
    }

    private fun unescape(text: String): String? {
        val output = StringBuilder()
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            if (ch != '\\') {
                output.append(ch)
                index += 1
                continue
            }
            if (index + 1 >= text.length) return null
            val next = text[index + 1]
            when (next) {
                'n' -> output.append('\n')
                't' -> output.append('\t')
                'r' -> output.append('\r')
                'b' -> output.append('\b')
                'f' -> output.append('\u000C')
                'v' -> output.append('\u000B')
                '0' -> output.append('\u0000')
                '\\' -> output.append('\\')
                '\'' -> output.append('\'')
                '"' -> output.append('"')
                '`' -> output.append('`')
                '\n' -> Unit
                'u' -> {
                    val hex = text.substring(index + 2, minOf(text.length, index + 6))
                    val code = hex.toIntOrNull(16)
                    if (hex.length != 4 || code == null) return null
                    output.append(code.toChar())
                    index += 4
                }
                'x' -> {
                    val hex = text.substring(index + 2, minOf(text.length, index + 4))
                    val code = hex.toIntOrNull(16)
                    if (hex.length != 2 || code == null) return null
                    output.append(code.toChar())
                    index += 2
                }
                else -> output.append(next)
            }
            index += 2
        }
        return output.toString()
    }

    private fun parseJsLiteral(raw: String): Any? = runCatching { JsLiteralParser(raw).parse() }.getOrNull()

    private class JsLiteralParser(private val source: String) {
        private var index = 0

        fun parse(): Any? {
            val value = parseValue()
            skipWhitespace()
            check(index == source.length)
            return value
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            check(index < source.length)
            return when (val ch = source[index]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '\'', '"', '`' -> parseString()
                't' -> parseKeyword("true", true)
                'f' -> parseKeyword("false", false)
                'n' -> parseKeyword("null", JSONObject.NULL)
                '-', '+' -> parseNumber()
                in '0'..'9' -> parseNumber()
                else -> error("unsupported literal $ch")
            }
        }

        private fun parseObject(): JSONObject {
            check(source[index] == '{')
            index += 1
            val result = JSONObject()
            skipWhitespace()
            if (peek() == '}') {
                index += 1
                return result
            }
            while (true) {
                skipWhitespace()
                val key = when (val ch = source[index]) {
                    '\'', '"', '`' -> parseString()
                    else -> parseIdentifier()
                }
                skipWhitespace()
                check(peek() == ':')
                index += 1
                result.put(key, parseValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> {
                        index += 1
                        skipWhitespace()
                        if (peek() == '}') {
                            index += 1
                            return result
                        }
                    }
                    '}' -> {
                        index += 1
                        return result
                    }
                    else -> error("invalid object")
                }
            }
        }

        private fun parseArray(): JSONArray {
            check(source[index] == '[')
            index += 1
            val result = JSONArray()
            skipWhitespace()
            if (peek() == ']') {
                index += 1
                return result
            }
            while (true) {
                result.put(parseValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> {
                        index += 1
                        skipWhitespace()
                        if (peek() == ']') {
                            index += 1
                            return result
                        }
                    }
                    ']' -> {
                        index += 1
                        return result
                    }
                    else -> error("invalid array")
                }
            }
        }

        private fun parseString(): String {
            val quote = source[index]
            index += 1
            val start = index
            while (index < source.length) {
                val ch = source[index]
                if (ch == '\\') {
                    index += 2
                    continue
                }
                if (ch == quote) {
                    val inner = source.substring(start, index)
                    index += 1
                    if (quote == '`' && inner.contains("\${")) error("template interpolation")
                    return unescape(inner) ?: error("invalid escape")
                }
                index += 1
            }
            error("unterminated string")
        }

        private fun parseIdentifier(): String {
            val start = index
            while (index < source.length && (source[index].isLetterOrDigit() || source[index] == '_' || source[index] == '$')) {
                index += 1
            }
            check(index > start)
            return source.substring(start, index)
        }

        private fun parseKeyword(word: String, value: Any): Any {
            check(source.startsWith(word, index))
            val end = index + word.length
            check(end >= source.length || !(source[end].isLetterOrDigit() || source[end] == '_'))
            index = end
            return value
        }

        private fun parseNumber(): Any {
            val start = index
            if (source.getOrNull(index) == '-' || source.getOrNull(index) == '+') index += 1
            while (index < source.length && (source[index].isDigit() || source[index] in ".eE+-")) index += 1
            val text = source.substring(start, index).trimStart('+')
            return text.toLongOrNull() ?: text.toDoubleOrNull() ?: error("invalid number")
        }

        private fun peek(): Char? = source.getOrNull(index)

        private fun skipWhitespace() {
            while (index < source.length && source[index].isWhitespace()) index += 1
        }
    }

    private val IDENTIFIER = Regex("^[A-Za-z_$][A-Za-z0-9_$]*$")
    private val TOOL_NAME_PATTERN = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$")
    private val SCHEMA_TYPES = setOf("string", "number", "integer", "boolean", "array", "object")
}