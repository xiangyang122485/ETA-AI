package io.github.mangi.eta.agent.frida

import java.nio.charset.StandardCharsets
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 回连参数必须就地覆写脚本里的定长占位槽：脚本是 frida-compile 资源包，首字节起就是清单头，
 * 前面拼接任何字节都会让整份脚本加载失败（gadget 的 JS 线程照起，用户代码一行不执行）。
 */
class FridaAgentBundleTest {

    private val magic = byteArrayOf(0xf0.toByte(), 0x9f.toByte(), 0x93.toByte(), 0xa6.toByte())

    private fun bundle(prefixPayload: String = "0".repeat(FridaAgentBundle.SLOT_BYTES)): ByteArray =
        magic + "\n17 /entry.js\n".toByteArray(StandardCharsets.US_ASCII) +
            ("const CONFIG_RAW = '${FridaAgentBundle.MARKER}$prefixPayload';").toByteArray(StandardCharsets.US_ASCII) +
            "\nconsole.log('started');".toByteArray(StandardCharsets.US_ASCII)

    private fun slotOf(patched: ByteArray): String {
        val text = patched.toString(StandardCharsets.US_ASCII)
        val at = text.indexOf(FridaAgentBundle.MARKER) + FridaAgentBundle.MARKER.length
        return text.substring(at, at + FridaAgentBundle.SLOT_BYTES)
    }

    @Test
    fun configOverwritesTheSlotInPlaceAndKeepsTheManifestHeader() {
        val original = bundle()
        val patched = FridaAgentBundle.withConfig(
            original,
            """{"host":"127.0.0.1","port":37483,"token":"0d59716f9dd25fcc5a4d05a5b739b657","readOnly":false}""",
        )

        assertEquals("覆写必须等长，资源包清单里的条目尺寸才不会失配", original.size, patched.size)
        assertArrayEquals("清单头必须留在首字节", magic, patched.copyOfRange(0, 4))
        val slot = slotOf(patched)
        assertEquals(FridaAgentBundle.SLOT_BYTES, slot.length)
        assertTrue("槽内尾部补空格", slot.endsWith(" "))
        val parsed = JSONObject(slot.trim())
        assertEquals(37483, parsed.getInt("port"))
        assertEquals("0d59716f9dd25fcc5a4d05a5b739b657", parsed.getString("token"))
        assertTrue("槽外的脚本内容不许被动", patched.toString(StandardCharsets.US_ASCII).endsWith("console.log('started');"))
    }

    @Test
    fun bundleWithoutManifestHeaderIsRejected() {
        val broken = bundle().copyOfRange(4, bundle().size)
        expectInvalid("缺少清单头") { FridaAgentBundle.withConfig(broken, """{"port":1}""") }
    }

    @Test
    fun bundleWithoutSlotIsRejectedInsteadOfShippingAnUnconfiguredScript() {
        val plain = "console.log('no slot');".toByteArray(StandardCharsets.US_ASCII)
        val withMagic = magic + plain
        expectInvalid("缺少参数占位槽") { FridaAgentBundle.withConfig(withMagic, """{"port":1}""") }
    }

    @Test
    fun duplicateSlotsAreRejected() {
        val slot = "0".repeat(FridaAgentBundle.SLOT_BYTES)
        val twice = magic +
            "const a = '${FridaAgentBundle.MARKER}$slot';const b = '${FridaAgentBundle.MARKER}$slot';"
                .toByteArray(StandardCharsets.US_ASCII)
        expectInvalid("出现了 2 次") { FridaAgentBundle.withConfig(twice, """{"port":1}""") }
    }

    @Test
    fun configLongerThanTheSlotIsRejected() {
        val huge = "x".repeat(FridaAgentBundle.SLOT_BYTES + 1)
        expectInvalid("超出脚本里的占位槽") { FridaAgentBundle.withConfig(bundle(), huge) }
    }

    private fun expectInvalid(fragment: String, block: () -> Unit) {
        try {
            block()
            fail("预期抛出 BundleException：$fragment")
        } catch (expected: FridaAgentBundle.BundleException) {
            assertTrue("错误信息要指名原因，实际：${expected.message}", expected.message!!.contains(fragment))
        }
    }
}
