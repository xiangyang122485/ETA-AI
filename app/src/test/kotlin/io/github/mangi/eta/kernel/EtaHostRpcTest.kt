package io.github.mangi.eta.kernel

import java.io.File
import java.nio.file.Files
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EtaHostRpcTest {
    private class FakeHostInfo : EtaHostInfoService {
        override fun info() = EtaHostInfo("io.github.mangi.eta", "4.0.0-test", 40000L)
    }

    private class FakeSkillCatalog : EtaSkillCatalog {
        override fun list() = listOf(EtaSkillSummary("demo", "示例技能", "用于测试"))
        override fun read(id: String): EtaSkillContent? =
            if (id == "demo") EtaSkillContent("demo", "示例技能", "# Demo\nbody", listOf("references/a.md")) else null
    }

    private class FakeSettingsCatalog : EtaPluginSettingsCatalog {
        override fun read(ownerId: String): Map<String, String>? = when (ownerId) {
            "plugin.one" -> mapOf("endpoint" to "https://example.com", "retries" to "3")
            "plugin.broken" -> null
            else -> emptyMap()
        }
    }

    private fun services(root: File): EtaServiceContainer = EtaServiceContainer("host-rpc-test").apply {
        provide(EtaHostServiceKeys.HOST_INFO, FakeHostInfo())
        provide(EtaHostServiceKeys.SKILLS, FakeSkillCatalog())
        provide(EtaHostServiceKeys.STORAGE, EtaScopedStorageService(root))
        provide(EtaHostServiceKeys.SETTINGS, FakeSettingsCatalog())
        provide(EtaHostServiceKeys.EVENTS, EtaEventBus(historyLimit = 4))
        provide(EtaHostServiceKeys.SIDECARS, object : EtaSidecarCatalog {
            override fun list() = listOf(EtaSidecarDescriptor("node.sidecar", "Node 侧车", EtaSidecarKind.NODE))
            override fun health(ownerId: String): EtaSidecarHealth {
                if (ownerId == "plugin.broken") throw EtaSidecarException("CAPABILITY_DENIED", "sidecar capability not granted")
                return EtaSidecarHealth(
                    available = true,
                    version = "v22.0.0",
                    protocol = 1,
                    capabilities = setOf("node.info", "sidecar.echo", "js.eval"),
                )
            }
            override fun call(ownerId: String, method: String, paramsJson: String): String {
                if (ownerId == "plugin.broken") throw EtaSidecarException("CAPABILITY_DENIED", "sidecar capability not granted")
                if (method != "sidecar.echo") throw EtaSidecarException("SIDECAR_METHOD_UNKNOWN", "unknown method")
                return paramsJson
            }
        })
    }

    private fun JSONObject.errorCode(): String = getJSONObject("error").getString("code")

    @Test
    fun hostInfoAndSkillsMethodsReturnEnvelopes() {
        val root = Files.createTempDirectory("eta-host-rpc-test").toFile()
        try {
            val container = services(root)
            val info = JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "host.info", "{}"))
            assertTrue(info.getBoolean("ok"))
            assertEquals("4.0.0-test", info.getJSONObject("result").getString("versionName"))

            val list = JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "skills.list", "{}"))
            assertTrue(list.getBoolean("ok"))
            assertEquals(1, list.getJSONArray("result").length())

            val skill = JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "skills.read", """{"id":"demo"}"""))
            assertTrue(skill.getBoolean("ok"))
            assertEquals("# Demo\nbody", skill.getJSONObject("result").getString("body"))

            val missing = JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "skills.read", """{"id":"nope"}"""))
            assertFalse(missing.getBoolean("ok"))
            assertEquals("SKILL_NOT_FOUND", missing.errorCode())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun storageMethodsAreScopedToCallerOwner() {
        val root = Files.createTempDirectory("eta-host-rpc-test").toFile()
        try {
            val container = services(root)
            val encoded = Base64.getEncoder().encodeToString("hello".toByteArray())
            val write = JSONObject(
                EtaHostRpc.dispatch(container, "plugin.one", "storage.write", """{"path":"a/b.txt","dataBase64":"$encoded"}"""),
            )
            assertTrue(write.getBoolean("ok"))

            val readOne = JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "storage.read", """{"path":"a/b.txt"}"""))
            assertTrue(readOne.getBoolean("ok"))
            assertEquals("hello", String(Base64.getDecoder().decode(readOne.getJSONObject("result").getString("dataBase64"))))

            val readOther = JSONObject(EtaHostRpc.dispatch(container, "plugin.two", "storage.read", """{"path":"a/b.txt"}"""))
            assertFalse(readOther.getBoolean("ok"))
            assertEquals("STORAGE_NOT_FOUND", readOther.errorCode())

            val list = JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "storage.list", """{"prefix":"a/"}"""))
            assertTrue(list.getBoolean("ok"))
            assertEquals("a/b.txt", list.getJSONObject("result").getJSONArray("paths").getString(0))

            val escape = JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "storage.read", """{"path":"../secret"}"""))
            assertFalse(escape.getBoolean("ok"))

            val delete = JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "storage.delete", """{"path":"a/b.txt"}"""))
            assertTrue(delete.getBoolean("ok"))
            assertTrue(delete.getJSONObject("result").getBoolean("deleted"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun settingsGetReturnsOwnSnapshotAndEventsRecentReturnsSummaries() {
        val root = Files.createTempDirectory("eta-host-rpc-test").toFile()
        try {
            val container = services(root)
            val settings = JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "settings.get", "{}"))
            assertTrue(settings.getBoolean("ok"))
            assertEquals("https://example.com", settings.getJSONObject("result").getString("endpoint"))
            assertEquals("3", settings.getJSONObject("result").getString("retries"))
            assertTrue(
                JSONObject(EtaHostRpc.dispatch(container, "plugin.other", "settings.get", "{}"))
                    .getJSONObject("result").length() == 0,
            )
            assertEquals(
                "SETTINGS_UNAVAILABLE",
                JSONObject(EtaHostRpc.dispatch(container, "plugin.broken", "settings.get", "{}")).errorCode(),
            )

            val bus = container.get(EtaHostServiceKeys.EVENTS)
            repeat(5) { index -> bus.publish("event-$index") }
            val recent = JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "events.recent", """{"limit":3}"""))
            assertTrue(recent.getBoolean("ok"))
            val events = recent.getJSONArray("result")
            assertEquals(3, events.length())
            assertEquals("String", events.getJSONObject(0).getString("type"))
            assertTrue(events.getJSONObject(0).getLong("sequence") > 0)
            assertTrue(events.getJSONObject(0).has("delivered"))

            val sidecars = JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "sidecar.list", "{}"))
            assertTrue(sidecars.getBoolean("ok"))
            assertEquals("node.sidecar", sidecars.getJSONArray("result").getJSONObject(0).getString("id"))
            assertEquals("NODE", sidecars.getJSONArray("result").getJSONObject(0).getString("kind"))

            val health = JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "sidecar.health", "{}"))
            assertTrue(health.getBoolean("ok"))
            assertTrue(health.getJSONObject("result").getBoolean("available"))
            assertEquals("v22.0.0", health.getJSONObject("result").getString("version"))
            assertEquals(3, health.getJSONObject("result").getJSONArray("capabilities").length())

            val echo = JSONObject(
                EtaHostRpc.dispatch(
                    container,
                    "plugin.one",
                    "sidecar.call",
                    """{"method":"sidecar.echo","params":{"value":7}}""",
                ),
            )
            assertTrue(echo.getBoolean("ok"))
            assertEquals(7, echo.getJSONObject("result").getInt("value"))

            assertEquals(
                "CAPABILITY_DENIED",
                JSONObject(EtaHostRpc.dispatch(container, "plugin.broken", "sidecar.health", "{}")).errorCode(),
            )
            assertEquals(
                "HOST_PAYLOAD_INVALID",
                JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "sidecar.call", """{"method":"sidecar.echo","params":[1]}""")).errorCode(),
            )
            assertEquals(
                "HOST_PAYLOAD_INVALID",
                JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "sidecar.call", """{"method":"../bad"}""")).errorCode(),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun invalidCallsReturnStructuredErrors() {
        val root = Files.createTempDirectory("eta-host-rpc-test").toFile()
        try {
            val container = services(root)
            assertEquals(
                "HOST_METHOD_INVALID",
                JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "../bad", "{}")).errorCode(),
            )
            assertEquals(
                "HOST_PAYLOAD_INVALID",
                JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "host.info", "not-json")).errorCode(),
            )
            assertEquals(
                "HOST_METHOD_UNKNOWN",
                JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "no.such.method", "{}")).errorCode(),
            )
            val huge = "{\"x\":\"" + "a".repeat(EtaHostRpc.MAX_PAYLOAD_BYTES) + "\"}"
            assertEquals(
                "HOST_PAYLOAD_TOO_LARGE",
                JSONObject(EtaHostRpc.dispatch(container, "plugin.one", "host.info", huge)).errorCode(),
            )
        } finally {
            root.deleteRecursively()
        }
    }
}