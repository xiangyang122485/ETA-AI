package io.github.mangi.eta.plugin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EtapTtsStreamProtocolTest {
    @Test fun chunkLimitAndNonEmptyRequirementAreEnforced() {
        val stream = stream()
        assertTrue(runCatching { stream.nextChunkSequence(ByteArray(EtapTtsStreamProtocol.MAX_CHUNK_BYTES + 1)) }.isFailure)
        assertTrue(runCatching { stream.nextChunkSequence(byteArrayOf()) }.isFailure)
        assertTrue(stream.isClosed().not())
        stream.close()
    }

    @Test fun onlyMatchingTokenOwnerGenerationAndPendingSequenceCanBeAcknowledged() {
        val stream = stream()
        val bytes = byteArrayOf(1, 2)
        val sequence = stream.nextChunkSequence(bytes)
        assertFalse(stream.acknowledge("other", OWNER, GENERATION, sequence))
        assertFalse(stream.acknowledge(TOKEN, "other.owner", GENERATION, sequence))
        assertFalse(stream.acknowledge(TOKEN, OWNER, GENERATION + 1, sequence))
        assertFalse(stream.acknowledge(TOKEN, OWNER, GENERATION, sequence + 1))
        assertTrue(stream.isCurrentChunk(TOKEN, OWNER, GENERATION, sequence, bytes))
        assertTrue(stream.acknowledge(TOKEN, OWNER, GENERATION, sequence))
        assertFalse(stream.isCurrentChunk(TOKEN, OWNER, GENERATION, sequence, bytes))
        stream.close()
    }

    @Test fun nextChunkCannotBeProducedUntilCurrentChunkIsAcknowledged() {
        val stream = stream()
        val first = stream.nextChunkSequence(byteArrayOf(1))
        assertTrue(runCatching { stream.nextChunkSequence(byteArrayOf(2)) }.isFailure)
        assertTrue(stream.acknowledge(TOKEN, OWNER, GENERATION, first))
        assertTrue(stream.nextChunkSequence(byteArrayOf(2)) > first)
        stream.close()
    }

    @Test fun closeIsIdempotentAndRejectsLateChunksAndAcks() {
        val stream = stream()
        val sequence = stream.nextChunkSequence(byteArrayOf(1))
        stream.close()
        stream.close()
        assertTrue(stream.isClosed())
        assertFalse(stream.isCurrentChunk(TOKEN, OWNER, GENERATION, sequence, byteArrayOf(1)))
        assertFalse(stream.acknowledge(TOKEN, OWNER, GENERATION, sequence))
        assertTrue(runCatching { stream.nextChunkSequence(byteArrayOf(2)) }.isFailure)
    }

    private fun stream() = EtapTtsStreamProtocol(TOKEN, OWNER, GENERATION)

    private companion object {
        const val TOKEN = "request-token"
        const val OWNER = "test.etap.tts"
        const val GENERATION = 7L
    }
}
