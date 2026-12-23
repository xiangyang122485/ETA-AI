package io.github.mangi.eta.agent.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

class McpSseInFlightCloseTest {
    @Test
    fun closingFallbackClientCancelsPostWhileReadingResponseBody() {
        val release = CountDownLatch(1)
        val bodyStarted = CountDownLatch(1)
        val handlers = Executors.newCachedThreadPool()
        val caller = Executors.newSingleThreadExecutor()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = handlers
        server.createContext("/rpc") { exchange ->
            exchange.use {
                if (it.requestMethod == "POST") {
                    it.requestBody.readBytes()
                    it.sendResponseHeaders(405, -1)
                } else {
                    it.responseHeaders.set("Content-Type", "text/event-stream")
                    it.sendResponseHeaders(200, 0)
                    it.responseBody.write("event: endpoint\ndata: /message\n\n".toByteArray())
                    it.responseBody.flush()
                    release.await(10, TimeUnit.SECONDS)
                }
            }
        }
        server.createContext("/message") { exchange ->
            exchange.use {
                val request = JSONObject(it.requestBody.readBytes().decodeToString())
                when (request.getString("method")) {
                    "initialize" -> it.respond(request, """{"protocolVersion":"2024-11-05","capabilities":{}}""")
                    "notifications/initialized" -> it.sendResponseHeaders(202, -1)
                    "tools/list" -> it.respond(request, """{"tools":[{"name":"echo","inputSchema":{"type":"object"}}]}""")
                    "tools/call" -> {
                        it.responseHeaders.set("Content-Type", "application/json")
                        it.sendResponseHeaders(200, 0)
                        it.responseBody.write("{".toByteArray())
                        it.responseBody.flush()
                        bodyStarted.countDown()
                        release.await(10, TimeUnit.SECONDS)
                    }
                }
            }
        }
        try {
            server.start()
            val setting = McpServerSetting(
                id = "sse-close",
                name = "SSE close fixture",
                url = "http://127.0.0.1:${server.address.port}/rpc",
                protocolMode = McpProtocolMode.LEGACY,
            )
            McpClientFactory.open(setting, bearerToken = null).use { client ->
                val tool = client.discoverTools().tools.single()
                val inFlight = caller.submit<Boolean> { runCatching { client.callTool(tool, JSONObject()) }.isFailure }
                assertTrue("SSE POST did not start its response", bodyStarted.await(5, TimeUnit.SECONDS))
                client.close()
                assertTrue("POST must exit while the fixture is still withholding the response", inFlight.get(3, TimeUnit.SECONDS))
            }
        } finally {
            release.countDown()
            server.stop(0)
            caller.shutdownNow()
            handlers.shutdownNow()
        }
    }

    private fun HttpExchange.respond(request: JSONObject, result: String) {
        val payload = JSONObject().put("jsonrpc", "2.0").put("id", request.get("id"))
            .put("result", JSONObject(result)).toString().toByteArray()
        responseHeaders.set("Content-Type", "application/json")
        sendResponseHeaders(200, payload.size.toLong())
        responseBody.write(payload)
    }
}
