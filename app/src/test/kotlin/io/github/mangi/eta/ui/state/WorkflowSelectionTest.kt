package io.github.mangi.eta.ui.state

import io.github.mangi.eta.plugin.AgentWorkflowDescriptor
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowSelectionTest {
    @Test
    fun `automatic selection is null and keeps aggregate behavior`() {
        val selection = WorkflowSelection()
        selection.select(null)
        assertNull(selection.selectedWorkflowId)
        assertTrue(selection.isActive(emptyList()))
    }

    @Test
    fun `selected workflow is active when descriptor exists`() {
        val selection = WorkflowSelection()
        selection.select("wf.run")
        assertTrue(selection.isActive(listOf(AgentWorkflowDescriptor("owner", "wf.run", 1))))
    }

    @Test
    fun `inactive workflow remains selected and is reported inactive`() {
        val selection = WorkflowSelection()
        selection.select("wf.removed")
        selection.reconcile(emptyList())
        assertFalse(selection.isActive(emptyList()))
        // The persisted binding is deliberately not changed by UI reconciliation.
        org.junit.Assert.assertEquals("wf.removed", selection.selectedWorkflowId)
    }
}
