package io.github.mangi.eta.agent.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.agent.auth.LoopbackAuthorizationReceiver
import io.github.mangi.eta.agent.runtime.AgentRunController
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 不连外网：本机假授权服务器按 RFC 9728/8414 的形状回答，
 * 再用真实回环接收器收一次 PKCE 回调，验证整条登录链路的接线。
 */
class McpOAuthTest {

    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    @Test
    fun cancellingLoginCancelsItsActiveHttpCall() {
        val requestStarted = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/mcp") { exchange ->
                requestStarted.countDown()
                releaseServer.await(5, TimeUnit.SECONDS)
                runCatching { exchange.respond(401, "") }
            }
            start()
        }
        val controller = AgentRunController()
        val task = java.util.concurrent.FutureTask<Throwable?> {
            runCatching {
                McpOAuth.login(
                    endpoint = "http://127.0.0.1:${server.address.port}/mcp",
                    controller = controller,
                    onAuthorize = { error("不应打开浏览器") },
                    http = http,
                )
            }.exceptionOrNull()
        }
        Thread(task, "mcp-oauth-cancel-test").apply { isDaemon = true; start() }
        try {
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS))
            controller.cancel()
            assertTrue(task.get(5, TimeUnit.SECONDS) is io.github.mangi.eta.agent.runtime.AgentRunCancelledException)
        } finally {
            releaseServer.countDown()
            server.stop(0)
        }
    }

    @Test
    fun parseBearerChallengeReadsResourceMetadataAndScope() {
        val (resource, scope) = McpOAuth.parseBearerChallenge(
            listOf(
                "Basic realm=\"ignored\"",
                "Bearer resource_metadata=\"https://mcp.notion.com/.well-known/oauth-protected-resource/mcp\", scope=\"default\"",
            ),
        )
        assertEquals("https://mcp.notion.com/.well-known/oauth-protected-resource/mcp", resource)
        assertEquals("default", scope)
    }

    @Test
    fun parseBearerChallengeAcceptsUnquotedValues() {
        val (resource, scope) = McpOAuth.parseBearerChallenge(
            listOf("Bearer error=invalid_token, scope=read write"),
        )
        assertNull(resource)
        assertEquals("read write", scope)
    }

    @Test
    fun loginWalksDiscoveryRegistrationAndPkceCallback() {
        val tokenRequest = AtomicReference<Map<String, String>>()
        val authorizeUrl = AtomicReference<String>()
        val server = oauthServer(
            onToken = { form ->
                tokenRequest.set(form)
                """{"access_token":"tok-1","token_type":"Bearer","expires_in":3600,"refresh_token":"refresh-1","scope":"read"}"""
            },
        )
        try {
            val callback = CountDownLatch(1)
            val credential = McpOAuth.login(
                endpoint = server.endpoint,
                controller = AgentRunController(),
                onAuthorize = { link ->
                    authorizeUrl.set(link)
                    val url = link.toHttpUrl()
                    val target = url.queryParameter("redirect_uri") +
                        "?code=code-1&state=" + url.queryParameter("state") +
                        "&iss=" + java.net.URLEncoder.encode(server.base, "UTF-8")
                    // 回调必须在登录线程之外打：接收端要等 onAuthorize 返回后才开始 accept。
                    Thread {
                        runCatching { http.newCall(okhttp3.Request.Builder().url(target).build()).execute() }
                        callback.countDown()
                    }.start()
                },
                http = http,
                receiverFactory = { expected, path ->
                    LoopbackAuthorizationReceiver(port = 0, expectedIssuer = expected, callbackPath = path)
                },
            )

            assertTrue(callback.await(5, TimeUnit.SECONDS))
            assertEquals("tok-1", credential.accessToken)
            assertEquals("refresh-1", credential.refreshToken)
            assertEquals("client-1", credential.clientId)
            assertEquals("read", credential.scope)
            assertNotNull(credential.expiresAt)
            assertTrue(credential.isFresh())

            val url = authorizeUrl.get().toHttpUrl()
            assertEquals("code", url.queryParameter("response_type"))
            assertEquals("client-1", url.queryParameter("client_id"))
            assertEquals("S256", url.queryParameter("code_challenge_method"))
            assertTrue(url.queryParameter("code_challenge").orEmpty().isNotBlank())
            assertEquals(server.endpoint, url.queryParameter("resource"))

            val form = requireNotNull(tokenRequest.get())
            assertEquals("authorization_code", form["grant_type"])
            assertEquals("code-1", form["code"])
            assertEquals("client-1", form["client_id"])
            assertTrue(form["code_verifier"].orEmpty().isNotBlank())
            assertEquals(server.endpoint, form["resource"])
        } finally {
            server.server.stop(0)
        }
    }

    @Test
    fun loginFindsAuthorizationMetadataUnderTheResourcePath() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/mcp") { exchange -> exchange.respond(401, "") }
        server.createContext("/.well-known/oauth-protected-resource/mcp") { exchange ->
            exchange.respond(200, """{"resource":"$base/mcp","authorization_servers":["$base"]}""")
        }
        // Sentry 把授权配置放在 well-known 之后追加资源路径的位置。
        server.createContext("/.well-known/oauth-authorization-server/mcp") { exchange ->
            exchange.respond(
                200,
                """{"issuer":"$base/mcp","authorization_endpoint":"$base/authorize",""" +
                    """"token_endpoint":"$base/token","registration_endpoint":"$base/register"}""",
            )
        }
        server.createContext("/register") { exchange ->
            exchange.respond(200, """{"client_id":"client-1","token_endpoint_auth_method":"none"}""")
        }
        server.start()
        try {
            val authorize = AtomicReference<String>()
            val failure = runCatching {
                McpOAuth.login(
                    endpoint = "$base/mcp",
                    controller = AgentRunController(),
                    onAuthorize = { link ->
                        authorize.set(link)
                        throw IllegalStateException("stop-before-browser")
                    },
                    http = http,
                )
            }.exceptionOrNull()
            assertEquals("stop-before-browser", failure?.message)
            assertTrue(authorize.get().orEmpty().contains("/authorize"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun loginFallsBackToOriginWhenResourceMetadataIsMissing() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/mcp") { exchange -> exchange.respond(401, "") }
        server.createContext("/.well-known/oauth-authorization-server") { exchange ->
            exchange.respond(
                200,
                """{"issuer":"$base","authorization_endpoint":"$base/authorize",""" +
                    """"token_endpoint":"$base/token","registration_endpoint":"$base/register"}""",
            )
        }
        server.createContext("/register") { exchange ->
            exchange.respond(200, """{"client_id":"client-1","token_endpoint_auth_method":"none"}""")
        }
        server.start()
        try {
            val authorize = AtomicReference<String>()
            val failure = runCatching {
                McpOAuth.login(
                    endpoint = "$base/mcp",
                    controller = AgentRunController(),
                    onAuthorize = { link ->
                        authorize.set(link)
                        throw IllegalStateException("stop-before-browser")
                    },
                    http = http,
                )
            }.exceptionOrNull()
            assertEquals("stop-before-browser", failure?.message)
            assertTrue(authorize.get().orEmpty().contains("/authorize"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun loginRejectsServerThatNeedsNoAuth() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/mcp") { exchange ->
                exchange.respond(200, """{"jsonrpc":"2.0","id":1,"result":{}}""")
            }
            start()
        }
        try {
            val failure = runCatching {
                McpOAuth.login(
                    endpoint = "http://127.0.0.1:${server.address.port}/mcp",
                    controller = AgentRunController(),
                    onAuthorize = { error("不该走到浏览器") },
                    http = http,
                )
            }.exceptionOrNull()
            assertTrue(failure is McpOAuthException)
            assertEquals("no_auth_required", (failure as McpOAuthException).code)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun loginWithoutRegistrationEndpointSuggestsManualToken() {
        val server = oauthServer(onToken = { "{}" }, registration = false)
        try {
            val failure = runCatching {
                McpOAuth.login(
                    endpoint = server.endpoint,
                    controller = AgentRunController(),
                    onAuthorize = { error("不该走到浏览器") },
                    http = http,
                    receiverFactory = { expected, path ->
                    LoopbackAuthorizationReceiver(port = 0, expectedIssuer = expected, callbackPath = path)
                },
                )
            }.exceptionOrNull()
            assertTrue(failure is McpOAuthException)
            assertEquals("oauth_registration_unsupported", (failure as McpOAuthException).code)
            assertEquals("该服务的授权服务器不允许自动注册客户端，请改用手动填写访问令牌", failure.message)
        } finally {
            server.server.stop(0)
        }
    }

    @Test
    fun refreshUsesStoredClientAndReplacesToken() {
        val form = AtomicReference<Map<String, String>>()
        val server = oauthServer(
            onToken = {
                form.set(it)
                """{"access_token":"tok-2","token_type":"Bearer","expires_in":7200}"""
            },
        )
        try {
            val credential = McpOAuthCredential(
                accessToken = "old",
                refreshToken = "refresh-1",
                expiresAt = 0L,
                clientId = "client-1",
                clientSecret = null,
                tokenEndpoint = "${server.base}/token",
                authorizationEndpoint = "${server.base}/authorize",
                issuer = server.base,
                scope = "read",
                resource = server.endpoint,
                tokenEndpointAuthMethod = "none",
            )
            val refreshed = McpOAuth.refresh(credential, AgentRunController(), http)
            assertEquals("tok-2", refreshed.accessToken)
            assertEquals("refresh-1", refreshed.refreshToken)
            assertEquals("read", refreshed.scope)
            assertTrue(refreshed.isFresh())
            assertEquals("refresh_token", form.get()["grant_type"])
            assertEquals("client-1", form.get()["client_id"])
        } finally {
            server.server.stop(0)
        }
    }

    @Test
    fun refreshWithoutRefreshTokenFailsLoudly() {
        val credential = McpOAuthCredential(
            accessToken = "old",
            refreshToken = null,
            expiresAt = 0L,
            clientId = "client-1",
            clientSecret = null,
            tokenEndpoint = "http://127.0.0.1:1/token",
            authorizationEndpoint = "http://127.0.0.1:1/authorize",
            issuer = null,
            scope = null,
            resource = "http://127.0.0.1:1/mcp",
            tokenEndpointAuthMethod = "none",
        )
        val failure = runCatching { McpOAuth.refresh(credential, AgentRunController(), http) }.exceptionOrNull()
        assertTrue(failure is McpOAuthException)
        assertEquals("oauth_session_expired", (failure as McpOAuthException).code)
    }

    private class FakeServer(val server: HttpServer) {
        val base: String = "http://127.0.0.1:${server.address.port}"
        val endpoint: String = "$base/mcp"
    }

    private fun oauthServer(
        onToken: (Map<String, String>) -> String,
        registration: Boolean = true,
    ): FakeServer {
        val created = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${created.address.port}"
        created.createContext("/mcp") { exchange ->
            exchange.responseHeaders.set(
                "WWW-Authenticate",
                "Bearer resource_metadata=\"$base/.well-known/oauth-protected-resource\", scope=\"read\"",
            )
            exchange.respond(401, "")
        }
        created.createContext("/.well-known/oauth-protected-resource") { exchange ->
            exchange.respond(200, """{"resource":"$base/mcp","authorization_servers":["$base"]}""")
        }
        created.createContext("/.well-known/oauth-authorization-server") { exchange ->
            exchange.respond(
                200,
                """{"issuer":"$base","authorization_endpoint":"$base/authorize",""" +
                    """"token_endpoint":"$base/token",""" +
                    (if (registration) "\"registration_endpoint\":\"$base/register\"," else "") +
                    """"response_types_supported":["code"],"code_challenge_methods_supported":["S256"]}""",
            )
        }
        if (registration) {
            created.createContext("/register") { exchange ->
                exchange.respond(200, """{"client_id":"client-1","token_endpoint_auth_method":"none"}""")
            }
        }
        created.createContext("/token") { exchange ->
            val body = exchange.requestBody.bufferedReader().use { it.readText() }
            exchange.respond(200, onToken(parseForm(body)))
        }
        created.start()
        return FakeServer(created)
    }

    private fun parseForm(body: String): Map<String, String> =
        body.split('&')
            .filter { it.contains('=') }
            .associate { pair ->
                URLDecoder.decode(pair.substringBefore('='), "UTF-8") to
                    URLDecoder.decode(pair.substringAfter('='), "UTF-8")
            }

    private fun HttpExchange.respond(status: Int, body: String) {
        if (body.isNotEmpty()) responseHeaders.set("Content-Type", "application/json")
        val bytes = body.toByteArray()
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}