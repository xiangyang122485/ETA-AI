package io.github.mangi.eta.agent.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.CRC32
import javax.net.ssl.SSLSocket

/**
 * 对着真机 adbd 量一次线上格式：头部校验字段、shell v2 的包类型与负载形状、stdout/stderr 分流、
 * 退出码、stdin 的 EOF、pty 服务名与窗口大小包，以及一条连接复用多条流。
 *
 * AOSP 的取值在离线环境里取不到权威定义，而写错的表现是"命令跑了但什么都没回来"或
 * "退出码被当成标准输出"，是最难查的一类故障；所以宁可留一个要显式打开的探针，
 * 也不凭印象把 [AdbStream] 的常量定下来。已经量到的结论都写在被验证的代码注释里。
 *
 * 打开方式（PC 上借用已有的 adb 授权，把手机上 adbd 的 TLS 连接端口映到本机回环；
 * 无线调试的连接端口会变，每次都要用 `adb mdns services` 现查）：
 *
 *   adb forward tcp:5038 tcp:<现查到的连接端口>
 *   ./gradlew :app:testDebugUnitTest --tests "*AdbWireProbeTest*" \
 *       -Peta.adb.probe.port=5038 -Peta.adb.probe.key=<PC 上已授权的 adbkey 路径>
 *
 * 每个实验的记录写在 app/build/eta-adb-*-trace.txt。
 */
class AdbWireProbeTest {

    private val unknownFrames = mutableListOf<AdbStream.Frame>()
    private val stdinHits = mutableMapOf<Int, Boolean>()
    private val multiplexedExits = mutableMapOf<Int, List<Int>>()
    private var receivedCnxn: Header? = null

    @Test
    fun `shell v2 framing matches what the live adbd sends`() {
        val port = probePort() ?: return
        val identity = probeIdentity()

        val markerFrames = experiment(port, identity, "markers") { client, report ->
            runShellMarkers(client, report)
        }.orEmpty()
        val multiFrames = experiment(port, identity, "multiplex") { client, report ->
            runMultiplexedCommands(client, report)
        }.orEmpty()
        unknownFrames += markerFrames + multiFrames

        for (id in setOf(0, AdbStream.SHELL_V2_STDIN)) {
            stdinHits[id] = experiment(port, identity, "stdin-$id") { client, report ->
                catEchoesInput(client, report, id)
            } == true
        }
        experiment(port, identity, "pty") { client, report ->
            probePtyAndWindowSize(client, report)
        }

        assertTrue("标准输出没有按 SHELL_V2_STDOUT 回来：\n${traceOf(markerFrames)}",
            markerFrames.any { it is AdbStream.Frame.Stdout && it.isText("ETA_OUT_MARKER\n") })
        assertTrue("标准错误没有按 SHELL_V2_STDERR 回来：\n${traceOf(markerFrames)}",
            markerFrames.any { it is AdbStream.Frame.Stderr && it.isText("ETA_ERR_MARKER\n") })
        assertEquals("退出码没按 SHELL_V2_EXIT 回来：\n${traceOf(markerFrames)}",
            listOf(7), markerFrames.filterIsInstance<AdbStream.Frame.Exit>().map { it.code })

        val accepted = stdinHits.filterValues { it }.keys
        assertEquals("只有 SHELL_V2_STDIN 这个 id 能让 cat 收到输入：\n$stdinHits",
            setOf(AdbStream.SHELL_V2_STDIN), accepted)

        assertEquals("一条连接上连跑三条命令，退出码必须各自对上：\n$multiplexedExits",
            mapOf(0 to listOf(0), 3 to listOf(3), 44 to listOf(44)), multiplexedExits)
        assertTrue("出现了表外的包类型，id 表与 adbd 不一致：\n${
            unknownFrames.filterIsInstance<AdbStream.Frame.Unknown>()
                .joinToString { "id=${it.id} hex=${it.bytes.joinToString("") { b -> "%02x".format(b) }}" }}",
            unknownFrames.none { it is AdbStream.Frame.Unknown })
    }

    /**
     * 单量一次"头里那个 data_crc32 字段到底装的什么函数"。
     *
     * 字段名叫 crc32，老实现塞的是字节累加和，新一点的 adbd 又换成 adler32；认错算法的话，
     * 合法消息会被当成协议违规丢掉，表现就是连不上又看不出原因。这里把候选都算一遍写进报告。
     */
    @Test
    fun `identify the checksum field adbd actually sends`() {
        val port = probePort() ?: return
        val identity = probeIdentity()
        val report = StringBuilder()

        val plain = Socket().apply {
            connect(InetSocketAddress(HOST, port), SOCKET_TIMEOUT_MS)
            tcpNoDelay = true
            soTimeout = SOCKET_TIMEOUT_MS
        }
        var input = DataInputStream(plain.inputStream)
        var output = DataOutputStream(plain.outputStream)
        try {
            val hello = AdbMessage(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.A_MAXDATA_LIMIT, AdbClient.BANNER)
            output.write(hello.toByteArray())
            output.flush()

            var header = readHeader(input)
            report.appendLine("first_reply=${header.describe()}")
            if (header.command == AdbProtocol.A_STLS) {
                output.write(AdbMessage(AdbProtocol.A_STLS, AdbProtocol.A_STLS_VERSION, 0).toByteArray())
                output.flush()
                val ssl = identity.sslContext.socketFactory.createSocket(plain, HOST, port, true) as SSLSocket
                ssl.soTimeout = SOCKET_TIMEOUT_MS
                ssl.startHandshake()
                report.appendLine("tls=outcome=ok protocol=${ssl.session.protocol} cipher=${ssl.session.cipherSuite}")
                input = DataInputStream(ssl.inputStream)
                header = readHeader(input)
                report.appendLine("after_tls_reply=${header.describe()}")
            }

            val payload = ByteArray(header.length).also { input.readFully(it) }
            report.appendLine("payload=${String(payload).trimEnd(0.toChar())}")
            val candidates = listOf(
                "byte_sum" to AdbMessage.checksum(payload),
                "adler32" to adler32(payload),
                "crc32" to crc32(payload),
            )
            candidates.forEach { (name, value) ->
                report.appendLine("$name=${Integer.toUnsignedString(value)} match=${value == header.checksum}")
            }
            report.appendLine("matched=${candidates.filter { it.second == header.checksum }.map { it.first }}")
            // 实测三个候选都对不上：adbd 在这个字段里填 0，所以收包侧只能认 magic 和长度。
            receivedCnxn = header
        } finally {
            writeReport("eta-adb-checksum-trace.txt", report.toString())
            runCatching { plain.close() }
        }

        assertEquals("握手第一帧应当是设备横幅 A_CNXN", AdbProtocol.A_CNXN, receivedCnxn?.command)
        assertEquals("对端声明的 maxdata 应当是协议上限：\n$receivedCnxn",
            AdbProtocol.A_MAXDATA_LIMIT, receivedCnxn?.arg1)
    }

    private fun runShellMarkers(client: AdbClient, report: StringBuilder): List<AdbStream.Frame> {
        val stream = client.shell("echo ETA_OUT_MARKER; echo ETA_ERR_MARKER >&2; exit 7")
        return try {
            collect(stream, 5_000, report, "markers")
        } finally {
            stream.close()
        }
    }

    /**
     * 一条连接连跑三条命令。[AdbSession] 就靠这一条长连接跑所有命令，
     * 所以流的 id 分配、A_OKAY 应答与 A_CLSE 收尾不能互相干扰。
     */
    private fun runMultiplexedCommands(client: AdbClient, report: StringBuilder): List<AdbStream.Frame> {
        val all = mutableListOf<AdbStream.Frame>()
        for (code in listOf(0, 3, 44)) {
            val stream = client.shell("echo run$code; exit $code")
            try {
                val collected = collect(stream, 3_000, report, "multiplex-$code")
                all += collected
                multiplexedExits[code] = collected.filterIsInstance<AdbStream.Frame.Exit>().map { it.code }
            } finally {
                stream.close()
            }
        }
        return all
    }

    /**
     * 用 [id] 当 stdin 的包类型发一行文本，再用零长度 4 号包收尾，看 `cat` 是否把这行回显出来。
     *
     * EOF 固定用 [AdbStream.closeStdin] 的形状，这样两件事被分开量：内容没回来是 [id] 不是 stdin；
     * 内容进了文件但回显不结束是 EOF 形状不对。上一版这里发的是"同号零长度包"，于是 0 号看起来
     * 通过了，实际它连 EOF 都没送到——write_file 卡满 20 秒就是这么漏过去的。
     */
    private fun catEchoesInput(client: AdbClient, report: StringBuilder, id: Int): Boolean {
        val stream = client.shell("cat")
        return try {
            val probe = "PING$id".toByteArray()
            stream.sendPacket(id, probe + '\n'.code.toByte())
            stream.sendPacket(AdbStream.SHELL_V2_WINDOW_SIZE, ByteArray(0))
            collect(stream, 2_000, report, "stdin-$id").any { it.isText("PING$id\n") }
        } finally {
            runCatching { stream.close() }
        }
    }

    /**
     * 量 pty 的服务名、窗口大小包的 id 与负载形状。
     *
     * id 或形状认错时 adbd 静默丢包，`stty size` 就一直报 0 0；终端功能要用的正是这个包，
     * 但它还不属于当前要交付的路径，所以只把实测结果写进报告，不作断言。
     */
    private fun probePtyAndWindowSize(client: AdbClient, report: StringBuilder) {
        for (name in PTY_SERVICE_NAMES) {
            for ((shape, payload) in WINDOW_SIZE_SHAPES) {
                for (id in WINDOW_SIZE_IDS) {
                    val tag = "pty=${name.removePrefix("shell,")} win=$shape id=$id"
                    val opened = runCatching { client.open(name + "sleep 0.3; stty size") }
                    if (opened.isFailure) {
                        report.appendLine("$tag outcome=open_failed message=${opened.exceptionOrNull()?.message}")
                        continue
                    }
                    val stream = opened.getOrThrow()
                    try {
                        stream.sendPacket(id, payload(COLUMNS, ROWS))
                        val size = collect(stream, 1_500, report, tag)
                            .filterIsInstance<AdbStream.Frame.Stdout>()
                            .joinToString("") { it.preview() }
                            .trim()
                        report.appendLine("$tag stty_size=[$size]")
                    } catch (e: Throwable) {
                        report.appendLine("$tag outcome=failed message=${e.message}")
                    } finally {
                        runCatching { stream.close() }
                    }
                }
            }
        }
    }

    private fun collect(stream: AdbStream, windowMillis: Long, report: StringBuilder, label: String): List<AdbStream.Frame> {
        val collected = mutableListOf<AdbStream.Frame>()
        val deadline = System.currentTimeMillis() + windowMillis
        while (System.currentTimeMillis() < deadline) {
            val frame = stream.poll((deadline - System.currentTimeMillis()).coerceAtLeast(1))
            if (frame == null) {
                if (stream.ended) break
                continue
            }
            collected += frame
            report.appendLine("$label ${describe(frame)}")
            if (frame is AdbStream.Frame.Exit) break
        }
        if (collected.isEmpty()) report.appendLine("$label <no packets in ${windowMillis}ms>")
        return collected
    }

    private fun probePort(): Int? {
        val port = System.getProperty("eta.adb.probe.port").orEmpty().toIntOrNull()
        assumeTrue("未传 -Peta.adb.probe.port，跳过实机探针", port != null)
        return port
    }

    private fun probeIdentity(): AdbIdentity {
        val keyPath = System.getProperty("eta.adb.probe.key").orEmpty()
        assertTrue("必须用 -Peta.adb.probe.key 指向 PC 上已授权的 adbkey", keyPath.isNotEmpty())
        return AdbIdentity(AdbIdentity.keyPairFromPkcs8(readPkcs8(File(keyPath))))
    }

    /**
     * 一条连接只做一件事：连接、跑 [body]、关掉；失败原因写进报告，不连累其它实验。
     *
     * 返回 null 表示这个实验没跑出结果。
     */
    private fun <T> experiment(
        port: Int,
        identity: AdbIdentity,
        label: String,
        body: (AdbClient, StringBuilder) -> T,
    ): T? {
        val report = StringBuilder()
        val client = AdbClient(HOST, port, identity)
        return try {
            client.connect()
            report.appendLine("$label banner=${client.remoteBanner.take(80)}")
            body(client, report)
        } catch (e: Throwable) {
            report.appendLine("$label outcome=failed exception=${e::class.java.name} message=${e.message}")
            null
        } finally {
            // 读线程死掉的原因不体现在帧里，只能从客户端取；不写进报告就只能靠猜。
            client.failureCause?.let {
                report.appendLine("$label reader_failed=${it::class.java.name} message=${it.message}")
            }
            client.close()
            writeReport("eta-adb-$label-trace.txt", report.toString())
        }
    }

    private fun traceOf(frames: List<AdbStream.Frame>) = frames.joinToString("; ") { describe(it) }

    private fun readPkcs8(file: File): ByteArray = file.readText()
        .lineSequence()
        .filterNot { it.isBlank() || it.startsWith("-----") }
        .joinToString("")
        .let(Base64.getDecoder()::decode)

    private fun readHeader(input: DataInputStream): Header {
        val bytes = ByteArray(AdbMessage.HEADER_LENGTH)
        input.readFully(bytes)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return Header(buffer.int, buffer.int, buffer.int, buffer.int, buffer.int, buffer.int)
    }

    private fun adler32(data: ByteArray): Int {
        var low = 1L
        var high = 0L
        for (byte in data) {
            low = (low + (byte.toInt() and 0xFF)) % ADLER_MODULUS
            high = (high + low) % ADLER_MODULUS
        }
        return ((high shl 16) or low).toInt()
    }

    private fun crc32(data: ByteArray): Int {
        val crc = CRC32()
        crc.update(data)
        return crc.value.toInt()
    }

    private fun describe(frame: AdbStream.Frame): String = when (frame) {
        is AdbStream.Frame.Stdout -> "id=${AdbStream.SHELL_V2_STDOUT} stdout=${frame.preview()}"
        is AdbStream.Frame.Stderr -> "id=${AdbStream.SHELL_V2_STDERR} stderr=${frame.preview()}"
        is AdbStream.Frame.Exit -> "id=${AdbStream.SHELL_V2_EXIT} exit=${frame.code}"
        is AdbStream.Frame.Unknown -> "id=${frame.id} unknown=${frame.preview()}"
    }

    private fun AdbStream.Frame.isText(expected: String): Boolean = when (this) {
        is AdbStream.Frame.Stdout -> bytes.contentEquals(expected.toByteArray())
        is AdbStream.Frame.Stderr -> bytes.contentEquals(expected.toByteArray())
        is AdbStream.Frame.Unknown -> bytes.contentEquals(expected.toByteArray())
        else -> false
    }

    private fun AdbStream.Frame.preview(): String = when (this) {
        is AdbStream.Frame.Stdout -> bytes.text()
        is AdbStream.Frame.Stderr -> bytes.text()
        is AdbStream.Frame.Unknown -> bytes.joinToString("") { "%02x".format(it) }
        else -> ""
    }

    private fun ByteArray.text(): String = String(this).replace("\n", "\\n").replace("\r", "\\r")

    private class Header(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val length: Int,
        val checksum: Int,
        val magic: Int,
    ) {
        fun describe(): String = AdbMessage(command, arg0, arg1, length, checksum, magic, null).describe() +
            " checksum=${Integer.toUnsignedString(checksum)} magic=${Integer.toHexString(magic)}"
    }

    private companion object {
        const val HOST = "127.0.0.1"
        const val SOCKET_TIMEOUT_MS = 10_000
        const val ADLER_MODULUS = 65521L
        const val COLUMNS = 137
        const val ROWS = 61

        /** 两种 pty 服务名拼法实测都能开会话，取哪一种要看的不是能不能连，而是尺寸包能不能生效。 */
        val PTY_SERVICE_NAMES = listOf("shell,pty,v2:", "shell,v2,pty:")

        /** 退出码包是 3 号，所以窗口大小只可能是 4 或 5；两种都试。 */
        val WINDOW_SIZE_IDS = listOf(4, 5)

        /** 负载形状没有权威定义：按 uint32 传还是按内核 winsize（4 个 uint16）传，都得量。 */
        val WINDOW_SIZE_SHAPES = listOf(
            "u32_cols_rows" to ::windowSizeU32,
            "u16_row_col" to ::windowSizeKernel,
            "u16_col_row" to ::windowSizeColumnFirst,
        )

        fun windowSizeU32(columns: Int, rows: Int): ByteArray =
            ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(columns).putInt(rows).putInt(0).putInt(0).array()

        fun windowSizeKernel(columns: Int, rows: Int): ByteArray =
            ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(rows.toShort()).putShort(columns.toShort()).putShort(0).putShort(0).array()

        fun windowSizeColumnFirst(columns: Int, rows: Int): ByteArray =
            ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(columns.toShort()).putShort(rows.toShort()).putShort(0).putShort(0).array()

        fun writeReport(name: String, content: String) {
            val file = File("build/$name")
            file.parentFile?.mkdirs()
            file.writeText(content)
        }
    }
}
