package io.github.mangi.eta.agent.multimodal

import java.io.IOException
import java.net.InetAddress
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultimodalHttpBrokerTest {
    private val publicAddress: InetAddress = InetAddress.getByName("93.184.216.34")

    private fun invoke(
        payload: JSONObject,
        resolver: (String) -> List<InetAddress> = { listOf(publicAddress) },
        transport: MultimodalHttpTransport = MultimodalHttpTransport { _, _ ->
            BrokerHttpResponse(200, "application/json", "{\"ok\":true}".toByteArray())
        },
        isCancelled: () -> Boolean = { false },
        sleeper: (Long, () -> Boolean) -> Unit = { _, _ -> },
    ): JSONObject = JSONObject(
        MultimodalHttpBroker.request(
            payloadJson = payload.toString(),
            isCancelled = isCancelled,
            resolver = resolver,
            transport = transport,
            sleeper = sleeper,
        ),
    )

    private fun errorCode(envelope: JSONObject, label: String = ""): String {
        assertFalse("$label unexpected success envelope: $envelope", envelope.optBoolean("ok", true))
        return envelope.getJSONObject("error").getString("code")
    }

    @Test
    fun postRequestReturnsStatusBodyAndValidatesTransportInput() {
        var captured: BrokerHttpRequest? = null
        val response = invoke(
            JSONObject()
                .put("method", "POST")
                .put("url", "https://api.example.com/v1/generate?x=1")
                .put("headers", JSONObject().put("Authorization", "Bearer secret").put("Content-Type", "application/json"))
                .put("body", JSONObject().put("prompt", "cat")),
            transport = MultimodalHttpTransport { request, _ ->
                captured = request
                BrokerHttpResponse(201, "Application/JSON; charset=utf-8", "{\"id\":\"job-1\"}".toByteArray())
            },
        )
        assertTrue(response.getBoolean("ok"))
        val result = response.getJSONObject("result")
        assertEquals(201, result.getInt("status"))
        assertEquals("application/json", result.getString("contentType"))
        assertEquals("{\"id\":\"job-1\"}", result.getString("body"))
        val request = requireNotNull(captured)
        assertEquals("POST", request.method)
        assertEquals("api.example.com", request.url.host)
        assertEquals(listOf("Authorization" to "Bearer secret", "Content-Type" to "application/json"), request.headers)
        assertEquals("{\"prompt\":\"cat\"}", String(requireNotNull(request.body), Charsets.UTF_8))
    }

    @Test
    fun httpErrorStatusIsStillReturnedToScriptForHandling() {
        val response = invoke(
            JSONObject().put("url", "https://api.example.com/fail"),
            transport = MultimodalHttpTransport { _, _ ->
                BrokerHttpResponse(429, "application/json", "{\"error\":\"rate limited\"}".toByteArray())
            },
        )
        assertTrue(response.getBoolean("ok"))
        assertEquals(429, response.getJSONObject("result").getInt("status"))
        assertEquals("{\"error\":\"rate limited\"}", response.getJSONObject("result").getString("body"))
    }

    @Test
    fun insecureAndUnsafeTargetsAreRejectedBeforeTransport() {
        val cases = listOf(
            JSONObject().put("url", "http://api.example.com/generate") to "HTTP_URL_INVALID",
            JSONObject().put("url", "https://user:pass@api.example.com/generate") to "HTTP_URL_INVALID",
            JSONObject().put("url", "https://api.example.com:8443/generate") to "HTTP_URL_INVALID",
            JSONObject().put("url", "https://localhost/generate") to "HTTP_URL_BLOCKED",
            JSONObject().put("url", "https://printer.local/generate") to "HTTP_URL_BLOCKED",
            JSONObject().put("url", "https://metadata.google.internal/computeMetadata/v1") to "HTTP_URL_BLOCKED",
            JSONObject().put("url", "https://127.0.0.1/generate") to "HTTP_URL_BLOCKED",
            JSONObject().put("url", "https://[::1]/generate") to "HTTP_URL_BLOCKED",
            JSONObject().put("url", "https://169.254.169.254/latest/meta-data") to "HTTP_URL_BLOCKED",
            JSONObject().put("url", "ftp://api.example.com/file") to "HTTP_URL_INVALID",
        )
        var transportCalls = 0
        for ((payload, expected) in cases) {
            val response = invoke(
                payload,
                transport = MultimodalHttpTransport { _, _ ->
                    transportCalls++
                    BrokerHttpResponse(200, "text/plain", ByteArray(0))
                },
            )
            assertEquals("payload=$payload", expected, errorCode(response, payload.toString()))
        }
        assertEquals(0, transportCalls)
    }

    @Test
    fun privateResolvedAddressesAreBlocked() {
        var transportCalls = 0
        val response = invoke(
            JSONObject().put("url", "https://rebind.example.com/generate"),
            resolver = { listOf(InetAddress.getByName("10.0.0.8")) },
            transport = MultimodalHttpTransport { _, _ ->
                transportCalls++
                BrokerHttpResponse(200, "text/plain", ByteArray(0))
            },
        )
        assertEquals("HTTP_URL_BLOCKED", errorCode(response))
        assertEquals(0, transportCalls)
        assertFalse(MultimodalHttpBroker.isPublicAddress(InetAddress.getByName("192.168.1.1")))
        assertFalse(MultimodalHttpBroker.isPublicAddress(InetAddress.getByName("100.64.0.1")))
        assertFalse(MultimodalHttpBroker.isPublicAddress(InetAddress.getByName("fd00::1")))
        assertTrue(MultimodalHttpBroker.isPublicAddress(publicAddress))
    }

    @Test
    fun invalidHeadersBodyAndDelayAreRejected() {
        val cases = listOf(
            JSONObject().put("url", "https://api.example.com").put("headers", JSONObject().put("Host", "evil.example")) to "HTTP_HEADER_INVALID",
            JSONObject().put("url", "https://api.example.com").put("headers", JSONObject().put("X-Test", "line1\r\nInjected: yes")) to "HTTP_HEADER_INVALID",
            JSONObject().put("url", "https://api.example.com").put("headers", JSONObject().put("X-Test", 123)) to "HTTP_HEADER_INVALID",
            JSONObject().put("url", "https://api.example.com").put("method", "GET").put("body", "x") to "HTTP_BODY_INVALID",
            JSONObject().put("url", "https://api.example.com").put("method", "POST").put("body", "x".repeat(MultimodalHttpBroker.MAX_REQUEST_BODY_BYTES + 1)) to "HTTP_BODY_TOO_LARGE",
            JSONObject().put("url", "https://api.example.com").put("delayMs", 10001) to "HTTP_DELAY_INVALID",
            JSONObject().put("url", "https://api.example.com").put("delayMs", 1.5) to "HTTP_DELAY_INVALID",
            JSONObject().put("url", "https://api.example.com").put("method", "TRACE") to "HTTP_METHOD_INVALID",
        )
        for ((payload, expected) in cases) {
            assertEquals("payload=$payload", expected, errorCode(invoke(payload)))
        }
    }

    @Test
    fun oversizedResponseTransportFailureAndCancellationReturnErrorEnvelopes() {
        val oversized = invoke(
            JSONObject().put("url", "https://api.example.com/big"),
            transport = MultimodalHttpTransport { _, _ ->
                BrokerHttpResponse(200, "application/json", ByteArray(MultimodalHttpBroker.MAX_RESPONSE_BYTES + 1))
            },
        )
        assertEquals("HTTP_RESPONSE_TOO_LARGE", errorCode(oversized))

        val transportLimit = invoke(
            JSONObject().put("url", "https://api.example.com/big"),
            transport = MultimodalHttpTransport { _, _ -> throw BrokerHttpResponseTooLargeException() },
        )
        assertEquals("HTTP_RESPONSE_TOO_LARGE", errorCode(transportLimit))

        val networkFailure = invoke(
            JSONObject().put("url", "https://api.example.com/down"),
            transport = MultimodalHttpTransport { _, _ -> throw IOException("connection reset") },
        )
        assertEquals("HTTP_REQUEST_FAILED", errorCode(networkFailure))
        assertTrue(networkFailure.getJSONObject("error").getString("message").contains("connection reset"))

        var transportCalls = 0
        val cancelled = invoke(
            JSONObject().put("url", "https://api.example.com/slow"),
            transport = MultimodalHttpTransport { _, _ ->
                transportCalls++
                BrokerHttpResponse(200, "application/json", ByteArray(0))
            },
            isCancelled = { true },
        )
        assertEquals("HTTP_CANCELLED", errorCode(cancelled))
        assertEquals(0, transportCalls)
    }

    @Test
    fun delayIsAppliedBeforeRequestAndHonoursCancellation() {
        var sleptMs = 0L
        var cancelledDuringSleep = false
        val response = invoke(
            JSONObject().put("url", "https://api.example.com/poll").put("delayMs", 250),
            sleeper = { ms, isCancelled ->
                assertFalse(isCancelled())
                sleptMs = ms
                cancelledDuringSleep = true
            },
        )
        assertTrue(response.getBoolean("ok"))
        assertEquals(250L, sleptMs)
        assertTrue(cancelledDuringSleep)
        assertNull(response.optJSONObject("error"))
    }
}