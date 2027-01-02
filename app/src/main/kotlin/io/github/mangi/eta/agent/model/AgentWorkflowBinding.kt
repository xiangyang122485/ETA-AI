package io.github.mangi.eta.agent.model

import io.github.mangi.eta.plugin.AgentWorkflowDescriptor

/** Stable persisted and wire identity for one ETAP workflow instance. */
internal object AgentWorkflowBinding {
    data class Instance(val ownerId: String, val workflowId: String)

    fun key(ownerId: String, workflowId: String): String {
        require(AgentPluginContextReference.acceptsId(ownerId) && AgentPluginContextReference.acceptsId(workflowId)) {
            "Invalid workflow instance"
        }
        return "$ownerId/$workflowId"
    }

    fun acceptsWireSelection(selection: String): Boolean {
        if (AgentPluginContextReference.acceptsId(selection)) return true
        val slash = selection.indexOf('/')
        return slash > 0 && slash == selection.lastIndexOf('/') && slash < selection.lastIndex &&
            AgentPluginContextReference.acceptsId(selection.substring(0, slash)) &&
            AgentPluginContextReference.acceptsId(selection.substring(slash + 1))
    }

    /** Resolves canonical identities exactly; legacy unqualified IDs are accepted only uniquely. */
    fun resolve(selection: String?, active: List<AgentWorkflowDescriptor>): Instance? {
        if (selection == null) return null
        require(selection.isNotBlank()) { "Invalid workflow selection" }
        val slash = selection.indexOf('/')
        val matches = if (slash >= 0) {
            require(slash == selection.lastIndexOf('/') && slash > 0 && slash < selection.lastIndex) {
                "Invalid workflow instance"
            }
            val instance = Instance(selection.substring(0, slash), selection.substring(slash + 1))
            require(AgentPluginContextReference.acceptsId(instance.ownerId) && AgentPluginContextReference.acceptsId(instance.workflowId)) {
                "Invalid workflow instance"
            }
            active.filter { it.ownerId == instance.ownerId && it.workflowId == instance.workflowId }
        } else {
            require(AgentPluginContextReference.acceptsId(selection)) { "Invalid workflow id" }
            active.filter { it.workflowId == selection }
        }
        require(matches.size == 1) {
            if (matches.isEmpty()) "Selected workflow is inactive" else "Selected workflow id is ambiguous"
        }
        return Instance(matches.single().ownerId, matches.single().workflowId)
    }

    fun forRun(selection: String?, active: List<AgentWorkflowDescriptor>): String? {
        if (selection == null) return null
        require(selection.isNotBlank()) { "Invalid workflow selection" }
        val slash = selection.indexOf('/')
        if (slash >= 0) {
            require(slash == selection.lastIndexOf('/') && slash > 0 && slash < selection.lastIndex) {
                "Invalid workflow instance"
            }
            val ownerId = selection.substring(0, slash)
            val workflowId = selection.substring(slash + 1)
            require(AgentPluginContextReference.acceptsId(ownerId) && AgentPluginContextReference.acceptsId(workflowId)) {
                "Invalid workflow instance"
            }
            return key(ownerId, workflowId)
        }
        require(AgentPluginContextReference.acceptsId(selection)) { "Invalid workflow id" }
        val matches = active.filter { it.workflowId == selection }
        require(matches.size <= 1) { "Selected workflow id is ambiguous" }
        return matches.singleOrNull()?.let { key(it.ownerId, it.workflowId) } ?: selection
    }
}
