package io.github.mangi.eta.plugin

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EtapPluginSettingsSchemaTest {
    private fun schema(vararg fields: JSONObject): EtapPluginSettingsSchema =
        EtapPluginSettingsSchema.parse(
            JSONObject()
                .put("version", 1)
                .put("fields", JSONArray().also { array -> fields.forEach(array::put) }),
        )!!

    private fun field(
        key: String,
        type: String,
        default: String,
        required: Boolean = false,
    ): JSONObject = JSONObject()
        .put("key", key)
        .put("label", "Default $key")
        .put("description", "Default description")
        .put("type", type)
        .put("default", default)
        .put("required", required)

    @Test
    fun `localized label and description resolve exact tag then language then default`() {
        val field = field("endpoint", "url", "https://example.com").apply {
            put(
                "localizedLabels",
                JSONObject().put("zh-CN", "服务地址").put("en", "Endpoint"),
            )
            put(
                "localizedDescriptions",
                JSONObject().put("zh-CN", "用于调用服务").put("en", "Service endpoint"),
            )
        }
        val parsed = schema(field).field("endpoint")!!
        assertEquals("服务地址", parsed.localizedLabel("zh-CN"))
        assertEquals("服务地址", parsed.localizedLabel("zh-cn"))
        assertEquals("服务地址", parsed.localizedLabel("zh-Hans-CN"))
        assertEquals("Endpoint", parsed.localizedLabel("en-US"))
        assertEquals("Default endpoint", parsed.localizedLabel("fr-FR"))
        assertEquals("服务地址", parsed.localizedLabel("zh_TW"))
        assertEquals("Default description", parsed.localizedDescription(null))
        assertEquals("Service endpoint", parsed.localizedDescription("en-GB"))
    }

    @Test
    fun `invalid locale maps are rejected`() {
        val badKey = field("endpoint", "text", "x").apply {
            put("localizedLabels", JSONObject().put("not a locale", "bad"))
        }
        assertTrue(runCatching { schema(badKey) }.isFailure)

        val badValue = field("endpoint", "text", "x").apply {
            put("localizedDescriptions", JSONObject().put("en", ""))
        }
        assertTrue(runCatching { schema(badValue) }.isFailure)

        val tooMany = field("endpoint", "text", "x").apply {
            put(
                "localizedLabels",
                JSONObject().apply {
                    listOf("en", "zh", "fr", "de", "ja", "ko", "es", "it", "pt").forEach { put(it, it) }
                },
            )
        }
        assertTrue(runCatching { schema(tooMany) }.isFailure)
    }

    @Test
    fun `number and url field types validate defaults and user values`() {
        val parsed = schema(
            field("retries", "number", "3", required = true),
            field("optional_ratio", "number", ""),
            field("base_url", "url", "https://example.com/api", required = true),
            field("optional_url", "url", ""),
        )
        assertEquals("5", parsed.validate(JSONObject().put("retries", "5").put("base_url", "https://eta.example/v1"))["retries"])
        assertEquals("", parsed.validate(JSONObject().put("retries", "5").put("base_url", "https://eta.example"))["optional_ratio"])
        assertTrue(parsed.validate(JSONObject().put("retries", "2.5").put("base_url", "http://127.0.0.1:8080")).has("optional_url"))

        assertTrue(runCatching { parsed.validate(JSONObject().put("retries", "abc").put("base_url", "https://eta.example")) }.isFailure)
        assertTrue(runCatching { parsed.validate(JSONObject().put("retries", "5").put("base_url", "javascript:alert(1)")) }.isFailure)
        assertTrue(runCatching { parsed.validate(JSONObject().put("retries", "5").put("base_url", "ftp://eta.example")) }.isFailure)
        assertTrue(runCatching { parsed.validate(JSONObject().put("retries", "5").put("base_url", "https://user:pass@eta.example")) }.isFailure)

        val badDefault = field("retries", "number", "many", required = true)
        assertTrue(runCatching { schema(badDefault) }.isFailure)
        val badUrlDefault = field("endpoint", "url", "ftp://example.com")
        assertTrue(runCatching { schema(badUrlDefault) }.isFailure)
    }

    @Test
    fun `existing toggle and select types keep their contracts`() {
        val toggle = field("enabled", "toggle", "true")
        val select = field("mode", "select", "fast").apply {
            put("options", JSONArray().put("fast").put("safe"))
        }
        val parsed = schema(toggle, select)
        assertTrue(parsed.field("enabled")!!.toggle)
        assertTrue(parsed.validate(JSONObject().put("enabled", "false").put("mode", "safe")).getString("mode") == "safe")
        assertTrue(runCatching { parsed.validate(JSONObject().put("enabled", "yes").put("mode", "fast")) }.isFailure)
        assertTrue(runCatching { parsed.validate(JSONObject().put("enabled", "true").put("mode", "turbo")) }.isFailure)
        assertFalse(parsed.field("enabled")!!.secret)
    }
}
