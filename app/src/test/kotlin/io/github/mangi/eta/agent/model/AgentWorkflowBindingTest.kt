package io.github.mangi.eta.agent.model

import io.github.mangi.eta.plugin.AgentWorkflowDescriptor
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentWorkflowBindingTest {
    @Test
    fun `null retains aggregate workflow selection`() {
        assertEquals(null, AgentWorkflowBinding.forRun(null, emptyList()))
    }

    @Test
    fun `inactive explicit instance is preserved and never becomes automatic`() {
        val selection = AgentWorkflowBinding.key("owner.plugin", "workflow.main")
        assertEquals(selection, AgentWorkflowBinding.forRun(selection, emptyList()))
    }

    @Test
    fun `legacy workflow id is qualified when exactly one active instance matches`() {
        val active = listOf(AgentWorkflowDescriptor("owner.plugin", "workflow.main", 3))
        assertEquals("owner.plugin/workflow.main", AgentWorkflowBinding.forRun("workflow.main", active))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `legacy workflow id is rejected when multiple owners match`() {
        val active = listOf(
            AgentWorkflowDescriptor("owner.one", "workflow.main", 1),
            AgentWorkflowDescriptor("owner.two", "workflow.main", 1),
        )
        AgentWorkflowBinding.forRun("workflow.main", active)
    }

    @Test
    fun `explicit owner and workflow identity remains stable`() {
        val selection = AgentWorkflowBinding.key("owner.plugin", "workflow.main")
        assertEquals(selection, AgentWorkflowBinding.forRun(selection, emptyList()))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `malformed workflow id is rejected without falling back to null`() {
        AgentWorkflowBinding.forRun("INVALID ID", emptyList())
    }
}
