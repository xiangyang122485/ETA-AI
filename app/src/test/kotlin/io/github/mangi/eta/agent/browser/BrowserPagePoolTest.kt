package io.github.mangi.eta.agent.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserPagePoolTest {

    private val removed = mutableListOf<String>()
    private fun newPool(maxPages: Int = BrowserPagePool.MAX_PAGES) =
        BrowserPagePool(removePage = { removed += it }, maxPages = maxPages)

    @Test
    fun `agent page is the conversation key and is always first`() {
        val pool = newPool()
        assertEquals(listOf("conv"), pool.pages("conv").map { it.key })
        assertTrue(pool.pages("conv").single().isAgentPage)

        val first = pool.openUserPage("conv")
        val second = pool.openUserPage("conv")
        assertEquals(listOf("conv", first, second), pool.pages("conv").map { it.key })
        assertFalse(pool.pages("conv")[1].isAgentPage)
        assertTrue(removed.isEmpty())
    }

    @Test
    fun `user page keys map back to their conversation`() {
        val pool = newPool()
        val key = pool.openUserPage("conv-a")
        assertEquals("conv-a", pool.conversationOf(key))
        assertEquals("browser:manual", pool.conversationOf("browser:manual"))
        assertTrue(key.startsWith("conv-a#p"))
    }

    @Test
    fun `closing a user page drops it and removes the session`() {
        val pool = newPool()
        val first = pool.openUserPage("conv")
        val second = pool.openUserPage("conv")

        pool.closePage("conv", first)

        assertEquals(listOf("conv", second), pool.pages("conv").map { it.key })
        assertEquals(listOf(first), removed)
        assertFalse(pool.lastActive("conv") == first)
    }

    @Test
    fun `closing the agent page through the pool is ignored`() {
        val pool = newPool()
        pool.closePage("conv", "conv")
        assertEquals(listOf("conv"), pool.pages("conv").map { it.key })
        assertTrue(removed.isEmpty())
    }

    @Test
    fun `over the cap the oldest user page is removed and the agent page survives`() {
        val pool = newPool(maxPages = 3)
        val first = pool.openUserPage("conv")
        val second = pool.openUserPage("conv")
        val third = pool.openUserPage("conv")

        assertEquals(listOf("conv", second, third), pool.pages("conv").map { it.key })
        assertEquals(listOf(first), removed)
    }

    @Test
    fun `closed keys are never reused`() {
        val pool = newPool()
        val first = pool.openUserPage("conv")
        pool.closePage("conv", first)
        val second = pool.openUserPage("conv")
        assertFalse(first == second)
    }

    @Test
    fun `dropping a conversation closes only its user pages`() {
        val pool = newPool()
        val first = pool.openUserPage("conv")
        val second = pool.openUserPage("conv")
        val other = pool.openUserPage("other")

        pool.dropConversation("conv")

        assertEquals(setOf(first, second), removed.toSet())
        assertEquals(listOf("conv"), pool.pages("conv").map { it.key })
        assertEquals(listOf("other", other), pool.pages("other").map { it.key })
    }

    @Test
    fun `last active falls back to the agent page when the remembered page is gone`() {
        val pool = newPool()
        val first = pool.openUserPage("conv")
        pool.noteActive("conv", first)
        assertEquals(first, pool.lastActive("conv"))

        pool.closePage("conv", first)
        assertEquals("conv", pool.lastActive("conv"))
        assertEquals("browser:manual", pool.lastActive("browser:manual"))
    }

    @Test
    fun `page lists are isolated between conversations`() {
        val pool = newPool()
        val a = pool.openUserPage("conv-a")
        val b = pool.openUserPage("conv-b")
        assertEquals(listOf("conv-a", a), pool.pages("conv-a").map { it.key })
        assertEquals(listOf("conv-b", b), pool.pages("conv-b").map { it.key })
    }
}
