package io.github.mangi.eta.agent.adb

import android.app.Application
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AdbClientLifecycleTest {
    private val clients = mutableListOf<AdbClient>()
    private val workers = mutableListOf<Thread>()

    @After
    fun cleanup() {
        clients.forEach(AdbClient::close)
        workers.forEach { it.interrupt() }
        workers.forEach { it.join(2_000) }
    }

    @Test
    fun eofEndsAllStreamsAndClosesTransport() {
        val client = client()
        val first = stream(client, 1)
        val second = stream(client, 2)
        val socket = Socket()
        client.setField("socket", socket)
        client.setField("input", DataInputStream(ByteArrayInputStream(byteArrayOf())))
        AdbClient::class.java.getDeclaredMethod("readLoop").apply { isAccessible = true }.invoke(client)
        assertFalse(client.isOpen)
        assertTrue("EOF 必须通知第一条流结束", first.ended)
        assertTrue("EOF 必须通知兄弟流结束", second.ended)
        assertNotNull(client.failureCause)
        assertTrue(socket.isClosed)
        assertTrue(client.streams().isEmpty())
    }

    @Test
    fun outputFailureEndsSiblingStreamsAndPreservesCause() {
        val client = client()
        val first = stream(client, 1)
        val second = stream(client, 2)
        val failure = IOException("synthetic output failure")
        val socket = Socket()
        client.setField("socket", socket)
        client.setField("output", DataOutputStream(object : OutputStream() {
            override fun write(value: Int) { throw failure }
        }))
        assertThrows(AdbException::class.java) { first.write(byteArrayOf(1)) }
        assertTrue(first.ended)
        assertTrue("写连接失败不能留下仍在等的兄弟流", second.ended)
        assertSame(failure, client.failureCause?.cause)
        assertTrue(socket.isClosed)
        assertTrue(client.streams().isEmpty())
    }

    @Test
    fun remoteCloseWhileAwaitingAckFailsTheWriteButNotSiblingStream() {
        val client = client()
        val wire = CapturedWire()
        client.setField("output", DataOutputStream(wire))
        val target = stream(client, 1)
        val sibling = stream(client, 2)
        val outcome = AtomicReference<Throwable?>()
        val writer = worker { runCatching { target.write(byteArrayOf(1)) }.onFailure(outcome::set) }
        assertNotNull(wire.writes.poll(2, TimeUnit.SECONDS))
        awaitParked(writer)
        target.onRemoteClosed()
        writer.join(2_000)
        assertFalse(writer.isAlive)
        assertTrue("远端关闭不能充当 A_OKAY", outcome.get() is AdbException)
        assertTrue(client.isOpen)
        assertFalse(sibling.ended)
    }

    @Test
    fun actualAckBeforeCloseStillCountsAsAcknowledged() {
        val target = stream(client(), 1)
        target.onWriteOkay()
        target.onRemoteClosed()
        target.awaitReady(50)
    }

    @Test
    fun writingClosedStreamDoesNotSendAnotherFrame() {
        val client = client()
        val wire = CapturedWire()
        client.setField("output", DataOutputStream(wire))
        val target = stream(client, 1)
        target.close()
        assertThrows(AdbException::class.java) { target.write(byteArrayOf(1)) }
        assertTrue("流已关闭时不得先发 WRTE 再检查结束状态", wire.writes.isEmpty())
    }

    @Test
    fun sameStreamWritesWaitForAckWithoutInterleavingPackets() {
        val client = client()
        client.setField("writeLimit", 2)
        val wire = CapturedWire()
        client.setField("output", DataOutputStream(wire))
        val target = stream(client, 1)
        val failures = LinkedBlockingQueue<Throwable>()
        val first = worker { runCatching { target.write(byteArrayOf(1, 2, 3, 4)) }.onFailure(failures::offer) }
        assertArrayEquals(byteArrayOf(1, 2), wire.writes.poll(2, TimeUnit.SECONDS))
        awaitParked(first)
        val second = worker { runCatching { target.write(byteArrayOf(5)) }.onFailure(failures::offer) }
        awaitParked(second)
        assertTrue("首帧尚未确认，第二个写者不得越过同流窗口", wire.writes.isEmpty())
        target.onWriteOkay()
        assertArrayEquals(byteArrayOf(3, 4), wire.writes.poll(2, TimeUnit.SECONDS))
        target.onWriteOkay()
        assertArrayEquals(byteArrayOf(5), wire.writes.poll(2, TimeUnit.SECONDS))
        target.onWriteOkay()
        first.join(2_000)
        second.join(2_000)
        assertFalse(first.isAlive)
        assertFalse(second.isAlive)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun waitingForAckOnOneStreamDoesNotBlockSiblingWrites() {
        val client = client()
        val wire = CapturedWire()
        client.setField("output", DataOutputStream(wire))
        val firstStream = stream(client, 1)
        val secondStream = stream(client, 2)
        val failures = LinkedBlockingQueue<Throwable>()
        val first = worker { runCatching { firstStream.write(byteArrayOf(1)) }.onFailure(failures::offer) }
        assertArrayEquals(byteArrayOf(1), wire.writes.poll(2, TimeUnit.SECONDS))
        awaitParked(first)
        val second = worker { runCatching { secondStream.write(byteArrayOf(2)) }.onFailure(failures::offer) }
        assertArrayEquals("等待确认不能锁住整条连接", byteArrayOf(2), wire.writes.poll(2, TimeUnit.SECONDS))
        secondStream.onWriteOkay()
        second.join(2_000)
        assertFalse(second.isAlive)
        assertTrue(first.isAlive)
        firstStream.onWriteOkay()
        first.join(2_000)
        assertFalse(first.isAlive)
        assertTrue(failures.isEmpty())
    }

    private fun client(): AdbClient = AdbClient("unused.invalid", 0, identity).also(clients::add)

    private fun stream(client: AdbClient, id: Int): AdbStream =
        AdbStream(client, id, "localabstract:synthetic-test").also {
            it.onOpenOkay(id + 10)
            client.streams()[id] = it
        }

    private fun worker(block: () -> Unit): Thread = thread(isDaemon = true, block = block).also(workers::add)

    private fun awaitParked(worker: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (worker.state !in setOf(Thread.State.BLOCKED, Thread.State.WAITING, Thread.State.TIMED_WAITING)) {
            check(worker.isAlive && System.nanoTime() < deadline) { "写线程未进入等待" }
            Thread.yield()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun AdbClient.streams(): ConcurrentHashMap<Int, AdbStream> =
        AdbClient::class.java.getDeclaredField("streams").apply { isAccessible = true }.get(this) as ConcurrentHashMap<Int, AdbStream>

    private fun AdbClient.setField(name: String, value: Any) {
        AdbClient::class.java.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }

    private class CapturedWire : OutputStream() {
        val writes = LinkedBlockingQueue<ByteArray>()
        override fun write(value: Int) = error("expected complete frame")
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            val buffer = ByteBuffer.wrap(bytes, offset, length).order(ByteOrder.LITTLE_ENDIAN)
            if (buffer.int == AdbProtocol.A_WRTE) {
                writes.offer(bytes.copyOfRange(offset + AdbMessage.HEADER_LENGTH, offset + length))
            }
        }
    }

    companion object {
        private val identity by lazy {
            AdbIdentity(KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair())
        }
    }
}
