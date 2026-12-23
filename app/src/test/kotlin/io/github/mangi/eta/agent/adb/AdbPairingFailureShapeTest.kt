package io.github.mangi.eta.agent.adb

import android.app.Application
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 配对通道上"这一包不对劲"的几种形状各自要报成什么。
 *
 * 这几种以前全部返回 null，被上层压成一句"手机拒绝了这次配对：配对码可能已经过期"。
 * 那句话把三件事说成一件事：6 位数字敲错（重开页面没用，重新输入才有用）、端口应答的东西
 * 根本不是 adbd 的配对协议、页面上那个码已经随页面关闭失效。用户在只能点"重试"的界面上
 * 按那句去做，就会一直停在同一个失败里。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AdbPairingFailureShapeTest {

    private fun client(): AdbPairingClient {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        return AdbPairingClient("127.0.0.1", 1, "123456", AdbIdentity(keyPair))
    }

    /** 只装包头所需那几字节：端口回什么形状，就在这里喂什么。 */
    private fun AdbPairingClient.withHeader(version: Int, type: Int, payload: Int): AdbPairingClient = apply {
        val bytes = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
            .put(version.toByte())
            .put(type.toByte())
            .putInt(payload)
            .array()
        setField("inputStream", DataInputStream(ByteArrayInputStream(bytes)))
    }

    private fun AdbPairingClient.readHeader(expectedType: Int, stage: String): Int =
        AdbPairingClient::class.java
            .getDeclaredMethod("readPacketHeader", Byte::class.javaPrimitiveType, String::class.java)
            .apply { isAccessible = true }
            .invoke(this, expectedType.toByte(), stage) as Int

    private fun AdbPairingClient.failureOf(expectedType: Int, stage: String): AdbException {
        val raw = runCatching { readHeader(expectedType, stage) }.exceptionOrNull()
            ?: error("这一包头规格式，测试喂错了")
        val cause = (raw as? java.lang.reflect.InvocationTargetException)?.targetException ?: raw
        return cause as? AdbException
            ?: error("配对失败没有归到 AdbException：${cause::class.java.name} ${cause.message}")
    }

    @Test
    fun aHeaderWeDoNotUnderstandIsAProtocolProblemNotAnExpiredCode() {
        val failure = client().withHeader(version = 9, type = 0, payload = 64).failureOf(0, "交换公钥")
        assertEquals(AdbException.CODE_PROTOCOL, failure.code)
        assertTrue("包头版本要说出版本号：${failure.message}", failure.message!!.contains("9"))
    }

    @Test
    fun aPacketFromTheWrongStageNamesTheStageItArrivedIn() {
        val failure = client().withHeader(version = 1, type = 1, payload = 64).failureOf(0, "交换公钥")
        assertEquals(AdbException.CODE_PROTOCOL, failure.code)
        assertTrue("要说清是哪一步收到了别的包：${failure.message}", failure.message!!.contains("交换公钥"))
    }

    @Test
    fun anOutOfRangeLengthIsReportedWithTheNumberThePeerDeclared() {
        val failure = client().withHeader(version = 1, type = 0, payload = 0).failureOf(0, "交换公钥")
        assertEquals(AdbException.CODE_PROTOCOL, failure.code)
        assertTrue("要报出对端声明的长度：${failure.message}", failure.message!!.contains("0"))

        val tooBig = client().withHeader(version = 1, type = 0, payload = 1 shl 20).failureOf(0, "交换公钥")
        assertEquals(AdbException.CODE_PROTOCOL, tooBig.code)
        assertTrue("超出上限也要报出那个数：${tooBig.message}", tooBig.message!!.contains((1 shl 20).toString()))
    }

    /** 对端把通道关掉：这一条只能说明页面退了，不能顺带断言配对码敲错。 */
    @Test
    fun aClosedChannelSaysThePeerStoppedTalking() {
        val peer = client().apply {
            setField("inputStream", DataInputStream(ByteArrayInputStream(byteArrayOf())))
        }
        val failure = peer.failureOf(0, "交换公钥")
        assertEquals(AdbException.CODE_PAIRING_FAILED, failure.code)
        assertTrue("要指出是对端不再应答：${failure.message}", failure.message!!.contains("对端"))
    }

    @Test
    fun aWellFormedHeaderPassesThroughItsLength() {
        assertEquals(8192, client().withHeader(version = 1, type = 0, payload = 8192).readHeader(0, "交换公钥"))
    }

    private fun Any.setField(name: String, value: Any?) {
        javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }
}
