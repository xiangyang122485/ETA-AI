package io.github.mangi.eta.ui.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.eta.plugin.ContextSourceDescriptor

internal class ContextSourceSelection {
    var selected by mutableStateOf<ContextSourceDescriptor?>(null)
        private set

    fun select(candidate: ContextSourceDescriptor?, activeSources: List<ContextSourceDescriptor>) {
        selected = candidate?.takeIf { it in activeSources }
    }

    fun reconcile(activeSources: List<ContextSourceDescriptor>) {
        selected?.let { if (it !in activeSources) selected = null }
    }

    fun consume(activeSources: List<ContextSourceDescriptor>): ContextSourceDescriptor? {
        val candidate = selected ?: return null
        selected = null
        return candidate.takeIf { it in activeSources }
    }
}

internal fun currentContextSourceReference(
    selected: ContextSourceDescriptor?,
    activeSources: List<ContextSourceDescriptor>,
): Pair<String, String>? = selected?.takeIf { it in activeSources }?.let {
    it.ownerId to it.sourceId
}
