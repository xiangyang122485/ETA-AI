package io.github.mangi.eta.agent.frida

import io.github.mangi.eta.core.DiagnosticFileLog
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/**
 * 注入进程回连的本地控制通道。
 *
 * 目标应用里的 gadget 加载注入脚本后，脚本主动连接 127.0.0.1 上的本服务；服务端只在这个连接上
 * 收发 NDJSON 请求。用回连而不是监听：目标进程不需要打开任何端口，Eta 也不必知道它的启动时机，
 * 应用被系统重启后脚本会自己重新连回来。
 *
 * 鉴权靠 prepare 时烘进脚本的随机令牌：本机其他应用也能连到回环端口，没有令牌的连接一律断开。
 */
internal class FridaControlServer(
    private val port: Int,
    private val token: String,
) : Closeable {

    private data class Peer(
        val pid: Int,
        val arch: String,
        val reader: BufferedReader,
        val writer: BufferedWriter,
        val socket: Socket,
    )

    private class Pending(val peer: Peer, val future: CompletableFuture<JSONObject>)

    private val peers = ConcurrentHashMap<Int, Peer>()
    private val pending = ConcurrentHashMap<Long, Pending>()
    private val requestIds = AtomicLong(1L)
    private val connections = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "eta-frida-conn").apply { isDaemon = true }
    }

    @Volatile
    private var closed = false

    @Volatile
    private var server: ServerSocket? = null

    private var acceptThread: Thread? = null

    val boundPort: Int get() = server?.localPort ?: port

    fun start() {
        if (server != null) return
        val socket = ServerSocket()
        // 上一条会话留下的连接可能仍在 TIME_WAIT，复用地址才能在同一端口重新监听。
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName(LOOPBACK), port), BACKLOG)
        server = socket
        acceptThread = Thread({ acceptLoop(socket) }, "eta-frida-accept").apply {
            isDaemon = true
            start()
        }
        DiagnosticFileLog.append("Agent frida channel action=listen outcome=started port=$port")
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { server?.close() }
        server = null
        peers.values.forEach { peer -> runCatching { peer.socket.close() } }
        peers.clear()
        pending.values.forEach { it.future.completeExceptionally(IOException("控制通道已关闭")) }
        pending.clear()
        acceptThread?.interrupt()
        acceptThread = null
        connections.shutdownNow()
        DiagnosticFileLog.append("Agent frida channel action=listen outcome=stopped port=$port")
    }

    /** 当前在线的注入进程。 */
    fun connectedPids(): Set<Int> = peers.keys.toSet()

    fun isConnected(pid: Int): Boolean = peers.containsKey(pid)

    /**
     * 等某个进程连上来。
     *
     * 启动应用后脚本要跑完一段重连循环才会到达，这里按毫秒预算等待，超时由调用方决定怎么说。
     */
    fun awaitPeer(timeoutMs: Long, predicate: (Int) -> Boolean = { true }): Int? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            peers.keys.firstOrNull(predicate)?.let { return it }
            if (closed) return null
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return peers.keys.firstOrNull(predicate)
    }

    /** 发一条请求并等响应；超时会从待答表里摘掉，不会在下一条响应里错配。 */
    fun request(pid: Int, method: String, params: JSONObject = JSONObject(), timeoutMs: Long = DEFAULT_TIMEOUT_MS): JSONObject {
        val peer = peers[pid] ?: throw FridaChannelException("NOT_CONNECTED", "进程 $pid 未连接控制通道")
        val id = requestIds.getAndIncrement()
        val future = CompletableFuture<JSONObject>()
        pending[id] = Pending(peer, future)
        val line = JSONObject()
            .put("id", id)
            .put("method", method)
            .put("params", params)
            .toString() + "\n"
        try {
            synchronized(peer) {
                peer.writer.write(line)
                peer.writer.flush()
            }
        } catch (failure: IOException) {
            pending.remove(id)
            throw FridaChannelException("CHANNEL_WRITE_FAILED", "控制通道写入失败：${failure.message ?: failure.javaClass.simpleName}")
        }
        val response = try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            throw FridaChannelException("CHANNEL_TIMEOUT", "注入进程在 ${timeoutMs} ms 内没有返回 $method 的结果")
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw FridaChannelException("CANCELLED", "控制请求已取消")
        } finally {
            pending.remove(id)
        }
        if (!response.optBoolean("ok", false)) {
            val error = response.optJSONObject("error")
            throw FridaChannelException(
                error?.optString("code").orEmpty().ifBlank { "FAILED" },
                error?.optString("message").orEmpty().ifBlank { "注入进程返回失败" },
            )
        }
        return response.optJSONObject("result") ?: JSONObject()
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!closed) {
            val connection = try {
                socket.accept()
            } catch (_: IOException) {
                break
            }
            // 每条连接独立处理：一旦握手成功，连接会一直挂到目标进程退出，
            // 串行处理会让第二条连接（另一个应用或一个静默来源）被永远排在后面。
            try {
                connections.execute { serve(connection) }
            } catch (_: RejectedExecutionException) {
                runCatching { connection.close() }
                break
            }
        }
    }

    private fun serve(connection: Socket) {
        try {
            handleConnection(connection)
        } catch (failure: IOException) {
            runCatching { connection.close() }
            DiagnosticFileLog.append(
                "Agent frida channel action=handshake outcome=failed reason=${failure.javaClass.simpleName}",
                level = "W",
            )
        }
    }

    /** 只接受回环来源；第一条消息必须是带正确令牌的 hello。 */
    private fun handleConnection(connection: Socket) {
        if (connection.inetAddress?.isLoopbackAddress != true) {
            DiagnosticFileLog.append("Agent frida channel action=handshake outcome=rejected reason=non-loopback", level = "W")
            connection.close()
            return
        }
        connection.soTimeout = HANDSHAKE_TIMEOUT_MS
        connection.tcpNoDelay = true
        val reader = BufferedReader(InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))
        val writer = BufferedWriter(OutputStreamWriter(connection.getOutputStream(), StandardCharsets.UTF_8))
        val firstLine = try {
            reader.readLine()
        } catch (_: SocketTimeoutException) {
            null
        }
        if (firstLine.isNullOrBlank()) {
            connection.close()
            return
        }
        val hello = runCatching { JSONObject(firstLine).optJSONObject("hello") }.getOrNull()
        if (hello == null || hello.optString("token") != token) {
            DiagnosticFileLog.append("Agent frida channel action=handshake outcome=rejected reason=token", level = "W")
            connection.close()
            return
        }
        val pid = hello.optInt("pid", -1)
        val arch = hello.optString("arch")
        if (pid <= 0) {
            connection.close()
            return
        }
        connection.soTimeout = 0
        val peer = Peer(pid, arch, reader, writer, connection)
        peers.put(pid, peer)?.let { previous -> runCatching { previous.socket.close() } }
        DiagnosticFileLog.append("Agent frida channel action=attach outcome=connected pid=$pid arch=$arch")
        try {
            readLoop(peer)
        } finally {
            peers.remove(pid, peer)
            // 只了结这条连接自己的在途请求：同一 pid 重连后新连接上的请求不能被旧连接带走。
            for ((id, entry) in pending.entries) {
                if (entry.peer === peer && pending.remove(id, entry)) {
                    entry.future.completeExceptionally(IOException("连接已断开"))
                }
            }
            runCatching { connection.close() }
            DiagnosticFileLog.append("Agent frida channel action=detach outcome=disconnected pid=$pid")
        }
    }

    private fun readLoop(peer: Peer) {
        while (!closed) {
            val line = try {
                peer.reader.readLine()
            } catch (_: IOException) {
                return
            } ?: return
            if (line.isBlank()) continue
            val message = runCatching { JSONObject(line) }.getOrNull() ?: continue
            val id = message.optLong("id", -1L)
            if (id < 0) continue
            // 请求编号由服务端递增分配，本机其他应用能猜到下一个号；只认发出该请求的那条连接的回执，
            // 认错之前不摘表，免得冒名的回执把真回执挤掉。
            val entry = pending[id] ?: continue
            if (entry.peer !== peer) {
                DiagnosticFileLog.append(
                    "Agent frida channel action=response outcome=ignored reason=peer-mismatch id=$id",
                    level = "W",
                )
                continue
            }
            if (!pending.remove(id, entry)) continue
            entry.future.complete(message)
        }
    }

    companion object {
        const val DEFAULT_PORT = 47321
        private const val LOOPBACK = "127.0.0.1"
        private const val BACKLOG = 4
        private const val POLL_INTERVAL_MS = 50L
        private const val HANDSHAKE_TIMEOUT_MS = 10_000
        private const val DEFAULT_TIMEOUT_MS = 15_000L
    }
}

/** 控制通道的失败一律带码返回，调用方据此决定是重试、提示安装还是拒绝。 */
internal class FridaChannelException(val code: String, message: String) : Exception(message)
