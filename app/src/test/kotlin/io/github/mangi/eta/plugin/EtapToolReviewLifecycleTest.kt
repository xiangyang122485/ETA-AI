package io.github.mangi.eta.plugin

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapToolReviewLifecycleTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun archive(): File {
        val file = temporaryFolder.newFile("tool-review.etap")
        val manifest = JSONObject()
            .put("id", "test.tool-review")
            .put("name", "Tool reviewer")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray().put(PluginCapability.AGENT_HOOKS))
        val payload = JSONObject()
            .put("manifest", manifest)
            .put("toolReviews", JSONArray().put(JSONObject()
                .put("id", "review-tools")
                .put("script", "hooks/review.js")))
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(payload.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("hooks/"))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("hooks/review.js"))
            zip.write("JSON.stringify(args)".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return file
    }

    @Test
    fun `external tool reviewer can allow reject and is skipped after revocation`() {
        val invocations = AtomicInteger()
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_HOOKS),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, script, args, _ ->
                invocations.incrementAndGet()
                assertEquals("JSON.stringify(args)", script)
                assertEquals("dangerous_action", JSONObject(args).getString("name"))
                if (JSONObject(args).optString("argumentsJson").contains("\"approved\"")) {
                    "{\"allow\":true,\"argumentsJson\":\"{\\\"approved\\\":true,\\\"normalized\\\":true}\"}"
                } else {
                    "{\"allow\":false,\"reason\":\"review denied\"}"
                }
            },
        )
        val definition = EtapPackageLoader.load(archive())
        host.registerInstalledPackage(definition)
        host.startAll()
        host.grantCapabilities(definition.manifest.id, setOf(PluginCapability.AGENT_HOOKS))
        host.enable(definition.manifest.id, manual = true)

        val rejected = requireNotNull(host.reviewAgentToolCall("dangerous_action", "{}", "call-1").rejectionJson)
        assertEquals("PLUGIN_TOOL_REVIEW_REJECTED", JSONObject(rejected).getString("code"))
        val transformed = host.reviewAgentToolCall("dangerous_action", "{\"approved\":true}", "call-2")
        assertEquals("{\"approved\":true,\"normalized\":true}", transformed.argumentsJson)
        assertNull(transformed.rejectionJson)
        assertEquals(2, invocations.get())

        host.revokeCapabilities(definition.manifest.id, setOf(PluginCapability.AGENT_HOOKS))
        assertEquals("{}", host.reviewAgentToolCall("dangerous_action", "{}", "call-3").argumentsJson)
        assertEquals(2, invocations.get())
        host.stopAll()
    }
}
