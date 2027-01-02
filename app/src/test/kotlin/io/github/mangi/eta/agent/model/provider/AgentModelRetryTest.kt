package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException

class AgentModelRetryTest {
    @Test
    fun retriesAreBoundedAndBackoffIsPerModelRound() {
        val delays = mutableListOf<Long>()
        val retry = AgentModelRetry { _, delay -> delays += delay }
        var calls = 0
        val failure = assertThrows(AgentModelFailure::class.java) {
            complete(retry, provider { _, _ -> calls++; throw SocketTimeoutException("timeout") })
        }
        assertEquals(9, calls)
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L, 30_000L, 30_000L), delays)
        assertTrue(failure.message.orEmpty().contains("已重试 8 次"))
        delays.clear()
        calls = 0
        val result = complete(retry, provider { _, _ ->
            if (calls++ == 0) throw IOException("connection reset")
            response()
        })
        assertEquals(2, result.round)
        // 连接级失败的第一次重试不等：撞死 socket 是本地几毫秒就能确认的事，睡满 2 秒只会把他那一轮拖长。
        assertEquals(listOf(0L), delays)
    }

    @Test
    fun cancellationDuringBackoffStopsBeforeAnotherRequest() {
        val controller = AgentRunController()
        var calls = 0
        assertThrows(AgentRunCancelledException::class.java) {
            complete(
                AgentModelRetry { control, _ -> control.cancel() },
                provider { _, _ -> calls++; throw SocketTimeoutException() },
                controller,
            )
        }
        assertEquals(1, calls)
    }

    @Test
    fun callbackFailuresAndHostedToolFailuresDoNotReplayProvider() {
        val noRetry = AgentModelRetry { _, _ -> fail("不应重试") }
        val callbackFailure = IOException("checkpoint write failed")
        val thrown = assertThrows(IOException::class.java) {
            complete(noRetry, provider { _, emit ->
                emit(ProviderEvent.RequestStarted)
                response()
            }, onProviderEvent = { _, _ -> throw callbackFailure })
        }
        assertSame(callbackFailure, thrown)
        assertThrows(AgentModelFailure::class.java) {
            complete(noRetry, provider { _, emit ->
                emit(ProviderEvent.HostedToolStarted("search-1", "web_search"))
                throw SocketTimeoutException()
            })
        }
    }

    @Test
    fun classifiesTransientFailuresWithoutRetryingPermanentFailures() {
        for (status in listOf(408, 429, 500, 502, 503, 504, 529)) {
            assertTrue(AgentModelFailure.http(status, "").retryable)
        }
        for (status in listOf(400, 401, 403, 404)) {
            assertFalse(AgentModelFailure.http(status, "").retryable)
        }
        assertFalse(AgentModelFailure.http(429, """{"error":{"code":"insufficient_quota"}}""").retryable)
        assertNull(AgentModelFailure.transport(org.json.JSONException("invalid JSON")))
        assertTrue(AgentModelFailure.stream(JSONObject().put("type", "overloaded_error"), "过载").retryable)
        assertFalse(AgentModelFailure.stream(JSONObject().put("type", "authentication_error"), "认证失败").retryable)
        assertFalse(AgentModelFailure.http(503, "secret request text").message.orEmpty().contains("secret"))
    }

    /**
     * 握手与协议层失败过去原样抛出：界面只剩服务商那句英文，用户读不懂，重试也不会变好。
     * 现在定档成不可重试并给出中文归因，同时保留异常类型名——只取类型，不取异常消息里的域名。
     */
    @Test
    fun handshakeAndProtocolFailuresAreAttributedWithoutReplayingProvider() {
        val noRetry = AgentModelRetry { _, _ -> fail("不应重试") }
        val failures = listOf(
            SSLHandshakeException("handshake failed for private-fixture-host") to "MODEL_TLS_FAILED",
            ProtocolException("unexpected status line private-fixture") to "MODEL_PROTOCOL_FAILED",
        )
        for ((failure, expectedCode) in failures) {
            var calls = 0
            val thrown = assertThrows(AgentModelFailure::class.java) {
                complete(noRetry, provider { _, _ -> calls++; throw failure })
            }
            assertEquals(1, calls)
            assertEquals(expectedCode, thrown.code)
            assertFalse(thrown.retryable)
            val message = thrown.message.orEmpty()
            assertTrue(message, message.contains(failure.javaClass.simpleName))
            assertFalse(message, message.contains("private-fixture"))
        }
    }

    @Test
    fun retryAfterFromProviderOverridesBackoff() {
        val delays = mutableListOf<Long>()
        val retry = AgentModelRetry { _, delay -> delays += delay }
        var calls = 0
        val result = complete(retry, provider { _, _ ->
            calls++
            if (calls <= 2) {
                throw AgentModelFailure.http(429, """{"error":{"code":"rate_limit_exceeded"}}""", retryAfterHeader = "$calls")
            }
            response()
        })
        assertEquals(3, result.round)
        assertEquals(listOf(1_000L, 2_000L), delays)
    }

    @Test
    fun connectionFailureBackoffResumesAfterTheFirstImmediateRetry() {
        val delays = mutableListOf<Long>()
        val retry = AgentModelRetry { _, delay -> delays += delay }
        var calls = 0
        val result = complete(retry, provider { _, _ ->
            calls++
            if (calls <= 2) throw IOException("dead pooled socket")
            response()
        })
        assertEquals(3, result.round)
        assertEquals(listOf(0L, 4_000L), delays)
    }

    @Test
    fun retryAfterHeaderIsOnlyTrustedWithinBounds() {
        assertEquals(7_000L, AgentModelFailure.parseRetryAfterMs("7"))
        assertNull(AgentModelFailure.parseRetryAfterMs("0"))
        assertNull(AgentModelFailure.parseRetryAfterMs("-3"))
        assertNull(AgentModelFailure.parseRetryAfterMs("301"))
        assertNull(AgentModelFailure.parseRetryAfterMs("not-a-duration"))
        assertNull(AgentModelFailure.parseRetryAfterMs(null))
    }

    @Test
    fun transformRequestRunsPerAttemptAndCarriesEffectiveRequest() {
        val attempts = mutableListOf<Int>()
        val seen = mutableListOf<String>()
        var calls = 0
        val retry = AgentModelRetry { _, _ -> }
        val result = complete(
            retry,
            provider { request, _ ->
                seen += request.config.model
                if (calls++ == 0) throw IOException("connection reset")
                response()
            },
            transformRequest = { request, _, attempt ->
                attempts += attempt
                request.copy(config = request.config.copy(model = "m$attempt"))
            },
        )
        assertEquals(listOf(1, 2), attempts)
        assertEquals(listOf("m1", "m2"), seen)
        assertEquals("m2", result.request.config.model)
    }

    /**
     * 握手与协议层失败过去原样抛出：界面只剩服务商那句英文，用户读不懂，重试也不会变好。
     * 现在定档成不可重试并给出中文归因，同时保留异常类型名——只取类型，不取异常消息里的域名。
     */
    @Test
    fun handshakeAndProtocolFailuresAreAttributedWithoutReplayingProvider() {
        val noRetry = AgentModelRetry { _, _ -> fail("不应重试") }
        val failures = listOf(
            SSLHandshakeException("handshake failed for private-fixture-host") to "MODEL_TLS_FAILED",
            ProtocolException("unexpected status line private-fixture") to "MODEL_PROTOCOL_FAILED",
        )
        for ((failure, expectedCode) in failures) {
            var calls = 0
            val thrown = assertThrows(AgentModelFailure::class.java) {
                complete(noRetry, provider { _, _ -> calls++; throw failure })
            }
            assertEquals(1, calls)
            assertEquals(expectedCode, thrown.code)
            assertFalse(thrown.retryable)
            val message = thrown.message.orEmpty()
            assertTrue(message, message.contains(failure.javaClass.simpleName))
            assertFalse(message, message.contains("private-fixture"))
        }
    }

    @Test
    fun retryAfterFromProviderOverridesBackoff() {
        val delays = mutableListOf<Long>()
        val retry = AgentModelRetry { _, delay -> delays += delay }
        var calls = 0
        val result = complete(retry, provider { _, _ ->
            calls++
            if (calls <= 2) {
                throw AgentModelFailure.http(429, """{"error":{"code":"rate_limit_exceeded"}}""", retryAfterHeader = "$calls")
            }
            response()
        })
        assertEquals(3, result.round)
        assertEquals(listOf(1_000L, 2_000L), delays)
    }

    @Test
    fun connectionFailureBackoffResumesAfterTheFirstImmediateRetry() {
        val delays = mutableListOf<Long>()
        val retry = AgentModelRetry { _, delay -> delays += delay }
        var calls = 0
        val result = complete(retry, provider { _, _ ->
            calls++
            if (calls <= 2) throw IOException("dead pooled socket")
            response()
        })
        assertEquals(3, result.round)
        assertEquals(listOf(0L, 4_000L), delays)
    }

    @Test
    fun retryAfterHeaderIsOnlyTrustedWithinBounds() {
        assertEquals(7_000L, AgentModelFailure.parseRetryAfterMs("7"))
        assertNull(AgentModelFailure.parseRetryAfterMs("0"))
        assertNull(AgentModelFailure.parseRetryAfterMs("-3"))
        assertNull(AgentModelFailure.parseRetryAfterMs("301"))
        assertNull(AgentModelFailure.parseRetryAfterMs("not-a-duration"))
        assertNull(AgentModelFailure.parseRetryAfterMs(null))
    }

    @Test
    fun transformRequestRunsPerAttemptAndCarriesEffectiveRequest() {
        val attempts = mutableListOf<Int>()
        val seen = mutableListOf<String>()
        var calls = 0
        val retry = AgentModelRetry { _, _ -> }
        val result = complete(
            retry,
            provider { request, _ ->
                seen += request.config.model
                if (calls++ == 0) throw IOException("connection reset")
                response()
            },
            transformRequest = { request, _, attempt ->
                attempts += attempt
                request.copy(config = request.config.copy(model = "m$attempt"))
            },
        )
        assertEquals(listOf(1, 2), attempts)
        assertEquals(listOf("m1", "m2"), seen)
        assertEquals("m2", result.request.config.model)
    }

    private fun complete(
        retry: AgentModelRetry,
        provider: AgentProviderClient,
        controller: AgentRunController = AgentRunController(),
        onProviderEvent: (Int, ProviderEvent) -> Unit = { _, _ -> },
        transformRequest: (ProviderRequest, Int, Int) -> ProviderRequest = { request, _, _ -> request },
    ) = retry.complete(
        initialRound = 1,
        request = ProviderRequest(
            AgentModelClient.ModelConfig(baseUrl = "https://example.invalid", apiKey = "test-key", model = "test-model", systemPrompt = ""),
            JSONArray(), JSONArray(),
        ),
        provider = provider,
        controller = controller,
        onEvent = {},
        onProviderEvent = onProviderEvent,
        discardAttemptReasoning = {},
        transformRequest = transformRequest,
    )

    private fun response() = ProviderResponse(JSONObject().put("content", "完成").put("finish_reason", "stop"))

    private fun provider(action: (ProviderRequest, (ProviderEvent) -> Unit) -> ProviderResponse) =
        object : AgentProviderClient {
            override val id = "test"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, true, true, false, false, false)
            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ) = action(request, onEvent)
        }
}
