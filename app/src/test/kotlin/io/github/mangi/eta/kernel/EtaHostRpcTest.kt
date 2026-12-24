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

    private fun services(root: File): EtaServiceContainer = EtaServiceContainer("host-rpc-test").apply {
        provide(EtaHostServiceKeys.HOST_INFO, FakeHostInfo())
        provide(EtaHostServiceKeys.SKILLS, FakeSkillCatalog())
        provide(EtaHostServiceKeys.STORAGE, EtaScopedStorageService(root))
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