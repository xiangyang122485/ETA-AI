package io.github.mangi.eta.agent.model.provider

import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 模块全局 OkHttp 客户端。
 *
 * 模型流与普通 HTTP 请求分离连接池与重试策略：
 * - 模型请求保留 `retryOnConnectionFailure(false)`，避免非幂等 POST 在网络异常时盲目重放；
 * - 独立缩短空闲连接保活，并仅在复用池化连接且尚未收到响应头、且可确认属于失效旧连接时透明重连一次。
 */
internal object AgentHttpClient {

    private const val CONNECT_TIMEOUT_MS = 15_000L
    private const val READ_TIMEOUT_MS = 60_000L
    private const val WRITE_TIMEOUT_MS = 30_000L

    const val MODEL_READ_TIMEOUT_MS = 300_000L

    private const val MODEL_MAX_IDLE_CONNECTIONS = 5
    private const val MODEL_KEEP_ALIVE_SECONDS = 45L
    private const val STALE_POOL_RESPONSE_WINDOW_MS = 2_000L

    val modelClient: OkHttpClient by lazy {
        createModelClient(baseClient = client)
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

    internal fun createModelClient(
        baseClient: OkHttpClient = client,
        keepAliveDurationMs: Long = TimeUnit.SECONDS.toMillis(MODEL_KEEP_ALIVE_SECONDS),
        stalePoolResponseWindowMs: Long = STALE_POOL_RESPONSE_WINDOW_MS,
        nanoTime: () -> Long = System::nanoTime,
    ): OkHttpClient {
        val pool = ConnectionPool(MODEL_MAX_IDLE_CONNECTIONS, keepAliveDurationMs, TimeUnit.MILLISECONDS)
        val recovery = StalePooledConnectionRecovery(
            connectionPool = pool,
            staleResponseWindowNanos = TimeUnit.MILLISECONDS.toNanos(stalePoolResponseWindowMs),
            nanoTime = nanoTime,
        )
        return baseClient.newBuilder()
            .connectionPool(pool)
            .readTimeout(MODEL_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .addInterceptor(recovery.interceptor)
            .eventListenerFactory(recovery.eventListenerFactory)
            .build()
    }
}

/**
 * 仅针对“复用到连接池中已失效旧连接”的一次性无感重连。
 *
 * 以下场景一律不透明重试，交由上层 [AgentModelRetry] 统一退避与呈现：
 * - 新建连接失败（`connectStart` 已触发）；
 * - 已收到任意响应头（含 1xx / SSE 流中途断流）；
 * - 超时（[InterruptedIOException]）、TLS（[SSLException]）与协议错误（[ProtocolException]）；
 * - 请求体写完后等待响应已超过短窗口（无法排除服务端已受理并开始推理）；
 * - 一次性请求体或调用已取消。
 */
private class StalePooledConnectionRecovery(
    private val connectionPool: ConnectionPool,
    private val staleResponseWindowNanos: Long,
    private val nanoTime: () -> Long,
) {
    private class AttemptState {
        @Volatile var connectedFresh: Boolean = false
        @Volatile var connectionAcquired: Boolean = false
        @Volatile var requestFailed: Boolean = false
        @Volatile var requestCompletedAtNanos: Long = 0L
        @Volatile var responseHeadersStarted: Boolean = false
    }

    private val attempts = ConcurrentHashMap<Call, AttemptState>()

    val eventListenerFactory = EventListener.Factory {
        object : EventListener() {
            override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                attempts[call]?.connectedFresh = true
            }

            override fun connectionAcquired(call: Call, connection: Connection) {
                attempts[call]?.connectionAcquired = true
            }

            override fun requestHeadersEnd(call: Call, request: Request) {
                if (request.body == null) {
                    attempts[call]?.requestCompletedAtNanos = nanoTime()
                }
            }

            override fun requestBodyEnd(call: Call, byteCount: Long) {
                attempts[call]?.requestCompletedAtNanos = nanoTime()
            }

            override fun requestFailed(call: Call, ioe: IOException) {
                attempts[call]?.requestFailed = true
            }

            override fun responseHeadersStart(call: Call) {
                attempts[call]?.responseHeadersStarted = true
            }
        }
    }

    val interceptor = Interceptor { chain ->
        val call = chain.call()
        val request = chain.request()
        val state = AttemptState()
        attempts[call] = state
        try {
            chain.proceed(request)
        } catch (failure: IOException) {
            attempts.remove(call)
            if (!shouldRetryStalePooledConnection(call, request, state, failure)) {
                throw failure
            }
            connectionPool.evictAll()
            try {
                chain.proceed(request)
            } catch (retryFailure: IOException) {
                if (retryFailure !== failure) {
                    retryFailure.addSuppressed(failure)
                }
                throw retryFailure
            }
        } finally {
            attempts.remove(call)
        }
    }

    private fun shouldRetryStalePooledConnection(
        call: Call,
        request: Request,
        state: AttemptState,
        failure: IOException,
    ): Boolean {
        if (call.isCanceled()) return false
        if (request.body?.isOneShot() == true) return false
        if (!state.connectionAcquired || state.connectedFresh || state.responseHeadersStarted) return false
        if (failure is InterruptedIOException || failure is SSLException || failure is ProtocolException) return false
        if (state.requestFailed || state.requestCompletedAtNanos == 0L) return true
        val elapsedNanos = (nanoTime() - state.requestCompletedAtNanos).coerceAtLeast(0L)
        return elapsedNanos <= staleResponseWindowNanos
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

