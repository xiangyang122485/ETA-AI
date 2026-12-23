package io.github.mangi.eta.plugin

import org.junit.Assert.assertEquals
import org.junit.Test

class EtaKernelExecutionBackendDispatcherTest {
    private val declaration = EtapExecutionBackendDeclaration(
        backendId = "test.backend",
        label = "Test backend",
        supportsWorkspace = true,
        fileOperations = setOf("read"),
        supportsCommand = false,
    )

    @Test
    fun `single dispatcher receives owner and generation`() {
        val requests = mutableListOf<Triple<String, Long, EtapExecutionBackendRequest>>()
        val dispatcher = EtapExecutionBackendHostDispatcher { ownerId, generation, _, request ->
            requests += Triple(ownerId, generation, request)
            EtapExecutionBackendResult.Success("ok")
        }
        val lease = EtaKernel.registerExecutionBackendDispatcher(dispatcher)
        try {
            val result = EtaKernel.executionBackendExecutor("owner.one", 7L, declaration).execute(
                EtapExecutionBackendRequest("android", relativePath = "docs/readme.txt", operation = "read"),
            )

            assertEquals("ok", (result as EtapExecutionBackendResult.Success).value)
            assertEquals("owner.one", requests.single().first)
            assertEquals(7L, requests.single().second)
            assertEquals("docs/readme.txt", requests.single().third.relativePath)
        } finally {
            lease.close()
        }
    }

    @Test
    fun `multiple run dispatchers fail closed instead of selecting the first`() {
        val first = EtapExecutionBackendHostDispatcher { _, _, _, _ ->
            EtapExecutionBackendResult.Success("first")
        }
        val second = EtapExecutionBackendHostDispatcher { _, _, _, _ ->
            EtapExecutionBackendResult.Success("second")
        }
        val firstLease = EtaKernel.registerExecutionBackendDispatcher(first)
        val secondLease = EtaKernel.registerExecutionBackendDispatcher(second)
        try {
            val result = EtaKernel.executionBackendExecutor("owner.one", 7L, declaration).execute(
                EtapExecutionBackendRequest("android", relativePath = "docs/readme.txt", operation = "read"),
            )

            assertEquals(
                "BACKEND_HOST_DISPATCH_AMBIGUOUS",
                (result as EtapExecutionBackendResult.Failure).code,
            )
        } finally {
            secondLease.close()
            firstLease.close()
        }
    }

    @Test
    fun `dispatcher lease removes only its own registration`() {
        val first = EtapExecutionBackendHostDispatcher { _, _, _, _ ->
            EtapExecutionBackendResult.Success("first")
        }
        val second = EtapExecutionBackendHostDispatcher { _, _, _, _ ->
            EtapExecutionBackendResult.Success("second")
        }
        val firstLease = EtaKernel.registerExecutionBackendDispatcher(first)
        val secondLease = EtaKernel.registerExecutionBackendDispatcher(second)
        firstLease.close()
        try {
            val result = EtaKernel.executionBackendExecutor("owner.one", 7L, declaration).execute(
                EtapExecutionBackendRequest("android", relativePath = "docs/readme.txt", operation = "read"),
            )

            assertEquals("second", (result as EtapExecutionBackendResult.Success).value)
        } finally {
            secondLease.close()
        }
    }
}
