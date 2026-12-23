package io.github.mangi.eta.plugin

import android.os.Looper
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IsolatedQuickJsJvmTest {
    @Test
    fun protocolRejectsEachRequestLimitIndependently() {
        assertEquals(
            "SCRIPT_TOO_LARGE",
            IsolatedQuickJsProtocol.validateRequest(
                "x".repeat(IsolatedQuickJsProtocol.MAX_SCRIPT_BYTES + 1),
                "{}",
            ),
        )
        assertEquals(
            "ARGUMENTS_TOO_LARGE",
            IsolatedQuickJsProtocol.validateRequest(
                "",
                jsonStringOfLength(IsolatedQuickJsProtocol.MAX_ARGUMENT_BYTES + 1),
            ),
        )

        val script = "x".repeat(IsolatedQuickJsProtocol.MAX_REQUEST_BYTES / 2)
        val arguments = jsonStringOfLength(IsolatedQuickJsProtocol.MAX_REQUEST_BYTES / 2 + 1)
        assertTrue(script.toByteArray(Charsets.UTF_8).size <= IsolatedQuickJsProtocol.MAX_SCRIPT_BYTES)
        assertTrue(arguments.toByteArray(Charsets.UTF_8).size <= IsolatedQuickJsProtocol.MAX_ARGUMENT_BYTES)
        assertEquals(
            "REQUEST_TOO_LARGE",
            IsolatedQuickJsProtocol.validateRequest(script, arguments),
        )
    }

    @Test
    fun protocolEnforcesByteLimitsAndValidatesBoundaryInputs() {
        val maxCombinedScript = "x".repeat(
            IsolatedQuickJsProtocol.MAX_REQUEST_BYTES - "{}".toByteArray(Charsets.UTF_8).size,
        )
        assertEquals(
            IsolatedQuickJsProtocol.MAX_REQUEST_BYTES,
            maxCombinedScript.toByteArray(Charsets.UTF_8).size + "{}".toByteArray(Charsets.UTF_8).size,
        )
        assertNull(IsolatedQuickJsProtocol.validateRequest(maxCombinedScript, "{}"))

        val maxScript = "x".repeat(IsolatedQuickJsProtocol.MAX_SCRIPT_BYTES)
        assertEquals(
            "REQUEST_TOO_LARGE",
            IsolatedQuickJsProtocol.validateRequest(maxScript, "{}"),
        )

        val maxArguments = jsonStringOfLength(IsolatedQuickJsProtocol.MAX_ARGUMENT_BYTES)
        assertEquals(IsolatedQuickJsProtocol.MAX_ARGUMENT_BYTES, maxArguments.toByteArray(Charsets.UTF_8).size)
        assertNull(IsolatedQuickJsProtocol.validateRequest("", maxArguments))
        assertNull(IsolatedQuickJsProtocol.validateRequest("", "{}"))
        assertEquals("ARGUMENTS_INVALID", IsolatedQuickJsProtocol.validateRequest("", ""))
    }

    @Test
    fun duplicateCallIdReplacesTheEarlierCancellationCallback() {
        val pluginId = uniquePluginId()
        var firstCancellationCount = 0
        var replacementCancellationCount = 0
        IsolatedQuickJsCalls.activate(pluginId, 1L)

        assertTrue(IsolatedQuickJsCalls.register(pluginId, 1L, "same-call") { firstCancellationCount++ })
        assertTrue(IsolatedQuickJsCalls.register(pluginId, 1L, "same-call") { replacementCancellationCount++ })
        IsolatedQuickJsCalls.cancelPlugin(pluginId, 1L)

        assertEquals(0, firstCancellationCount)
        assertEquals(1, replacementCancellationCount)
    }

    @Test
    fun cancelPluginCancelsOnlyItsActiveGenerationAndIgnoresStaleGeneration() {
        val pluginId = uniquePluginId()
        var oldGenerationCancellationCount = 0
        var currentGenerationCancellationCount = 0

        IsolatedQuickJsCalls.activate(pluginId, 1L)
        assertTrue(IsolatedQuickJsCalls.register(pluginId, 1L, "old-call") { oldGenerationCancellationCount++ })
        IsolatedQuickJsCalls.activate(pluginId, 2L)
        assertTrue(IsolatedQuickJsCalls.register(pluginId, 2L, "current-call") { currentGenerationCancellationCount++ })

        IsolatedQuickJsCalls.cancelPlugin(pluginId, 1L)
        assertEquals(0, oldGenerationCancellationCount)
        assertEquals(0, currentGenerationCancellationCount)
        assertFalse(IsolatedQuickJsCalls.register(pluginId, 1L, "stale-call") { oldGenerationCancellationCount++ })

        IsolatedQuickJsCalls.cancelPlugin(pluginId, 2L)
        assertEquals(0, oldGenerationCancellationCount)
        assertEquals(1, currentGenerationCancellationCount)

        IsolatedQuickJsCalls.activate(pluginId, 1L)
        IsolatedQuickJsCalls.cancelPlugin(pluginId, 1L)
        assertEquals(1, oldGenerationCancellationCount)
    }

    @Test
    fun runnerRejectsCallsOnTheMainLooperBeforeAnyServiceBinding() {
        assertEquals(Looper.getMainLooper(), Looper.myLooper())
        val failure = runCatching {
            IsolatedQuickJsRunner.evaluate(
                RuntimeEnvironment.getApplication(),
                uniquePluginId(),
                1L,
                "1",
                "{}",
            )
        }.exceptionOrNull()

        assertTrue("expected the explicit main-looper guard, got $failure", failure is IllegalStateException)
        assertEquals("QuickJS execution must not block the main thread", failure?.message)
    }

    private fun jsonStringOfLength(byteLength: Int): String {
        val prefix = "{\"value\":\""
        val suffix = "\"}"
        require(byteLength >= prefix.length + suffix.length)
        return prefix + "x".repeat(byteLength - prefix.length - suffix.length) + suffix
    }

    private fun uniquePluginId(): String = "test.quickjs.${UUID.randomUUID()}"
}
