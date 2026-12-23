package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/**
 * stdio 传输的 MCP 客户端：子进程的标准输入输出之间跑换行分隔的 JSON-RPC 2.0。
 *
 * 与 http 的区别决定了这份实现必须自己做的事：没有状态码、没有会话头，唯一的存活信号是进程还在不在、
 * 有没有回话。因此进程中途退出时必须把手里还没答复的请求一并判失败，并带上退出码和 stderr 末尾，
 * 不能让它退化成「服务器没有工具」。
 */
internal class McpStdioClient(
    private val server: McpServerSetting,
    private val environment: Map<String, String>,
    private val starter: McpProcessStarter,
    private val responseTimeoutMs: Long = RESPONSE_TIMEOUT_MS,
    private val heartbeatIntervalMs: Long = HEARTBEAT_INTERVAL_MS,
    private val softDeadlineMs: Long = SOFT_DEADLINE_MS,
) : McpClient {
    private val requestIds = AtomicLong(1)
    private val startLock = Any()
    private val handshakeLock = Any()
    private val writeLock = Any()
    private val pending = ConcurrentHashMap<Long, Pending>()
    @Volatile
    private var child: McpChildProcess? = null
    @Volatile
    private var reader: Thread? = null
    @Volatile
    private var negotiatedVersion: String? = null
    @Volatile
    private var serverInstructions: String? = null
    @Volatile
    private var closed = false

    override fun discoverTools(): McpToolDiscovery {
        val version = ensureStarted()
        val tools = McpToolParsing.collect { cursor ->
            val params = JSONObject()
            cursor?.let { params.put("cursor", it) }
            unwrapResult(request("tools/list", params))
        }
        return McpToolDiscovery(version, tools, cacheTtlMs = null, instructions = serverInstructions)
    }

    override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject {
        ensureStarted()
        return unwrapResult(
            request("tools/call", JSONObject().put("name", tool.name).put("arguments", arguments)),
        )
    }

    override fun close() {
        AndroidAgentLogger.info(
            "MCP stdio close requested: server=${server.id} closed=$closed child=${child != null}"
        )
        val closing: McpChildProcess?
        val reading: Thread?
        synchronized(startLock) {
            if (closed) return
            closed = true
            closing = child
            reading = reader
            child = null
            reader = null
            negotiatedVersion = null
            serverInstructions = null
        }
        val abandoned = IOException("MCP stdio 客户端已关闭")
        pending.values.forEach { it.fail(abandoned) }
        pending.clear()
        closing?.destroy()
        reading?.join(THREAD_JOIN_MS)
    }

    /** 起进程并完成 initialize 握手；已握手且进程还在时直接复用上一次协商到的版本。 */
    private fun ensureStarted(): String {
        require(server.protocolMode != McpProtocolMode.LATEST) {
            "stdio 传输不支持 ${McpProtocolMode.LATEST} 无状态协议，protocolMode 须为 auto 或 ${McpProtocolMode.LEGACY}"
        }
        synchronized(handshakeLock) {
            val started: McpChildProcess
            synchronized(startLock) {
                if (closed) error("MCP stdio 客户端已关闭")
                negotiatedVersion?.takeIf { child?.isAlive() == true }?.let { return it }
                val previous = child
                negotiatedVersion = null
                serverInstructions = null
                if (previous != null) {
                    // 上一轮的进程与它的未答复请求一起作废，新进程从干净的请求表开始。
                    abandonPending(IOException("MCP stdio 服务器进程已退出"))
                    previous.destroy()
                }
                started = starter.start(McpCommandLine.split(server.command), environment)
                child = started
                reader = Thread { readLoop(started) }.apply {
                    isDaemon = true
                    name = "eta-mcp-stdio-reader"
                    start()
                }
            }
            // 握手放到 startLock 之外：服务器不回包时 close() 仍能拿到锁并把进程杀掉，
            // 否则 run 收尾会被这把锁挡满 responseTimeoutMs（默认 5 分钟）。
            val version = try {
                val result = unwrapResult(
                    request(
                        "initialize",
                        JSONObject()
                            .put("protocolVersion", McpProtocolMode.LEGACY)
                            .put("capabilities", JSONObject())
                            .put(
                                "clientInfo",
                                JSONObject()
                                    .put("name", MCP_CLIENT_NAME)
                                    .put("version", MCP_CLIENT_VERSION),
                            ),
                        HANDSHAKE_TIMEOUT_MS,
                    ),
                )
                val negotiated = result.optString("protocolVersion")
                require(negotiated in SUPPORTED_MCP_LEGACY_VERSIONS) {
                    "MCP stdio 服务器返回了不支持的协议版本：${negotiated.take(40).ifBlank { "空" }}"
                }
                synchronized(startLock) {
                    if (closed) error("MCP stdio 客户端已关闭")
                    negotiatedVersion = negotiated
                    serverInstructions = normalizeMcpInstructions(result.opt("instructions") as? String)
                }
                negotiated
            } catch (failure: Throwable) {
                // 握手失败就把刚起的进程收掉，避免留下一个没人管的子进程。
                synchronized(startLock) {
                    if (child === started) {
                        child = null
                        reader = null
                        negotiatedVersion = null
                        serverInstructions = null
                    }
                }
                runCatching { started.destroy() }
                throw failure
            }
            writeMessage(
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("method", "notifications/initialized")
                    .put("params", JSONObject()),
            )
            return version
        }
    }

    private fun request(
        method: String,
        params: JSONObject,
        timeoutMs: Long = responseTimeoutMs,
    ): JSONObject {
        if (child == null) throw IOException("MCP stdio 服务器未启动")
        val id = requestIds.getAndIncrement()
        val startedNs = System.nanoTime()
        val entry = Pending()
        pending[id] = entry
        try {
            writeMessage(
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", id)
                    .put("method", method)
                    .put("params", params),
            )
        } catch (failure: Throwable) {
            pending.remove(id)
            throw failure
        }
        // 300 秒的硬上限保持不变，但沉默期间必须有心跳与软截止提示：
        // 否则「服务器在跑长任务」和「连接已经卡死」在观感上完全一样。
        val watchdog = if (timeoutMs > softDeadlineMs) {
            startWatchdog(method, id, startedNs, timeoutMs)
        } else {
            null
        }
        val answered = try {
            entry.await(timeoutMs)
        } finally {
            watchdog?.interrupt()
        }
        if (!answered) {
            pending.remove(id)
            AndroidAgentLogger.warn(
                "MCP stdio request timeout: method=$method, id=$id, timeout_ms=$timeoutMs, " +
                    "ms=${(System.nanoTime() - startedNs) / 1_000_000}, " +
                    "child_alive=${runCatching { child?.isAlive() }.getOrDefault(false)}",
            )
            throw IOException(silenceExplanation(timeoutMs))
        }
        pending.remove(id)
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000
        if (elapsedMs >= SLOW_REQUEST_MS) {
            AndroidAgentLogger.info("MCP stdio slow request: method=$method, id=$id, ms=$elapsedMs")
        }
        val message = entry.payload ?: run {
            throw entry.cause ?: IOException("MCP stdio 服务器返回了空响应")
        }
        message.optJSONObject("error")?.let { error ->
            throw IOException(
                "MCP 协议错误：code=${error.optInt("code")} " +
                    error.optString("message").take(MAX_ERROR_CHARS),
            )
        }
        return message
    }

    /** 等不到回话时分两种说法：进程还在＝服务器沉默，进程没了＝带退出码和 stderr 末尾。 */
    private fun silenceExplanation(timeoutMs: Long): String {
        val source = child ?: return "MCP stdio 服务器未启动"
        if (source.isAlive()) {
            return "MCP stdio 服务器在 ${timeoutMs / 1000} 秒内未返回响应"
        }
        return "MCP stdio 服务器进程已退出${exitDetail(source)}"
    }

    /**
     * 静默看门狗：每 [heartbeatIntervalMs] 记一次心跳，超过 [softDeadlineMs] 记一条软截止警告。
     *
     * 这里只观测、不主动杀连接：MCP 服务器可能确实在编译或跑检索，硬性取消会误伤；
     * 真正的上限仍由 [timeoutMs] 决定，超时后调用方走 close() 作废连接。
     */
    private fun startWatchdog(method: String, id: Long, startedNs: Long, timeoutMs: Long): Thread {
        val watchdog = Thread {
            var softDeadlineReported = false
            try {
                while (!Thread.currentThread().isInterrupted) {
                    Thread.sleep(heartbeatIntervalMs)
                    val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000
                    if (elapsedMs >= timeoutMs) return@Thread
                    if (!softDeadlineReported && elapsedMs >= softDeadlineMs) {
                        softDeadlineReported = true
                        AndroidAgentLogger.warn(
                            "MCP stdio soft deadline: method=$method, id=$id, ms=$elapsedMs, " +
                                "hard_timeout_ms=$timeoutMs, still_waiting=true",
                        )
                    } else {
                        AndroidAgentLogger.info(
                            "MCP stdio heartbeat: method=$method, id=$id, ms=$elapsedMs",
                        )
                    }
                }
            } catch (_: InterruptedException) {
                // 请求已结束，看门狗正常退出。
            }
        }
        watchdog.isDaemon = true
        watchdog.name = "eta-mcp-watchdog"
        watchdog.start()
        return watchdog
    }

    private fun writeMessage(message: JSONObject) {
        val target = child ?: throw IOException("MCP stdio 服务器未启动")
        val line = (message.toString() + "\n").toByteArray(Charsets.UTF_8)
        synchronized(writeLock) {
            try {
                target.toChild.write(line)
                target.toChild.flush()
            } catch (failure: Throwable) {
                val detail = exitDetail(target)
                abandonPending(IOException("MCP stdio 写入失败$detail"))
                throw IOException("MCP stdio 写入失败${failure.message?.take(80).orEmpty()}$detail", failure)
            }
        }
    }

    private fun readLoop(source: McpChildProcess) {
        val exit = runCatching { drain(source.fromChild) }.exceptionOrNull()
        if (closed || child !== source) return
        val cause = IOException(
            "MCP stdio 服务器输出已结束" +
                exit?.message?.take(MAX_ERROR_CHARS)?.let { "：$it" }.orEmpty() +
                exitDetail(source),
        )
        abandonPending(cause)
        source.destroy()
    }

    /** 按换行切一条 JSON-RPC 消息；单行超过 [MAX_LINE_BYTES] 判超限，不对端给多长都往内存里攒。 */
    private fun drain(source: InputStream) {
        val buffer = ByteArray(8_192)
        val current = ByteArrayOutputStream()
        while (true) {
            val read = source.read(buffer)
            if (read == -1) return
            var start = 0
            while (start < read) {
                var newline = start
                while (newline < read && buffer[newline] != '\n'.code.toByte()) newline++
                if (newline > start) current.write(buffer, start, newline - start)
                if (newline < read) {
                    dispatch(current.toString("UTF-8"))
                    current.reset()
                    start = newline + 1
                } else {
                    start = read
                }
                if (current.size() > MAX_LINE_BYTES) throw IOException("单行响应超过大小限制")
            }
        }
    }

    private fun dispatch(text: String) {
        val message = runCatching { JSONObject(text) }.getOrNull() ?: return
        val method = message.optString("method")
        val id = message.opt("id")?.toString()?.toLongOrNull()
        when {
            method.isNotBlank() && id == null -> Unit
            method.isNotBlank() && id != null -> respondNotFound(id, method)
            id != null -> pending[id]?.complete(message)
        }
    }

    /** 服务器反过来发请求（如 sampling）时明确回 method not found，别让它一直等我们的答复。 */
    private fun respondNotFound(id: Long, method: String) {
        runCatching {
            writeMessage(
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", id)
                    .put(
                        "error",
                        JSONObject()
                            .put("code", -32601)
                            .put("message", "Eta 的 stdio 客户端不支持服务器发起的 ${method.take(40)} 请求"),
                    ),
            )
        }
    }

    private fun abandonPending(cause: IOException) {
        pending.values.toList().forEach { it.fail(cause) }
        pending.clear()
    }

    /** stdout 关闭时进程通常正在退出；等一小会儿拿到退出码，stderr 末尾无论如何都带上。 */
    private fun exitDetail(source: McpChildProcess): String {
        val exitCode = source.waitForExit(EXIT_PROBE_MS)
        val tail = source.stderrTail().trim().replace('\n', ' ').take(STDERR_CHARS)
        if (exitCode == null && tail.isBlank()) return ""
        return buildString {
            append("（")
            if (exitCode != null) {
                append("退出码 ").append(exitCode)
                if (tail.isNotBlank()) append("，stderr：").append(tail)
            } else {
                append("进程仍在运行，stderr：").append(tail)
            }
            append("）")
        }
    }

    private fun unwrapResult(response: JSONObject): JSONObject =
        response.optJSONObject("result") ?: throw IOException("MCP 响应缺少 result")

    private class Pending {
        private val latch = CountDownLatch(1)

        @Volatile
        var payload: JSONObject? = null
            private set

        @Volatile
        var cause: Throwable? = null
            private set

        fun complete(message: JSONObject) {
            payload = message
            latch.countDown()
        }

        fun fail(cause: Throwable) {
            this.cause = cause
            latch.countDown()
        }

        fun await(timeoutMs: Long): Boolean = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private companion object {
        /** 一次 stdio 请求的等待上限：服务器可能在做检索、编译或跑本地脚本，一分钟远不够。 */
        const val RESPONSE_TIMEOUT_MS = 300_000L
        /** 握手只是问一句协议版本，服务器卡住时不该按请求上限干等五分钟。 */
        /** uvx/npx 首次拉起要下载依赖，握手留足 2 分钟。 */
        const val HANDSHAKE_TIMEOUT_MS = 120_000L
        const val THREAD_JOIN_MS = 2_000L
        /** 超过这个耗时就记一条慢请求日志，用于区分"静默卡死"和"服务器确实在跑长任务"。 */
        const val SLOW_REQUEST_MS = 10_000L
        /** 静默期心跳间隔：让现场日志能证明这段时间一直在等，而不是进程已经死掉。 */
        const val HEARTBEAT_INTERVAL_MS = 15_000L
        /** 软截止：只提示不取消，真正的硬上限仍是 RESPONSE_TIMEOUT_MS。 */
        const val SOFT_DEADLINE_MS = 120_000L
        const val EXIT_PROBE_MS = 200L
        const val MAX_ERROR_CHARS = 200
        const val STDERR_CHARS = 600
        /** 单行 JSON-RPC 上限，与 HTTP/SSE 传输保持一致，取更宽松的 8 MiB。 */
        const val MAX_LINE_BYTES = 8 * 1024 * 1024
    }
}
