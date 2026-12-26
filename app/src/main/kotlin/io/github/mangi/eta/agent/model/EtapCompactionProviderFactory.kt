package io.github.mangi.eta.agent.model

import io.github.mangi.eta.plugin.CompactionProviderContribution
import io.github.mangi.eta.plugin.PluginCompactionProvider
import io.github.mangi.eta.plugin.PluginCompactionRequest
import io.github.mangi.eta.plugin.PluginCompactionResult
import java.util.Locale
import org.json.JSONObject

/** 把 ETAP 上下文压缩脚本包成摘要提供者；失败由核心压缩器回退内置模型摘要。 */
internal object EtapCompactionProviderFactory {
    const val MAX_SUMMARY_CHARS = 400_000
    const val MAX_TRANSCRIPT_CHARS = 200_000
    const val MAX_PREVIOUS_SUMMARY_CHARS = 50_000

    fun contribution(
        id: String,
        name: String,
        script: String,
        execute: (String, String, () -> Boolean) -> String,
    ): CompactionProviderContribution {
        require(script.isNotBlank()) { "ETAP_COMPACTION_SCRIPT_EMPTY" }
        return CompactionProviderContribution(
            id = id,
            name = name,
            provider = PluginCompactionProvider { request, isCancelled ->
                summarize(id, script, request, execute, isCancelled)
            },
        )
    }

    private fun summarize(
        id: String,
        script: String,
        request: PluginCompactionRequest,
        execute: (String, String, () -> Boolean) -> String,
        isCancelled: () -> Boolean,
    ): PluginCompactionResult {
        if (isCancelled()) throw IllegalStateException("COMPACTION_PLUGIN_CANCELLED")
        val arguments = JSONObject()
            .put("transcript", request.transcript.take(MAX_TRANSCRIPT_CHARS))
            .put("previousSummary", request.previousSummary.take(MAX_PREVIOUS_SUMMARY_CHARS))
            .put("targetChars", request.targetChars.coerceIn(200, MAX_SUMMARY_CHARS))
            .put("roleplay", request.roleplay)
            .put("locale", Locale.getDefault().toLanguageTag())
        val raw = execute(script, arguments.toString(), isCancelled)
        if (isCancelled()) throw IllegalStateException("COMPACTION_PLUGIN_CANCELLED")
        val response = runCatching { JSONObject(raw) }.getOrElse {
            throw IllegalStateException("COMPACTION_PLUGIN_RESPONSE_INVALID")
        }
        if (!response.optBoolean("ok", false)) {
            val message = response.optString("message").trim().take(240)
            throw IllegalStateException(message.ifBlank { "COMPACTION_PLUGIN_FAILED" })
        }
        val summary = response.optString("summary").trim()
        require(summary.isNotEmpty()) { "COMPACTION_SUMMARY_EMPTY" }
        require(summary.length <= MAX_SUMMARY_CHARS) { "COMPACTION_SUMMARY_TOO_LONG" }
        require('\u0000' !in summary) { "COMPACTION_SUMMARY_INVALID" }
        return PluginCompactionResult(summary)
    }
}
