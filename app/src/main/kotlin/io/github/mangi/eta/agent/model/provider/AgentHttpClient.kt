package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.core.DiagnosticFileLog
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response

/**
 * 模块全局 OkHttp 客户端。
 *
 * 模型流与普通 HTTP 请求共享连接池，但独立设置读取等待与重试策略。
 */
internal object AgentHttpClient {

    private const val CONNECT_TIMEOUT_MS = 15_000L
    private const val READ_TIMEOUT_MS = 60_000L
    private const val WRITE_TIMEOUT_MS = 30_000L

    const val MODEL_READ_TIMEOUT_MS = 300_000L

    /** 工具侧请求（MCP 远程调用等）的读等待，与模型流同量级。 */
    private const val TOOL_READ_TIMEOUT_MS = 300_000L

    /**
     * 模型链路专用的连接池：空闲连接只留 30 秒。
     *
     * 一次审批或交接能让连接空着几分钟，移动网络的 NAT 早就把这条 TCP 断了；而 [modelClient] 按上游
     * 设定关掉了自动重连（`retryOnConnectionFailure(false)`），拿到死连接就直接失败，剩下的是
     * `AgentModelRetry` 退避 2 秒再打一次。主动在 30 秒后丢掉空闲连接，让下一次付一次新握手（几百毫秒），
     * 而不是付一次撞死 socket（2 秒起步，还可能连着两次）。
     */
    private val modelPool = ConnectionPool(5, 30, TimeUnit.SECONDS)

    /** 工具侧长任务通道：远程 MCP 工具调用、插件媒体下载等请求可能运行很久。 */
    val toolClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(300_000L, TimeUnit.MILLISECONDS)
            .build()
    }

    val modelClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(MODEL_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .connectionPool(modelPool)
            .eventListenerFactory { ModelLinkTiming() }
            .build()
    }

    private val compactionClient: OkHttpClient by lazy {
        modelClient.newBuilder()
            .callTimeout(MODEL_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    fun modelClient(purpose: ProviderRequestPurpose): OkHttpClient =
        if (purpose == ProviderRequestPurpose.COMPACTION) compactionClient else modelClient

    fun vertexClient(client: OkHttpClient): OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .build()

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    /**
     * 工具侧长任务通道：远程 MCP 工具调用、技能源抓取这类请求本身就在对方机器上跑活。
     * 通用 [client] 的 60 秒读等待只够传一个小响应，一次远程检索或构建正常就超过一分钟。
     */
    val toolClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(TOOL_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }
}

/**
 * 一次模型请求"我们这侧"的分段计时，只写一行日志，不改任何超时/重试语义。
 *
 * 存在的理由：他说响应有时三四秒、有时一分钟，而日志里只有最终耗时，分不出是手机重新握手、
 * 服务商排队，还是模型自己在想。这条把链路这一段单独量出来；模型思考那段是上游的
 * `Agent provider first delta received`（headers 之后那截），两条按时间戳对着看。
 *
 * 请求体上传与服务端等待分开记：长对话的请求体有几百 KB，慢网络下上传本身就可能占掉几秒，
 * 而上游预填（读完整段前缀才开始出字）在 header 到达前就已经发生了。两者混成一个数，
 * 就会把"该减前缀"误判成"该换网络"。
 *
 * 直接写 [DiagnosticFileLog] 而不走 `AndroidAgentLogger`：后者最后要调 `android.util.Log`，
 * 上游那批用 MockWebServer 的 JVM 单测没有 mock 它，会在监听器里抛；这条本来就只为落盘给人读。
 */
private class ModelLinkTiming : EventListener() {
    private var startedAt = 0L
    private var acquiredMs = -1L
    private var connectMs = -1L
    private var tlsMs = -1L
    private var bodyEndMs = -1L
    private var headersStartMs = -1L
    private var fresh = false

    private fun since() = if (startedAt == 0L) -1L else (System.nanoTime() - startedAt) / 1_000_000L

    override fun callStart(call: Call) {
        startedAt = System.nanoTime()
        bodyEndMs = -1L
        headersStartMs = -1L
    }

    override fun connectionAcquired(call: Call, connection: Connection) {
        acquiredMs = since()
    }

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        fresh = true
    }

    override fun connectEnd(
        call: Call,
        inetSocketAddress: InetSocketAddress,
        proxy: Proxy,
        protocol: Protocol?,
    ) {
        connectMs = since()
    }

    override fun secureConnectEnd(call: Call, handshake: Handshake?) {
        tlsMs = since()
    }

    override fun requestBodyEnd(call: Call, byteCount: Long) {
        bodyEndMs = since()
    }

    override fun responseHeadersStart(call: Call) {
        headersStartMs = since()
    }

    override fun responseHeadersEnd(call: Call, response: Response) {
        val serverWaitMs = if (bodyEndMs >= 0 && headersStartMs >= bodyEndMs) headersStartMs - bodyEndMs else -1L
        val bodyBytes = call.request().body?.contentLength() ?: -1L
        DiagnosticFileLog.append(
            "Agent model link: reused=${!fresh} acquired_ms=$acquiredMs connect_ms=$connectMs " +
                "tls_ms=$tlsMs upload_ms=$bodyEndMs server_wait_ms=$serverWaitMs body_bytes=$bodyBytes " +
                "headers_ms=${since()} code=${response.code}",
        )
    }

    /** 连不上、握手失败、socket 死了都从这里走：这一段没有响应头，只有断掉的阶段。 */
    override fun callFailed(call: Call, ioe: IOException) {
        DiagnosticFileLog.append(
            "Agent model link failed: reused=${!fresh} acquired_ms=$acquiredMs connect_ms=$connectMs " +
                "tls_ms=$tlsMs at_ms=${since()} error=${ioe.javaClass.simpleName}",
            level = "W",
        )
    }
}

