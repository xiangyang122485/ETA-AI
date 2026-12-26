package io.github.mangi.eta.ui.model

import androidx.compose.runtime.Immutable
import io.github.mangi.eta.agent.knowledge.KnowledgeDocument
import io.github.mangi.eta.agent.knowledge.KnowledgeStatus
import io.github.mangi.eta.agent.knowledge.KnowledgeStore

@Immutable
internal data class AgentKnowledgeUiState(
    val isLoading: Boolean = true,
    val enabled: Boolean = true,
    val documents: List<KnowledgeDocument> = emptyList(),
    val usageBytes: Long = 0L,
    val maxBytes: Long = KnowledgeStore.MAX_TOTAL_BYTES,
    val isImporting: Boolean = false,
    val parserKey: String = "",
    val notice: String? = null,
) {
    val activeDocuments: List<KnowledgeDocument> get() = documents.filter { it.status == KnowledgeStatus.Active }
    val pendingDocuments: List<KnowledgeDocument> get() = documents.filter { it.pending }
}

internal sealed interface AgentKnowledgeAction {
    data object NavigateBack : AgentKnowledgeAction
    data object Refresh : AgentKnowledgeAction
    data class ToggleEnabled(val enabled: Boolean) : AgentKnowledgeAction
    data class SetParserKey(val key: String) : AgentKnowledgeAction
    data class ImportFile(val uri: String, val displayName: String, val mime: String?) : AgentKnowledgeAction
    data class Confirm(val id: String) : AgentKnowledgeAction
    data class Delete(val id: String) : AgentKnowledgeAction
    data object DismissNotice : AgentKnowledgeAction
}