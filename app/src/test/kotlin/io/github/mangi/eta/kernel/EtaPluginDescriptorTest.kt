package io.github.mangi.eta.kernel

import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class EtaPluginDescriptorTest {
    @Test
    fun descriptorRejectsContradictoryDeclarations() {
        try {
            EtaPluginDescriptor(requiredServices = setOf("llm"), optionalServices = setOf("llm"))
            fail("required and optional services must be disjoint")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("disjoint"))
        }
        try {
            EtaPluginDescriptor(activation = EtaActivationPolicy.EVENT)
            fail("event activation requires prefixes")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("event prefix"))
        }
        try {
            EtaPluginDescriptor(ownedHooks = setOf("chat.before"), observedHooks = setOf("chat.before"))
            fail("a hook cannot be owned and observed by the same plugin")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("owned, observed"))
        }
    }

    @Test
    fun assemblyValidatorAcceptsComposablePlugins() {
        val descriptors = mapOf(
            "plugin.time" to EtaPluginDescriptor(
                providedServices = setOf("time.source"),
                ownedHooks = setOf("chat.before"),
                emittedEvents = setOf("time"),
                activation = EtaActivationPolicy.LAZY,
            ),
            "plugin.reminder" to EtaPluginDescriptor(
                requiredServices = setOf("llm"),
                optionalServices = setOf("time.source"),
                observedHooks = setOf("chat.before"),
                activation = EtaActivationPolicy.EVENT,
                activationEventPrefixes = setOf("time.tick"),
            ),
        )
        EtaPluginAssemblyValidator.validate(
            descriptors = descriptors,
            hostProvidedServices = setOf("llm"),
        )
    }

    @Test
    fun assemblyValidatorRejectsConflicts() {
        fun expectCode(code: String, block: () -> Unit) {
            try {
                block()
                fail("expected $code")
            } catch (expected: EtaDescriptorValidationException) {
                assertEquals(code, expected.code)
            }
        }
        expectCode("SERVICE_PROVIDER_DUPLICATE") {
            EtaPluginAssemblyValidator.validate(
                mapOf(
                    "a" to EtaPluginDescriptor(providedServices = setOf("shared")),
                    "b" to EtaPluginDescriptor(providedServices = setOf("shared")),
                ),
            )
        }
        expectCode("REQUIRED_SERVICE_MISSING") {
            EtaPluginAssemblyValidator.validate(
                mapOf("a" to EtaPluginDescriptor(requiredServices = setOf("llm"))),
            )
        }
        expectCode("HOOK_OWNER_DUPLICATE") {
            EtaPluginAssemblyValidator.validate(
                mapOf(
                    "a" to EtaPluginDescriptor(ownedHooks = setOf("chat.before")),
                    "b" to EtaPluginDescriptor(ownedHooks = setOf("chat.before")),
                ),
            )
        }
        expectCode("HOOK_OWNER_MISSING") {
            EtaPluginAssemblyValidator.validate(
                mapOf("a" to EtaPluginDescriptor(observedHooks = setOf("chat.before"))),
            )
        }
        expectCode("EVENT_PREFIX_UNKNOWN") {
            EtaPluginAssemblyValidator.validate(
                mapOf(
                    "a" to EtaPluginDescriptor(
                        activation = EtaActivationPolicy.EVENT,
                        activationEventPrefixes = setOf("never.emitted"),
                    ),
                ),
            )
        }
    }

    @Test
    fun manifestRoundTripsDescriptor() {
        val descriptor = EtaPluginDescriptor(
            requiredServices = setOf("llm"),
            providedServices = setOf("search.tool"),
            ownedHooks = setOf("tool.before"),
            emittedEvents = setOf("search"),
            configType = "SearchConfig",
            activation = EtaActivationPolicy.EVENT,
            activationEventPrefixes = setOf("search.request"),
        )
        val manifest = PluginManifest(
            id = "demo.search",
            name = "Demo Search",
            version = "1.0.0",
            runtime = PluginRuntime.JS,
            descriptor = descriptor,
        )
        val restored = PluginManifest.fromJson(manifest.toJson())
        assertEquals(descriptor, restored.descriptor)
        assertEquals(JSONObject(manifest.toJson().toString()).toString(), JSONObject(restored.toJson().toString()).toString())
    }
}