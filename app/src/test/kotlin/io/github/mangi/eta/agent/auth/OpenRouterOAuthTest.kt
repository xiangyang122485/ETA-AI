package io.github.mangi.eta.agent.auth

import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenRouterOAuthTest {
    @Test
    fun browserLoginExchangesThePkceCodeForAnApiKey() {
        var authorization: HttpUrl? = null
        var verifier: String? = null
        val result = runLogin(
            onAuthorization = { url ->
                authorization = url
                assertEquals("https://openrouter.ai/auth", url.toString().substringBefore('?'))
                assertEquals("S256", url.queryParameter("code_challenge_method"))
                assertEquals(OpenRouterBrowserKeyLogin.KEY_LABEL, url.queryParameter("key_label"))
                assertTrue(url.queryParameter("callback_url")!!.startsWith("http://127.0.0.1:"))
                assertTrue(url.queryParameter("callback_url")!!.endsWith("/auth/callback"))
                assertTrue(!url.queryParameter("state").isNullOrBlank())
            },
            onExchange = { body ->
                verifier = body.getString("code_verifier")
                assertEquals("fixture-code", body.getString("code"))
                assertEquals("S256", body.getString("code_challenge_method"))
            },
        )

        assertNull(result.exceptionOrNull())
        assertEquals("sk-or-v1-fixture0123456789", result.getOrNull())
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(requireNotNull(verifier).toByteArray(Charsets.US_ASCII)),
        )
        assertEquals(challenge, authorization!!.queryParameter("code_challenge"))
    }

    @Test
    fun rejectedCodeIsReportedAsAnExpiredLogin() {
        val result = runLogin(exchangeStatus = 403, exchangeBody = """{"error":{"message":"Invalid code"}}""")

        val error = result.exceptionOrNull() as ProviderAuthException
        assertEquals("oauth_code_rejected", error.code)
        assertEquals("授权码无效或已过期，请重新登录", error.message)
    }

    @Test
    fun exchangeFailureKeepsTheHttpStatusInTheMessage() {
        val result = runLogin(exchangeStatus = 500, exchangeBody = """{"error":"server_error"}""")

        val error = result.exceptionOrNull() as ProviderAuthException
        assertEquals("oauth_request_failed", error.code)
        assertTrue(error.message!!.contains("HTTP 500"))
    }

    @Test
    fun unexpectedExchangePayloadIsRejected() {
        val result = runLogin(exchangeBody = """{"key":"not-an-openrouter-key"}""")

        assertEquals("oauth_invalid_response", (result.exceptionOrNull() as ProviderAuthException).code)
    }

    @Test
    fun cancellingStopsTheBrowserWait() {
        val controller = AgentRunController()
        val prompted = CountDownLatch(1)
        val client = OpenRouterBrowserKeyLogin(
            http = OAuthHttpClient(OkHttpClient.Builder().addInterceptor { error("unexpected request") }.build()),
            callbackReceiver = { LoopbackAuthorizationReceiver(port = 0) },
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<String> { client.login(controller) { prompted.countDown() } }
            assertTrue(prompted.await(3, TimeUnit.SECONDS))
            controller.cancel()
            val failure = assertThrows(ExecutionException::class.java) { future.get(3, TimeUnit.SECONDS) }
            assertEquals(AgentRunCancelledException::class.java, failure.cause!!.javaClass)
        } finally { executor.shutdownNow() }
    }

    private fun runLogin(
        exchangeStatus: Int = 200,
        exchangeBody: String = """{"key":"sk-or-v1-fixture0123456789"}""",
        onAuthorization: (HttpUrl) -> Unit = {},
        onExchange: (JSONObject) -> Unit = {},
    ): Result<String> {
        lateinit var authorization: HttpUrl
        val http = OAuthHttpClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals(OpenRouterBrowserKeyLogin.EXCHANGE_URL, request.url.toString())
            assertEquals("POST", request.method)
            onExchange(JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8()))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(exchangeStatus).message("test")
                .body(exchangeBody.toResponseBody("application/json".toMediaType())).build()
        }.build())
        val client = OpenRouterBrowserKeyLogin(http, callbackReceiver = { LoopbackAuthorizationReceiver(port = 0) })
        val executor = Executors.newSingleThreadExecutor()
        try {
            return runCatching {
                client.login(AgentRunController()) { prompt ->
                    authorization = prompt.authorizationUrl.toHttpUrl()
                    onAuthorization(authorization)
                    executor.submit {
                        val callback = authorization.queryParameter("callback_url")!!.toHttpUrl().newBuilder()
                            .addQueryParameter("code", "fixture-code")
                            .addQueryParameter("state", authorization.queryParameter("state")).build()
                        val connection = URI(callback.toString()).toURL().openConnection() as HttpURLConnection
                        connection.connectTimeout = 2_000
                        connection.readTimeout = 2_000
                        try { connection.responseCode } finally { connection.disconnect() }
                    }
                }
            }
        } finally { executor.shutdownNow() }
    }
}