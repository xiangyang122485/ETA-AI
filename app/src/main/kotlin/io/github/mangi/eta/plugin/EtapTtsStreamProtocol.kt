package io.github.mangi.eta.plugin

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** TTS-only bounded PCM protocol state shared by the isolated runner and host broker. */
internal class EtapTtsStreamProtocol(
    val requestToken: String,
    val ownerId: String,
    val generation: Long,
    private val maxChunkBytes: Int = MAX_CHUNK_BYTES,
) : AutoCloseable {
    private val nextSequence = AtomicLong(0)
    private val pendingAck = AtomicReference<Long?>(null)
    private val closed = AtomicBoolean(false)

    init {
        require(requestToken.isNotBlank())
        require(ownerId.matches(Regex("^[a-z0-9][a-z0-9._-]{1,63}$")))
        require(generation > 0)
        require(maxChunkBytes in 1..MAX_CHUNK_BYTES)
    }

    fun nextChunkSequence(bytes: ByteArray): Long {
        check(!closed.get()) { "TTS_STREAM_CLOSED" }
        require(bytes.isNotEmpty() && bytes.size <= maxChunkBytes) { "TTS_PCM_CHUNK_SIZE_INVALID" }
        check(pendingAck.get() == null) { "TTS_PCM_ACK_PENDING" }
        val sequence = nextSequence.getAndIncrement()
        check(pendingAck.compareAndSet(null, sequence)) { "TTS_PCM_ACK_PENDING" }
        return sequence
    }

    fun acknowledge(token: String, owner: String, ownerGeneration: Long, sequence: Long): Boolean {
        if (closed.get() || token != requestToken || owner != ownerId || ownerGeneration != generation) return false
        return pendingAck.compareAndSet(sequence, null)
    }

    fun isCurrentChunk(token: String, owner: String, ownerGeneration: Long, sequence: Long, bytes: ByteArray): Boolean =
        !closed.get() && token == requestToken && owner == ownerId && ownerGeneration == generation &&
            bytes.isNotEmpty() && bytes.size <= maxChunkBytes && pendingAck.get() == sequence

    fun isClosed(): Boolean = closed.get()

    override fun close() {
        closed.set(true)
        pendingAck.set(null)
    }

    companion object {
        const val MAX_CHUNK_BYTES = 32 * 1024
    }
}
