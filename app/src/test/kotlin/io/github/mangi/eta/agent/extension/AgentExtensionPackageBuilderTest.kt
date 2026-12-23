package io.github.mangi.eta.agent.extension

import io.github.mangi.eta.plugin.EtapPackageLoader
import java.io.File
import java.util.zip.ZipFile
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentExtensionPackageBuilderTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `mcp endpoint validator allows public https only`() {
        assertEquals("https://mcp.example.com/rpc", AgentExtensionPackageBuilder.validateMcpEndpoint("https://mcp.example.com/rpc"))
        listOf(
            "http://mcp.example.com/rpc",
            "https://localhost/rpc",
            "https://127.0.0.1/rpc",
            "https://10.1.2.3/rpc",
            "https://192.168.1.4/rpc",
            "https://[::1]/rpc",
            "https://mcp.example.com/rpc?token=secret",
        ).forEach { url ->
            assertThrows(IllegalArgumentException::class.java) {
                AgentExtensionPackageBuilder.validateMcpEndpoint(url)
            }
        }
    }

    @Test
    fun `builds a single skill archive with stable identity and metadata`() {
        val archive = AgentExtensionPackageBuilder.buildSkillArchive(
            id = "plain-skill",
            description = "A concise helper",
            instructions = "Use existing Eta tools only.",
        )
        val file = File(temporaryFolder.root, "generated-skill.zip").apply { writeBytes(archive) }
        ZipFile(file).use { zip ->
            assertEquals(1, zip.entries().asSequence().count())
            val text = zip.getInputStream(zip.getEntry("plain-skill/SKILL.md"))
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            assertEquals(
                "---\nname: plain-skill\ndescription: A concise helper\n---\n\nUse existing Eta tools only.\n",
                text,
            )
        }
    }

    @Test
    fun `skill builder rejects invalid id and oversized body`() {
        assertThrows(IllegalArgumentException::class.java) {
            AgentExtensionPackageBuilder.buildSkillArchive("../escape", "desc", "body")
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentExtensionPackageBuilder.buildSkillArchive("plain-skill", "desc", "x".repeat(512 * 1024 + 1))
        }
    }

    @Test
    fun `builds archive accepted by ETAP loader with tool descriptors`() {
        val manifest = manifest()
            .put("capabilities", JSONArray(listOf("agent_tools")))
        val files = JSONObject()
            .put("tools.json", JSONArray().put(
                JSONObject()
                    .put("name", "hello")
                    .put("script", "tools/hello.js")
                    .put("schema", JSONObject()
                        .put("type", "function")
                        .put("function", JSONObject()
                            .put("name", "hello")
                            .put("description", "Return a fixed greeting.")
                            .put("parameters", JSONObject()
                                .put("type", "object")
                                .put("properties", JSONObject())
                                .put("additionalProperties", false))))
                    .put("risk", "READ_ONLY")
                    .put("requiredCapabilities", JSONArray()),
            ))
            .put("tools/hello.js", "return { ok: true }; ")
        val archive = AgentExtensionPackageBuilder.build(manifest, files)
        val file = File(temporaryFolder.root, "generated.etap").apply { writeBytes(archive) }

        val loaded = EtapPackageLoader.load(file)

        assertEquals("wish-plugin", loaded.manifest.id)
        assertEquals(1, loaded.tools.size)
        ZipFile(file).use { zip ->
            assertEquals(2, zip.entries().asSequence().count())
        }
    }

    @Test
    fun `builds loader accepted theme and startup animation image assets`() {
        val png = java.io.ByteArrayOutputStream().use { output ->
            val bitmap = android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output)
            } finally {
                bitmap.recycle()
            }
            output.toByteArray()
        }
        val theme = JSONObject()
            .put("id", "illustrated")
            .put("label", "Illustrated")
            .put("light", JSONObject().put("primary", "#112233"))
            .put("dark", JSONObject().put("primary", "#AABBCC"))
            .put("backgroundImage", "assets/theme/background.png")
        val animation = JSONObject()
            .put("id", "sequence")
            .put("label", "Sequence")
            .put("text", "Eta")
            .put("backgroundColor", "#101820")
            .put("foregroundColor", "#FEE715")
            .put("durationMs", 1200)
            .put("fadeInMs", 300)
            .put("scaleFrom", 0.8)
            .put("frames", JSONArray().put("assets/startup/frame.png"))
        val archive = AgentExtensionPackageBuilder.build(
            manifest().put("capabilities", JSONArray(listOf("ui"))),
            files = JSONObject(),
            contributions = JSONObject()
                .put("themes", JSONArray().put(theme))
                .put("startupAnimations", JSONArray().put(animation)),
            assetsBase64 = JSONObject()
                .put("assets/theme/background.png", java.util.Base64.getEncoder().encodeToString(png))
                .put("assets/startup/frame.png", java.util.Base64.getEncoder().encodeToString(png)),
        )
        val file = File(temporaryFolder.root, "generated-theme.etap").apply { writeBytes(archive) }

        val loaded = EtapPackageLoader.load(file)
        assertEquals(1, loaded.themes.size)
        assertEquals(1, loaded.startupAnimations.single().frames.size)
        assertEquals(png.toList(), loaded.themes.single().backgroundImage!!.toList())
    }

    @Test
    fun `rejects traversal and unsupported package files`() {
        assertThrows(IllegalArgumentException::class.java) {
            AgentExtensionPackageBuilder.build(manifest(), JSONObject().put("../escape.js", "x"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentExtensionPackageBuilder.build(manifest(), JSONObject().put("manifest.json", "{}"))
        }
    }

    @Test
    fun `rejects duplicate tool payload and oversized contributions`() {
        val tools = JSONArray()
        assertThrows(IllegalArgumentException::class.java) {
            AgentExtensionPackageBuilder.build(
                manifest(),
                JSONObject().put("tools.json", tools),
                JSONObject().put("tools", tools),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentExtensionPackageBuilder.build(
                manifest(),
                JSONObject(),
                JSONObject().put("features", JSONArray().put(JSONObject().put("text", "x".repeat(1024 * 1024)))),
            )
        }
    }

    @Test
    fun `rejects oversized script before archive creation`() {
        assertThrows(IllegalArgumentException::class.java) {
            AgentExtensionPackageBuilder.build(
                manifest(),
                JSONObject().put("tools/large.js", "x".repeat(128 * 1024 + 1)),
            )
        }
    }

    private fun manifest() = JSONObject()
        .put("id", "wish-plugin")
        .put("name", "Wish Plugin")
        .put("version", "1.0.0")
        .put("runtime", "JS")
        .put("defaultEnabled", false)
        .put("essential", false)
        .put("capabilities", JSONArray(listOf("UI")))
        .put("requires", JSONArray())
        .put("maxCrashes", 1)
}
