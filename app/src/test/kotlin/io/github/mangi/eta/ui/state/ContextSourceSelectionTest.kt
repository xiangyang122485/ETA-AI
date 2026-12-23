package io.github.mangi.eta.ui.state

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.plugin.ContextSourceDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ContextSourceSelectionTest {
    @Test
    fun selectionIsExplicitAndSingleAndRequestContainsOnlySelectedIds() {
        val first = source("owner.one", "source.one", 4)
        val second = source("owner.two", "source.two", 9).copy(title = "private source title")
        val selection = ContextSourceSelection()

        selection.select(first, listOf(first, second))
        assertEquals(first, selection.selected)
        selection.select(second, listOf(first, second))
        assertEquals(second, selection.selected)

        val request = AgentRuntimeWire.RunRequest(
            runId = "run",
            prompt = "user prompt",
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid",
                apiKey = "",
                model = "test-model",
                systemPrompt = "",
            ),
            images = emptyList(),
            explicitContextReference = currentContextSourceReference(
                selection.consume(listOf(first, second)),
                listOf(first, second),
            ),
        )

        assertEquals("owner.two" to "source.two", request.explicitContextReference)
        assertEquals("user prompt", request.prompt)
        org.junit.Assert.assertFalse(request.prompt.contains("private source title"))
        assertNull(selection.selected)
        assertNull(selection.consume(listOf(first, second)))
    }

    @Test
    fun selectionClearsWhenSourceIsRevokedOrReplacedByAnotherGeneration() {
        val selected = source("owner", "source", 4)
        val replacement = selected.copy(activationGeneration = 5)
        val selection = ContextSourceSelection()
        selection.select(selected, listOf(selected))

        selection.reconcile(listOf(replacement))

        assertNull(selection.selected)
        assertNull(selection.consume(listOf(replacement)))

        selection.select(selected, listOf(selected))
        selection.reconcile(emptyList())
        assertNull(selection.selected)
        assertNull(selection.consume(emptyList()))
    }

    @Test
    fun staleSelectionIsRejectedAtRequestConstructionAndConsumedOnlyOnce() {
        val selected = source("owner", "source", 4)
        val replacement = selected.copy(activationGeneration = 5)
        val selection = ContextSourceSelection()
        selection.select(selected, listOf(selected))

        val consumedSelection = selection.consume(listOf(selected))
        val staleRequest = AgentRuntimeWire.RunRequest(
            runId = "stale-run",
            prompt = "user prompt",
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid",
                apiKey = "",
                model = "test-model",
                systemPrompt = "",
            ),
            images = emptyList(),
            explicitContextReference = currentContextSourceReference(
                consumedSelection,
                listOf(replacement),
            ),
        )
        val nextRequest = AgentRuntimeWire.RunRequest(
            runId = "next-run",
            prompt = "next user prompt",
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid",
                apiKey = "",
                model = "test-model",
                systemPrompt = "",
            ),
            images = emptyList(),
            explicitContextReference = currentContextSourceReference(
                selection.consume(listOf(replacement)),
                listOf(replacement),
            ),
        )

        assertNull(staleRequest.explicitContextReference)
        assertNull(nextRequest.explicitContextReference)
        assertNull(selection.selected)
    }

    private fun source(owner: String, id: String, generation: Long) =
        ContextSourceDescriptor(owner, id, "title", generation)
}
