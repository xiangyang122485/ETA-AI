package io.github.mangi.eta.ui.screens.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpProcessHostPresetTest {
    private val android = McpProcessHostChoice(
        id = "android",
        label = "Android native",
        aliases = setOf("native"),
        available = true,
        defaultForCommands = true,
    )
    private val linux = McpProcessHostChoice(
        id = "linux",
        label = "Linux",
        aliases = setOf("alpine", "debian"),
        available = true,
        preferredExecutables = setOf(
            "npx", "npm", "node", "nodejs", "bun", "bunx", "deno",
            "uv", "uvx", "python", "python3", "pip", "pip3",
            "go", "cargo", "rustc", "java", "gradle", "ruby", "gem", "perl", "php",
        ),
    )
    private val hosts = listOf(android, linux)

    @Test
    fun guestOnlyExecutablesDefaultToContributedLinuxHost() {
        val commands = listOf(
            "npx -y @modelcontextprotocol/server-filesystem /sdcard",
            "uvx mcp-server-fetch",
            "node server.js",
            "python3 -m mcp_server",
            "uv run server",
            "bunx some-mcp",
            "deno run server.ts",
            "go run .",
            "cargo run",
            "java -jar server.jar",
            "gradle bootRun",
            "/usr/bin/npx -y pkg",
            "/data/guest/bin/uvx pkg",
            "FOO=bar npx -y pkg",
            "  npx   -y pkg  ",
        )
        for (command in commands) {
            assertEquals(command, "linux", defaultProcessHostId(command, hosts))
        }
    }

    @Test
    fun nativeExecutablesAndEmptyCommandUseRegisteredDefault() {
        val commands = listOf("", "   ", "sh -c echo", "/system/bin/toybox ls", "ls -la", "eta-mcp-bridge")
        for (command in commands) {
            assertEquals(command, "android", defaultProcessHostId(command, hosts))
        }
    }

    @Test
    fun catalogCommandEntriesDefaultToAContributingHost() {
        val commandEntries = McpConnectorCatalog.ALL.filter {
            it.auth == McpConnectorAuth.COMMAND && it.command.isNotBlank()
        }
        assertTrue(commandEntries.isNotEmpty())
        for (entry in commandEntries) {
            assertEquals(entry.id, "linux", defaultProcessHostId(entry.command, hosts))
        }
    }

    @Test
    fun noImplicitDefaultIsChosenWithoutPluginMetadata() {
        val choices = listOf(android.copy(defaultForCommands = false), linux.copy(preferredExecutables = emptySet()))

        assertNull(defaultProcessHostId("unknown-command", choices))
    }

    @Test
    fun legacyAliasesResolveToCanonicalPluginIds() {
        assertEquals(0, processHostChoiceIndex(hosts, "native"))
        assertEquals("android", processHostIdForSave("native", hosts))
        assertEquals(1, processHostChoiceIndex(hosts, "debian"))
        assertEquals("linux", processHostIdForSave("debian", hosts))
    }

    @Test
    fun unavailableSavedHostRemainsSelectedAndCannotBeResavedAsAnotherHost() {
        val choices = processHostChoices(hosts, "third.party.runtime")
        val unavailable = choices[processHostChoiceIndex(choices, "third.party.runtime")]

        assertEquals("third.party.runtime", unavailable.id)
        assertFalse(unavailable.available)
        assertNull(processHostIdForSave("third.party.runtime", choices))
        assertEquals("android", processHostIdForSave("native", choices))
    }
}
