package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.model.McpTransportKind
import io.github.mangi.eta.agent.model.provider.ProviderHttpsBroker
import java.net.Proxy
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject

internal const val MCP_CLIENT_NAME = "Eta"
internal const val MCP_CLIENT_VERSION = "1"

/** 不依赖现代无状态信封、需要 initialize 协商才能用起来的协议版本。 */
internal val SUPPORTED_MCP_LEGACY_VERSIONS = setOf(
    "2024-11-05",
    "2025-03-26",
    "2025-06-18",
    McpProtocolMode.LEGACY,
)

internal data class McpToolDiscovery(
    val protocolVersion: String,
    val tools: List<McpToolDefinition>,
    val cacheTtlMs: Long?,
    /** 服务器在 initialize 里随结果给出的用法说明；无状态协议不回 initialize，所以为 null。 */
    val instructions: String? = null,
)

/**
 * 一部分服务器会把用法写成很长的 Markdown；这里只做有界清洗，注入提示时再按预算裁剪。
 * 存进数据库的原文要保留换行，去掉回车与不可见控制符，避免下游按行解析时吃到脏字节。
 */
internal fun normalizeMcpInstructions(raw: String?): String? {
    val cleaned = raw
        ?.replace("\r\n", "\n")
        ?.replace('\r', '\n')
        ?.filter { it == '\n' || it == '\t' || it.code >= 0x20 }
        ?.trim()
        .orEmpty()
    if (cleaned.isBlank()) return null
    return cleaned.take(MCP_INSTRUCTIONS_MAX_CHARS).trim()
}

/** 一条服务器说明的存储上限：再长也只会被提示预算裁掉，没必要让数据库跟着膨胀。 */
internal const val MCP_INSTRUCTIONS_MAX_CHARS = 8_000

/** 两种传输共同的形状：先列工具，再按名字调用，用完必须把进程或会话收掉。 */
internal interface McpClient : AutoCloseable {
    fun discoverTools(): McpToolDiscovery

    fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject
}

/**
 * URL 查询参数档（高德 key、百度 ak）：参数名在数据库，值在 Keystore，
 * 这里只把它拼到出站地址上。地址里已有的同名参数以密钥为准。
 */
internal fun HttpUrl.withUrlKey(param: String, value: String?): HttpUrl {
    if (param.isBlank() || value.isNullOrBlank()) return this
    return newBuilder()
        .removeAllQueryParameters(param)
        .addQueryParameter(param, value)
        .build()
}

/**
 * 按服务器的传输方式给客户端。
 *
 * stdio 的进程接缝可以注入，单测因此能在同一 JVM 里跑完整的 JSON-RPC 往返；
 * 真机不传时按服务器记录的运行环境取启动器（默认安卓原生，附加 Linux 环境是显式选中的一档）。
 *
 * HTTP 档外面再包一层传输回退：2024 版服务器对 POST 一律 405，只有 GET 事件流能用，
 * 这种服务器在第一次请求时就换到 [McpSseClient]，不必让用户自己分辨传输年代。
 */
internal fun resolvePublicMcpDns(host: String, resolver: Dns): Dns {
    val addresses = ProviderHttpsBroker.resolvePublicAddresses(host, resolver)
    return ProviderHttpsBroker.pinnedDns(host, addresses)
}

internal fun OkHttpClient.Builder.pinMcpConnection(pinnedDns: Dns?): OkHttpClient.Builder = apply {
    if (pinnedDns != null) {
        dns(pinnedDns)
        proxy(Proxy.NO_PROXY)
        connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
    }
}

internal object McpClientFactory {
    fun open(
        server: McpServerSetting,
        bearerToken: String?,
        environment: Map<String, String> = emptyMap(),
        customHeaders: Map<String, String> = emptyMap(),
        processStarter: McpProcessStarter? = null,
        tokenRefresher: ((String?) -> String?)? = null,
        urlKeyValue: String? = null,
        followRedirects: Boolean = true,
        dnsResolver: Dns = Dns.SYSTEM,
    ): McpClient {
        val pinnedDns = if (followRedirects || server.transport == McpTransportKind.BUILTIN || server.isStdio) {
            null
        } else {
            resolvePublicMcpDns(validateMcpEndpoint(server.url).host, dnsResolver)
        }
        return if (server.transport == McpTransportKind.BUILTIN) {
            // 内置服务器由 App 进程自己实现，不读 url、也不起子进程；令牌仍由 OAUTH2 档提供。
            if (server.url.trim().trimEnd('/') == BuiltinHomeMcp.URL) {
                BuiltinHomeMcpClient()
            } else if (server.url.trim().trimEnd('/') == BuiltinQqMcp.URL) {
                BuiltinQqMcpClient()
            } else {
                BuiltinOutlookMcpClient(
                    bearerToken = bearerToken,
                    tokenRefresher = tokenRefresher,
                )
            }
        } else if (server.isStdio) {
            McpStdioClient(
                server = server,
                environment = environment,
                starter = processStarter ?: McpPluginProcessStarter(
                    io.github.mangi.eta.plugin.EtaKernel.executionProcessStarter(server.processHost),
                ),
            )
        } else if (server.transport == McpTransportKind.SSE) {
            McpSseClient(
                server = server,
                bearerToken = bearerToken,
                customHeaders = customHeaders,
                tokenRefresher = tokenRefresher,
                urlKeyValue = urlKeyValue,
                followRedirects = followRedirects,
                dns = pinnedDns,
                sameOriginEndpoints = pinnedDns != null,
            )
        } else if (server.protocolMode == McpProtocolMode.LATEST) {
            McpHttpClient(
                server = server,
                bearerToken = bearerToken,
                customHeaders = customHeaders,
                tokenRefresher = tokenRefresher,
                urlKeyValue = urlKeyValue,
                followRedirects = followRedirects,
                dns = pinnedDns,
            )
        } else {
            McpTransportFallbackClient(
                openHttp = {
                    McpHttpClient(
                        server = server,
                        bearerToken = bearerToken,
                        customHeaders = customHeaders,
                        tokenRefresher = tokenRefresher,
                        urlKeyValue = urlKeyValue,
                        followRedirects = followRedirects,
                        dns = pinnedDns,
                    )
                },
                openSse = {
                    McpSseClient(
                        server = server,
                        bearerToken = bearerToken,
                        customHeaders = customHeaders,
                        tokenRefresher = tokenRefresher,
                        urlKeyValue = urlKeyValue,
                        followRedirects = followRedirects,
                        dns = pinnedDns,
                        sameOriginEndpoints = pinnedDns != null,
                    )
                },
            )
        }
    }
}

/**
 * 先按 current 的 Streamable HTTP 打通；服务器对 POST 回 404/405 时说明它是 2024 版 SSE 传输，
 * 换一份客户端重来。选择结果记下来，后续调用直接复用，不会每次失败一次再回退。
 */
private class McpTransportFallbackClient(
    private val openHttp: () -> McpClient,
    private val openSse: () -> McpClient,
) : McpClient {
    private val lock = Any()
    private val clients = linkedSetOf<McpClient>()
    private var closed = false
    private var delegate: McpClient? = null
    private var discovery: McpToolDiscovery? = null

    override fun discoverTools(): McpToolDiscovery {
        synchronized(lock) {
            check(!closed) { "MCP 客户端已关闭" }
            discovery?.let { return it }
        }
        val http = openTracked(openHttp)
        try {
            val found = http.discoverTools()
            accept(http, found)
            return found
        } catch (failure: McpHttpStatusException) {
            closeTracked(http)
            if (failure.code !in SSE_FALLBACK_STATUS_CODES) throw failure
        } catch (failure: Throwable) {
            closeTracked(http)
            throw failure
        }
        val sse = openTracked(openSse)
        try {
            val found = sse.discoverTools()
            accept(sse, found)
            return found
        } catch (failure: Throwable) {
            closeTracked(sse)
            throw failure
        }
    }

    override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject {
        val current = synchronized(lock) {
            check(!closed) { "MCP 客户端已关闭" }
            delegate
        }
        if (current != null) return current.callTool(tool, arguments)
        val http = openTracked(openHttp)
        val result = try {
            http.callTool(tool, arguments)
        } catch (failure: McpHttpStatusException) {
            closeTracked(http)
            if (failure.code !in SSE_FALLBACK_STATUS_CODES) throw failure
            return callSse(tool, arguments)
        } catch (failure: Throwable) {
            closeTracked(http)
            throw failure
        }
        accept(http, null)
        return result
    }

    private fun callSse(tool: McpToolDefinition, arguments: JSONObject): JSONObject {
        val sse = openTracked(openSse)
        val result = try {
            sse.callTool(tool, arguments)
        } catch (failure: Throwable) {
            closeTracked(sse)
            throw failure
        }
        accept(sse, null)
        return result
    }

    private fun openTracked(open: () -> McpClient): McpClient {
        val client = open()
        val accepted = synchronized(lock) {
            if (closed) false else clients.add(client)
        }
        if (!accepted) {
            client.close()
            throw IllegalStateException("MCP 客户端已关闭")
        }
        return client
    }

    private fun accept(client: McpClient, found: McpToolDiscovery?) {
        synchronized(lock) {
            check(!closed && client in clients) { "MCP 客户端已关闭" }
            delegate = client
            if (found != null) discovery = found
        }
    }

    private fun closeTracked(client: McpClient) {
        val closing = synchronized(lock) { clients.remove(client) }
        if (closing) client.close()
    }

    override fun close() {
        val closing = synchronized(lock) {
            if (closed) return
            closed = true
            delegate = null
            clients.toList().also { clients.clear() }
        }
        closing.forEach { runCatching { it.close() } }
    }

    private companion object {
        /** 2024 版 SSE 服务器没有 POST 入口：404/405 就是换传输的信号。 */
        val SSE_FALLBACK_STATUS_CODES = setOf(404, 405)
    }
}
