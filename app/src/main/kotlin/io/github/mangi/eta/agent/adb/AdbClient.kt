package io.github.mangi.eta.agent.adb

import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * 单个到 adbd 的连接：握手、认证、TLS 升级，并把多条逻辑流复用到一条 socket 上。
 *
 * id 方向最容易搞反：收到的消息里 arg1 是本端 id、arg0 是对端 id；发出时相反。
 */
internal class AdbClient(
    private val host: String,
    private val port: Int,
    private val identity: AdbIdentity,
) : Closeable {

    private var socket: Socket? = null
    private var tlsSocket: SSLSocket? = null
    private var input: DataInputStream? = null
    private var output: DataOutputStream? = null

    /** 发送侧分片上限：协商前用保守值，A_CNXN 之后换成对端声明值。 */
    @Volatile
    private var writeLimit = AdbProtocol.A_MAXDATA_DEFAULT

    /**
     * 接收侧单帧长度上限：首帧 A_CNXN 之前也得能吃下满上限的设备横幅，
     * 所以初值取协议最大值，协商后再按对端声明收紧。
     */
    @Volatile
    private var readLimit = AdbProtocol.A_MAXDATA_LIMIT

    @Volatile
    private var closed = false

    @Volatile
    var remoteBanner: String = ""
        private set

    /** 读线程终止的原因；连接断开后要给上层一个准确说法，而不是只剩"连接已关闭"。 */
    @Volatile
    var failureCause: Throwable? = null
        private set

    /** 读循环终止（含主动 close）时通知上层，用于把"已连接"改成真实状态。 */
    @Volatile
    internal var onTerminated: (() -> Unit)? = null

    private val localIds = AtomicInteger(1)
    private val streams = ConcurrentHashMap<Int, AdbStream>()
    private val writeLock = Any()
    private var reader: Thread? = null

    val isOpen: Boolean get() = !closed

    fun connect() {
        val plain = Socket()
        plain.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        plain.tcpNoDelay = true
        plain.soTimeout = READ_TIMEOUT_MS
        socket = plain
        input = DataInputStream(plain.getInputStream())
        output = DataOutputStream(plain.getOutputStream())

        write(AdbMessage(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.A_MAXDATA_LIMIT, BANNER))
        var message = read()

        if (message.command == AdbProtocol.A_STLS) {
            upgradeToTls(plain)
            message = read()
        }

        var offeredKey = false
        while (message.command == AdbProtocol.A_AUTH) {
            val token = message.data
            if (message.arg0 != AdbProtocol.ADB_AUTH_TOKEN ||
                token == null || token.size != AdbProtocol.AUTH_TOKEN_LENGTH
            ) {
                throw AdbException("认证阶段收到意外消息：${message.describe()}", AdbException.CODE_PROTOCOL)
            }
            write(AdbMessage(AdbProtocol.A_AUTH, AdbProtocol.ADB_AUTH_SIGNATURE, 0, identity.sign(token)))
            message = read()
            if (message.command != AdbProtocol.A_AUTH || offeredKey) break
            // 签名被拒说明公钥还没被授权，递一次公钥换取手机上的确认弹窗。
            offeredKey = true
            write(AdbMessage(AdbProtocol.A_AUTH, AdbProtocol.ADB_AUTH_RSAPUBLICKEY, 0, identity.adbPublicKey))
            // 这一条读等的是**人**在手机上点确认，adbd 在人家作答前一个字节都不发。
            // 拿平时的 30 秒去卡它，慢一点点的允许会被判成读取超时，界面那句提示就成了"无线调试没开"，
            // 而 100-105 行专门为这种情况写的"未确认本次授权"永远进不去。等待窗口单独放大，
            // 且只放大这一条读：握手前那几条是机器对机器，超时就是真超时。
            val socket = currentSocket()
            val plainTimeout = socket.soTimeout
            socket.soTimeout = AUTH_PROMPT_TIMEOUT_MS
            message = try {
                read()
            } catch (e: AdbException) {
                if (e.code == AdbException.CODE_UNREACHABLE) {
                    throw AdbException(
                        "设备上未在 ${AUTH_PROMPT_TIMEOUT_MS / 1000} 秒内确认本次 adb 授权",
                        AdbException.CODE_AUTH_DENIED,
                        e,
                    )
                }
                throw e
            } finally {
                runCatching { socket.soTimeout = plainTimeout }
            }
        }

        if (message.command != AdbProtocol.A_CNXN) {
            throw AdbException(
                if (offeredKey) "设备上未确认本次 adb 授权" else "握手未完成：${message.describe()}",
                if (offeredKey) AdbException.CODE_AUTH_DENIED else AdbException.CODE_PROTOCOL,
            )
        }
        // 服务端在 arg1 回送它能接受的最大负载，取较小值后再收发。
        val peerMax = message.arg1.coerceIn(AdbProtocol.A_MAXDATA_DEFAULT, AdbProtocol.A_MAXDATA_LIMIT)
        writeLimit = peerMax
        readLimit = peerMax
        remoteBanner = message.data?.let { String(it).trimEnd(0.toChar()) } ?: ""

        reader = Thread(::readLoop, "EtaAdbReader").apply {
            isDaemon = true
            start()
        }
    }

    /** 打开一条逻辑流；调用方用完必须 close，否则服务端会一直挂着这个流。 */
    fun open(service: String): AdbStream {
        val stream = synchronized(this) {
            ensureOpen()
            AdbStream(this, localIds.getAndIncrement(), service).also { streams[it.localId] = it }
        }
        try {
            write(AdbMessage(AdbProtocol.A_OPEN, stream.localId, 0, service))
            stream.awaitOpened()
        } catch (e: Throwable) {
            streams.remove(stream.localId)
            // 打开流等到超时说明对端已经不应答了。读循环现在把空闲当正常状态，
            // 不会替我们踢掉这种连接；不在这里判死，后面每条命令都会再白等一次超时。
            if (e is AdbException && e.code == AdbException.CODE_UNREACHABLE) terminate(e)
            throw e
        }
        return stream
    }

    fun shell(command: String): AdbStream = open("${AdbProtocol.SHELL_V2_RAW_PREFIX}$command")

    fun closeStream(stream: AdbStream) {
        if (isOpen && stream.remoteId >= 0) {
            runCatching { write(AdbMessage(AdbProtocol.A_CLSE, stream.localId, stream.remoteId)) }
        }
        streams.remove(stream.localId)
    }

    /** 按协商上限切分发送，每帧都要等到对应 A_OKAY。 */
    fun writeStreamData(stream: AdbStream, payload: ByteArray) = synchronized(stream.writeLock) {
        var offset = 0
        try {
            while (offset < payload.size) {
                val size = minOf(writeLimit, payload.size - offset)
                synchronized(writeLock) {
                    stream.ensureWritable()
                    write(AdbMessage(AdbProtocol.A_WRTE, stream.localId, stream.remoteId,
                        payload.copyOfRange(offset, offset + size)))
                }
                stream.awaitReady(AdbStream.WRITE_TIMEOUT_MS)
                offset += size
            }
        } catch (failure: Throwable) {
            // 有一帧已经写进 socket 却没等到 A_OKAY，这条流的窗口就再也对不齐了：
            // 迟到的那个确认会被记到**下一帧**头上，于是我们可能越过对端的接收窗口继续写。
            // 所以这里当场把流关掉（发 A_CLSE、从路由表摘掉），绝不留着给调用方重试复用——
            // 真机上唯一见过的一次异常就是"70000 字节写到一半对端没了"（§三十四 第四节）。
            stream.close()
            throw failure
        }
    }

    /**
     * 握手期间真正承载读写的 socket：TLS 升级之后是加密层那一条。
     *
     * 读超时是逐条 socket 的属性，设错了等于没设——升级前的明文那条还挂在字段里。
     */
    private fun currentSocket(): Socket =
        tlsSocket ?: socket ?: throw AdbException("连接未建立", AdbException.CODE_CLOSED)

    private fun upgradeToTls(plain: Socket) {
        write(AdbMessage(AdbProtocol.A_STLS, AdbProtocol.A_STLS_VERSION, 0))
        val context: SSLContext = identity.sslContext
        val upgraded = try {
            context.socketFactory.createSocket(plain, host, port, true) as SSLSocket
        } catch (e: IOException) {
            throw AdbException("TLS 升级失败：${e.message}", AdbException.CODE_TLS, e)
        }
        upgraded.enabledProtocols = arrayOf("TLSv1.3")
        upgraded.soTimeout = READ_TIMEOUT_MS
        try {
            upgraded.startHandshake()
        } catch (e: IOException) {
            throw AdbException("TLS 握手失败：${e.message}", adbTlsErrorCode(e, AdbException.CODE_TLS), e)
        }
        tlsSocket = upgraded
        input = DataInputStream(upgraded.getInputStream())
        output = DataOutputStream(upgraded.getOutputStream())
    }

    private fun readLoop() {
        try {
            while (!closed) {
                // 空闲不是故障：30 秒没流量就回到循环继续等，别把连接掐了逼出一次重连。
                val message = readFrame(idleOk = true) ?: continue
                if (message.command == AdbProtocol.A_CNXN || message.command == AdbProtocol.A_AUTH) continue
                val stream = streams[message.arg1] ?: continue
                when (message.command) {
                    // 首帧 A_OKAY 是 A_OPEN 的应答，之后的都是写入确认。
                    AdbProtocol.A_OKAY -> if (stream.remoteId < 0) {
                        stream.onOpenOkay(message.arg0)
                    } else {
                        stream.onWriteOkay()
                    }
                    AdbProtocol.A_WRTE -> {
                        stream.onData(message.data ?: ByteArray(0))
                        write(AdbMessage(AdbProtocol.A_OKAY, stream.localId, stream.remoteId))
                    }
                    AdbProtocol.A_CLSE -> {
                        stream.onRemoteClosed()
                        streams.remove(stream.localId)
                    }
                }
            }
        } catch (e: Throwable) {
            terminate(e)
            runCatching { AndroidAgentLogger.warn("AdbClient readLoop outcome=terminated error=${e::class.java.name}") }
            // 读循环是唯一主动发现"对端已断开"的地方；不把这个事实交出去，上层就只能继续显示"已连接"。
            runCatching { onTerminated?.invoke() }
        }
    }

    private fun ensureOpen() {
        if (!closed) return
        val cause = failureCause
        throw AdbException(
            if (cause == null) "连接已关闭" else "连接已关闭：${cause::class.java.name} ${cause.message}",
            AdbException.CODE_CLOSED,
            cause,
        )
    }

    private fun write(message: AdbMessage) = synchronized(writeLock) {
        ensureOpen()
        val stream = output ?: throw AdbException("连接未建立", AdbException.CODE_CLOSED)
        try {
            stream.write(message.toByteArray())
            stream.flush()
        } catch (e: IOException) {
            val failure = AdbException("写入失败：${e.message}", adbTlsErrorCode(e, AdbException.CODE_UNREACHABLE), e)
            terminate(failure)
            throw failure
        }
    }

    private fun read(): AdbMessage = readFrame(idleOk = false)!!

    /**
     * 读一帧。[idleOk] 为 true 时，**一个字节都没读到**的读超时返回 null——那只是连接空闲，
     * 不是故障：adb 的长连接可以几分钟没有流量，而 30 秒的 soTimeout 每轮都会到点。
     *
     * 读到一半才超时是另一回事：帧已经截断、字节流失步，必须判死。
     */
    private fun readFrame(idleOk: Boolean): AdbMessage? {
        val source = input ?: throw AdbException("连接未建立", AdbException.CODE_CLOSED)
        val header = ByteArray(AdbMessage.HEADER_LENGTH)
        if (!readHeader(source, header, idleOk)) return null
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val command = buffer.int
        val arg0 = buffer.int
        val arg1 = buffer.int
        val length = buffer.int
        val checksum = buffer.int
        val magic = buffer.int
        if (length < 0 || length > readLimit) {
            throw AdbException("负载长度越界：$length", AdbException.CODE_PROTOCOL)
        }
        val data = if (length == 0) null else ByteArray(length).also { source.readFully(it) }
        val message = AdbMessage(command, arg0, arg1, length, checksum, magic, data)
        if (!message.validate()) {
            throw AdbException("消息校验失败：${message.describe()}", AdbException.CODE_PROTOCOL)
        }
        return message
    }

    override fun close() = terminate(IOException("连接关闭"))

    @Synchronized
    private fun terminate(cause: Throwable) {
        if (closed) return
        failureCause = cause
        closed = true
        streams.values.forEach { it.onFailure(cause) }
        streams.clear()
        reader = null
        runCatching { tlsSocket?.close() }
        runCatching { socket?.close() }
        tlsSocket = null
        socket = null
        input = null
        output = null
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 30_000

        /**
         * 递完公钥以后等用户在手机上点确认的窗口。
         *
         * 不敢照 PC 端 adb 那样无限等：这一段握着 AdbAccess 的锁，等太久会把同时进来的每条命令一起挂住。
         * 60 秒是"人在兜里翻手机、看清弹窗、点一下"够用的长度，也是最长的一次锁占用。
         */
        private const val AUTH_PROMPT_TIMEOUT_MS = 60_000

        /** 首包 A_CNXN 的负载：以 host:: 开头，adbd 据此把我们当成客户端而不是第二台设备。 */
        val BANNER = "host::features=shell_v2,cmd,stat_v2,ls_v2,fixed_push".toByteArray() + 0.toByte()
    }
}

/**
 * adbd 对没登记过的 client key 不弹确认框，而是在 TLS 阶段直接回 certificate_unknown
 * 关掉连接（真机实测 SSLV3_ALERT_CERTIFICATE_UNKNOWN），Conscrypt 还要把这个错误推迟到
 * 握手之后的第一次读写才抛出来。这种失败的解法是配对，不是"等手机点允许"。
 */
internal fun adbTlsErrorCode(error: Throwable, fallback: String): String {
    val chain = generateSequence(error) { it.cause }
        .joinToString(" ") { "${it::class.java.name} ${it.message}" }
        .uppercase()
    return if ("CERTIFICATE_UNKNOWN" in chain) AdbException.CODE_KEY_UNTRUSTED else fallback
}

/**
 * 读满一帧头。返回 false 只表示"连接空闲"：读超时时一个字节都没拿到，
 * 连接本身没问题，读循环继续等下一轮即可。
 *
 * 读到一半才超时是失步，必须判死——把这种情况也当空闲，字节流就会从帧中间往下解析。
 */
internal fun readHeader(source: InputStream, header: ByteArray, idleOk: Boolean): Boolean {
    var offset = 0
    while (offset < header.size) {
        val count = try {
            source.read(header, offset, header.size - offset)
        } catch (e: SocketTimeoutException) {
            if (idleOk && offset == 0) return false
            throw AdbException("读取超时：${e.message}", adbTlsErrorCode(e, AdbException.CODE_UNREACHABLE), e)
        } catch (e: EOFException) {
            throw AdbException("对端关闭连接", AdbException.CODE_UNREACHABLE, e)
        } catch (e: IOException) {
            throw AdbException("读取失败：${e.message}", adbTlsErrorCode(e, AdbException.CODE_UNREACHABLE), e)
        }
        if (count < 0) throw AdbException("对端关闭连接", AdbException.CODE_UNREACHABLE)
        offset += count
    }
    return true
}
