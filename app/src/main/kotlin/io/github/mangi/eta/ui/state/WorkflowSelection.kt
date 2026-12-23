package io.github.mangi.eta.ui.state

import io.github.mangi.eta.plugin.AgentWorkflowDescriptor

/** UI-only workflow selection; an inactive persisted id is intentionally retained. */
internal class WorkflowSelection {
    var selectedWorkflowId: String? = null
        private set

    fun select(workflowId: String?) {
        selectedWorkflowId = workflowId
    }

    fun reconcile(active: List<AgentWorkflowDescriptor>) {
        // Do not clear inactive bindings: the run path must preserve the explicit id.
    }

    fun isActive(active: List<AgentWorkflowDescriptor>): Boolean =
        selectedWorkflowId == null || active.any { "${it.ownerId}/${it.workflowId}" == selectedWorkflowId } ||
            active.count { it.workflowId == selectedWorkflowId } == 1
}
