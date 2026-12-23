package io.github.mangi.eta.plugin

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.eta.agent.mcp.McpClientFactory
import io.github.mangi.eta.agent.mcp.McpRunSnapshot
import io.github.mangi.eta.agent.mcp.McpToolExecutor
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.repository.McpServerRepository
import java.io.BufferedInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EtapMcpClientRevocationCleanupRegressionTest {
    @get:Rule
    val temporaryFolder = org.junit.rules.TemporaryFolder()

    @Test
    fun revokeWhileProductionToolRequestIsBlockedClosesSocketAndDropsLateResult() =
        verifyBlockedToolRequest { host, manifestId ->
            host.revokeCapabilities(manifestId, setOf(PluginCapability.MCP, PluginCapability.NETWORK))
        }

    @Test
    fun disableWhileProductionToolRequestIsBlockedClosesSocketAndDropsLateResult() =
        verifyBlockedToolRequest { host, manifestId -> host.disable(manifestId) }

    @Test
    fun closeDuringEtapContributionDiscoveryClosesUnpromotedClientAndPublishesNoTools() = runBlocking {
        val appContext = setupContext()
        val fixture = LoopbackMcpFixture(blockMethod = "tools/list")
        val worker = Executors.newSingleThreadExecutor()
        val result = AtomicReference<McpRunSnapshot>()
        try {
            assertTrue(EtaKernel.install(appContext) != null)
            val manifest = EtaKernel.installEtapPackage(samplePackage().inputStream())
            val host = requireNotNull(EtaKernel.pluginHost())
            grantAndEnable(host, manifest.id)
            McpServerRepository.init(appContext)
            fixture.start()

            val loading = worker.submit {
                result.set(runBlocking {
                    McpRunSnapshot.load(
                        waitForRefresh = true,
                        discover = { _, _, _, _ -> error("user MCP discovery must not handle ETAP servers") },
                        openPluginClient = { setting -> fixture.factoryClient(setting) },
                    )
                })
            }
            assertTrue("ETAP contribution did not enter HTTP discovery", fixture.requestStarted.await(5, TimeUnit.SECONDS))
            host.disable(manifest.id)
            assertTrue("discovery client did not close its active socket", fixture.socketClosed.await(2, TimeUnit.SECONDS))
            fixture.releaseBlockedResponse.countDown()
            loading.get(5, TimeUnit.SECONDS)

            val snapshot = requireNotNull(result.get())
            assertTrue(snapshot.tools.isEmpty())
            val catalog = JSONArray().also(snapshot::appendModelTools)
            assertEquals(0, catalog.length())
        } finally {
            fixture.releaseBlockedResponse.countDown()
            worker.shutdownNow()
            fixture.close()
            EtaKernel.shutdown()
            EtaDatabase.closeForTests()
            appContext.deleteDatabase("eta.db")
        }
    }

    private fun verifyBlockedToolRequest(invalidate: (PluginHost, String) -> Unit) = runBlocking {
        val appContext = setupContext()
        val fixture = LoopbackMcpFixture(blockMethod = "tools/call")
        val worker = Executors.newSingleThreadExecutor()
        var executor: McpToolExecutor? = null
        try {
            assertTrue(EtaKernel.install(appContext) != null)
            val manifest = EtaKernel.installEtapPackage(samplePackage().inputStream())
            val host = requireNotNull(EtaKernel.pluginHost())
            grantAndEnable(host, manifest.id)
            McpServerRepository.init(appContext)
            fixture.start()

            val snapshot = McpRunSnapshot.load(
                waitForRefresh = true,
                discover = { _, _, _, _ -> error("user MCP discovery must not handle ETAP servers") },
                openPluginClient = { setting -> fixture.client(setting) },
            )
            val tool = snapshot.tools.single()
            assertEquals(manifest.id, tool.pluginBinding?.ownerId)
            val modelTool = JSONArray().also(snapshot::appendModelTools)
                .getJSONObject(0).getJSONObject("function").getString("name")
            val activeExecutor = McpToolExecutor(
                snapshot = snapshot,
                openClient = { setting, _, _, _, _, followRedirects ->
                    assertFalse("ETAP MCP connections must reject redirects", followRedirects)
                    fixture.client(setting)
                },
            )
            executor = activeExecutor
            val result = AtomicReference<AgentModelClient.ToolResult>()
            val caller = worker.submit {
                result.set(activeExecutor.execute(AgentModelClient.ToolCall("blocked", modelTool, "{}")))
            }

            assertTrue("production MCP call did not reach loopback fixture", fixture.requestStarted.await(5, TimeUnit.SECONDS))
            invalidate(host, manifest.id)
            assertTrue("revocation did not close the active HTTP socket", fixture.socketClosed.await(2, TimeUnit.SECONDS))
            fixture.releaseBlockedResponse.countDown()
            caller.get(5, TimeUnit.SECONDS)

            val content = requireNotNull(result.get()).content
            assertEquals("PLUGIN_DISABLED", JSONObject(content).optString("code"))
            assertFalse(content.contains("LATE_FIXTURE_SECRET"))
            val staleCatalog = JSONArray().also(snapshot::appendModelTools)
            assertEquals(0, staleCatalog.length())
            val staleDetail = snapshot.directoryResult("""{"name":"$modelTool"}""").content
            assertEquals("UNKNOWN_MCP_TOOL", JSONObject(staleDetail).optString("code"))
            assertFalse(staleDetail.contains("inputSchema"))
            assertEquals(1, fixture.toolCallCount)
        } finally {
            executor?.close()
            fixture.releaseBlockedResponse.countDown()
            worker.shutdownNow()
            fixture.close()
            EtaKernel.shutdown()
            EtaDatabase.closeForTests()
            appContext.deleteDatabase("eta.db")
        }
    }

    private fun setupContext(): Context {
        EtaKernel.shutdown()
        EtaDatabase.closeForTests()
        val app = RuntimeEnvironment.getApplication()
        val prefix = "plugin-mcp-client-revoke-${UUID.randomUUID()}"
        val filesRoot = temporaryFolder.newFolder("files-${UUID.randomUUID()}")
        return object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$prefix-$name", mode)
        }.also { context ->
            if (context.getDatabasePath("eta.db").exists()) check(context.deleteDatabase("eta.db"))
        }
    }

    private fun grantAndEnable(host: PluginHost, manifestId: String) {
        host.grantCapabilities(manifestId, setOf(PluginCapability.MCP, PluginCapability.NETWORK))
        host.enable(manifestId, manual = true)
    }

    private fun samplePackage(): File {
        var candidate = File(requireNotNull(System.getProperty("user.dir"))).canonicalFile
        repeat(8) {
            val packageFile = File(candidate, "samples/plugins/eta-mcp-lifecycle.etap")
            if (packageFile.isFile) return packageFile
            candidate = candidate.parentFile ?: throw AssertionError("repository root was not found")
        }
        throw AssertionError("samples/plugins/eta-mcp-lifecycle.etap was not found")
    }

    private class LoopbackMcpFixture(private val blockMethod: String) : AutoCloseable {
        private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        private val accepting = Executors.newSingleThreadExecutor()
        val requestStarted = CountDownLatch(1)
        val socketClosed = CountDownLatch(1)
        val releaseBlockedResponse = CountDownLatch(1)
        @Volatile
        var toolCallCount = 0
            private set

        fun start() {
            accepting.submit {
                while (!server.isClosed) {
                    val socket = try {
                        server.accept()
                    } catch (_: java.net.SocketException) {
                        return@submit
                    }
                    handle(socket)
                }
            }
        }

        fun factoryClient(setting: io.github.mangi.eta.data.model.McpServerSetting) = McpClientFactory.open(
            server = setting.copy(url = url()),
            bearerToken = null,
            followRedirects = true,
        )

        fun client(setting: io.github.mangi.eta.data.model.McpServerSetting) = io.github.mangi.eta.agent.mcp.McpHttpClient(
            setting.copy(url = url()),
            bearerToken = null,
            followRedirects = false,
        )

        private fun url() = "http://127.0.0.1:${server.localPort}/rpc"

        private fun handle(socket: Socket) {
            socket.use { connection ->
                val input = BufferedInputStream(connection.getInputStream())
                val output = connection.getOutputStream()
                while (!connection.isClosed) {
                    if (readLine(input) == null) return
                    val headers = LinkedHashMap<String, String>()
                    while (true) {
                        val line = readLine(input) ?: return
                        if (line.isEmpty()) break
                        val separator = line.indexOf(':')
                        if (separator > 0) headers[line.substring(0, separator).lowercase()] = line.substring(separator + 1).trim()
                    }
                    val body = ByteArray(headers["content-length"]?.toInt() ?: 0)
                    var offset = 0
                    while (offset < body.size) {
                        val count = input.read(body, offset, body.size - offset)
                        if (count < 0) return
                        offset += count
                    }
                    val request = JSONObject(String(body, Charsets.UTF_8))
                    val method = request.optString("method")
                    if (method == blockMethod) {
                        if (method == "tools/call") toolCallCount += 1
                        requestStarted.countDown()
                        val peerClosed = runCatching { input.read() < 0 }
                            .getOrElse { it is java.io.IOException }
                        if (peerClosed) socketClosed.countDown()
                        releaseBlockedResponse.await(5, TimeUnit.SECONDS)
                        runCatching {
                            writeResponse(output, response(method, request), keepAlive = false)
                        }
                        return
                    }
                    writeResponse(output, response(method, request), keepAlive = true)
                }
            }
        }

        private fun response(method: String, request: JSONObject): ByteArray {
            val id = request.optLong("id")
            val payload = when (method) {
                "tools/list" -> JSONObject()
                    .put("resultType", "complete")
                    .put("tools", JSONArray().put(JSONObject()
                        .put("name", "fixture_echo")
                        .put("inputSchema", JSONObject().put("type", "object"))))
                "tools/call" -> JSONObject()
                    .put("resultType", "complete")
                    .put("content", JSONArray().put(JSONObject()
                        .put("type", "text")
                        .put("text", "LATE_FIXTURE_SECRET")))
                else -> JSONObject()
            }
            return JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", id)
                .put("result", payload)
                .toString()
                .toByteArray(Charsets.UTF_8)
        }

        private fun writeResponse(output: java.io.OutputStream, body: ByteArray, keepAlive: Boolean) {
            val headers = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${body.size}\r\nConnection: ${if (keepAlive) "keep-alive" else "close"}\r\n\r\n"
            output.write(headers.toByteArray(Charsets.US_ASCII))
            output.write(body)
            output.flush()
        }

        override fun close() {
            server.close()
            accepting.shutdownNow()
            accepting.awaitTermination(1, TimeUnit.SECONDS)
        }

        private fun readLine(input: BufferedInputStream): String? {
            val bytes = ArrayList<Byte>()
            while (true) {
                val value = input.read()
                if (value < 0) return if (bytes.isEmpty()) null else bytes.toByteArray().toString(Charsets.US_ASCII).trimEnd('\r')
                if (value == '\n'.code) return bytes.toByteArray().toString(Charsets.US_ASCII).trimEnd('\r')
                bytes += value.toByte()
            }
        }
    }
}
