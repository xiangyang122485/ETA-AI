package io.github.mangi.eta.kernel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EtaSidecarRuntimeTest {
    private class FakeKernel(
        override val id: String = EtaSidecarRuntime.KERNEL_ID,
        var healthy: Boolean = true,
        var failCalls: Boolean = false,
        var capabilities: Set<String> = setOf("node.info", "sidecar.echo", "js.eval"),
    ) : EtaSidecarKernel {
        override val displayName: String = "Fake sidecar"
        override val kind: EtaSidecarKind = EtaSidecarKind.NODE
        var callCount: Int = 0
        var lastToken: String? = null
        var callHandler: ((String, String) -> String)? = null

        override fun health(): EtaSidecarHealth = if (healthy) {
            EtaSidecarHealth(true, version = "v22.0.0", protocol = 1, capabilities = capabilities)
        } else {
            EtaSidecarHealth(false, detail = "SIDECAR_UNAVAILABLE")
        }

        override fun call(method: String, paramsJson: String): String {
            callCount += 1
            if (failCalls) throw EtaSidecarException("SIDECAR_CALL_FAILED", "boom")
            return callHandler?.invoke(method, paramsJson) ?: paramsJson
        }
    }

    @Test
    fun `disabled runtime fails closed and never registers a kernel`() {
        val registry = EtaSidecarRegistry()
        val runtime = EtaSidecarRuntime(registry)
        assertTrue(runtime.configure(EtaSidecarConfig(enabled = false), "token"))
        assertTrue(registry.list().isEmpty())
        assertFalse(runtime.status.value.enabled)
        assertEquals("SIDECAR_DISABLED", runtime.health().detail)
        val error = assertThrows(EtaSidecarException::class.java) { runtime.call("plugin.one", "node.info", "{}") }
        assertEquals("SIDECAR_DISABLED", error.code)
    }

    @Test
    fun `configured runtime enforces method allowlist and js eval opt in`() {
        val registry = EtaSidecarRegistry()
        val kernel = FakeKernel()
        val runtime = EtaSidecarRuntime(registry)
        val config = EtaSidecarConfig(enabled = true, allowScriptEval = false)
        assertTrue(runtime.configure(config, "secret") { _, token ->
            kernel.lastToken = token
            kernel
        })
        assertEquals(kernel, registry.get(EtaSidecarRuntime.KERNEL_ID))
        assertEquals("secret", kernel.lastToken)
        assertEquals("{}", runtime.call("plugin.one", "node.info", "{}"))
        assertEquals("""{"a":1}""", runtime.call("plugin.one", "sidecar.echo", """{"a":1}"""))
        assertEquals("{}", runtime.call("plugin.one", "plugins.list", "{}"))
        assertEquals("{}", runtime.call("plugin.one", "plugins.invoke", "{}"))
        assertEquals("{}", runtime.call("plugin.one", "node.diagnostics", "{}"))
        assertEquals("{}", runtime.call("plugin.one", "node.logs", "{}"))

        val blocked = assertThrows(EtaSidecarException::class.java) { runtime.call("plugin.one", "js.eval", "{}") }
        assertEquals("SIDECAR_METHOD_NOT_ALLOWED", blocked.code)
        val unknown = assertThrows(EtaSidecarException::class.java) { runtime.call("plugin.one", "fs.read", "{}") }
        assertEquals("SIDECAR_METHOD_NOT_ALLOWED", unknown.code)
        assertEquals(6, kernel.callCount)

        assertTrue(runtime.configure(config.copy(allowScriptEval = true), "secret") { _, _ -> kernel })
        assertEquals("{}", runtime.call("plugin.one", "js.eval", "{}"))
        assertEquals(7, kernel.callCount)
    }

    @Test
    fun `reconfiguration replaces the registered kernel cleanly`() {
        val registry = EtaSidecarRegistry()
        val first = FakeKernel()
        val second = FakeKernel(id = "other.sidecar")
        val runtime = EtaSidecarRuntime(registry)
        assertTrue(runtime.configure(EtaSidecarConfig(enabled = true), "a") { _, _ -> first })
        assertEquals(listOf(EtaSidecarRuntime.KERNEL_ID), registry.list().map { it.id })
        assertTrue(runtime.configure(EtaSidecarConfig(enabled = true), "b") { _, _ -> second })
        assertEquals(listOf("other.sidecar"), registry.list().map { it.id })
        assertTrue(runtime.configure(EtaSidecarConfig(enabled = false), null))
        assertTrue(registry.list().isEmpty())
    }

    @Test
    fun `invalid endpoint keeps runtime unregistered and exposes error`() {
        val registry = EtaSidecarRegistry()
        val runtime = EtaSidecarRuntime(registry)
        assertFalse(
            runtime.configure(EtaSidecarConfig(enabled = true, endpoint = "http://192.168.1.2:17890"), "token"),
        )
        assertTrue(registry.list().isEmpty())
        assertTrue(runtime.status.value.enabled)
        assertFalse(runtime.status.value.configured)
        assertEquals("SIDECAR_ENDPOINT_INVALID", runtime.status.value.lastError)
        assertEquals("SIDECAR_CONFIG_INVALID", runtime.health().detail)
    }

    @Test
    fun `call quota is enforced per owner in a sliding window`() {
        var now = 1_000_000L
        val runtime = EtaSidecarRuntime(EtaSidecarRegistry(), clock = { now })
        val kernel = FakeKernel()
        assertTrue(runtime.configure(EtaSidecarConfig(enabled = true), null) { _, _ -> kernel })
        repeat(EtaSidecarRuntime.RATE_LIMIT_MAX) {
            assertEquals("{}", runtime.call("plugin.one", "node.info", "{}"))
        }
        val limited = assertThrows(EtaSidecarException::class.java) { runtime.call("plugin.one", "node.info", "{}") }
        assertEquals("SIDECAR_RATE_LIMITED", limited.code)
        // 另一个插件拥有独立配额。
        assertEquals("{}", runtime.call("plugin.two", "node.info", "{}"))
        now += EtaSidecarRuntime.RATE_LIMIT_WINDOW_MS
        assertEquals("{}", runtime.call("plugin.one", "node.info", "{}"))
    }

    @Test
    fun `three consecutive failures open the circuit for the cooldown window`() {
        var now = 5_000_000L
        val runtime = EtaSidecarRuntime(EtaSidecarRegistry(), clock = { now })
        val kernel = FakeKernel(failCalls = true)
        assertTrue(runtime.configure(EtaSidecarConfig(enabled = true), null) { _, _ -> kernel })
        repeat(EtaSidecarRuntime.FAILURE_THRESHOLD) {
            val error = assertThrows(EtaSidecarException::class.java) { runtime.call("plugin.one", "node.info", "{}") }
            assertEquals("SIDECAR_CALL_FAILED", error.code)
        }
        assertTrue(runtime.status.value.circuitOpen)
        assertEquals("SIDECAR_CALL_FAILED", runtime.status.value.lastError)
        val callsBefore = kernel.callCount
        val open = assertThrows(EtaSidecarException::class.java) { runtime.call("plugin.one", "node.info", "{}") }
        assertEquals("SIDECAR_CIRCUIT_OPEN", open.code)
        assertEquals(callsBefore, kernel.callCount)

        now += EtaSidecarRuntime.CIRCUIT_COOLDOWN_MS
        kernel.failCalls = false
        assertEquals("{}", runtime.call("plugin.one", "node.info", "{}"))
        assertFalse(runtime.status.value.circuitOpen)
        assertEquals(null, runtime.status.value.lastError)
    }

    @Test
    fun `health and reload expose loaded sidecar prompt sections for the prompt bridge`() {
        val runtime = EtaSidecarRuntime(EtaSidecarRegistry())
        val kernel = FakeKernel(capabilities = setOf("node.info", "plugins.list", "plugins.reload"))
        kernel.callHandler = { method, _ ->
            when (method) {
                "plugins.list" -> """{"plugins":[
                    {"id":"demo.consumer","owner":"com.acme.dsh","state":"loaded","promptSections":[{"name":"guide","order":5,"text":"Keep answers short."}],"tools":[{"name":"multi.echo","description":"Echo text","parameters":{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}}]},
                    {"id":"demo.broken","owner":"com.acme.dsh","state":"failed","promptSections":[{"name":"bad","text":"must not leak"}],"tools":[{"name":"leak.tool","description":"must not load","parameters":{"type":"object"}}]},
                    {"id":"demo.orphan","owner":"","state":"loaded","promptSections":[{"name":"orphan","text":"must not leak"}],"tools":[{"name":"orphan.tool","description":"must not load","parameters":{"type":"object"}}]},
                    {"id":"demo.sample","owner":"com.acme.dsh","state":"loaded","promptSections":[],"tools":[]}
                ]}"""
                "plugins.reload" -> """{"plugins":[{"id":"demo.consumer","owner":"com.acme.dsh","state":"loaded","promptSections":[{"name":"guide","order":7,"text":"Reloaded prompt."}]}]}"""
                else -> "{}"
            }
        }
        assertTrue(runtime.configure(EtaSidecarConfig(enabled = true), null) { _, _ -> kernel })
        val health = runtime.health()
        assertTrue(health.available)
        val sections = runtime.promptSections()
        assertEquals(1, sections.size)
        assertEquals("com.acme.dsh", sections.single().ownerId)
        assertEquals("demo.consumer", sections.single().pluginId)
        assertEquals("guide", sections.single().name)
        assertEquals(5, sections.single().order)
        assertEquals("Keep answers short.", sections.single().text)
        val tools = runtime.runtimeTools()
        assertEquals(1, tools.size)
        assertEquals("com.acme.dsh", tools.single().ownerId)
        assertEquals("demo.consumer", tools.single().pluginId)
        assertEquals("multi.echo", tools.single().name)
        assertEquals("Echo text", tools.single().description)
        assertTrue(tools.single().parametersJson.contains("\"required\""))

        val reloadRaw = runtime.call("plugin.one", "plugins.reload", "{}")
        assertTrue(reloadRaw.contains("demo.consumer"))
        val reloaded = runtime.promptSections()
        assertEquals(1, reloaded.size)
        assertEquals(7, reloaded.single().order)
        assertEquals("Reloaded prompt.", reloaded.single().text)
        assertTrue(runtime.runtimeTools().isEmpty())
    }

    @Test
    fun `health reports capabilities and resets failure state`() {
        val runtime = EtaSidecarRuntime(EtaSidecarRegistry())
        val kernel = FakeKernel()
        assertTrue(runtime.configure(EtaSidecarConfig(enabled = true), null) { _, _ -> kernel })
        val health = runtime.health()
        assertTrue(health.available)
        assertEquals(setOf("node.info", "sidecar.echo", "js.eval"), health.capabilities)
        assertEquals(setOf("node.info", "sidecar.echo", "js.eval"), runtime.status.value.capabilities)
        assertEquals("v22.0.0", runtime.status.value.version)
        assertEquals(1, runtime.status.value.protocol)
        assertNotNull(runtime.activeKernel())
    }
}
