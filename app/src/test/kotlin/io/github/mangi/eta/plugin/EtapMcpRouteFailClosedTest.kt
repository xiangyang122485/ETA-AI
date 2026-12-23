package io.github.mangi.eta.plugin

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.eta.agent.mcp.McpClient
import io.github.mangi.eta.agent.mcp.McpRunSnapshot
import io.github.mangi.eta.agent.mcp.McpSseClient
import io.github.mangi.eta.agent.mcp.McpToolDiscovery
import io.github.mangi.eta.agent.mcp.McpToolExecutor
import io.github.mangi.eta.agent.mcp.RoutingToolExecutor
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.repository.McpServerRepository
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EtapMcpRouteFailClosedTest {
    @get:Rule val folder = TemporaryFolder()

    private lateinit var host: PluginHost
    private lateinit var owner: String
    private val grants = setOf(PluginCapability.MCP, PluginCapability.NETWORK)
    private val definition = McpToolDefinition(name = "fixture_echo", inputSchemaJson = """{"type":"object"}""")

    @Before
    fun setUp() {
        EtaKernel.shutdown()
        EtaDatabase.closeForTests()
        val app = RuntimeEnvironment.getApplication()
        val prefix = "etap-mcp-route-${UUID.randomUUID()}"
        val files = folder.newFolder("files")
        val databases = folder.newFolder("databases")
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = files
            override fun getDatabasePath(name: String): File = File(databases, name)
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$prefix-$name", mode)
        }
        checkNotNull(EtaKernel.install(context))
        McpServerRepository.init(context)
        host = checkNotNull(EtaKernel.pluginHost())
        val sample = generateSequence(File(System.getProperty("user.dir")).canonicalFile) { it.parentFile }
            .map { File(it, "samples/plugins/eta-mcp-lifecycle.etap") }
            .first(File::isFile)
        owner = sample.inputStream().use(EtaKernel::installEtapPackage).id
    }

    @After
    fun tearDown() {
        try {
            EtaKernel.shutdown()
        } finally {
            EtaDatabase.closeForTests()
        }
    }

    @Test
    fun should_rejectLateResultAndStaleRoute_when_onlyNetworkIsRevoked() {
        verifySingleGrantRevocation(PluginCapability.NETWORK)
    }

    @Test
    fun should_rejectLateResultAndStaleRoute_when_onlyMcpIsRevoked() {
        verifySingleGrantRevocation(PluginCapability.MCP)
    }

    private fun verifySingleGrantRevocation(revoked: String) = runBlocking {
        val remaining = grants - revoked
        host.grantCapabilities(owner, remaining)
        val denied = runCatching { host.enable(owner, manual = true) }.exceptionOrNull() as? PluginException
        assertEquals("CAPABILITY_DENIED", denied?.code)
        assertTrue(load { error("partial grant must not start discovery") }.tools.isEmpty())

        activate()
        val snapshot = load { fixtureClient() }
        val tool = snapshot.tools.single()
        val binding = requireNotNull(tool.pluginBinding)
        assertEquals(owner, binding.ownerId)
        val oldGeneration = binding.activationGeneration
        var opened = 0
        var closed = 0
        var returnedLateResult = false
        routing(snapshot) {
            opened++
            fixtureClient(onClose = { closed++ }) {
                host.revokeCapabilities(owner, setOf(revoked))
                assertEquals(remaining, host.grantedCapabilities(owner))
                assertEquals("revocation must close the owned client before the call returns", 1, closed)
                activate()
                assertTrue(EtaKernel.pluginMcpServers(host).single().activationGeneration > oldGeneration)
                val result = JSONObject("""{"content":[{"type":"text","text":"LATE_MCP_TEXT"}],"structuredContent":{"value":"LATE_MCP_STRUCTURED"}}""")
                returnedLateResult = true
                result
            }
        }.use { route ->
            val result = route.execute(call(McpRunSnapshot.DIRECTORY_CALL_TOOL, """{"name":"${tool.modelName}"}"""))
            assertTrue("fixture must return a real result after reauthorization", returnedLateResult)
            assertEquals("PLUGIN_DISABLED", code(result))
            assertFalse(result.content.contains("LATE_MCP_"))
            assertTrue(result.images.isEmpty())
            assertEquals(0, JSONArray().also(snapshot::appendModelTools).length())
            assertEquals("PLUGIN_DISABLED", code(route.execute(call(tool.modelName))))
            assertEquals("UNKNOWN_MCP_TOOL", code(route.execute(call(McpRunSnapshot.DIRECTORY_CALL_TOOL,
                """{"name":"${tool.modelName}"}"""))))
            assertEquals(1, opened)
            assertEquals(1, closed)
        }
    }

    @Test
    fun should_publishNoPluginToolsOrInstructions_when_coldDiscoveryFailsAfterSuccess() = runBlocking {
        activate()
        val first = load { fixtureClient() }
        val oldTool = first.tools.single()
        assertEquals("ETAP_FIXTURE_INSTRUCTIONS", first.usageNotes.single().instructions)
        var attempts = 0
        var closes = 0
        val next = load {
            attempts++
            object : McpClient by fixtureClient(onClose = { closes++ }) {
                override fun discoverTools(): McpToolDiscovery = throw IOException("ETAP_DISCOVERY_FIXTURE_FAILURE")
            }
        }
        assertEquals(1, attempts)
        assertEquals(1, closes)
        assertTrue(EtaKernel.isPluginMcpBindingActive(requireNotNull(oldTool.pluginBinding)))
        assertTrue(next.tools.isEmpty())
        assertTrue(next.usageNotes.isEmpty())
        assertEquals(listOf(oldTool.server.name), next.idleServers)
        assertTrue(McpServerRepository.servers().isEmpty())
        routing(next) { error("failed plugin discovery must not produce a callable tool") }.use { route ->
            val result = route.execute(call(McpRunSnapshot.DIRECTORY_CALL_TOOL, """{"name":"${oldTool.modelName}"}"""))
            assertEquals("UNKNOWN_MCP_TOOL", code(result))
            assertFalse(result.content.contains("ETAP_DISCOVERY_FIXTURE_FAILURE"))
        }
    }

    @Test
    fun should_closeSseStreamAndPostBody_when_networkGrantIsRevoked() = runBlocking {
        activate()
        val snapshot = load { fixtureClient() }
        val tool = snapshot.tools.single()
        val caller = Executors.newSingleThreadExecutor()
        try {
            HeldSseResponses().use { fixture ->
                routing(snapshot, fixture::client).use { route ->
                    val bodyReader = java.util.concurrent.CompletableFuture<Thread>()
                    val pending = caller.submit<AgentModelClient.ToolResult> {
                        bodyReader.complete(Thread.currentThread())
                        route.execute(call(tool.modelName))
                    }
                    assertTrue("tools/call POST did not reach the fixture", fixture.postStarted.await(5, TimeUnit.SECONDS))
                    awaitBodyRead(bodyReader.get(1, TimeUnit.SECONDS))
                    host.revokeCapabilities(owner, setOf(PluginCapability.NETWORK))
                    assertTrue("revocation did not close the SSE event stream", fixture.streamClosed.await(3, TimeUnit.SECONDS))
                    assertTrue("revocation did not close the in-flight SSE POST response", fixture.postClosed.await(3, TimeUnit.SECONDS))
                    assertEquals("PLUGIN_DISABLED", code(pending.get(3, TimeUnit.SECONDS)))
                }
            }
        } finally {
            caller.shutdownNow()
            caller.awaitTermination(3, TimeUnit.SECONDS)
        }
        Unit
    }

    private fun awaitBodyRead(caller: Thread) {
        // Revoking before the response headers are consumed would only exercise the already tracked call.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            if (caller.stackTrace.any { it.className == McpSseClient::class.java.name && it.methodName == "readBounded" }) return
            TimeUnit.MILLISECONDS.sleep(10)
        }
        throw AssertionError("caller never started reading the held POST body")
    }

    private fun activate() {
        host.grantCapabilities(owner, grants)
        host.enable(owner, manual = true)
    }

    private suspend fun load(open: (McpServerSetting) -> McpClient): McpRunSnapshot = McpRunSnapshot.load(
        waitForRefresh = false,
        discover = { _, _, _, _ -> error("ETAP discovery must not use the user MCP route") },
        openPluginClient = open,
    )

    private fun routing(snapshot: McpRunSnapshot, open: (McpServerSetting) -> McpClient) = RoutingToolExecutor(
        local = AgentModelClient.ToolExecutor { error("unexpected local fallback: ${it.name}") },
        mcp = McpToolExecutor(snapshot, openClient = { server, token, env, headers, urlKey, redirects ->
            assertNull(token)
            assertNull(urlKey)
            assertTrue(env.isEmpty())
            assertTrue(headers.isEmpty())
            assertFalse(redirects)
            open(server)
        }),
        snapshot = snapshot,
    )

    private fun fixtureClient(onClose: () -> Unit = {}, onCall: () -> JSONObject = { error("unexpected call") }) =
        object : McpClient {
            override fun discoverTools() = McpToolDiscovery(
                McpProtocolMode.LEGACY, listOf(definition), null, "ETAP_FIXTURE_INSTRUCTIONS",
            )
            override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject = onCall()
            override fun close() = onClose()
        }

    private fun call(name: String, arguments: String = "{}") = AgentModelClient.ToolCall("fixture-call", name, arguments)

    private fun code(result: AgentModelClient.ToolResult): String = JSONObject(result.content).getString("code")

    private class HeldSseResponses : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val workers = Executors.newFixedThreadPool(4)
        private val sockets = mutableSetOf<Socket>()
        val postStarted = CountDownLatch(1)
        val streamClosed = CountDownLatch(1)
        val postClosed = CountDownLatch(1)

        init {
            workers.execute {
                while (!server.isClosed) {
                    val socket = try {
                        server.accept()
                    } catch (_: SocketException) {
                        return@execute
                    }
                    synchronized(sockets) {
                        if (server.isClosed) socket.close() else {
                            sockets.add(socket)
                            workers.execute {
                                try {
                                    socket.use(::respond)
                                } finally {
                                    synchronized(sockets) { sockets.remove(socket) }
                                }
                            }
                        }
                    }
                }
            }
        }

        fun client(setting: McpServerSetting): McpClient = McpSseClient(
            setting.copy(url = "http://127.0.0.1:${server.localPort}/events", protocolMode = McpProtocolMode.LEGACY),
            bearerToken = null,
            followRedirects = false,
            sameOriginEndpoints = true,
        )

        private fun respond(socket: Socket) {
            socket.soTimeout = 12_000
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = input.asciiLine()
            var length = 0
            while (true) {
                val header = input.asciiLine()
                if (header.isEmpty()) break
                if (header.startsWith("Content-Length:", ignoreCase = true)) length = header.substringAfter(':').trim().toInt()
            }
            val request = input.readNBytes(length)
            if (requestLine.startsWith("GET /events ")) {
                socket.reply("text/event-stream", "event: endpoint\ndata: /message\n\n", heldOpen = true)
                observePeerClose(input, streamClosed)
                return
            }
            check(requestLine.startsWith("POST /message ")) { requestLine }
            val rpc = JSONObject(request.decodeToString())
            when (rpc.getString("method")) {
                "initialize" -> socket.reply("application/json", JSONObject()
                    .put("jsonrpc", "2.0").put("id", rpc.get("id"))
                    .put("result", JSONObject("""{"protocolVersion":"2024-11-05","capabilities":{}}"""))
                    .toString())
                "notifications/initialized" -> socket.reply("application/json", "")
                "tools/call" -> {
                    socket.reply("application/json", "{", heldOpen = true)
                    postStarted.countDown()
                    observePeerClose(input, postClosed)
                }
                else -> error("unexpected MCP request: $rpc")
            }
        }

        private fun observePeerClose(input: BufferedInputStream, closed: CountDownLatch) {
            try {
                if (input.read() == -1) closed.countDown()
            } catch (_: SocketException) {
                if (!server.isClosed) closed.countDown()
            }
        }

        private fun Socket.reply(type: String, body: String, heldOpen: Boolean = false) {
            val bytes = body.toByteArray()
            val length = bytes.size + if (heldOpen) 1024 else 0
            getOutputStream().apply {
                write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: $length\r\nConnection: close\r\n\r\n".toByteArray())
                write(bytes)
                flush()
            }
        }

        private fun BufferedInputStream.asciiLine(): String = buildString {
            while (true) {
                val byte = read()
                check(byte >= 0) { "unexpected end of request headers" }
                if (byte == '\n'.code) break
                if (byte != '\r'.code) append(byte.toChar())
            }
        }

        override fun close() {
            server.close()
            synchronized(sockets) { sockets.forEach(Socket::close) }
            workers.shutdownNow()
            workers.awaitTermination(3, TimeUnit.SECONDS)
        }
    }
}
