package io.github.mangi.eta.agent.adb

import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.KeyPairGenerator
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 配对这一步真正拨的是哪个端口，以及拨不通时界面上该说哪一行。
 *
 * 端口这条只在真机上按「配对」时才走到，而写错的表现是 ConnectException 里带着 `port 0`：
 * 地址是对的、端口是 0，看起来像"手机没在听"，实际是客户端自己没把端口传出去。
 * 这里在本机回环上开一个真的监听端口，只断言"对端确实来敲过这个端口"，
 * 不依赖 adbd、不依赖配对码，因此能在离机门禁里长期看着这条线。
 */
class AdbPairingTargetGuardTest {

    @Test
    fun pairingDialsThePortItWasGiven() {
        val identity = AdbIdentity(KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair())
        ServerSocket().use { server ->
            server.bind(InetSocketAddress(LOOPBACK, 0))
            server.soTimeout = ACCEPT_TIMEOUT_MS
            val dialled = AtomicBoolean(false)
            val acceptor = thread(name = "pairing-target-acceptor") {
                // 接到就立刻关掉：握手必然失败，但"有没有拨到这个端口"已经取到证了。
                runCatching { server.accept().use { dialled.set(true) } }
            }
            val given = server.localPort
            runCatching { AdbPairingClient(LOOPBACK, given, "123456", identity).start() }
            acceptor.join(ACCEPT_TIMEOUT_MS + JOIN_GRACE_MS)
            assertTrue(
                "配对没有连到交给它的端口：给了 $given，回环上那个监听一次都没被敲到",
                dialled.get(),
            )
        }
    }

    /**
     * 按「配对」失败时，不带 ADB 错误码的异常（ConnectException、IOException 这些）
     * 也必须落在"配对失败："那一行下。归到通用的"连接失败："会把用户引到另一件事上去。
     */
    @Test
    fun aPairingFailureWithoutAnAdbCodeIsStillAPairingFailure() {
        assertEquals(AdbAccessStatus.PAIR_FAILED, adbPairingStatusFor(""))
        assertEquals(AdbAccessStatus.PAIR_FAILED, adbPairingStatusFor(AdbException.CODE_TLS))
        assertEquals(AdbAccessStatus.PAIR_FAILED, adbPairingStatusFor(AdbException.CODE_PROTOCOL))
        assertEquals(AdbAccessStatus.PAIR_FAILED, adbPairingStatusFor(AdbException.CODE_PAIRING_FAILED))
        assertEquals(AdbAccessStatus.UNAVAILABLE, adbPairingStatusFor(AdbException.CODE_UNREACHABLE))
        assertEquals(AdbAccessStatus.NEEDS_AUTHORIZE, adbPairingStatusFor(AdbException.CODE_AUTH_DENIED))
        assertEquals(AdbAccessStatus.NEEDS_AUTHORIZE, adbPairingStatusFor(AdbException.CODE_NO_KEY))
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val ACCEPT_TIMEOUT_MS = 3_000
        const val JOIN_GRACE_MS = 9_000L
    }
}