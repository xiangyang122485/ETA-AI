package io.github.mangi.eta.kernel

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EtaSidecarKernelTest {
    @Test
    fun `node sidecar client authenticates and unwraps envelopes`() {
        var capturedUrl = ""
        var capturedHeaders: Map<String, String> = emptyMap()
        var capturedBody = ""
        val kernel = EtaNodeSidecarKernel(
            endpoint = "http://127.0.0.1:17890/",
            token = "secret",
            transport = { url, headers, body, _ ->
                capturedUrl = url
                capturedHeaders = headers
                capturedBody = body
                EtaSidecarHttpResult(200, """{"ok":true,"result":{"version":"v22.0.0","protocol":1,"capabilities":["node.info","sidecar.echo","js.eval"]}}""")
            },
        )
        val health = kernel.health()
        assertEquals("http://127.0.0.1:17890/rpc", capturedUrl)
        assertEquals("secret", capturedHeaders["X-Eta-Sidecar-Token"])
        assertEquals("node.info", JSONObject(capturedBody).getString("method"))
        assertTrue(health.available)
        assertEquals("v22.0.0", health.version)
        assertEquals(1, health.protocol)
        assertEquals(setOf("node.info", "sidecar.echo", "js.eval"), health.capabilities)

        val info = JSONObject(kernel.call("node.info", "{}"))
        assertEquals("v22.0.0", info.getString("version"))
        assertEquals(1, info.getInt("protocol"))
    }

    @Test
    fun `node sidecar reports structured errors and refuses non-loopback endpoints`() {
        val failing = EtaNodeSidecarKernel(
            endpoint = "http://localhost:17890",
            transport = { _, _, _, _ -> EtaSidecarHttpResult(200, """{"ok":false,"error":{"code":"JS_FAILED","message":"boom"}}""") },
        )
        val error = assertThrows(EtaSidecarException::class.java) { failing.call("js.eval", "{}") }
        assertEquals("JS_FAILED", error.code)
        assertFalse(failing.health().available)

        val unreachable = EtaNodeSidecarKernel(
            endpoint = "http://127.0.0.1:17890",
            transport = { _, _, _, _ -> throw java.io.IOException("refused") },
        )
        assertEquals("SIDECAR_UNAVAILABLE", unreachable.health().detail)

        assertThrows(IllegalArgumentException::class.java) {
            EtaNodeSidecarKernel(endpoint = "http://192.168.1.2:17890")
        }
        assertThrows(IllegalArgumentException::class.java) {
            EtaNodeSidecarKernel(endpoint = "https://127.0.0.1:17890")
        }
    }

    @Test
    fun `endpoint normalization only accepts loopback http with explicit port`() {
        assertEquals("http://127.0.0.1:17890", EtaNodeSidecarKernel.normalizeEndpoint(" http://127.0.0.1:17890/ "))
        assertEquals("http://localhost:17890", EtaNodeSidecarKernel.normalizeEndpoint("http://LOCALHOST:17890"))
        assertEquals("http://[::1]:17890", EtaNodeSidecarKernel.normalizeEndpoint("http://[::1]:17890/"))
        assertThrows(IllegalArgumentException::class.java) {
            EtaNodeSidecarKernel.normalizeEndpoint("http://user:pass@127.0.0.1:17890")
        }
        assertThrows(IllegalArgumentException::class.java) {
            EtaNodeSidecarKernel.normalizeEndpoint("http://127.0.0.1")
        }
    }

    @Test
    fun `sidecar registry lists kernels and rejects duplicates`() {
        val registry = EtaSidecarRegistry()
        val kernel = EtaNodeSidecarKernel(endpoint = "http://127.0.0.1:17890")
        assertTrue(registry.register(kernel))
        assertFalse(registry.register(kernel))
        assertEquals(listOf("node.sidecar"), registry.list().map { it.id })
        assertTrue(registry.unregister("node.sidecar"))
        assertTrue(registry.list().isEmpty())
    }
}
