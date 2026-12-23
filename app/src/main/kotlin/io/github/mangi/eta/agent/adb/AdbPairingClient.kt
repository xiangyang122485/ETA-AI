package io.github.mangi.eta.agent.adb

import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLSocket
import org.lsposed.hiddenapibypass.HiddenApiBypass

private const val CURRENT_HEADER_VERSION = 1.toByte()
private const val MIN_SUPPORTED_HEADER_VERSION = 1.toByte()
private const val MAX_SUPPORTED_HEADER_VERSION = 1.toByte()

/** 配对包里的 PeerInfo 是定长 8192 字节，短内容要补零到整槽再发。 */
private const val MAX_PEER_INFO_SIZE = 8192
private const val MAX_PAYLOAD_SIZE = MAX_PEER_INFO_SIZE * 2
private const val PACKET_HEADER_SIZE = 6

private const val PACKET_TYPE_SPAKE2_MSG = 0.toByte()
private const val PACKET_TYPE_PEER_INFO = 1.toByte()
private const val PEER_INFO_TYPE_ADB_RSA_PUB_KEY = 0.toByte()

/**
 * 配对这条通道自己限时。
 *
 * 配对端口是手机上那个临时页面：页面一关，adbd 就不再应答。而 AdbAccess 把整次配对与命令执行
 * 攥在同一把锁里，没有超时的 `readFully` 会把此后每一条 adb 命令一起挂住，界面上只剩"配对中"转圈，
 * 没有任何一条路径能自己走出来。
 */
private const val CONNECT_TIMEOUT_MS = 8_000
private const val READ_TIMEOUT_MS = 20_000

/** TLS exporter 的标签与长度同样参与派生，改一个字节就配不上 adbd。 */
private const val EXPORTED_KEY_LABEL = "adb-label\u0000"
private const val EXPORTED_KEY_SIZE = 64

/** 隐藏 API 豁免按签名前缀生效，这里只放开取 exporter 的这一个方法。 */
private const val EXPORTER_SIGNATURE = "Lcom/android/org/conscrypt/Conscrypt;->exportKeyingMaterial"

/**
 * 两侧算出的密钥不是同一个时给用户的说法。
 *
 * 这一步没有第三种解释：口令由 6 位码与 TLS exporter 拼成，exporter 来自刚建好的这条会话，
 * 于是对不上只可能是那 6 位数字与页面上正在显示的不是同一串——页面重开后旧码即失效，也归在这一句里。
 */
private const val PAIRING_CODE_MISMATCH =
    "配对未通过：输入的 6 位数字与手机上「配对设备」页面当前显示的配对码不一致；" +
        "请核对页面上正在显示的数字，页面关闭后重新打开会换成新的配对码"

/**
 * 原生 SPAKE2 会话。
 *
 * 这个类故意不是 internal：JNI 是用字符串名字注册方法的，Kotlin 会给 internal
 * 成员函数加上 $module 后缀，一旦改成 internal 就注册不上。native 方法本身是 private，
 * 不参与改名，所以只要类名保持稳定即可。
 */
private class PairingContext private constructor(private val nativePtr: Long) {

    val msg: ByteArray = nativeMsg(nativePtr)

    fun initCipher(theirMsg: ByteArray): Boolean = nativeInitCipher(nativePtr, theirMsg)

    fun encrypt(input: ByteArray): ByteArray? = nativeEncrypt(nativePtr, input)

    fun decrypt(input: ByteArray): ByteArray? = nativeDecrypt(nativePtr, input)

    fun destroy() = nativeDestroy(nativePtr)

    private external fun nativeMsg(nativePtr: Long): ByteArray
    private external fun nativeInitCipher(nativePtr: Long, theirMsg: ByteArray): Boolean
    private external fun nativeEncrypt(nativePtr: Long, input: ByteArray): ByteArray?
    private external fun nativeDecrypt(nativePtr: Long, input: ByteArray): ByteArray?
    private external fun nativeDestroy(nativePtr: Long)

    companion object {
        private var loadFailure: Throwable? = null

        init {
            loadFailure = runCatching { System.loadLibrary("eta_adb_pairing") }.exceptionOrNull()
        }

        fun isAvailable(): Boolean = loadFailure == null

        fun create(password: ByteArray): PairingContext? {
            loadFailure?.let {
                AndroidAgentLogger.warn("AdbPairing native outcome=library_unavailable error=${it::class.java.simpleName} msg=${it.message}")
                return null
            }
            val ptr = nativeConstructor(true, password)
            return if (ptr == 0L) null else PairingContext(ptr)
        }

        @JvmStatic
        private external fun nativeConstructor(isClient: Boolean, password: ByteArray): Long
    }
}

/**
 * 无线调试"配对码"流程：对配对端口做 TLS，用 6 位配对码 + TLS exporter 跑 SPAKE2，
 * 成功后把 Eta 的 adb 公钥作为 PeerInfo 交给 adbd。
 *
 * 注意这里连的是配对端口，与之后真正执行命令的连接端口不是同一个；配完之后要靠
 * [AdbMdns] 发现 _adb-tls-connect._tcp 才能拿到那个端口。
 */
internal class AdbPairingClient(
    private val host: String,
    private val port: Int,
    private val pairCode: String,
    private val identity: AdbIdentity,
) : Closeable {

    private enum class State { Ready, ExchangingMsgs, ExchangingPeerInfo, Stopped }

    private var socket: Socket? = null
    private var inputStream: DataInputStream? = null
    private var outputStream: DataOutputStream? = null
    private var pairingContext: PairingContext? = null
    private var state = State.Ready

    /**
     * 走完一次配对；失败一律以 [AdbException] 抛出，成功正常返回。
     *
     * 这里原来返回 Boolean：配对码输错、对端回了不合规的包、端口被别的服务应答，三种形状
     * 出来都是 `false`，界面上只剩一句"手机拒绝了这次配对：配对码可能已经过期"。用户按那句
     * 去做是重新开页面——码输错的那次这么做毫无用处，而他也不会想到去核对数字。
     */
    fun start() {
        setupTlsConnection()
        state = State.ExchangingMsgs
        doExchangeMsgs()
        state = State.ExchangingPeerInfo
        doExchangePeerInfo()
        state = State.Stopped
    }

    private fun setupTlsConnection() {
        // Socket(host, port) 那个构造器是不带超时的阻塞连接；配对端口又只在页面开着的时候有人听。
        // 这里不能写成 Socket().apply { … }：apply 里 this 是 Socket，而 Socket 自带 getPort()，
        // Kotlin 把它当属性 port 且压过本类的 port，未连接时它是 0，于是每次都去连 127.0.0.1:0。
        val raw = Socket()
        raw.tcpNoDelay = true
        raw.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        raw.soTimeout = READ_TIMEOUT_MS
        socket = raw

        val sslSocket = try {
            identity.sslContext.socketFactory.createSocket(raw, host, port, true) as SSLSocket
        } catch (e: Throwable) {
            throw AdbException("配对 TLS 通道建立失败：${e.message}", AdbException.CODE_TLS, e)
        }
        socket = sslSocket
        // 读超时是逐条 socket 的属性：明文那条设过了，包上 TLS 之后要在这条上再设一次才真的生效。
        sslSocket.soTimeout = READ_TIMEOUT_MS

        try {
            sslSocket.startHandshake()
        } catch (e: Throwable) {
            throw AdbException("配对 TLS 握手失败：${e.message}", AdbException.CODE_TLS, e)
        }
        inputStream = DataInputStream(sslSocket.inputStream)
        outputStream = DataOutputStream(sslSocket.outputStream)

        val keyMaterial = exportKeyingMaterial(sslSocket)
        val pairCodeBytes = pairCode.toByteArray()
        val password = ByteArray(pairCodeBytes.size + keyMaterial.size)
        pairCodeBytes.copyInto(password)
        keyMaterial.copyInto(password, pairCodeBytes.size)

        val context = PairingContext.create(password)
            ?: throw AdbException("无法创建 SPAKE2 会话（配对原生库不可用或配对码长度异常）", AdbException.CODE_PAIRING_FAILED)
        pairingContext = context
    }

    /**
     * 走 conscrypt 的隐藏静态方法取 TLS 1.3 exporter。
     *
     * 公版 javax.net.ssl 里没有导出器接口，而 adbd 把 exporter 一起混进了 SPAKE2 口令，
     * 少了它就等于换了个口令，必然配不上。这个方法在 ART 的隐藏 API 名单里，普通反射
     * 只会拿到 NoSuchMethodException（真机实测），所以按本仓库的惯例（见
     * [io.github.mangi.eta.ui.app.PredictiveBackController]）只给这一个成员开豁免。
     */
    private fun exportKeyingMaterial(sslSocket: SSLSocket): ByteArray {
        val value = try {
            HiddenApiBypass.addHiddenApiExemptions(EXPORTER_SIGNATURE)
            val conscrypt = Class.forName("com.android.org.conscrypt.Conscrypt")
            val method = conscrypt.getDeclaredMethod(
                "exportKeyingMaterial",
                SSLSocket::class.java,
                String::class.java,
                ByteArray::class.java,
                Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            method.invoke(null, sslSocket, EXPORTED_KEY_LABEL, null, EXPORTED_KEY_SIZE) as ByteArray
        } catch (e: Throwable) {
            throw AdbException(
                "读取 TLS 会话密钥材料失败（Conscrypt.exportKeyingMaterial 不可用）：${e.message}",
                AdbException.CODE_TLS,
                e,
            )
        }
        if (value.size != EXPORTED_KEY_SIZE) {
            throw AdbException("TLS exporter 返回长度异常：${value.size}", AdbException.CODE_TLS)
        }
        return value
    }

    private fun doExchangeMsgs() {
        val context = pairingContext ?: throw AdbException("配对会话尚未建立", AdbException.CODE_PAIRING_FAILED)
        writePacket(PACKET_TYPE_SPAKE2_MSG, context.msg)
        val payload = readPacketHeader(PACKET_TYPE_SPAKE2_MSG, "交换公钥")
        // 原生层这一步返回 false 时，绝大多数是 confirm 校验不通过，也就是两侧算出的密钥不是同一个。
        if (!context.initCipher(readPayload(payload))) {
            throw AdbException(PAIRING_CODE_MISMATCH, AdbException.CODE_PAIRING_FAILED)
        }
    }

    private fun doExchangePeerInfo() {
        val context = pairingContext ?: throw AdbException("配对会话尚未建立", AdbException.CODE_PAIRING_FAILED)

        val plain = ByteBuffer.allocate(MAX_PEER_INFO_SIZE).order(ByteOrder.BIG_ENDIAN)
        plain.put(PEER_INFO_TYPE_ADB_RSA_PUB_KEY)
        val publicKey = identity.adbPublicKey
        // 协议要求整槽发送，公钥超出槽位属于实现错误而不是对端问题。
        if (publicKey.size > MAX_PEER_INFO_SIZE - 1) {
            throw AdbException("adb 公钥超出 PeerInfo 槽位：${publicKey.size}", AdbException.CODE_PROTOCOL)
        }
        plain.put(publicKey)
        plain.position(MAX_PEER_INFO_SIZE)

        val encrypted = context.encrypt(plain.array())
            ?: throw AdbException("配对数据包加密失败", AdbException.CODE_PROTOCOL)
        writePacket(PACKET_TYPE_PEER_INFO, encrypted)

        val payload = readPacketHeader(PACKET_TYPE_PEER_INFO, "登记公钥")
        val decrypted = context.decrypt(readPayload(payload))
            ?: throw AdbException(PAIRING_CODE_MISMATCH, AdbException.CODE_PAIRING_FAILED)
        if (decrypted.size != MAX_PEER_INFO_SIZE) {
            throw AdbException(
                "对端返回的公钥包长度不是约定的 $MAX_PEER_INFO_SIZE 字节：${decrypted.size}",
                AdbException.CODE_PROTOCOL,
            )
        }
    }

    private fun writePacket(type: Byte, payload: ByteArray) {
        val stream = outputStream ?: throw AdbException("配对流尚未建立", AdbException.CODE_PAIRING_FAILED)
        val header = ByteBuffer.allocate(PACKET_HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        header.put(CURRENT_HEADER_VERSION)
        header.put(type)
        header.putInt(payload.size)
        stream.write(header.array())
        stream.write(payload)
        stream.flush()
    }

    /**
     * 读包头并确认它属于当前这一步，返回负载长度。
     *
     * 每一种不合规都单独说：版本不认识、这一阶段来了另一种包、长度越界，处置分别是升级
     * Eta、对端应答错位、以及对端根本没按协议发；合成一句"配对失败"就都没了。
     */
    private fun readPacketHeader(expectedType: Byte, stage: String): Int {
        val stream = inputStream ?: throw AdbException("配对流已关闭", AdbException.CODE_PAIRING_FAILED)
        val bytes = ByteArray(PACKET_HEADER_SIZE)
        readOrExplain(stream, bytes)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val version = buffer.get()
        val type = buffer.get()
        val payload = buffer.int

        if (version < MIN_SUPPORTED_HEADER_VERSION || version > MAX_SUPPORTED_HEADER_VERSION) {
            AndroidAgentLogger.warn("AdbPairing header outcome=version_mismatch them=$version")
            throw AdbException(
                "对端返回的配对包头版本为 $version，本端按版本 $CURRENT_HEADER_VERSION 配对",
                AdbException.CODE_PROTOCOL,
            )
        }
        if (type != expectedType) {
            AndroidAgentLogger.warn("AdbPairing header outcome=unexpected_type stage=$stage them=$type")
            throw AdbException(
                "配对进行到「$stage」这一步时收到的不是这一步的数据包（包类型 $type）",
                AdbException.CODE_PROTOCOL,
            )
        }
        if (payload <= 0 || payload > MAX_PAYLOAD_SIZE) {
            AndroidAgentLogger.warn("AdbPairing header outcome=payload_out_of_range size=$payload")
            throw AdbException(
                "对端声明的数据包长度为 $payload 字节，超出配对协议允许的 $MAX_PAYLOAD_SIZE 字节上限",
                AdbException.CODE_PROTOCOL,
            )
        }
        return payload
    }

    private fun readPayload(size: Int): ByteArray {
        val stream = inputStream ?: throw AdbException("配对流已关闭", AdbException.CODE_PAIRING_FAILED)
        val buffer = ByteArray(size)
        readOrExplain(stream, buffer)
        return buffer
    }

    /**
     * 读满一段配对数据，并把"这条通道为什么没读完"说清楚。
     *
     * 超时与对端关闭原样抛出去时，界面上只剩 `SocketTimeoutException Read timed out` 一句：
     * 那既没说明是手机上那一页关了，也没说明这一页必须一直开着。
     */
    private fun readOrExplain(
        stream: DataInputStream,
        buffer: ByteArray,
    ) {
        try {
            stream.readFully(buffer)
        } catch (e: SocketTimeoutException) {
            throw AdbException(
                "配对端口在 ${READ_TIMEOUT_MS / 1000} 秒内没有回应；请保持手机上「配对设备」那一页开着再试",
                AdbException.CODE_PAIRING_FAILED,
                e,
            )
        } catch (e: EOFException) {
            throw AdbException(
                "配对通道被对端关闭：手机上「配对设备」那一页可能已经退出",
                AdbException.CODE_PAIRING_FAILED,
                e,
            )
        } catch (e: IOException) {
            throw AdbException("配对通道读取失败：${e.message}", AdbException.CODE_PAIRING_FAILED, e)
        }
    }

    override fun close() {
        runCatching { inputStream?.close() }
        runCatching { outputStream?.close() }
        runCatching { socket?.close() }
        inputStream = null
        outputStream = null
        socket = null
        if (state != State.Ready) pairingContext?.destroy()
        pairingContext = null
    }

    companion object {
        /** 原生库缺失时让界面先给出准确提示，而不是等到用户点了"配对"才炸。 */
        val isSupported: Boolean get() = PairingContext.isAvailable()
    }
}
