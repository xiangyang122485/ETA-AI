package io.github.mangi.eta.agent.knowledge

import io.github.mangi.eta.plugin.KnowledgeParserContribution
import io.github.mangi.eta.plugin.PluginKnowledgeParser
import io.github.mangi.eta.plugin.PluginKnowledgeRequest
import io.github.mangi.eta.plugin.PluginKnowledgeResult
import io.github.mangi.eta.plugin.PluginKnowledgeSegment
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** Host-owned adapter of an ETAP knowledge parser script; document bytes travel via a one-time handle. */
internal object EtapKnowledgeParserFactory {
    const val MAX_TEXT_CHARS = 1_500_000
    private const val MAX_SEGMENTS = 2_000
    private const val MAX_NOTES = 20
    private val FORMATS = setOf("pdf", "word", "presentation", "spreadsheet", "text", "webpage")

    fun contribution(
        id: String,
        name: String,
        script: String,
        execute: (script: String, argumentsJson: String, document: ByteArray, isCancelled: () -> Boolean) -> String,
    ): KnowledgeParserContribution {
        require(script.isNotBlank()) { "ETAP_KNOWLEDGE_SCRIPT_EMPTY" }
        return KnowledgeParserContribution(
            id = id,
            name = name,
            parser = PluginKnowledgeParser { request, isCancelled ->
                parse(script, request, execute, isCancelled)
            },
        )
    }

    private fun parse(
        script: String,
        request: PluginKnowledgeRequest,
        execute: (String, String, ByteArray, () -> Boolean) -> String,
        isCancelled: () -> Boolean,
    ): PluginKnowledgeResult {
        val document = JSONObject()
            .put("displayName", request.displayName.take(240))
            .put("mimeType", request.mimeType.take(120))
            .put("formatHint", request.formatHint.take(32))
            .put("sizeBytes", request.bytes.size)
        val arguments = JSONObject()
            .put("document", document)
            .put("locale", Locale.getDefault().toLanguageTag())
        val raw = execute(script, arguments.toString(), request.bytes, isCancelled)
        val response = runCatching { JSONObject(raw) }.getOrElse {
            throw KnowledgeException("KNOWLEDGE_PLUGIN_FAILED", "插件文档解析器返回了无法解析的数据")
        }
        if (!response.optBoolean("ok", false)) {
            val message = response.optString("message").trim().take(240)
            throw KnowledgeException("KNOWLEDGE_PLUGIN_FAILED", message.ifBlank { "插件文档解析失败" })
        }
        val rawFormat = response.optString("format").trim().lowercase()
        val format = rawFormat.takeIf { it in FORMATS }
        val segments = mutableListOf<PluginKnowledgeSegment>()
        var totalChars = 0L
        val rawSegments = response.optJSONArray("segments")
        if (rawSegments != null) {
            if (rawSegments.length() > MAX_SEGMENTS) {
                throw KnowledgeException("KNOWLEDGE_PLUGIN_FAILED", "插件返回的段落数量过多")
            }
            for (index in 0 until rawSegments.length()) {
                val item = rawSegments.opt(index)
                val locator: String
                val text: String
                when (item) {
                    is JSONObject -> {
                        locator = item.optString("locator").trim().take(80)
                        text = item.optString("text").trim()
                    }
                    is String -> {
                        locator = ""
                        text = item.trim()
                    }
                    else -> continue
                }
                if (text.isEmpty()) continue
                totalChars += text.length
                if (totalChars > MAX_TEXT_CHARS) {
                    throw KnowledgeException("KNOWLEDGE_PLUGIN_FAILED", "插件返回的正文超过大小限制")
                }
                segments += PluginKnowledgeSegment(locator.ifBlank { "段${index + 1}" }, text)
            }
        } else {
            val text = response.optString("text").trim()
            if (text.length > MAX_TEXT_CHARS) {
                throw KnowledgeException("KNOWLEDGE_PLUGIN_FAILED", "插件返回的正文超过大小限制")
            }
            if (text.isNotEmpty()) {
                var ordinal = 0
                text.split(Regex("\n[ \t]*\n")).forEach { paragraph ->
                    val body = paragraph.trim()
                    if (body.isNotEmpty()) {
                        ordinal++
                        segments += PluginKnowledgeSegment("段$ordinal", body)
                    }
                }
            }
        }
        if (segments.isEmpty()) {
            throw KnowledgeException("KNOWLEDGE_PLUGIN_NO_TEXT", "插件文档解析器没有返回正文")
        }
        val notes = mutableListOf<String>()
        val rawNotes = response.optJSONArray("notes")
        if (rawNotes != null) {
            for (index in 0 until minOf(rawNotes.length(), MAX_NOTES)) {
                val note = rawNotes.optString(index).trim().take(240)
                if (note.isNotEmpty()) notes += note
            }
        }
        return PluginKnowledgeResult(format = format, segments = segments, notes = notes)
    }
}
