package io.github.mangi.eta.agent.mcp

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 新服务器的工具默认启用规则：添加后必须立刻能用，刷新时不能把用户关掉的工具又打开。
 */
class McpServerManagerDefaultsTest {
    @Test
    fun firstDiscoveryEnablesEveryDiscoveredTool() {
        assertEquals(
            setOf("search", "fetch"),
            McpServerManager.enabledToolNamesAfterDiscovery(
                previousEnabled = emptySet(),
                firstDiscovery = true,
                available = setOf("search", "fetch"),
            ),
        )
    }

    @Test
    fun firstDiscoveryWithoutToolsStaysEmpty() {
        assertEquals(
            emptySet<String>(),
            McpServerManager.enabledToolNamesAfterDiscovery(
                previousEnabled = emptySet(),
                firstDiscovery = true,
                available = emptySet(),
            ),
        )
    }

    @Test
    fun laterRefreshEnablesNewToolsWhenEverythingWasEnabledBefore() {
        assertEquals(
            setOf("search", "fetch", "whoami"),
            McpServerManager.enabledToolNamesAfterDiscovery(
                previousEnabled = setOf("search", "fetch"),
                previousAvailable = setOf("search", "fetch"),
                firstDiscovery = false,
                available = setOf("search", "fetch", "whoami"),
            ),
        )
    }

    @Test
    fun laterRefreshKeepsUserSelectionAndDropsVanishedTools() {
        assertEquals(
            setOf("search"),
            McpServerManager.enabledToolNamesAfterDiscovery(
                previousEnabled = setOf("search", "removed"),
                firstDiscovery = false,
                available = setOf("search", "fetch"),
            ),
        )
    }
}
