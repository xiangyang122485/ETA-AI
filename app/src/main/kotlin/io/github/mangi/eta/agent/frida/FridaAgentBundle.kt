package io.github.mangi.eta.agent.frida

import java.nio.charset.StandardCharsets

/**
 * 把回连参数写进注入脚本。
 *
 * frida-compile 的产物是资源包格式，从首字节起就是清单头（📦），在它前面拼接任何字节都会让整份脚本
 * 加载失败（gadget 的 JS 运行时仍会起线程，但用户代码一行都不执行，表现为「装好了、没有回连」）。
 * 所以参数只能就地覆写脚本里的定长占位槽：`ETA_FRIDA_CFG:` 之后 256 字节，JSON 尾部补空格，
 * 覆写前后 bundle 长度不变，清单里记的条目尺寸也不会失配。
 */
internal object FridaAgentBundle {
    const val MARKER = "ETA_FRIDA_CFG:"
    const val SLOT_BYTES = 256
    private val MAGIC = byteArrayOf(0xf0.toByte(), 0x9f.toByte(), 0x93.toByte(), 0xa6.toByte())

    class BundleException(val code: String, message: String) : Exception(message)

    fun withConfig(bundle: ByteArray, configJson: String): ByteArray {
        if (!hasMagic(bundle)) {
            throw BundleException("AGENT_INVALID", "注入脚本不是 frida-compile 资源包（缺少清单头），请重新生成注入资产")
        }
        val marker = MARKER.toByteArray(StandardCharsets.US_ASCII)
        val slots = mutableListOf<Int>()
        var at = indexOf(bundle, marker, 0)
        while (at >= 0) {
            val start = at + marker.size
            if (start + SLOT_BYTES <= bundle.size && isPlaceholder(bundle, start)) slots += start
            at = indexOf(bundle, marker, at + 1)
        }
        if (slots.isEmpty()) {
            throw BundleException("AGENT_INVALID", "注入脚本缺少参数占位槽 $MARKER（槽宽 $SLOT_BYTES），请重新生成注入资产")
        }
        if (slots.size > 1) {
            throw BundleException("AGENT_INVALID", "注入脚本里的参数占位槽出现了 ${slots.size} 次，无法确定覆写位置")
        }
        val slotStart = slots.first()
        if (configJson.length > SLOT_BYTES) {
            throw BundleException("AGENT_INVALID", "通道参数长度超出脚本里的占位槽（${configJson.length} > $SLOT_BYTES 字节）")
        }
        val payload = (configJson + " ".repeat(SLOT_BYTES - configJson.length)).toByteArray(StandardCharsets.US_ASCII)
        if (payload.size != SLOT_BYTES) {
            throw BundleException("AGENT_INVALID", "通道参数不是纯 ASCII，写出长度与占位槽不一致")
        }
        val patched = bundle.copyOf()
        payload.copyInto(patched, slotStart)
        return patched
    }

    /** 占位槽内容固定为零，覆写后变成「JSON + 空格」；两种都算占位形态。 */    private fun isPlaceholder(bundle: ByteArray, start: Int): Boolean {
        for (i in start until start + SLOT_BYTES) {
            val byte = bundle[i]
            if (byte != ' '.code.toByte() && byte != '0'.code.toByte()) return false
        }
        return true
    }

    private fun hasMagic(bundle: ByteArray): Boolean {
        if (bundle.size < MAGIC.size) return false
        for (i in MAGIC.indices) if (bundle[i] != MAGIC[i]) return false
        return true
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int): Int {
        if (needle.isEmpty()) return if (from <= haystack.size) from else -1
        val last = haystack.size - needle.size
        var i = from
        while (i <= last) {
            if (haystack[i] == needle[0]) {
                var j = 1
                while (j < needle.size && haystack[i + j] == needle[j]) j++
                if (j == needle.size) return i
            }
            i++
        }
        return -1
    }
}
