package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpTransportKind
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Windows 上的 JVM 派不动真进程，stdio 的协议行为只能在进程内用一个假子进程验：
 * 握手、翻页、服务器反提问、中途退出与静默各自的失败说法。
 *
 * 客户端会写诊断日志，日志落到 android.util.Log；没有 Robolectric 时这类调用会直接抛
 * "not mocked"，把协议断言掩盖成环境错误。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class McpStdioClientTest {
    @Test
    fun handshakePagesToolListAndPassesCommandAndEnvironment() {
        val child = FakeChild { message, target ->
            when (message.optString("method")) {
                "initialize" -> target.reply(
                    message.get("id"),
                    JSONObject().put("protocolVersion", McpProtocolMode.LEGACY).put("capabilities", JSONObject()),
                )
                "tools/list" -> if (message.optJSONObject("params")?.optString("cursor").isNullOrBlank()) {
                    target.reply(
                        message.get("id"),
                        JSONObject()
                            .put("tools", tools("alpha", "beta"))
                            .put("nextCursor", "page2"),
                    )
                } else {
                    target.reply(
                        message.get("id"),
                        JSONObject().put("tools", tools("gamma")),
                    )
                }
            }
        }
        val starter = RecordingStarter(child)
        val server = stdioServer(command = "python3 -m 'demo server'")

        val discovery = McpStdioClient(server, mapOf("DEMO_KEY" to "v1"), starter).use { it.discoverTools() }

        assertEquals(listOf("alpha", "beta", "gamma"), discovery.tools.map { it.name })
        assertEquals(McpProtocolMode.LEGACY, discovery.protocolVersion)
        assertNull(discovery.cacheTtlMs)
        assertEquals(listOf("python3", "-m", "demo server"), starter.argv)
        assertEquals(mapOf("DEMO_KEY" to "v1"), starter.environment)
        assertEquals(
            listOf("initialize", "notifications/initialized", "tools/list", "tools/list"),
            child.received.map { it.optString("method") },
        )
    }

    @Test
    fun toolCallReusesTheLiveProcess() {
        val child = FakeChild { message, target ->
            when (message.optString("method")) {
                "initialize" -> target.reply(
                    message.get("id"),
                    JSONObject().put("protocolVersion", "2025-06-18").put("capabilities", JSONObject()),
                )
                "tools/list" -> target.reply(
                    message.get("id"),
                    JSONObject().put("tools", tools("alpha")),
                )
                "tools/call" -> target.reply(
                    message.get("id"),
                    JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "ok"))),
                )
            }
        }
        val starter = RecordingStarter(child)
        val client = McpStdioClient(stdioServer(), emptyMap(), starter)

        val result = try {
            val tools = client.discoverTools().tools
            client.callTool(tools.single(), JSONObject().put("q", "hello"))
        } finally {
            client.close()
        }

        assertEquals("ok", result.getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals(1, starter.calls)
        val call = child.received.first { it.optString("method") == "tools/call" }
        assertEquals("alpha", call.getJSONObject("params").getString("name"))
        assertEquals("hello", call.getJSONObject("params").getJSONObject("arguments").getString("q"))
    }

    @Test
    fun serverInitiatedRequestIsAnsweredWithMethodNotFound() {
        val child = FakeChild { message, target ->
            when (message.optString("method")) {
                "initialize" -> {
                    target.send("""{"jsonrpc":"2.0","id":77,"method":"sampling/createMessage"}""")
                    target.reply(
                        message.get("id"),
                        JSONObject().put("protocolVersion", McpProtocolMode.LEGACY).put("capabilities", JSONObject()),
                    )
                }
                "tools/list" -> target.reply(
                    message.get("id"),
                    JSONObject().put("tools", tools("alpha")),
                )
            }
        }

        val discovery = McpStdioClient(stdioServer(), emptyMap(), RecordingStarter(child))
            .use { it.discoverTools() }

        assertEquals(listOf("alpha"), discovery.tools.map { it.name })
        val answer = child.received.first { it.has("error") }
        assertEquals(77L, answer.getLong("id"))
        assertEquals(-32601, answer.getJSONObject("error").getInt("code"))
    }

    @Test
    fun processDeathFailsPendingRequestWithExitCodeAndStderr() {
        val child = FakeChild { message, target ->
            when (message.optString("method")) {
                "initialize" -> target.reply(
                    message.get("id"),
                    JSONObject().put("protocolVersion", McpProtocolMode.LEGACY).put("capabilities", JSONObject()),
                )
                "tools/list" -> {
                    target.stderrText = "Traceback: demo crashed"
                    target.exit(3)
                }
            }
        }

        val failure = runCatching {
            McpStdioClient(stdioServer(), emptyMap(), RecordingStarter(child)).use { it.discoverTools() }
        }.exceptionOrNull()

        val reason = requireNotNull(failure?.message) { "进程退出没有给出失败原因" }
        assertTrue("失败原因里看不到退出码：$reason", "退出码 3" in reason)
        assertTrue("失败原因里看不到 stderr 末尾：$reason", "Traceback: demo crashed" in reason)
    }

    @Test
    fun silentServerTimesOutWithItsOwnExplanation() {
        val child = FakeChild { message, target ->
            if (message.optString("method") == "initialize") {
                target.reply(
                    message.get("id"),
                    JSONObject().put("protocolVersion", McpProtocolMode.LEGACY).put("capabilities", JSONObject()),
                )
            }
        }

        val failure = runCatching {
            McpStdioClient(stdioServer(), emptyMap(), RecordingStarter(child), responseTimeoutMs = 1_000)
                .use { it.discoverTools() }
        }.exceptionOrNull()

        val reason = requireNotNull(failure?.message) { "服务器不响应时没有给出失败原因" }
        assertTrue("沉默与退出要说的是两件事：$reason", "1 秒内未返回响应" in reason)
    }

    @Test
    fun silentServerEmitsHeartbeatsAndSoftDeadlineBeforeHardTimeout() {
        ShadowLog.clear()
        val child = FakeChild { message, target ->
            if (message.optString("method") == "initialize") {
                target.reply(
                    message.get("id"),
                    JSONObject().put("protocolVersion", McpProtocolMode.LEGACY).put("capabilities", JSONObject()),
                )
            }
        }

        val failure = runCatching {
            McpStdioClient(
                stdioServer(), emptyMap(), RecordingStarter(child),
                responseTimeoutMs = 1_000,
                heartbeatIntervalMs = 80,
                softDeadlineMs = 240,
            ).use { it.discoverTools() }
        }.exceptionOrNull()

        val reason = requireNotNull(failure?.message) { "静默服务器没有超时" }
        assertTrue("沉默说明应保留：$reason", "1 秒内未返回响应" in reason)
        val lines = ShadowLog.getLogsForTag("Eta").map { it.msg }
        assertTrue("应有静默心跳：$lines", lines.any { it.contains("MCP stdio heartbeat") })
        assertTrue("应有软截止提示：$lines", lines.any { it.contains("MCP stdio soft deadline") })
    }

    @Test
    fun unsupportedNegotiatedVersionIsRejected() {
        val child = FakeChild { message, target ->
            if (message.optString("method") == "initialize") {
                target.reply(
                    message.get("id"),
                    JSONObject().put("protocolVersion", "2099-01-01").put("capabilities", JSONObject()),
                )
            }
        }

        val failure = runCatching {
            McpStdioClient(stdioServer(), emptyMap(), RecordingStarter(child)).use { it.discoverTools() }
        }.exceptionOrNull()

        val reason = requireNotNull(failure?.message) { "协议版本不被支持时没有给出失败原因" }
        assertTrue("要说清楚是哪个版本：$reason", "2099-01-01" in reason)
    }

    /** 同一条说明在两条传输里必须被掐成同一个长度，否则模型看不出自己拿到的是半句。 */
    @Test
    fun descriptionBudgetIsTheSameAsOverHttp() {
        val description = "说".repeat(2_100)
        val child = FakeChild { message, target ->
            when (message.optString("method")) {
                "initialize" -> target.reply(
                    message.get("id"),
                    JSONObject().put("protocolVersion", McpProtocolMode.LEGACY).put("capabilities", JSONObject()),
                )
                "tools/list" -> target.reply(
                    message.get("id"),
                    JSONArray().apply {
                        put(
                            JSONObject()
                                .put("name", "read_calendar")
                                .put("description", description)
                                .put("inputSchema", JSONObject()),
                        )
                    }.let { JSONObject().put("tools", it) },
                )
            }
        }

        val tool = McpStdioClient(stdioServer(), emptyMap(), RecordingStarter(child))
            .use { it.discoverTools().tools.single() }

        assertEquals(description.take(2_000) + "…（此处显示前 2000 字，共 2100 字）", tool.description)
    }

    @Test
    fun statelessProtocolModeIsRejectedWithoutStartingAProcess() {
        val starter = RecordingStarter(FakeChild { _, _ -> })

        val failure = runCatching {
            McpStdioClient(stdioServer(protocolMode = McpProtocolMode.LATEST), emptyMap(), starter)
                .use { it.discoverTools() }
        }.exceptionOrNull()

        assertTrue(
            "无状态档要在起进程之前就拦住：${failure?.message}",
            failure?.message?.contains("stdio 传输不支持") == true,
        )
        assertEquals(0, starter.calls)
    }

    @Test
    fun initializeInstructionsAreCapturedAndNormalized() {
        val child = FakeChild { message, target ->
            when (message.optString("method")) {
                "initialize" -> target.reply(
                    message.get("id"),
                    JSONObject()
                        .put("protocolVersion", McpProtocolMode.LEGACY)
                        .put("capabilities", JSONObject())
                        .put("instructions", "  先用 search 找条目。\r\n再用 get 读取详情。  "),
                )
                "tools/list" -> target.reply(message.get("id"), JSONObject().put("tools", tools("alpha")))
            }
        }

        val discovery = McpStdioClient(stdioServer(), emptyMap(), RecordingStarter(child))
            .use { it.discoverTools() }

        assertEquals("先用 search 找条目。\n再用 get 读取详情。", discovery.instructions)
    }

    @Test
    fun nonStringInstructionsAreIgnoredInsteadOfRenderedAsJson() {
        val child = FakeChild { message, target ->
            when (message.optString("method")) {
                "initialize" -> target.reply(
                    message.get("id"),
                    JSONObject()
                        .put("protocolVersion", McpProtocolMode.LEGACY)
                        .put("capabilities", JSONObject())
                        .put("instructions", JSONObject().put("note", "不是字符串")),
                )
                "tools/list" -> target.reply(message.get("id"), JSONObject().put("tools", tools("alpha")))
            }
        }

        val discovery = McpStdioClient(stdioServer(), emptyMap(), RecordingStarter(child))
            .use { it.discoverTools() }

        assertNull(discovery.instructions)
    }

    private fun tool(name: String) = JSONObject().put("name", name).put("inputSchema", JSONObject())

    private fun tools(vararg names: String) = JSONArray().apply { names.forEach { put(tool(it)) } }

    private fun stdioServer(
        command: String = "python3 -m demo",
        protocolMode: String = McpProtocolMode.AUTO,
    ) = McpServerSetting(
        id = "stdio",
        name = "Stdio",
        url = "",
        transport = McpTransportKind.STDIO,
        command = command,
        protocolMode = protocolMode,
    )
}

private class RecordingStarter(private val child: FakeChild) : McpProcessStarter {
    var calls = 0
        private set
    var argv: List<String> = emptyList()
        private set
    var environment: Map<String, String> = emptyMap()
        private set

    override fun start(argv: List<String>, environment: Map<String, String>): McpChildProcess {
        calls++
        this.argv = argv
        this.environment = environment
        return child
    }
}

/** 用两对管道冒充子进程的 stdin/stdout，消息按换行分隔，行为由 [responder] 决定。 */
private class FakeChild(
    private val responder: (JSONObject, FakeChild) -> Unit,
) : McpChildProcess {
    val received = ConcurrentLinkedQueue<JSONObject>()

    @Volatile
    var stderrText = ""

    @Volatile
    private var exited = false

    @Volatile
    private var exitCode: Int? = null

    @Volatile
    private var destroyed = false

    private val clientWrites = PipedOutputStream()
    private val serverWrites = PipedOutputStream()
    private val serverReads = PipedInputStream(clientWrites, PIPE_BYTES)
    override val toChild: OutputStream = clientWrites
    override val fromChild: InputStream = PipedInputStream(serverWrites, PIPE_BYTES)

    init {
        Thread {
            runCatching {
                BufferedReader(InputStreamReader(serverReads, StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        val message = JSONObject(line)
                        received += message
                        responder(message, this)
                    }
                }
            }
        }.apply {
            isDaemon = true
            name = "eta-mcp-fake-child"
            start()
        }
    }

    override fun stderrTail(): String = stderrText

    override fun isAlive(): Boolean = !exited && !destroyed

    override fun waitForExit(timeoutMs: Long): Int? = exitCode

    override fun destroy() {
        destroyed = true
        closeQuietly(serverWrites)
        closeQuietly(clientWrites)
    }

    /** 服务器退出：先留下 stderr 末尾，再让输出端到达 EOF。 */
    fun exit(code: Int, stderr: String = stderrText) {
        stderrText = stderr
        exited = true
        exitCode = code
        closeQuietly(serverWrites)
    }

    fun send(text: String) {
        serverWrites.write((text + "\n").toByteArray(StandardCharsets.UTF_8))
        serverWrites.flush()
    }

    fun reply(id: Any?, result: JSONObject) {
        send(JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result).toString())
    }

    private fun closeQuietly(stream: PipedOutputStream) {
        runCatching { stream.close() }
    }

    private companion object {
        const val PIPE_BYTES = 65_536
    }
}
