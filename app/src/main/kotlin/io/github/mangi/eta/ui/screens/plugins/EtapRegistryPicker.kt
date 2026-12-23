package io.github.mangi.eta.ui.screens.plugins

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.mangi.eta.plugin.EtapRegistryCandidate
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaPreferenceGroup

internal fun filterRegistryCandidates(
    candidates: List<EtapRegistryCandidate>,
    query: String,
): List<EtapRegistryCandidate> {
    val needle = query.trim()
    if (needle.isEmpty()) return candidates
    return candidates.filter { candidate ->
        listOf(candidate.pluginId, candidate.name, candidate.version, candidate.summary)
            .any { it.contains(needle, ignoreCase = true) }
    }
}

/**
 * Discovery-only UI contract for the registry entry point.
 * The caller owns catalog loading and must not interpret selection as install, execute, or grant.
 * Text is supplied by the caller so this isolated component does not modify shared resources.
 */
@Composable
internal fun EtapRegistryPicker(
    candidates: List<EtapRegistryCandidate>,
    title: @Composable () -> Unit,
    emptyContent: @Composable () -> Unit,
    onCandidateSelected: (EtapRegistryCandidate) -> Unit,
    searchQuery: String = "",
    onSearchQueryChange: ((String) -> Unit)? = null,
    publisherStates: Map<String, String> = emptyMap(),
    modifier: Modifier = Modifier,
) {
    val visibleCandidates = filterRegistryCandidates(candidates, searchQuery)
    androidx.compose.foundation.layout.Column(modifier) {
        title()
        onSearchQueryChange?.let { onChange ->
            io.github.mangi.eta.ui.components.SettingsTextField(
                label = "Search plugins",
                value = searchQuery,
                singleLine = true,
                onChange = onChange,
            )
        }
        if (visibleCandidates.isEmpty()) {
            if (candidates.isEmpty()) emptyContent() else
                top.yukonga.miuix.kmp.basic.Text("No plugins match this search")
        } else {
            EtaPreferenceGroup {
                visibleCandidates.forEach { candidate ->
                    EtaArrowPreference(
                        title = "${candidate.name} ${candidate.version}",
                        summary = buildString {
                            append(candidate.pluginId)
                            append(" · ")
                            append(candidate.summary.ifBlank { "No description" })
                            append(" · ")
                            append(publisherStates[candidate.pluginId + "@" + candidate.version] ?: "Publisher not verified")
                        },

                        onClick = { onCandidateSelected(candidate) },
                    )
                }
            }
        }
    }
}


