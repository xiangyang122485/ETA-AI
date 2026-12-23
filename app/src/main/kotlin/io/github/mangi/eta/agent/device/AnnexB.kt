package io.github.mangi.eta.agent.device

/** Annex-B helpers shared by the H.264 player; kept free of Android types so the parser stays unit-testable. */
internal object AnnexB {
    /**
     * Returns (nalStartIndex, nalHeaderIndex) for the first start code at or after [from].
     * The header byte (and thus the NAL type) sits right after the 3- or 4-byte code.
     */
    fun findStartCode(buffer: ByteArray, from: Int): Pair<Int, Int>? {
        var i = from
        while (i + 2 < buffer.size) {
            if (buffer[i] == 0.toByte() && buffer[i + 1] == 0.toByte()) {
                if (buffer[i + 2] == 1.toByte()) return i to i + 3
                if (buffer[i + 2] == 0.toByte() && i + 3 < buffer.size && buffer[i + 3] == 1.toByte()) {
                    return i to i + 4
                }
            }
            i++
        }
        return null
    }

    fun withoutStartCode(nal: ByteArray): ByteArray {
        var i = 0
        if (nal.size >= 4 && nal[0] == 0.toByte() && nal[1] == 0.toByte()) {
            i = if (nal[2] == 1.toByte()) 3 else if (nal[2] == 0.toByte() && nal[3] == 1.toByte()) 4 else 0
        }
        return if (i == 0) nal else nal.copyOfRange(i, nal.size)
    }

    fun concat(head: ByteArray, chunk: ByteArray, length: Int): ByteArray {
        val out = ByteArray(head.size + length)
        head.copyInto(out, 0)
        chunk.copyInto(out, head.size, 0, length)
        return out
    }
}
