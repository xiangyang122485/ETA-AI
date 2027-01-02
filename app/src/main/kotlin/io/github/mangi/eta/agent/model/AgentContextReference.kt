package io.github.mangi.eta.agent.model

import io.github.mangi.eta.plugin.ContextSourceBinding
import java.nio.charset.CharacterCodingException

/** Host-side lookup only. No session objects, queries, or executable source are passed across it. */
internal interface AgentContextReferenceAccess {
    fun find(ownerId: String, sourceId: String): ContextSourceBinding?
    fun <T : Any> withCurrent(binding: ContextSourceBinding, publish: () -> T): T?

    class Binding internal constructor(
        val hostBinding: ContextSourceBinding,
        val ownerId: String = hostBinding.ownerId,
        val generation: Long = hostBinding.activationGeneration,
        val sourceId: String = hostBinding.source.sourceId,
        val title: String = hostBinding.source.title,
        val text: String = hostBinding.source.text,
    )
}

/** Untrusted, read-only reference data. Not a prompt, conversation message, or durable snapshot entry. */
internal class AgentPluginContextReference private constructor(
    val ownerId: String,
    val generation: Long,
    val sourceId: String,
    val title: String,
    val text: String,
    internal val binding: ContextSourceBinding,
) {
    companion object {
        const val MAX_TEXT_BYTES = 8 * 1024
        private const val MAX_TITLE_CHARS = 256
        private val idPattern = Regex("[a-z0-9][a-z0-9._-]{1,63}")

        fun acceptsId(id: String): Boolean = id.length in 2..64 && idPattern.matches(id)

        fun prepare(binding: AgentContextReferenceAccess.Binding): AgentPluginContextReference? {
            val title = binding.title
            val text = binding.text
            if (title.length !in 1..MAX_TITLE_CHARS || text.length !in 1..MAX_TEXT_BYTES) return null
            if (title.isBlank() || title.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) return null
            if (text.isBlank() || text.any { it.isISOControl() && it !in "\t\n\r" }) return null
            try {
                // The cheap UTF-16 length check above bounds the allocation for this strict UTF-8 check.
                if (title.encodeToByteArray(throwOnInvalidSequence = true).size > MAX_TEXT_BYTES) return null
                if (text.encodeToByteArray(throwOnInvalidSequence = true).size > MAX_TEXT_BYTES) return null
            } catch (_: CharacterCodingException) {
                return null
            }
            return AgentPluginContextReference(binding.ownerId, binding.generation, binding.sourceId, title, text, binding.hostBinding)
        }
    }
}
