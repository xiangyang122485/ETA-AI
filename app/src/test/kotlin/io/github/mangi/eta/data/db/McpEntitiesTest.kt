package io.github.mangi.eta.data.db

import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpProcessHost
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpTransportKind
import org.junit.Assert.assertEquals
import org.junit.Test

class McpEntitiesTest {
    @Test
    fun legacyUnavailableReasonIsIgnoredWhenLoadingCachedTools() {
        val entity = row(
            toolsJson = """[{"name":"create_task","inputSchemaJson":"{\"type\":\"object\",\"anyOf\":[]}","unavailableReason":"暂不支持 schema 关键字 anyOf"}]""",
        )

        val server = entity.toDomain()

        assertEquals(listOf("create_task"), server.tools.map { it.name })
        assertEquals(listOf("create_task"), server.activeTools.map { it.name })
    }

    @Test
    fun stdioTransportAndCommandLineSurviveTheRoundTrip() {
        val saved = row(transport = McpTransportKind.STDIO, command = "python3 -m demo_server").toDomain()

        assertEquals(McpTransportKind.STDIO, saved.transport)
        assertEquals("python3 -m demo_server", saved.command)
        assertEquals(McpProcessHost.NATIVE, saved.processHost)
        assertEquals(saved, saved.toEntity().toDomain())
    }

    @Test
    fun stdioProcessHostSurvivesTheRoundTrip() {
        val saved = row(
            transport = McpTransportKind.STDIO,
            command = "/system/bin/sh -c cat",
            processHost = McpProcessHost.LINUX,
        ).toDomain()

        assertEquals(McpProcessHost.LINUX, saved.processHost)
    }

    @Test
    fun explicitSseTransportSurvivesTheRoundTrip() {
        val server = row(transport = McpTransportKind.SSE).toDomain()

        assertEquals(McpTransportKind.SSE, server.transport)
        assertEquals(McpTransportKind.SSE, server.toEntity().toDomain().transport)
    }

    /** 更高版本写进来的运行环境名这一版读不懂时按安卓原生读回，不留在库里等下次升级。 */
    @Test
    fun unknownProcessHostReadsBackAsNative() {
        val server = row(processHost = "emulator").toDomain()

        assertEquals(McpProcessHost.NATIVE, server.processHost)
    }

    private fun row(
        transport: String = McpTransportKind.HTTP,
        command: String = "",
        processHost: String = McpProcessHost.NATIVE,
        toolsJson: String = "[]",
    ): McpServerEntity =
        McpServerSetting(
            id = "server",
            name = "Server",
            url = "https://example.com/mcp",
            transport = transport,
            command = command,
            processHost = processHost,
            protocolMode = McpProtocolMode.AUTO,
            authorizationType = McpAuthorizationType.NONE,
            tools = emptyList(),
        ).toEntity().copy(
            toolsJson = toolsJson,
            enabledToolNamesJson = """["create_task"]""",
        )
}
