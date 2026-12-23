package io.github.mangi.eta.plugin

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class EtapExecutionBackendTest {
    @Test
    fun `strict declaration loader produces static contract only`() {
        val declarations = EtapExecutionBackendLoader.parse(JSONObject()
            .put("executionBackends", JSONArray().put(JSONObject()
                .put("backendId", "remote.workspace")
                .put("label", "Remote workspace")
                .put("aliases", JSONArray().put("remote"))
                .put("workspace", true)
                .put("fileOperations", JSONArray().put("read").put("list"))
                .put("command", true))))

        assertEquals("remote.workspace", declarations.single().backendId)
        assertTrue(declarations.single().matches("remote"))
        assertEquals(setOf("read", "list"), declarations.single().fileOperations)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `unknown declaration field is rejected`() {
        EtapExecutionBackendLoader.parse(JSONObject()
            .put("executionBackends", JSONArray().put(JSONObject()
                .put("backendId", "remote")
                .put("label", "Remote")
                .put("workspace", true)
                .put("providerLambda", "java.lang.Runtime"))))
    }

    @Test
    fun `explicit backend is selected and revocation rejects late result`() {
        val calls = AtomicInteger()
        val broker = EtapExecutionBackendBroker()
        broker.register("plugin.one", 7,
            EtapExecutionBackendDeclaration("remote", "Remote", supportsWorkspace = true,
                fileOperations = setOf("read"), supportsCommand = false),
            object : EtapExecutionBackendExecutor {
                override fun execute(request: EtapExecutionBackendRequest): EtapExecutionBackendResult {
                    calls.incrementAndGet()
                    broker.revoke("plugin.one", 7)
                    return EtapExecutionBackendResult.Success("should be discarded")
                }
            })

        val result = broker.execute("remote", EtapExecutionBackendRequest("workspace", relativePath = "a.txt", operation = "read"))
        assertEquals("BACKEND_REVOKED", (result as EtapExecutionBackendResult.Failure).code)
        assertEquals(1, calls.get())
    }

    @Test
    fun `owner generation must match the registered backend binding`() {
        val broker = EtapExecutionBackendBroker()
        broker.register(
            "owner",
            2,
            EtapExecutionBackendDeclaration("remote", "Remote", supportsWorkspace = true, fileOperations = setOf("read"), supportsCommand = false),
            EtapExecutionBackendExecutor { EtapExecutionBackendResult.Success("ok") },
        )

        val result = broker.execute(
            "remote",
            EtapExecutionBackendRequest("workspace", relativePath = "x", operation = "read"),
            ownerId = "owner",
            generation = 1,
        )

        assertEquals("BACKEND_UNAVAILABLE", (result as EtapExecutionBackendResult.Failure).code)
    }

    @Test
    fun `unselected backend uses host fallback but unavailable explicit backend does not`() {
        val fallback = EtapExecutionBackendExecutor { EtapExecutionBackendResult.Success("host") }
        val broker = EtapExecutionBackendBroker(fallback)
        val request = EtapExecutionBackendRequest("workspace", operation = "read", relativePath = "x")
        assertEquals("host", (broker.execute(null, request) as EtapExecutionBackendResult.Success).value)
        assertEquals("BACKEND_UNAVAILABLE", (broker.execute("missing", request) as EtapExecutionBackendResult.Failure).code)
    }

    @Test
    fun `declared operations and command capability are enforced`() {
        val broker = EtapExecutionBackendBroker()
        broker.register("owner", 1,
            EtapExecutionBackendDeclaration("remote", "Remote", supportsWorkspace = true,
                fileOperations = setOf("read"), supportsCommand = false),
            EtapExecutionBackendExecutor { EtapExecutionBackendResult.Success("unused") })
        assertEquals("BACKEND_OPERATION_DENIED",
            (broker.execute("remote", EtapExecutionBackendRequest("android", relativePath = "x", operation = "write")) as EtapExecutionBackendResult.Failure).code)
        assertEquals("BACKEND_COMMAND_DENIED",
            (broker.execute("remote", EtapExecutionBackendRequest("android", command = "rm -rf")) as EtapExecutionBackendResult.Failure).code)
    }

    @Test
    fun `revocation cancels an in flight operation cooperatively`() {
        val broker = EtapExecutionBackendBroker()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        broker.register(
            "owner",
            3,
            EtapExecutionBackendDeclaration("cancel.backend", "Cancel", supportsWorkspace = true,
                fileOperations = setOf("read"), supportsCommand = false),
            object : EtapExecutionBackendExecutor {
                override fun execute(request: EtapExecutionBackendRequest) = EtapExecutionBackendResult.Success("legacy")
                override fun execute(request: EtapExecutionBackendRequest, cancellation: EtapExecutionBackendCancellation): EtapExecutionBackendResult {
                    entered.countDown()
                    release.await()
                    cancelled.set(cancellation.isCancelled())
                    cancellation.checkActive()
                    return EtapExecutionBackendResult.Success("late")
                }
            },
        )
        val result = java.util.concurrent.atomic.AtomicReference<EtapExecutionBackendResult>()
        val thread = Thread {
            result.set(broker.execute("cancel.backend", EtapExecutionBackendRequest("android", operation = "read", relativePath = "x")))
        }
        thread.start()
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        broker.revoke("owner", 3)
        release.countDown()
        thread.join(2_000)
        assertTrue(cancelled.get())
        assertEquals("BACKEND_CANCELLED", (result.get() as EtapExecutionBackendResult.Failure).code)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `workspace traversal is rejected before provider`() {
        EtapExecutionBackendRequest("workspace", relativePath = "../outside", operation = "read")
    }
}
