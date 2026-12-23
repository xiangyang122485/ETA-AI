package io.github.mangi.eta.agent.adb

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 一条 ADB 消息：24 字节头 + 可选负载。
 *
 * 头里的 data_crc32 名字有误导性：发送侧填的是负载的无符号字节累加和，
 * 接收侧不能拿它当校验用（见 [validate]）。
 */
internal class AdbMessage(
    val command: Int,
    val arg0: Int,
    val arg1: Int,
    val dataLength: Int,
    val dataChecksum: Int,
    val magic: Int,
    val data: ByteArray?,
) {

    constructor(command: Int, arg0: Int, arg1: Int, data: ByteArray?) : this(
        command,
        arg0,
        arg1,
        data?.size ?: 0,
        checksum(data),
        command xor -0x1,
        data,
    )

    /** A_OKAY / A_CLSE / A_STLS 这类控制消息没有负载，只有两个 id。 */
    constructor(command: Int, arg0: Int, arg1: Int) : this(command, arg0, arg1, null as ByteArray?)

    /** 字符串服务名必须以 NUL 结尾，这是协议要求而非编码习惯。 */
    constructor(command: Int, arg0: Int, arg1: Int, service: String) : this(
        command,
        arg0,
        arg1,
        "$service\u0000".toByteArray(),
    )

    /**
     * 只校验 magic 与长度，不校验 checksum。
     *
     * 真机实测（vivo 测试机 / adbd 37.0.1）：A_CNXN 的 checksum 字段回的是 0，AOSP 收包侧
     * 本来也只认 magic 和长度。把这个字段当校验和用会把合法消息判成协议违规，
     * 表现是"连上了但握手失败"。发送侧仍然填累加和，兼容可能校验它的老 adbd。
     */
    fun validate(): Boolean {
        if (magic != command xor -0x1) return false
        return dataLength == (data?.size ?: 0)
    }

    fun toByteArray(): ByteArray {
        val buffer = ByteBuffer.allocate(HEADER_LENGTH + dataLength).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(command).putInt(arg0).putInt(arg1)
        buffer.putInt(dataLength).putInt(dataChecksum).putInt(magic)
        data?.let { buffer.put(it) }
        return buffer.array()
    }

    fun describe(): String {
        val name = when (command) {
            AdbProtocol.A_SYNC -> "A_SYNC"
            AdbProtocol.A_CNXN -> "A_CNXN"
            AdbProtocol.A_AUTH -> "A_AUTH"
            AdbProtocol.A_OPEN -> "A_OPEN"
            AdbProtocol.A_OKAY -> "A_OKAY"
            AdbProtocol.A_CLSE -> "A_CLSE"
            AdbProtocol.A_WRTE -> "A_WRTE"
            AdbProtocol.A_STLS -> "A_STLS"
            else -> "0x${Integer.toHexString(command)}"
        }
        return "$name arg0=$arg0 arg1=$arg1 len=$dataLength"
    }

    companion object {
        const val HEADER_LENGTH = 24

        fun checksum(data: ByteArray?): Int {
            if (data == null) return 0
            var sum = 0
            for (b in data) sum += b.toInt() and 0xFF
            return sum
        }
    }
}
